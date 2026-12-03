package tk.glucodata.mod.carelink

import tk.glucodata.mod.iob.ModIob

/**
 * JugglucoNGmod, CareLink (stage 4d): the pump's active insulin of each cycle. Since 02.12 the phone computes the number
 * itself ([ModIob]: as on the pump, or by the app's insulin; it goes on without the link) and puts it into upstream's
 * remote snapshot `ApiIobSnapshot` for their IoB plate, notification and widgets - this only hands the pump's number
 * over. Plan decision 9: the time is the pump's `activeInsulin` time (none - the data time), not later than now; a time
 * more than 5 min ahead is dropped.
 */
object CareLinkIob {

    /** [pumpNow] - the snapshot of this answer; null - the empty answer: nothing to hand over. Not suspend. */
    fun publish(pumpNow: PumpNow?) {
        val p = pumpNow ?: return
        val units = p.iobUnits?.takeIf { it.isFinite() && it >= 0.0 } ?: return
        val now = CareLinkClock.now()
        val at = p.iobAtMs ?: p.dataAtMs
        if (at > now + CareLinkPumpNow.IOB_FUTURE_MS) return
        ModIob.onPumpReading(units, minOf(at, now))
    }

    /**
     * The source turned off: the pump's number leaves the plate now, not after 30 min (critic of the joints, N2) - only
     * while upstream's snapshot still holds ours (the same slot is their API follower source).
     */
    fun clear() {
        ModIob.clear()
        // the reservoir leaves the always-on line and the widget with it (03.12)
        ModReservoir.clear()
    }
}
