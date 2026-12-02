package tk.glucodata.mod.iob

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import tk.glucodata.JournalSnapshotAccess
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.journal.IobDose
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalIobCalculator
import tk.glucodata.data.journal.JournalRepository
import tk.glucodata.drivers.api.ApiGlucoseSourceRegistry
import tk.glucodata.drivers.api.ApiIobSnapshot
import tk.glucodata.mod.carelink.CareLinkClock
import tk.glucodata.mod.carelink.CareLinkStateStore
import tk.glucodata.mod.carelink.PumpSourceSwitch
import tk.glucodata.mod.pumpbt.PumpBtHistoryStore
import tk.glucodata.mod.pumpbt.PumpBtJournal
import tk.glucodata.mod.pumpbt.PumpBtLog
import tk.glucodata.mod.pumpbt.core.PumpEvent
import tk.glucodata.mod.pumpbt.core.PumpEvents

/**
 * JugglucoNGmod: the phone's own active insulin (the owner's decision 02.12: [ModIobCalc], [ModIobCurve]) - one per
 * process.
 *
 * **Inputs.** The pump's numbers come from each Bluetooth cycle ([onPumpReading], through `CareLinkIob`), its boluses
 * from the cycle's history events ([onPumpEvents], from `PumpBtSource`; at the process start from the history memory
 * file, read only), the journal's doses from upstream's journal (every minute). The readings and the active insulin time
 * are kept in [ModIobStore]; the time is found again at every reading ([ModIobCalc.fitDia]).
 *
 * **Output.** [ModIobNow] for the always-on line, the widget and the watch face (they compute the number at their own
 * moment); in mode [ModIobMode.PUMP] also upstream's remote snapshot [ApiIobSnapshot] (the IoB plate of the home screen,
 * the notification, the `glucodata.Minute` broadcast) - our number with the time of the computation, once a minute and at
 * every reading, so it no longer stays for 30 minutes and then drops; taken away when there is none (then upstream's own
 * journal computation shows again). Mode [ModIobMode.APP] leaves the snapshot to upstream: their journal computation is
 * the same number. Nothing goes to Nightscout or Clone (upstream keeps remote snapshots off those). Upstream's HTTP API
 * follower switched on - the snapshot is its, never touched.
 *
 * **Link journal.** At every reading one line "pump number / computed" (no doses): to check the curve on the phone.
 *
 * Calls are safe from any thread; the minute's work runs on our own thread, the reading's at once on the caller's.
 */
object ModIob {

    /** How often the number is computed again on our own thread. */
    const val TICK_MS = 60_000L

    /** A new reading of the phone (upstream's refresh bus) computes again at most this often. */
    const val MIN_GAP_MS = 20_000L

    /** The pump's journal rows: their sourceRecordId (`PumpBtBridge.journalKey`). */
    private const val PUMP_ROW = "carelink:"

    /** Upstream's journal switch (`OutboundApiJournalSnapshot`: their preferences file and key, read only). */
    private const val UPSTREAM_PREFS = "tk.glucodata_preferences"
    private const val UPSTREAM_JOURNAL_ON = "dashboard_journal_enabled"

    /** The journal's doses: not the pump's ([pen]) and all ([all]; null - upstream's journal is off). */
    internal data class JournalDoses(val pen: List<IobDose>, val all: List<IobDose>?)

    private val lock = Any()

    @Volatile private var app: Context? = null

    // under lock
    private var executor: ScheduledExecutorService? = null
    private var busJob: Job? = null
    private var loaded = false
    private var saved = ModIobSaved()
    private var dosesKnown = false
    private var doses: List<ModPumpDose> = emptyList()
    private var knownSinceMs: Long? = null
    private var journal = JournalDoses(emptyList(), null)
    private var published: ApiIobSnapshot.RemoteIob? = null
    private var lastRunAtMs = Long.MIN_VALUE

    /** The journal's doses at a moment; tests put their own. */
    @Volatile
    internal var readJournal: (Context, Long) -> JournalDoses? = { c, now -> journalDoses(c, now) }

    /** Upstream's HTTP API follower is on (the snapshot is then its); tests put their own. */
    @Volatile
    internal var followerOn: (Context) -> Boolean = { c ->
        try {
            ApiGlucoseSourceRegistry.loadConfig(c).enabled
        } catch (_: Throwable) {
            true // unknown: the snapshot may be the follower's
        }
    }

    /** The kept active insulin time, read without the lock (the pump window draws on the main thread). */
    @Volatile private var foundDia: Int? = null

    /** The last number put into upstream's snapshot (the broadcast cache is dropped only when it moved). */
    private var publishedUnits = Double.NaN

    /** The active insulin time found (minutes), null - not yet: for the pump window. */
    fun diaMinutes(): Int? = foundDia

    /**
     * Starts the minute's work for the life of the process (the pump starter at the process start, the first cycle of a
     * source turned on later); again - nothing. The first run at once: the number is there before the next reading.
     */
    fun start(context: Context) {
        attach(context)
        synchronized(lock) {
            if (executor != null) return
            try {
                val ex = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ModIob").apply { isDaemon = true } }
                executor = ex
                ex.scheduleWithFixedDelay({ run(force = true) }, 0L, TICK_MS, TimeUnit.MILLISECONDS)
                // also while the phone dozes between sensor packets: each new reading wakes this too
                busJob = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
                    PumpBtLog.w("active insulin: refresh watch failed (${t.javaClass.simpleName})")
                }).launch {
                    UiRefreshBus.revision.drop(1).collect { post { run(force = false) } }
                }
            } catch (t: Throwable) {
                PumpBtLog.w("active insulin: not started (${t.javaClass.simpleName})")
            }
        }
    }

    /** The pump window changed the mode: computed and published again at once, on our thread (never the caller's). */
    fun modeChanged(context: Context) {
        start(context)
        post { run(force = true, changed = true) }
    }

    /**
     * The pump's boluses of one cycle ([events] - every event built from the history memory, pump local times in
     * [zone]); starts the minute's work when it is not running (a source turned on in this process). Never throws.
     */
    internal fun onPumpEvents(context: Context, events: List<PumpEvent>, zone: ZoneId) {
        try {
            val d = ModIobPumpDoses.from(events, zone)
            val since = ModIobPumpDoses.knownSince(events, zone)
            synchronized(lock) {
                doses = d
                knownSinceMs = since
                dosesKnown = true
            }
            start(context)
        } catch (t: Throwable) {
            PumpBtLog.w("active insulin: boluses not taken (${t.javaClass.simpleName})")
        }
    }

    /**
     * The pump's active insulin [units] read at [atMs] (phone clock; a cycle of a source that is on): kept, the time
     * found again, the check line written and the number published at once; the journal's doses follow on our thread.
     * Never throws.
     */
    fun onPumpReading(units: Double, atMs: Long) {
        val c = app
        try {
            if (c != null) load(c)
            val now = CareLinkClock.now()
            synchronized(lock) {
                val readings = ModIobReadings.add(saved.readings, ModPumpReading(atMs, units), now) ?: return
                val fit = ModIobCalc.fitDia(readings, doses, knownSinceMs)
                val oldDia = saved.diaMinutes
                val dia = fit.minutes ?: oldDia
                val previous = anchorLocked()
                checkLine(previous, ModPumpReading(atMs, units), oldDia, dia, fit, c)
                saved = saved.copy(readings = readings, diaMinutes = dia)
                foundDia = dia
                saveLocked(c)
                updateLocked(c, now, changed = true)
            }
        } catch (t: Throwable) {
            PumpBtLog.w("active insulin: reading not taken (${t.javaClass.simpleName})")
        }
        post { run(force = true) }
    }

    /**
     * The pump source was turned off: nothing is shown until its next reading, our number leaves upstream's snapshot
     * now. The readings and the time stay (for when it is on again). Never throws.
     */
    fun clear() {
        try {
            // the kept readings and time first: a save of an empty memory must not write over them
            app?.let { load(it) }
            synchronized(lock) {
                saved = saved.copy(clearedAtMs = CareLinkClock.now())
                saveLocked(app)
                ModIobNow.inputs = null
                unpublishLocked()
            }
        } catch (t: Throwable) {
            PumpBtLog.w("active insulin: not cleared (${t.javaClass.simpleName})")
        }
    }

    // MARK: - The minute's work

    private fun attach(context: Context) {
        if (app == null) app = context.applicationContext ?: context
    }

    /** [block] on our thread; false - not started. */
    private fun post(block: () -> Unit): Boolean {
        val ex = synchronized(lock) { executor } ?: return false
        return try {
            ex.execute { block() }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * One computation: the source off - nothing; else the journal read again and the number published ([changed] - the
     * mode was changed: upstream's broadcast cache is dropped at once).
     */
    private fun run(force: Boolean, changed: Boolean = false) {
        val c = app ?: return
        try {
            val now = CareLinkClock.now()
            if (!PumpSourceSwitch.bluetoothOn(c)) {
                synchronized(lock) {
                    ModIobNow.inputs = null
                    unpublishLocked()
                }
                return
            }
            synchronized(lock) {
                if (!force && now - lastRunAtMs in 0 until MIN_GAP_MS) return
                lastRunAtMs = now
            }
            load(c)
            val j = try {
                readJournal(c, now)
            } catch (_: Throwable) {
                null
            }
            synchronized(lock) {
                if (j != null) journal = j
                updateLocked(c, now, changed)
            }
        } catch (t: Throwable) {
            PumpBtLog.w("active insulin: not computed (${t.javaClass.simpleName})")
        }
    }

    /** The kept readings and, until a cycle brings them, the boluses of the history memory file - once. */
    private fun load(c: Context) {
        val needSaved: Boolean
        val needDoses: Boolean
        synchronized(lock) {
            needSaved = !loaded
            needDoses = !dosesKnown
        }
        if (needSaved) {
            var s = ModIobStore(c).load()
            if (s.readings.isEmpty()) s = s.copy(readings = listOfNotNull(lastKnownReading(c)))
            synchronized(lock) {
                if (!loaded) {
                    saved = s.copy(readings = ModIobReadings.merge(s.readings, saved.readings),
                        diaMinutes = saved.diaMinutes ?: s.diaMinutes, clearedAtMs = saved.clearedAtMs ?: s.clearedAtMs)
                    foundDia = saved.diaMinutes
                    loaded = true
                }
            }
        }
        if (needDoses) {
            val zone = ZoneId.systemDefault()
            val events = historyEvents(c)
            if (events != null) {
                val d = ModIobPumpDoses.from(events, zone)
                val since = ModIobPumpDoses.knownSince(events, zone)
                synchronized(lock) {
                    if (!dosesKnown) {
                        doses = d
                        knownSinceMs = since
                        dosesKnown = true
                    }
                }
            }
        }
    }

    /** The pump's last number the intake kept (`pump.json`): the first anchor after an update. */
    private fun lastKnownReading(c: Context): ModPumpReading? = try {
        CareLinkStateStore(c).read().pumpNow?.let { p ->
            val units = p.iobUnits?.takeIf { it.isFinite() && it >= 0.0 } ?: return@let null
            ModPumpReading(p.iobAtMs ?: p.dataAtMs, units)
        }
    } catch (_: Throwable) {
        null
    }

    /** Every event of the history memory file, read only (the source owns the file); null - none or not readable. */
    private fun historyEvents(c: Context): List<PumpEvent>? = try {
        val f = File(File(c.noBackupFilesDir, PumpBtHistoryStore.DIR), PumpBtHistoryStore.FILE)
        if (!f.isFile) {
            null
        } else {
            val m = PumpBtHistoryStore.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
            PumpEvents.build(m.records, m.reference, m.contiguousTo).events
        }
    } catch (_: Throwable) {
        null
    }

    /** The newest reading not before the source was last turned off. Under [lock]. */
    private fun anchorLocked(): ModPumpReading? {
        val last = saved.readings.lastOrNull() ?: return null
        val cleared = saved.clearedAtMs
        return if (cleared != null && last.atMs <= cleared) null else last
    }

    /**
     * The inputs for every surface, and upstream's snapshot by the mode ([changed] - a new reading or mode: their
     * broadcast cache is dropped at once). Under [lock].
     */
    private fun updateLocked(c: Context?, now: Long, changed: Boolean = false) {
        val mode = c?.let { mode(it) } ?: ModIobMode.PUMP
        val inputs = ModIobInputs(mode, anchorLocked(), doses, saved.diaMinutes, journal.pen, journal.all)
        ModIobNow.inputs = inputs
        val shown = ModIobCalc.shown(inputs, now)
        val follower = c?.let { followerOn(it) } ?: false
        if (mode == ModIobMode.PUMP && shown != null && !follower) publishLocked(shown.units, now, changed) else unpublishLocked()
    }

    private fun mode(c: Context): ModIobMode = try {
        ModIobSettings(c).mode
    } catch (_: Throwable) {
        ModIobMode.PUMP
    }

    /**
     * Our number into upstream's snapshot with the time of the computation (a clock set back - ours goes first).
     * Upstream's broadcast cache (30 s) is dropped only for a new reading or mode ([changed]), a first number or one moved
     * by [CACHE_STEP_U]: a dropped cache gives a caller on the main thread no number at all until it is built again, and
     * the slow fall reaches the cache within its 30 seconds anyway.
     */
    private fun publishLocked(units: Double, now: Long, changed: Boolean) {
        val ours = published
        if (ours != null && now < ours.timestampMillis && ApiIobSnapshot.fresh(now) === ours) ApiIobSnapshot.clear()
        val remote = ApiIobSnapshot.RemoteIob(units.toFloat(), Float.NaN, Float.NaN, now)
        if (ApiIobSnapshot.update(remote)) {
            val moved = ours == null || !publishedUnits.isFinite() || kotlin.math.abs(units - publishedUnits) >= CACHE_STEP_U
            published = remote
            publishedUnits = units
            if (changed || moved) JournalSnapshotAccess.invalidateBroadcastIobCache()
        }
    }

    /** See [publishLocked]. */
    private const val CACHE_STEP_U = 0.05

    /** Our number out of upstream's snapshot - only while it still holds ours. */
    private fun unpublishLocked() {
        val ours = published ?: return
        published = null
        publishedUnits = Double.NaN
        if (ApiIobSnapshot.fresh(CareLinkClock.now()) === ours) {
            ApiIobSnapshot.clear()
            JournalSnapshotAccess.invalidateBroadcastIobCache()
        }
    }

    private fun saveLocked(c: Context?) {
        val ctx = c ?: return
        try {
            ModIobStore(ctx).save(saved)
        } catch (t: Throwable) {
            PumpBtLog.w("active insulin memory not saved (${t.javaClass.simpleName})")
        }
    }

    // MARK: - The check line

    private val clockFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    /**
     * The link journal at a reading: the pump's number, what was shown just before (the previous reading carried on by
     * the curve), the curve alone and the time - or that the time is not found yet; a time found or changed - one line
     * more. Numbers only, no doses.
     */
    private fun checkLine(
        previous: ModPumpReading?, reading: ModPumpReading, oldDia: Int?, dia: Int?, fit: ModIobCalc.DiaFit, c: Context?,
    ) {
        try {
            val mode = c?.let { mode(it) } ?: ModIobMode.PUMP
            val line = StringBuilder("active insulin: pump ").append(units(reading.units))
            if (dia != null) {
                if (previous != null && reading.atMs - previous.atMs <= ModIobCalc.HIDE_MS) {
                    line.append(", computed ").append(units(ModIobCalc.pumpPart(previous, doses, dia, reading.atMs)))
                        .append(" (from ").append(clock(previous.atMs)).append(')')
                }
                line.append(", curve ").append(units(ModIobCalc.curve(doses, dia, reading.atMs)))
                    .append(", time ").append(hours(dia))
            } else {
                line.append(", time not found yet (usable readings ").append(fit.usable).append(')')
            }
            line.append(", mode ").append(mode.name.lowercase())
            PumpBtJournal.add(line.toString())
            if (fit.minutes != null && fit.minutes != oldDia) {
                PumpBtJournal.add(
                    "active insulin: time ${hours(fit.minutes)} found from ${fit.usable} pump readings " +
                        "(error ${units(fit.rms ?: 0.0)} U)" + (oldDia?.let { ", was ${hours(it)}" } ?: ""),
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun units(v: Double) = String.format(Locale.ROOT, "%.2f", v)

    private fun hours(minutes: Int) = String.format(Locale.ROOT, "%d:%02d", minutes / 60, minutes % 60)

    private fun clock(ms: Long) = clockFormat.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    // MARK: - The journal

    /**
     * Upstream's journal insulin doses with their own curves (their computation, `JournalIobCalculator`) within the
     * longest insulin type's action before [now]: not the pump's rows (pens) and all. Upstream's journal off - no pens,
     * no "all".
     */
    private fun journalDoses(c: Context, now: Long): JournalDoses {
        val prefs = c.applicationContext.getSharedPreferences(UPSTREAM_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(UPSTREAM_JOURNAL_ON, true)) return JournalDoses(emptyList(), null)
        return runBlocking(Dispatchers.IO) {
            val repo = JournalRepository()
            val presets = repo.getInsulinPresetsSnapshot().associateBy { it.id }
            val longest = presets.values.maxOfOrNull { it.durationMinutes.coerceAtLeast(0) } ?: 0
            val window = maxOf(longest.toLong() * 60_000L, ModIobCalc.DIA_MAX * 60_000L) + 60_000L
            val entries = repo.getEntriesBetweenSnapshot(now - window, now)
            val pen = entries.filter { it.sourceRecordId?.startsWith(PUMP_ROW) != true }
            JournalDoses(iob(pen, presets), iob(entries, presets))
        }
    }

    private fun iob(entries: List<JournalEntry>, presets: Map<Long, tk.glucodata.data.journal.JournalInsulinPreset>) =
        JournalIobCalculator.dosesFromModels(entries, presets).map { IobDose(it.timestampMillis, it.amountUnits, it.curvePoints) }

    /** Back to the start (tests): the thread stopped, the memory and our snapshot gone, the loaders back. */
    internal fun resetForTest() {
        synchronized(lock) {
            executor?.shutdownNow()
            executor = null
            busJob?.cancel()
            busJob = null
            unpublishLocked()
            ModIobNow.inputs = null
            loaded = false
            saved = ModIobSaved()
            dosesKnown = false
            doses = emptyList()
            knownSinceMs = null
            journal = JournalDoses(emptyList(), null)
            lastRunAtMs = Long.MIN_VALUE
            publishedUnits = Double.NaN
        }
        foundDia = null
        app = null
        readJournal = { c, now -> journalDoses(c, now) }
        followerOn = { c ->
            try {
                ApiGlucoseSourceRegistry.loadConfig(c).enabled
            } catch (_: Throwable) {
                true
            }
        }
    }
}
