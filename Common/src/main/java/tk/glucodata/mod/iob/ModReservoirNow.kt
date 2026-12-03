package tk.glucodata.mod.iob

/**
 * JugglucoNGmod: the insulin left in the pump's reservoir as the pump last told it, for the small line of the phone's
 * always-on block and our widget ([ModPumpIobLine]). [units] - the pump's own number (not rounded), [atMs] - the phone's
 * clock when it was read.
 */
data class ModReservoirReading(val units: Double, val atMs: Long)

/**
 * The holder the phone's pump code fills (`mod/carelink/ModReservoir`: every pump cycle, a reservoir taken out empties
 * it, the pump source turned off empties it); null - nothing to show (no pump, the source off, the watch builds). Code
 * shared by every build, as [ModIobNow]: the shared code never calls into the phone's.
 */
object ModReservoirNow {

    @Volatile
    var reading: ModReservoirReading? = null
}
