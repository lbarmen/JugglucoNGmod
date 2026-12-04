package mod.iob

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tk.glucodata.mod.iob.ModIobCheck
import tk.glucodata.mod.iob.ModIobPumpDoses
import tk.glucodata.mod.iob.ModIobReadings
import tk.glucodata.mod.iob.ModIobSaved
import tk.glucodata.mod.iob.ModIobStore
import tk.glucodata.mod.iob.ModPumpDose
import tk.glucodata.mod.iob.ModPumpReading
import tk.glucodata.mod.pumpbt.core.BolusEvent
import tk.glucodata.mod.pumpbt.core.MealEvent

/**
 * JugglucoNGmod: what the phone keeps of the pump's active insulin (02.12) - the file there and back, a broken file is
 * an empty memory, the kept readings, the pump's boluses from its history events. Made-up numbers and times only.
 */
class ModIobStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone: ZoneId = ZoneOffset.ofHours(3)
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L

    private fun file() = File(tmp.root, "mod-iob/pump-iob.json")

    // ---------------------------------------------------------------- the file

    @Test
    fun theMemoryGoesToTheFileAndBack() {
        val saved = ModIobSaved(
            readings = listOf(ModPumpReading(now - 2 * hour, 3.2), ModPumpReading(now - hour, 1.7), ModPumpReading(now, 0.0)),
            fittedDia = 285,
            clearedAtMs = now - 30 * hour,
            check = ModIobCheck(300, misses = 2, matches = 0, failed = true, judgedAtMs = now - hour),
        )
        val store = ModIobStore(file())
        store.save(saved)
        assertEquals(saved, store.load())
        assertEquals(saved, ModIobStore.fromJson(ModIobStore.toJson(saved)))
        // nothing found yet, never turned off
        val empty = ModIobSaved(readings = listOf(ModPumpReading(now, 1.1)))
        store.save(empty)
        assertEquals(empty, ModIobStore(file()).load())
        // no temporary file left behind
        assertEquals(listOf("pump-iob.json"), file().parentFile!!.list()!!.toList())
    }

    @Test
    fun aMissingOrBrokenFileIsAnEmptyMemory() {
        assertEquals(ModIobSaved(), ModIobStore(file()).load())
        file().parentFile!!.mkdirs()
        file().writeText("{\"v\":1,\"readings\":[[1,")
        assertEquals(ModIobSaved(), ModIobStore(file()).load())
        file().writeText("{\"v\":2,\"readings\":[]}")
        assertEquals(ModIobSaved(), ModIobStore(file()).load())
    }

    @Test
    fun readingsAreSortedBrokenOnesAndATimeOutOfRangeDropped() {
        file().parentFile!!.mkdirs()
        file().writeText("{\"v\":1,\"readings\":[[300,1.5],[100,2.0],[0,1.0],[200,-1.0],[100,9.0]],\"dia\":600}")
        val s = ModIobStore(file()).load()
        assertEquals(listOf(ModPumpReading(100, 2.0), ModPumpReading(300, 1.5)), s.readings)
        assertNull(s.fittedDia)
        assertNull(s.clearedAtMs)
        assertNull(s.check)
    }

    @Test
    fun aFileOfBuild28HasNoSelfCheckAndABrokenSelfCheckIsNone() {
        file().parentFile!!.mkdirs()
        // build 28 kept the found time under "dia" and no self-check
        file().writeText("{\"v\":1,\"readings\":[[100,2.0]],\"dia\":300}")
        val old = ModIobStore(file()).load()
        assertEquals(300, old.fittedDia)
        assertNull(old.check)
        // a time off the 15-minute grid, a broken or negative self-check: none, the readings stay
        file().writeText("{\"v\":1,\"readings\":[[100,2.0]],\"dia\":290,\"check\":[290,1,0,false]}")
        val offGrid = ModIobStore(file()).load()
        assertNull(offGrid.fittedDia)
        assertNull(offGrid.check)
        assertEquals(listOf(ModPumpReading(100, 2.0)), offGrid.readings)
        file().writeText("{\"v\":1,\"readings\":[[100,2.0]],\"check\":[300,\"x\"]}")
        assertNull(ModIobStore(file()).load().check)
        file().writeText("{\"v\":1,\"readings\":[[100,2.0]],\"check\":[300,-1,0,true]}")
        assertNull(ModIobStore(file()).load().check)
        file().writeText("{\"v\":1,\"readings\":[[100,2.0]],\"check\":[300,0,4,true]}")
        assertEquals(ModIobCheck(300, 0, 4, true), ModIobStore(file()).load().check)
    }

    // ---------------------------------------------------------------- the kept readings

    @Test
    fun aReadingNotLaterThanTheLastIsNotAdded() {
        val list = listOf(ModPumpReading(now - hour, 2.0), ModPumpReading(now, 1.5))
        assertNull(ModIobReadings.add(list, ModPumpReading(now, 1.4), now))
        assertNull(ModIobReadings.add(list, ModPumpReading(now - 10 * 60_000L, 1.4), now))
        // broken ones too
        assertNull(ModIobReadings.add(list, ModPumpReading(now + 1, Double.NaN), now))
        assertNull(ModIobReadings.add(list, ModPumpReading(now + 1, -0.1), now))
        assertNull(ModIobReadings.add(list, ModPumpReading(0L, 1.0), now))
        assertEquals(list + ModPumpReading(now + 1, 1.4), ModIobReadings.add(list, ModPumpReading(now + 1, 1.4), now))
    }

    @Test
    fun theClockSetBackDropsTheReadingsFromTheFuture() {
        // kept while the clock was an hour ahead: a new reading at the right time is taken, those ahead go
        val ahead = listOf(ModPumpReading(now - hour, 2.0), ModPumpReading(now + hour, 1.5))
        assertEquals(
            listOf(ModPumpReading(now - hour, 2.0), ModPumpReading(now, 1.2)),
            ModIobReadings.add(ahead, ModPumpReading(now, 1.2), now),
        )
        // a few minutes ahead is still believed (as everywhere: 5 min)
        val slightly = listOf(ModPumpReading(now + 4 * 60_000L, 1.5))
        assertNull(ModIobReadings.add(slightly, ModPumpReading(now, 1.2), now))
    }

    @Test
    fun readingsOlderThan48HoursAreDroppedTheLastAlwaysStays() {
        val old = ModPumpReading(now - ModIobReadings.KEEP_MS - 1, 2.0)
        val edge = ModPumpReading(now - ModIobReadings.KEEP_MS, 1.8)
        val added = ModIobReadings.add(listOf(old, edge), ModPumpReading(now, 1.0), now)
        assertEquals(listOf(edge, ModPumpReading(now, 1.0)), added)
        // a reading itself older than that, as the only one, stays
        val lone = ModPumpReading(now - 3 * ModIobReadings.KEEP_MS, 0.5)
        assertEquals(listOf(lone), ModIobReadings.add(emptyList(), lone, now))
    }

    @Test
    fun twoListsMergeByTimeTheSecondWins() {
        val a = listOf(ModPumpReading(100, 1.0), ModPumpReading(300, 3.0))
        val b = listOf(ModPumpReading(200, 2.0), ModPumpReading(300, 3.5))
        assertEquals(listOf(ModPumpReading(100, 1.0), ModPumpReading(200, 2.0), ModPumpReading(300, 3.5)), ModIobReadings.merge(a, b))
    }

    // ---------------------------------------------------------------- the pump's boluses

    private fun at(h: Int, m: Int, s: Int = 0) = LocalDateTime.of(2026, 10, 15, h, m, s)

    private fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()

    private fun bolus(
        seq: Long, at: LocalDateTime, deliveredAt: LocalDateTime?, programmed: Double?, delivered: Double?, completed: Boolean,
        timeFromDelivery: Boolean = false, minutes: Int? = null, extended: Double? = null,
    ) = BolusEvent(
        sequence = seq, at = at, bolusId = seq.toInt(), requestSequence = seq, deliveredSequence = if (completed) seq + 1 else null,
        deliveredAt = deliveredAt, bolusType = if (extended != null) 0x3C else 0x33, programmedUnits = programmed,
        deliveredUnits = delivered, programmedExtendedUnits = extended, deliveredExtendedUnits = null,
        durationMinutes = minutes, completed = completed, endReason = null, activationType = null,
        timeFromDelivery = timeFromDelivery,
    )

    @Test
    fun aDeliveredBolusCountsItsDeliveredUnitsFromTheEndOfItsDelivery() {
        val b = bolus(1, at(10, 0), at(10, 2), 3.0, 2.6, completed = true)
        assertEquals(listOf(ModPumpDose(ms(at(10, 0)), ms(at(10, 2)), 2.6)), ModIobPumpDoses.from(listOf(b), zone))
        // only the "delivered" record: its time is the end, the start by the speed of the pump
        val late = bolus(2, at(11, 0), at(11, 0), null, 3.0, completed = true, timeFromDelivery = true)
        assertEquals(
            listOf(ModPumpDose(ms(at(11, 0)) - 3 * ModIobPumpDoses.MS_PER_UNIT, ms(at(11, 0)), 3.0)),
            ModIobPumpDoses.from(listOf(late), zone),
        )
    }

    @Test
    fun aRunningBolusCountsItsProgrammedUnitsFromItsExpectedEnd() {
        val running = bolus(1, at(12, 0), null, 2.5, null, completed = false)
        assertEquals(
            listOf(ModPumpDose(ms(at(12, 0)), ms(at(12, 0)) + (2.5 * ModIobPumpDoses.MS_PER_UNIT).toLong(), 2.5)),
            ModIobPumpDoses.from(listOf(running), zone),
        )
        // a running square bolus: its own duration
        val square = bolus(2, at(13, 0), null, 1.0, null, completed = false, minutes = 30, extended = 1.0)
        assertEquals(
            listOf(ModPumpDose(ms(at(13, 0)), ms(at(13, 0)) + 30 * 60_000L, 1.0, extended = true)),
            ModIobPumpDoses.from(listOf(square), zone),
        )
    }

    @Test
    fun aCancelledBolusWithNothingDeliveredIsSkipped() {
        val none = bolus(1, at(10, 0), at(10, 1), 3.0, 0.0, completed = true)
        val broken = bolus(2, at(10, 5), at(10, 6), 3.0, Double.NaN, completed = true)
        val unknown = bolus(3, at(10, 10), null, null, null, completed = false)
        val meal = MealEvent(4, at(10, 0), 40.0)
        assertEquals(emptyList<ModPumpDose>(), ModIobPumpDoses.from(listOf(none, broken, unknown, meal), zone))
    }

    @Test
    fun everyBolusIsKnownFromTheOldestEvent() {
        val meal = MealEvent(1, at(9, 30), 40.0)
        val b = bolus(2, at(10, 0), at(10, 2), 3.0, 3.0, completed = true)
        assertEquals(ms(at(9, 30)), ModIobPumpDoses.knownSince(listOf(b, meal), zone))
        assertEquals(ms(at(10, 0)), ModIobPumpDoses.knownSince(listOf(b), zone))
        assertNull(ModIobPumpDoses.knownSince(emptyList(), zone))
    }
}
