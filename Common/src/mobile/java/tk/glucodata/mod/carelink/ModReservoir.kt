package tk.glucodata.mod.carelink

import android.content.Context
import tk.glucodata.mod.iob.ModReservoirNow
import tk.glucodata.mod.iob.ModReservoirReading

/**
 * JugglucoNGmod: the insulin left in the pump's reservoir for the always-on line and our widget (the owner's word
 * 03.12: "IOB 2,4 · Res 85"). Fills [ModReservoirNow] from each pump cycle of a source that is on (`CareLinkIntake`,
 * next to the active insulin): the pump's number with the cycle's time; a reservoir taken out (the pump says not
 * attached) - nothing; a cycle without the reservoir status keeps the last number with its own time (it ages on the
 * line, it is not made fresh by a later cycle). Kept in a small preferences file so a process start (an update, a
 * reboot) shows it before the next cycle; the source turned off empties both. Numbers only, nothing personal.
 * Calls are safe from any thread and never throw.
 */
object ModReservoir {

    private const val PREFS = "tk.glucodata.mod.reservoir"
    private const val KEY_UNITS = "units"
    private const val KEY_AT = "atMs"

    @Volatile
    private var app: Context? = null

    /** The process started with the pump source in use: the kept number shown at once, if the source is on. */
    fun start(context: Context) {
        try {
            val c = attach(context)
            if (!PumpSourceSwitch.bluetoothOn(c)) {
                ModReservoirNow.reading = null
                return
            }
            if (ModReservoirNow.reading == null) ModReservoirNow.reading = load(c)
        } catch (t: Throwable) {
            CareLinkLog.w("reservoir: not started (${t.javaClass.simpleName})")
        }
    }

    /** The snapshot of one pump cycle ([pump] - null: nothing came). */
    fun onPumpNow(context: Context, pump: PumpNow?) {
        try {
            val c = attach(context)
            val prev = ModReservoirNow.reading
            val next = next(prev, pump, CareLinkClock.now())
            if (next == prev) return
            ModReservoirNow.reading = next
            save(c, next)
        } catch (t: Throwable) {
            CareLinkLog.w("reservoir: not taken (${t.javaClass.simpleName})")
        }
    }

    /** The pump source was turned off: nothing shown until its next cycle, the kept number gone. */
    fun clear() {
        ModReservoirNow.reading = null
        try {
            app?.let { save(it, null) }
        } catch (t: Throwable) {
            CareLinkLog.w("reservoir: not cleared (${t.javaClass.simpleName})")
        }
    }

    /**
     * The holder after [pump] at [nowMs]: no snapshot - [prev]; the reservoir taken out - null; a usable number (0 or
     * more) - it with the snapshot's time (not later than now; more than [CareLinkPumpNow.IOB_FUTURE_MS] ahead or older
     * than [prev] - [prev]); no number - [prev].
     */
    internal fun next(prev: ModReservoirReading?, pump: PumpNow?, nowMs: Long): ModReservoirReading? {
        val p = pump ?: return prev
        if (p.reservoirAttached == false) return null
        val units = p.reservoirUnits?.takeIf { it.isFinite() && it >= 0.0 } ?: return prev
        if (p.dataAtMs <= 0L || p.dataAtMs > nowMs + CareLinkPumpNow.IOB_FUTURE_MS) return prev
        val at = minOf(p.dataAtMs, nowMs)
        if (prev != null && at < prev.atMs) return prev
        return ModReservoirReading(units, at)
    }

    private fun attach(context: Context): Context =
        app ?: (context.applicationContext ?: context).also { app = it }

    private fun load(c: Context): ModReservoirReading? {
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val units = prefs.getString(KEY_UNITS, null)?.toDoubleOrNull() ?: return null
        val at = prefs.getLong(KEY_AT, 0L)
        return if (units.isFinite() && units >= 0.0 && at > 0L) ModReservoirReading(units, at) else null
    }

    private fun save(c: Context, reading: ModReservoirReading?) {
        val edit = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (reading == null) edit.clear() else edit.putString(KEY_UNITS, reading.units.toString()).putLong(KEY_AT, reading.atMs)
        edit.apply()
    }

    /** Back to the start (tests). */
    internal fun resetForTest() {
        app = null
        ModReservoirNow.reading = null
    }
}
