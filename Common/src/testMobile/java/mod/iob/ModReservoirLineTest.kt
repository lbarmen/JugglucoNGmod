package mod.iob

import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tk.glucodata.mod.carelink.ModReservoir
import tk.glucodata.mod.carelink.PumpNow
import tk.glucodata.mod.iob.ModPumpIobLine
import tk.glucodata.mod.iob.ModReservoirReading

/**
 * JugglucoNGmod: the reservoir on the always-on line and the widget (the owner's word 03.12: "IOB 2,4 · Res 85") -
 * the line's rules and the holder's, without Android.
 */
class ModReservoirLineTest {

    private val moscow = ZoneId.of("Europe/Moscow")
    private val reading = ZonedDateTime.of(2026, 12, 3, 16, 40, 0, 0, moscow).toInstant().toEpochMilli()
    private val ru = Locale.forLanguageTag("ru-RU")
    private val min = 60_000L

    private fun res(units: Double?, ageMs: Long, at: Long? = reading) =
        ModPumpIobLine.reservoirPart(units, at, reading + ageMs, "Рез")

    private fun iob(units: Float, ageMs: Long, at: Long = reading) = ModPumpIobLine.iobPart(units, at, reading + ageMs, ru, "АИ")

    private fun line(vararg parts: ModPumpIobLine.Part?) = ModPumpIobLine.line(parts.filterNotNull(), moscow, "HH:mm", ru)

    @Test
    fun wholeUnitsRoundedDown() {
        assertEquals("Рез 85", res(85.4, min)!!.body)
        assertEquals("Рез 85", res(85.999, min)!!.body)
        assertEquals("Рез 85", res(85.0, min)!!.body)
        // a float's tail below a whole number still counts as it
        assertEquals("Рез 85", res(84.9999999, min)!!.body)
        assertEquals("Рез 0", res(0.6, min)!!.body)
        assertEquals("Рез 0", res(0.0, min)!!.body)
        assertEquals("Рез 300", res(300.0, min)!!.body)
        assertEquals("Рез 999", res(5000.0, min)!!.body)
    }

    @Test
    fun theSameFreshnessAsTheActiveInsulin() {
        assertEquals(false, res(85.0, 30 * min)!!.old)
        assertEquals(true, res(85.0, 30 * min + 1L)!!.old)
        assertEquals(true, res(85.0, 5 * 60 * min)!!.old)
        assertNull(res(85.0, 5 * 60 * min + 1L))
        // a time ahead of the clock by up to 5 minutes is new, further is not believed
        assertEquals(false, res(85.0, -5 * min)!!.old)
        assertNull(res(85.0, -5 * min - 1L))
    }

    @Test
    fun noReservoirWithoutAUsableNumber() {
        assertNull(res(null, min))
        assertNull(res(Double.NaN, min))
        assertNull(res(Double.POSITIVE_INFINITY, min))
        assertNull(res(-1.0, min))
        assertNull(res(85.0, min, at = null))
        assertNull(res(85.0, min, at = 0L))
    }

    @Test
    fun theLineAsTheOwnerChoseIt() {
        // fresh: both numbers alone
        assertEquals("АИ 2,4 · Рез 85", line(iob(2.4f, min), res(85.4, min)))
        // the active insulin unknown, the reservoir known: the reservoir alone
        assertEquals("Рез 85", line(null, res(85.4, min)))
        assertEquals("АИ 2,4", line(iob(2.4f, min), null))
        assertNull(line(null, null))
        // old, from one reading: one time at the end
        assertEquals("АИ 2,4 · Рез 85 (16:40)", line(iob(2.4f, 40 * min), res(85.4, 40 * min)))
        // old, from different readings: each its own time
        val earlier = reading - 20 * min
        assertEquals(
            "АИ 2,4 (16:40) · Рез 85 (16:20)",
            line(iob(2.4f, 40 * min), ModPumpIobLine.reservoirPart(85.4, earlier, reading + 40 * min, "Рез")),
        )
        // only one of them old: only it carries its time
        assertEquals(
            "АИ 2,4 · Рез 85 (16:00)",
            line(iob(2.4f, 5 * min), ModPumpIobLine.reservoirPart(85.4, reading - 40 * min, reading + 5 * min, "Рез")),
        )
        assertEquals("Рез 85 (16:40)", line(null, res(85.4, 40 * min)))
        // English
        assertEquals(
            "IOB 2.4 · Res 85 (4:40 PM)",
            ModPumpIobLine.line(
                listOfNotNull(
                    ModPumpIobLine.iobPart(2.4f, reading, reading + 40 * min, Locale.US, "IOB"),
                    ModPumpIobLine.reservoirPart(85.4, reading, reading + 40 * min, "Res"),
                ),
                moscow, "h:mm a", Locale.US,
            ),
        )
    }

    @Test
    fun theActiveInsulinAloneIsAsBefore() {
        assertEquals("АИ 2,4 (16:40)", ModPumpIobLine.text(2.4f, reading, reading + 40 * min, moscow, "HH:mm", ru, "АИ"))
        assertEquals("АИ 0", ModPumpIobLine.text(0f, reading, reading + min, moscow, "HH:mm", ru, "АИ"))
    }

    private val now = 1_764_770_000_000L

    @Test
    fun theHolderTakesEachCyclesNumberWithItsTime() {
        val first = ModReservoir.next(null, PumpNow(now - 5 * min, reservoirUnits = 86.2, reservoirAttached = true), now)
        assertEquals(ModReservoirReading(86.2, now - 5 * min), first)
        // attached unknown: the number is still taken
        assertEquals(ModReservoirReading(85.9, now), ModReservoir.next(first, PumpNow(now, reservoirUnits = 85.9), now))
        // a cycle without the reservoir status keeps the last number with its own time
        assertEquals(first, ModReservoir.next(first, PumpNow(now, iobUnits = 1.0, iobAtMs = now), now))
        assertEquals(first, ModReservoir.next(first, null, now))
        assertEquals(first, ModReservoir.next(first, PumpNow(now, reservoirUnits = Double.NaN), now))
        assertEquals(first, ModReservoir.next(first, PumpNow(now, reservoirUnits = -1.0), now))
    }

    @Test
    fun aReservoirTakenOutShowsNothing() {
        val last = ModReservoirReading(12.0, now - 5 * min)
        assertNull(ModReservoir.next(last, PumpNow(now, reservoirUnits = 0.0, reservoirAttached = false), now))
        assertNull(ModReservoir.next(last, PumpNow(now, reservoirAttached = false), now))
        // put in again
        assertEquals(
            ModReservoirReading(180.0, now),
            ModReservoir.next(null, PumpNow(now, reservoirUnits = 180.0, reservoirAttached = true), now),
        )
    }

    @Test
    fun anOlderOrFarFutureSnapshotDoesNotReplaceTheLastNumber() {
        val last = ModReservoirReading(80.0, now)
        assertEquals(last, ModReservoir.next(last, PumpNow(now - min, reservoirUnits = 81.0), now))
        assertEquals(last, ModReservoir.next(last, PumpNow(now + 5 * min + 1L, reservoirUnits = 79.0), now))
        assertEquals(last, ModReservoir.next(last, PumpNow(0L, reservoirUnits = 79.0), now))
        // a time ahead by up to 5 minutes is taken as now
        assertEquals(ModReservoirReading(79.0, now), ModReservoir.next(null, PumpNow(now + 3 * min, reservoirUnits = 79.0), now))
    }
}
