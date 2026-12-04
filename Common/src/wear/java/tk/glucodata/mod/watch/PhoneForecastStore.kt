package tk.glucodata.mod.watch

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableStatusCodes
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * JugglucoNGmod, watch block (build 32): the phone's forecast from the last `/mod/forecast`
 * ([ModWatchMessages.Forecast]), kept in memory only - a minute's message written to a file would undo build 31's one
 * write a tick, and after a restart of the process the face computes its own line until the next message, about a
 * minute. A new message bumps [revision]: the face reads at once, as for a new reading. An older message arriving after
 * a newer one (by the phone's time, [ModWatchMessages.Forecast.sentAtMs]) is dropped, unless the phone's clock was set
 * back ([TickOrder.CLOCK_JUMP_MS]). The log has counts and codes, never a value.
 */
object PhoneForecastStore {

    /** [forecast] as received at [receivedAtMs] (the watch's clock). */
    data class Received(val forecast: ModWatchMessages.Forecast, val receivedAtMs: Long)

    @Volatile private var latest: Received? = null

    private val _revision = MutableStateFlow(0L)

    /** Bumped on every message taken; the face collects it. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /** The last message taken; `null` - none in this process. */
    fun latest(): Received? = latest

    /** [forecast] is not older than the last one taken (or the phone's clock went back). */
    fun inOrder(forecast: ModWatchMessages.Forecast): Boolean =
        TickOrder.inOrder(latest?.forecast?.sentAtMs, forecast.sentAtMs)

    /** Keeps [forecast] received at [receivedAtMs] unless an older one ([inOrder]); true when taken. */
    @Synchronized
    fun put(forecast: ModWatchMessages.Forecast, receivedAtMs: Long): Boolean {
        if (!inOrder(forecast)) return false
        latest = Received(forecast, receivedAtMs)
        _revision.value = _revision.value + 1L
        return true
    }

    /** Tests only. */
    internal fun clearForTests() {
        latest = null
    }

    private val announced = AtomicBoolean(false)

    /**
     * Declares [ModWatchMessages.CAPABILITY_FORECAST] for this watch app, once a process (the face and our listener
     * call it): the phone sends `/mod/forecast` only to watches with it. "Already there" counts as done; another
     * failure lets the next call try again. Never throws.
     */
    fun announce(context: Context) {
        if (!announced.compareAndSet(false, true)) return
        try {
            Wearable.getCapabilityClient(context).addLocalCapability(ModWatchMessages.CAPABILITY_FORECAST)
                .addOnSuccessListener { ModWatchLog.i("forecast capability added") }
                .addOnFailureListener { e ->
                    val code = (e as? ApiException)?.statusCode
                    if (code != WearableStatusCodes.DUPLICATE_CAPABILITY) {
                        announced.set(false)
                        ModWatchLog.w("forecast capability not added: ${code ?: e.javaClass.simpleName}")
                    }
                }
        } catch (t: Throwable) {
            announced.set(false)
            ModWatchLog.w("forecast capability not added: ${t.javaClass.simpleName}")
        }
    }
}

/**
 * Which forecast the face draws (build 32; pure, tested). The phone's line only when it starts from the reading the
 * watch shows: the same time ([SAME_READING_MS]) and the same value within [tolerance] (another lane - calibrated, raw
 * or auto - has the same time but another value). While the phone's messages come ([FRESH_MS]) and its line is for the
 * reading just before or just after the watch's ([WAIT_MS]) - nothing: the matching message is a second away, and
 * neither an old line nor a second computation is wanted (the lit face reads again when it comes; the dim face, which
 * reads only in its minute frame, draws its own line then). Otherwise (no message, an old one, the phone not sending -
 * an older phone app, its notification chart forecast off, the link down) the watch's own line, as before build 32.
 */
object PhoneForecastRule {

    enum class Use { PHONE, OFF, WAIT, OWN }

    /** [use] and, for [Use.PHONE], the phone's [points]. */
    data class Pick(val use: Use, val points: List<ModWatchMessages.ForecastPoint> = emptyList())

    /** The phone's messages count as coming while the last one is at most this old. */
    const val FRESH_MS = 3 * 60_000L

    /** A first point this close to the watch's reading is of the same reading (readings come a minute apart). */
    const val SAME_READING_MS = 15_000L

    /** The phone's line for a reading up to this far from the watch's: wait for the matching one. */
    const val WAIT_MS = 90_000L

    /** The value of the same reading in either units: 0.05 mmol/L or 1 mg/dL (and a hair for the float). */
    fun tolerance(isMmol: Boolean): Float = if (isMmol) 0.0501f else 1.001f

    /**
     * The choice at [nowMs] (the watch's clock) for [received] (`null` - none). [isMmol] - the face's units;
     * [readings] - the watch's newest reading as time and value, once per value it has for it (the lane value of the
     * history and the shown number); empty - no reading.
     */
    fun pick(
        received: PhoneForecastStore.Received?,
        nowMs: Long,
        isMmol: Boolean,
        readings: List<ModWatchMessages.ForecastPoint>,
        watchRaw: Boolean = false,
        mayWait: Boolean = true,
    ): Pick {
        if (received == null) return Pick(Use.OWN)
        if (nowMs - received.receivedAtMs !in 0..FRESH_MS) return Pick(Use.OWN)
        val f = received.forecast
        if (f.state == ModWatchMessages.FORECAST_OFF) return Pick(Use.OFF)
        val base = f.base ?: return Pick(Use.OWN)
        if (f.isMmol != isMmol) return Pick(Use.OWN)
        // critic 32, M2: a raw line on an auto face (or the other way round) is another line, whatever its value
        if (!laneFits(f.lane, watchRaw)) return Pick(Use.OWN)
        val newestAt = readings.maxOfOrNull { it.atMs } ?: return Pick(Use.OWN)
        val dt = newestAt - base.atMs
        if (abs(dt) <= SAME_READING_MS) {
            val same = readings.any {
                abs(it.atMs - newestAt) <= SAME_READING_MS && abs(it.value - base.value) <= tolerance(isMmol)
            }
            return if (same) Pick(Use.PHONE, f.points) else Pick(Use.OWN)
        }
        // critic 32, M1: the dim face reads once a minute, in its frame - a wait there could last minute after minute
        // (readings come at the same second of each minute); it draws its own line of this reading instead
        return if (abs(dt) <= WAIT_MS && mayWait) Pick(Use.WAIT) else Pick(Use.OWN)
    }

    /**
     * The phone's [lane] is the one the face draws: raw on a face in a raw view mode ([watchRaw]), auto on the others;
     * a calibrated line on either (the value then tells whether the watch shows the same calibrated reading).
     */
    fun laneFits(lane: Int, watchRaw: Boolean): Boolean = when (lane) {
        ModWatchMessages.LANE_RAW -> watchRaw
        ModWatchMessages.LANE_AUTO -> !watchRaw
        else -> true
    }
}
