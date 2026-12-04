package tk.glucodata.mod.watch

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import tk.glucodata.UiRefreshBus
import tk.glucodata.mod.iob.ModIobNow
import tk.glucodata.mod.iob.ModIobShown

/**
 * JugglucoNGmod, watch block (watch face, 20.11 decision "1a with fixes"; since 02.12 the phone's own number): the
 * active insulin for the watch face, carried by `/mod/tick` ([ModWatchMessages.PumpIob]).
 *
 * **The phone's own number.** [ModIobNow] - the active insulin the phone computes itself (`mod/iob/ModIob`: as on the
 * pump or by the app's insulin; it goes on between the pump's readings and without the link) - the same number as the
 * always-on display and the widget. Never upstream's journal number alone (`JournalIobAccess`, `RemoteIobSnapshot`,
 * Clone or Nightscout): without the pump the watch shows nothing rather than a journal "0".
 *
 * **Fresh or dim, the watch code unchanged.** The number is computed at the tick: its age at sending is 0 while the
 * pump's last reading is up to 30 minutes old - the watch shows it in light blue; older (up to 5 hours, boluses after it
 * not known) it is sent with the age [STALE_AGE_SEC] - the watch's own fresh limit (`FaceValues.IOB_FRESH_MINUTES`), so
 * it is dim at once; past 5 hours none - the watch drops its copy. The watch ages the number on its own clock between
 * ticks, as before: a phone gone quiet still dims it and then shows "- U".
 *
 * **Extra ticks.** Looked at once a minute on our own thread and on every new reading on the phone
 * (`UiRefreshBus.revision`, which also runs while the device dozes between sensor packets). A tick with
 * [ModWatchMessages.REASON_IOB] goes when the number came or went, turned dim or fresh, or moved by
 * [PumpIobTicks.MIN_STEP_TENTHS] tenths or more since the last tick (a bolus, a reading) - not within
 * [WatchTicker.MIN_EXTRA_GAP_MS] of any tick ([PumpIobTicks.due]); the slow fall between readings rides the 5-minute
 * cycle tick. The log has no doses.
 */
object PumpIobPhone {

    /** How often the number is looked at on our own thread. */
    const val CHECK_PERIOD_MS = 60_000L

    /** The age a dim number is sent with: the watch's fresh limit (`FaceValues.IOB_FRESH_MINUTES`, 15 minutes). */
    const val STALE_AGE_SEC = 15 * 60

    /** What a tick carries: [tenths] of a unit (rounded half up, as the face) and whether it is shown dim ([stale]). */
    data class Reading(val tenths: Int, val stale: Boolean)

    private val lock = Any()
    private val ticks = PumpIobTicks()

    @Volatile private var started = false
    private var executor: ScheduledExecutorService? = null

    /** The phone's number at [nowMs] as a [Reading]; `null` - none. Never throws. */
    fun current(nowMs: Long): Reading? = try {
        ModIobNow.at(nowMs)?.let(::reading)
    } catch (_: Throwable) {
        null
    }

    /** [shown] as a [Reading]: its tenths (at most [ModWatchMessages.IOB_MAX_TENTHS]) and its dim state. */
    fun reading(shown: ModIobShown): Reading? {
        val units = shown.units.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val tenths = (units * 10.0).roundToInt().coerceAtMost(ModWatchMessages.IOB_MAX_TENTHS)
        return Reading(tenths, shown.stale)
    }

    /** [reading] as a tick field: fresh - age 0, dim - [STALE_AGE_SEC]. */
    fun toMessage(reading: Reading): ModWatchMessages.PumpIob =
        ModWatchMessages.PumpIob(reading.tenths, if (reading.stale) STALE_AGE_SEC else 0)

    /** What a tick at [nowMs] carries; notes it as sent (the extra-tick rule compares with it). Never throws. */
    fun forTick(@Suppress("UNUSED_PARAMETER") context: Context, nowMs: Long): ModWatchMessages.PumpIob? = try {
        synchronized(lock) {
            val reading = current(nowMs)
            ticks.sent(reading)
            reading?.let(::toMessage)
        }
    } catch (t: Throwable) {
        ModWatchLog.w("pump iob not read: ${t.javaClass.simpleName}")
        null
    }

    /**
     * What a forecast message at [nowMs] carries (build 32, [PhoneForecast]: the active insulin with every reading);
     * `null` - none. Not noted as sent until the message reached a watch ([forecastDelivered]). Never throws.
     */
    fun forForecast(nowMs: Long): Reading? = current(nowMs)

    /**
     * A forecast message carrying [reading] reached a watch: noted as sent like a tick's, so a change it already carried
     * sends no extra tick (critic 32: not before - a failed send must leave the extra tick due).
     */
    fun forecastDelivered(reading: Reading?) {
        try {
            synchronized(lock) { ticks.sent(reading) }
        } catch (_: Throwable) {
        }
    }

    /** Starts the checks for the life of the process (from [ModWatchStarter]); a second call does nothing. */
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext ?: context
        try {
            val ex = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "ModPumpIob").apply { isDaemon = true }
            }
            executor = ex
            ex.scheduleWithFixedDelay({ check(app) }, CHECK_PERIOD_MS, CHECK_PERIOD_MS, TimeUnit.MILLISECONDS)
            CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
                ModWatchLog.w("pump iob watch failed: ${t.javaClass.simpleName}")
            }).launch {
                UiRefreshBus.revision.drop(1).collect {
                    try {
                        ex.execute { check(app) }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            ModWatchLog.w("pump iob watch not started: ${t.javaClass.simpleName}")
        }
    }

    /** One look at the number (our thread): an extra tick when it changed for the eye and no tick went within a minute. */
    private fun check(context: Context) {
        try {
            val now = System.currentTimeMillis()
            val due = synchronized(lock) {
                val reading = current(now)
                // claimed as sent now: without a watch the send carries nothing, and this number must not ask
                // for a tick every minute (the next cycle tick carries it)
                ticks.due(reading, now, WatchTicker.lastTickAtMs()).also { if (it) ticks.sent(reading) }
            }
            if (due) {
                ModWatchLog.i("pump iob changed: extra tick")
                WatchTicker.sendAsync(context, ModWatchMessages.REASON_IOB)
            }
        } catch (t: Throwable) {
            ModWatchLog.w("pump iob check failed: ${t.javaClass.simpleName}")
        }
    }
}

/**
 * When the number's change sends an extra tick (pure): it came or went, turned dim or fresh, or its tenths moved by
 * [MIN_STEP_TENTHS] or more from what the last tick carried or the last extra tick claimed ([sent]); and no tick of any
 * reason went within [WatchTicker.MIN_EXTRA_GAP_MS] - a change within that minute waits for the next check. The number
 * falls a tenth every few minutes between the pump's readings: that alone sends none (the 5-minute cycle tick carries it).
 */
class PumpIobTicks {

    private var lastSent: PumpIobPhone.Reading? = null
    private var anySent = false

    /** A tick carried [reading] (`null` - none), or an extra tick for it was claimed. */
    fun sent(reading: PumpIobPhone.Reading?) {
        lastSent = reading
        anySent = true
    }

    /**
     * An extra tick is due at [nowMs] for [current]; [lastTickAtMs] - the last tick attempt of any reason (0 - none).
     * Before the first tick of the process (no watch found yet) nothing is due: the tick that finds one carries it.
     */
    fun due(current: PumpIobPhone.Reading?, nowMs: Long, lastTickAtMs: Long): Boolean {
        if (!anySent || !differs(current, lastSent)) return false
        return WatchTicker.gapPassed(nowMs, lastTickAtMs)
    }

    companion object {
        /** A rise of this many tenths or more sends an extra tick (a bolus, a pump reading that moved the number up). */
        const val MIN_STEP_TENTHS = 2

        /**
         * A fall of this many tenths or more sends one: the curve's own fall is at most about 2 tenths in 5 minutes even
         * after a large meal bolus (critic 02.12) - that rides the cycle tick; a bigger drop is a reading that corrected it.
         */
        const val MIN_DROP_TENTHS = 5

        /**
         * [a] (now) and [b] (last sent) differ for the watch's eye: one is there and the other not, dim or not, up by
         * [MIN_STEP_TENTHS] or down by [MIN_DROP_TENTHS].
         */
        fun differs(a: PumpIobPhone.Reading?, b: PumpIobPhone.Reading?): Boolean =
            if (a == null || b == null) (a == null) != (b == null)
            else a.stale != b.stale || a.tenths - b.tenths >= MIN_STEP_TENTHS || b.tenths - a.tenths >= MIN_DROP_TENTHS
    }
}
