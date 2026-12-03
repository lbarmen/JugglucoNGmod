package tk.glucodata.mod.watch

import android.content.Context
import tk.glucodata.mod.health.HealthHandOver

/**
 * JugglucoNGmod, watch block (part 2): what a `/mod/tick` from the phone wakes for heart rate and steps. Part 4
 * fills [onTickForHealth] (hand over what was collected); here it is the call point and the filter of too frequent
 * ticks: within [MIN_GAP_MS] of the last one that went through, a tick is dropped silently (cycle, battery and start
 * ticks may come close together).
 */
object HealthTick {

    /** Ticks closer than this to the last one that went through are dropped (Glucove's watch rule). */
    const val MIN_GAP_MS = 60_000L

    /**
     * The time the last tick went through, in memory (build 32, critic of build 31, item 4: it was a second write of our
     * preferences file on every tick with collection on); `null` - none in this process. After a restart the first
     * tick goes through - the filter is only against ticks a moment apart.
     */
    @Volatile private var lastMs: Long? = null

    /** A tick received at [nowMs]: calls [onTickForHealth] unless one went through within [MIN_GAP_MS]. */
    fun onTick(context: Context, nowMs: Long): Boolean {
        // build 31: collection off and frozen - nothing at all for health (no write, no task, no send)
        if (try { tk.glucodata.mod.health.HealthCollect.idle(context) } catch (_: Throwable) { false }) return false
        synchronized(this) {
            if (!shouldRun(nowMs, lastMs)) return false
            lastMs = nowMs
        }
        onTickForHealth(context)
        return true
    }

    /** Tests only: no tick went through yet. */
    internal fun resetForTests() {
        lastMs = null
    }

    /** No tick went through yet, or the last one ([lastMs]) is [MIN_GAP_MS] or more ago (a clock set back too). */
    fun shouldRun(nowMs: Long, lastMs: Long?): Boolean = lastMs == null || nowMs - lastMs !in 0 until MIN_GAP_MS

    /**
     * Part 4: hand the collected heart rate and steps to the phone ([HealthHandOver]: flush the source, wait for its
     * data, close the heart rate windows, send). Nothing when no source is registered. Never throws.
     */
    fun onTickForHealth(context: Context) {
        try {
            HealthHandOver.onTick(context)
        } catch (t: Throwable) {
            ModWatchLog.w("health tick failed: ${t.javaClass.simpleName}")
        }
    }
}
