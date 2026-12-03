package tk.glucodata.mod.watch

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * JugglucoNGmod, watch block (watch face, 20.11 decision "1a with fixes"): the pump's active insulin from the last
 * `/mod/tick` ([ModWatchMessages.PumpIob]), kept in our preferences file ([PhoneBatteryStore.PREFS]) as the number and
 * its own time on the watch's clock (receipt time less the age the phone sent), so the face counts its age on and on
 * between ticks. A tick without the field (the phone has none, or an older phone) removes it: the face then shows two
 * rows. The face's freshness rules (15 / 30 minutes) are in `FaceValues`; this store keeps a number of any age.
 *
 * A changed number (another value, its time moved by more than [SAME_TIME_MS], or gone) bumps [revision]: the face
 * reads it at once, as a new reading. The log has the fact and the age, never the dose.
 */
object PumpIobStore {

    private const val KEY_TENTHS = "pump_iob_tenths"
    private const val KEY_AT = "pump_iob_at"
    /** Build 32: when the tick that put the number came (the watch's clock), against the forecast's number in memory. */
    private const val KEY_RECEIVED = "pump_iob_received_at"

    /**
     * Build 32: the number of the last `/mod/forecast` ([putFromForecast]), in memory only (a minute's write of the
     * file would undo build 31), with its time of receipt; it wins over the file's while it came after the tick that
     * wrote that. `null` inside - the phone had none.
     */
    private class Live(val iob: PumpIob?, val receivedAtMs: Long)

    @Volatile private var live: Live? = null

    /** Times this close count as the same number's (the age is sent in whole seconds, the delivery takes some). */
    const val SAME_TIME_MS = 60_000L

    /** [tenths] of a unit, [valueAtMs] - the number's own time on the watch's clock. */
    data class PumpIob(val tenths: Int, val valueAtMs: Long)

    private val _revision = MutableStateFlow(0L)

    /** Bumped when the kept number changed; the face collects it. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /** Keeps the active insulin of [tick] received at [receivedAtMs] (watch time), or removes it when there is none. */
    fun save(context: Context, tick: ModWatchMessages.Tick, receivedAtMs: Long) {
        val edit = PhoneBatteryStore.prefs(context).edit()
        val change = put(context, edit, tick, receivedAtMs)
        edit.apply()
        announce(change)
    }

    /**
     * [save] in two steps (build 31: a tick is one write of the file): puts the number into [edit] of
     * [PhoneBatteryStore.prefs] and returns what [announce] needs once the caller applied it (`null` - no change).
     */
    fun put(context: Context, edit: android.content.SharedPreferences.Editor, tick: ModWatchMessages.Tick,
            receivedAtMs: Long): Change? {
        val next = fromTick(tick, receivedAtMs)
        val old = read(context)
        if (next == null) edit.remove(KEY_TENTHS).remove(KEY_AT)
        else edit.putInt(KEY_TENTHS, next.tenths).putLong(KEY_AT, next.valueAtMs)
        edit.putLong(KEY_RECEIVED, receivedAtMs)
        return if (changed(old, next)) Change(next == null, tick.iob?.ageSec) else null
    }

    /**
     * Build 32: the active insulin of a forecast message ([iob], `null` - the phone has none) received at
     * [receivedAtMs], kept in memory (not the file, not the tick's [put]); returns what [announce] needs (`null` - no
     * change for the face). The freshness rules are the tick's: the phone sends the same age (0 or 15 minutes).
     */
    fun putFromForecast(context: Context, iob: ModWatchMessages.PumpIob?, receivedAtMs: Long): Change? {
        val next = iob?.let { PumpIob(it.tenths, receivedAtMs - it.ageSec * 1000L) }
        val old = read(context)
        live = Live(next, receivedAtMs)
        return if (changed(old, next)) Change(next == null, iob?.ageSec) else null
    }

    /** [announce] without bumping [revision] (the forecast's own revision wakes the face once). */
    fun log(change: Change?) {
        if (change == null) return
        ModWatchLog.i(if (change.none) "pump iob: none" else "pump iob: received age=${change.ageSec} s")
    }

    /** Tests only. */
    internal fun clearLiveForTests() {
        live = null
    }

    /** A change [put] found: the number is gone ([none]) or came with [ageSec]. */
    class Change(val none: Boolean, val ageSec: Int?)

    /** After the edit of [put] was applied: the journal line and [revision] bumped - the face reads the new number. */
    fun announce(change: Change?) {
        if (change == null) return
        ModWatchLog.i(if (change.none) "pump iob: none" else "pump iob: received age=${change.ageSec} s")
        _revision.value = _revision.value + 1L
    }

    /**
     * The kept number, any age; `null` - none. The forecast's number (build 32) when it came after the tick that wrote
     * the file's (a file of build 31 has no time of receipt: older).
     */
    fun read(context: Context): PumpIob? {
        val prefs = PhoneBatteryStore.prefs(context)
        live?.let { l ->
            val tickAt = if (prefs.contains(KEY_RECEIVED)) prefs.getLong(KEY_RECEIVED, Long.MIN_VALUE) else Long.MIN_VALUE
            if (l.receivedAtMs >= tickAt) return l.iob
        }
        if (!prefs.contains(KEY_AT) || !prefs.contains(KEY_TENTHS)) return null
        val tenths = prefs.getInt(KEY_TENTHS, -1)
        if (tenths !in 0..ModWatchMessages.IOB_MAX_TENTHS) return null
        return PumpIob(tenths, prefs.getLong(KEY_AT, 0L))
    }

    /** The number of [tick] on the watch's clock: its time is [receivedAtMs] less the age the phone sent. */
    fun fromTick(tick: ModWatchMessages.Tick, receivedAtMs: Long): PumpIob? =
        tick.iob?.let { PumpIob(it.tenths, receivedAtMs - it.ageSec * 1000L) }

    /** [next] differs from [old] for the face: there or not, another value, or a time moved by more than [SAME_TIME_MS]. */
    fun changed(old: PumpIob?, next: PumpIob?): Boolean {
        if (old == null || next == null) return old != next
        return old.tenths != next.tenths || Math.abs(old.valueAtMs - next.valueAtMs) > SAME_TIME_MS
    }
}

/**
 * JugglucoNGmod, watch block (critic 9, L3): `/mod/tick` in the phone's order. The phone sends ticks from two threads
 * (the 5-minute cycle and the extra ticks), so an older one can arrive after a newer one; it must not put back the
 * older battery or active insulin. A tick is taken when its phone time ([ModWatchMessages.Tick.sentAtMs]) is not older
 * than the last taken - or older by more than [CLOCK_JUMP_MS]: the phone's clock was set back, and refusing would
 * leave the face without new ticks until the clock caught up.
 */
object TickOrder {

    private const val KEY_SENT_AT = "tick_sent_at"

    /** Older than the last taken by more than this: the phone's clock moved back, the tick is taken. */
    const val CLOCK_JUMP_MS = 10 * 60_000L

    /** Whether the tick sent at [sentAtMs] (phone time) is taken; a taken one becomes the last. */
    fun accept(context: Context, sentAtMs: Long): Boolean {
        val edit = PhoneBatteryStore.prefs(context).edit()
        return accept(context, sentAtMs, edit).also { if (it) edit.apply() }
    }

    /** [accept] into an edit of [PhoneBatteryStore.prefs] the caller applies (build 31: one write a tick). */
    fun accept(context: Context, sentAtMs: Long, edit: android.content.SharedPreferences.Editor): Boolean {
        val prefs = PhoneBatteryStore.prefs(context)
        val last = if (prefs.contains(KEY_SENT_AT)) prefs.getLong(KEY_SENT_AT, 0L) else null
        if (!inOrder(last, sentAtMs)) return false
        edit.putLong(KEY_SENT_AT, sentAtMs)
        return true
    }

    /** The rule of [accept]: [lastMs] - the last taken tick's phone time, `null` - none yet. */
    fun inOrder(lastMs: Long?, sentAtMs: Long): Boolean =
        lastMs == null || sentAtMs >= lastMs || lastMs - sentAtMs > CLOCK_JUMP_MS
}
