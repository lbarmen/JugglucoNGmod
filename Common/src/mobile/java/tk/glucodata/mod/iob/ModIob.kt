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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import tk.glucodata.JournalSnapshotAccess
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.journal.IobDose
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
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
 * file, read only), the journal's doses from upstream's journal (every minute), the active insulin time from the pump
 * window ([ModIobSettings.diaMinutes], 5:00 by default). The readings, the time found from them (a hint only,
 * [ModIobCalc.fitDia]) and the self-check of the set time ([ModIobSelfCheck]) are kept in [ModIobStore] and judged
 * again at every reading.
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

    /**
     * The journal's doses: not the pump's ([pen]) and all ([all]; null - upstream's journal is off); [copies] - doses
     * left out as copies of the pump's boluses ([ModIobPumpDoses.isCopy]).
     */
    internal data class JournalDoses(val pen: List<IobDose>, val all: List<IobDose>?, val copies: Int = 0)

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

    /** The journal's doses at a moment, the pump's boluses known then given; tests put their own. */
    @Volatile
    internal var readJournal: (Context, Long, List<ModPumpDose>) -> JournalDoses? = { c, now, pump -> journalDoses(c, now, pump) }

    /** A journal was read since the start (until then "off" is not known). Under [lock]. */
    private var journalKnown = false

    /** Upstream's HTTP API follower is on (the snapshot is then its); tests put their own. */
    @Volatile
    internal var followerOn: (Context) -> Boolean = { c ->
        try {
            ApiGlucoseSourceRegistry.loadConfig(c).enabled
        } catch (_: Throwable) {
            true // unknown: the snapshot may be the follower's
        }
    }

    /**
     * What the pump window shows in its active insulin rows: [fittedDia] - the time found from the pump's numbers (null -
     * not yet; a hint only), [checkFailed] - the self-check of the set time [checkedDia] failed, [journalOff] - upstream's
     * journal is off (mode "by the app's insulin" has no number then).
     */
    data class Status(
        val fittedDia: Int? = null,
        val checkedDia: Int? = null,
        val checkFailed: Boolean = false,
        val journalOff: Boolean = false,
    )

    private val statusFlow = MutableStateFlow(Status())

    /** For the pump window (read on the main thread, without the lock). */
    val status: StateFlow<Status> = statusFlow

    /** The last number put into upstream's snapshot (the broadcast cache is dropped only when it moved). */
    private var publishedUnits = Double.NaN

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
     * The pump window set another active insulin time (already saved in [ModIobSettings]): the self-check starts afresh
     * for it, the number is computed again at once, a journal line says so. On our thread, never the caller's.
     */
    fun diaChanged(context: Context) {
        start(context)
        post {
            try {
                val c = app ?: return@post
                load(c)
                val dia = dia(c)
                synchronized(lock) {
                    saved = saved.copy(check = ModIobCheck(dia))
                    saveLocked(c)
                    publishStatusLocked(dia)
                }
                PumpBtJournal.add("active insulin: time set to ${hours(dia)} in the pump window, self-check afresh")
            } catch (t: Throwable) {
                PumpBtLog.w("active insulin: time not taken (${t.javaClass.simpleName})")
            }
            run(force = true, changed = true)
        }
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
            val dia = c?.let { dia(it) } ?: ModIobCalc.DIA_DEFAULT
            synchronized(lock) {
                val reading = ModPumpReading(atMs, units)
                val readings = ModIobReadings.add(saved.readings, reading, now) ?: return
                val fit = ModIobCalc.fitDia(readings, doses, knownSinceMs)
                val oldFitted = saved.fittedDia
                val fitted = fit.minutes ?: oldFitted
                val previous = anchorLocked()
                val judged = ModIobSelfCheck.judge(readings, reading, doses, dia, knownSinceMs)
                val oldCheck = saved.check?.takeIf { it.forDia == dia }
                val check = ModIobSelfCheck.next(oldCheck, dia, judged?.off, atMs)
                checkLine(previous, reading, dia, judged, check, oldCheck, oldFitted, fit, c)
                saved = saved.copy(readings = readings, fittedDia = fitted, check = check)
                saveLocked(c)
                publishStatusLocked(dia)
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
            val pump = synchronized(lock) { doses }
            val j = try {
                readJournal(c, now, pump)
            } catch (_: Throwable) {
                null
            }
            synchronized(lock) {
                if (j != null) takeJournalLocked(j, dia(c))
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
            val dia = dia(c)
            synchronized(lock) {
                if (!loaded) {
                    saved = s.copy(readings = ModIobReadings.merge(s.readings, saved.readings),
                        fittedDia = saved.fittedDia ?: s.fittedDia, clearedAtMs = saved.clearedAtMs ?: s.clearedAtMs,
                        check = saved.check ?: s.check)
                    loaded = true
                    publishStatusLocked(dia)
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
        val dia = c?.let { dia(it) } ?: ModIobCalc.DIA_DEFAULT
        val failed = saved.check?.takeIf { it.forDia == dia }?.failed == true
        val inputs = ModIobInputs(mode, anchorLocked(), doses, dia, journal.pen, journal.all, failed)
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

    /** The active insulin time set in the pump window ([ModIobCalc.DIA_DEFAULT] when it cannot be read). */
    private fun dia(c: Context): Int = try {
        ModIobSettings(c).diaMinutes
    } catch (_: Throwable) {
        ModIobCalc.DIA_DEFAULT
    }

    /** The pump window's [status] from the kept memory for the set time [dia]. Under [lock]. */
    private fun publishStatusLocked(dia: Int) {
        val check = saved.check?.takeIf { it.forDia == dia }
        statusFlow.value = Status(saved.fittedDia, dia, check?.failed == true, journalKnown && journal.all == null)
    }

    /** The journal's doses just read: kept, the pump window told whether the journal is off. Under [lock]. */
    private fun takeJournalLocked(j: JournalDoses, dia: Int) {
        journal = j
        journalKnown = true
        publishStatusLocked(dia)
    }

    /** Tests: [j] taken as if just read, the number computed at [now]. */
    internal fun takeJournalForTest(j: JournalDoses, now: Long) {
        synchronized(lock) {
            takeJournalLocked(j, app?.let { dia(it) } ?: ModIobCalc.DIA_DEFAULT)
            updateLocked(app, now)
        }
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
     * The link journal at a reading: the pump's number, the previous reading carried on by the curve with the set time
     * [dia], the curve alone, the time, the self-check ([judged] - how far a reading 30-60 minutes before, carried on,
     * was; null - not judged) and the time found from the pump's numbers (a hint); the self-check failed or passed again,
     * or another time found - one line more. Numbers only, no doses.
     */
    private fun checkLine(
        previous: ModPumpReading?, reading: ModPumpReading, dia: Int, judged: ModIobSelfCheck.Judged?, check: ModIobCheck,
        oldCheck: ModIobCheck?, oldFitted: Int?, fit: ModIobCalc.DiaFit, c: Context?,
    ) {
        try {
            val mode = c?.let { mode(it) } ?: ModIobMode.PUMP
            val line = StringBuilder("active insulin: pump ").append(units(reading.units))
            if (previous != null && reading.atMs - previous.atMs <= ModIobCalc.HIDE_MS) {
                line.append(", computed ").append(units(ModIobCalc.pumpPart(previous, doses, dia, reading.atMs)))
                    .append(" (from ").append(clock(previous.atMs)).append(')')
            }
            line.append(", curve ").append(units(ModIobCalc.curve(doses, dia, reading.atMs)))
                .append(", time ").append(hours(dia))
            line.append(", check ")
                .append(judged?.let { "off ${units(it.off)} from ${clock(it.base.atMs)}" } ?: "not judged")
            if (judged != null && check.judgedAtMs != reading.atMs) line.append(" not counted (< 10 min)")
                .append(" (misses ").append(check.misses).append(", matches ").append(check.matches)
                .append(if (check.failed) ", failed)" else ")")
            val found = fit.minutes ?: oldFitted
            if (found != null) {
                line.append(", found ").append(hours(found))
            } else {
                line.append(", found not yet (usable readings ").append(fit.usable).append(')')
            }
            // the app's way at the same moment (journal of the last minute), to check it against the pump too
            val all = journal.all
            line.append(", app ").append(
                when {
                    !journalKnown -> "unknown"
                    all == null -> "off"
                    else -> units(ModIobCalc.journal(all, reading.atMs))
                },
            )
            if (journal.copies > 0) line.append(" (copies of pump boluses left out ").append(journal.copies).append(')')
            line.append(", mode ").append(mode.name.lowercase())
            PumpBtJournal.add(line.toString())
            val wasFailed = oldCheck?.failed == true
            if (check.failed && !wasFailed) {
                PumpBtJournal.add(
                    "active insulin: self-check failed - ${ModIobSelfCheck.FAIL_COUNT} readings in a row off the pump " +
                        "by more than ${units(ModIobSelfCheck.OFF_U)} U with the time ${hours(dia)}: the pump's number " +
                        "is shown as is, the pump window asks to check the time",
                )
            } else if (!check.failed && wasFailed) {
                PumpBtJournal.add(
                    "active insulin: self-check passed again - ${ModIobSelfCheck.PASS_COUNT} readings in a row within " +
                        "${units(ModIobSelfCheck.OFF_U)} U, the curve carries the number again",
                )
            }
            if (fit.minutes != null && fit.minutes != oldFitted) {
                PumpBtJournal.add(
                    "active insulin: by ${fit.usable} pump readings the time looks like ${hours(fit.minutes)} " +
                        "(error ${units(fit.rms ?: 0.0)} U; set ${hours(dia)}; a hint only)",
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
     * longest insulin type's action before [now]: not the pump's rows (pens) and all. A dose that is not a pump row but
     * repeats one of the pump's boluses [pump] ([ModIobPumpDoses.isCopy]) is left out of both ([journalCopiesOut]).
     * Upstream's journal off - no pens, no "all".
     */
    private fun journalDoses(c: Context, now: Long, pump: List<ModPumpDose>): JournalDoses {
        val prefs = c.applicationContext.getSharedPreferences(UPSTREAM_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(UPSTREAM_JOURNAL_ON, true)) return JournalDoses(emptyList(), null)
        return runBlocking(Dispatchers.IO) {
            val repo = JournalRepository()
            val presets = repo.getInsulinPresetsSnapshot().associateBy { it.id }
            val longest = presets.values.maxOfOrNull { it.durationMinutes.coerceAtLeast(0) } ?: 0
            val window = maxOf(longest.toLong() * 60_000L, ModIobCalc.DIA_MAX * 60_000L) + 60_000L
            val entries = repo.getEntriesBetweenSnapshot(now - window, now)
            val kept = journalCopiesOut(entries, pump)
            val pen = kept.filter { it.sourceRecordId?.startsWith(PUMP_ROW) != true }
            JournalDoses(iob(pen, presets), iob(kept, presets), entries.size - kept.size)
        }
    }

    /**
     * [entries] without the insulin doses that are not pump rows and repeat one of the pump's boluses [pump] (the owner's
     * word 02.12: no bolus counted twice in either mode).
     */
    internal fun journalCopiesOut(entries: List<JournalEntry>, pump: List<ModPumpDose>): List<JournalEntry> =
        if (pump.isEmpty()) entries else entries.filterNot { e ->
            e.type == JournalEntryType.INSULIN && e.sourceRecordId?.startsWith(PUMP_ROW) != true &&
                ModIobPumpDoses.isCopy(e.timestamp, e.amount?.toDouble() ?: Double.NaN, pump)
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
            journalKnown = false
            lastRunAtMs = Long.MIN_VALUE
            publishedUnits = Double.NaN
            statusFlow.value = Status()
        }
        app = null
        readJournal = { c, now, pump -> journalDoses(c, now, pump) }
        followerOn = { c ->
            try {
                ApiGlucoseSourceRegistry.loadConfig(c).enabled
            } catch (_: Throwable) {
                true
            }
        }
    }
}
