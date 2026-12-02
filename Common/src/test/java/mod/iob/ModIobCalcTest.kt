package mod.iob

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.journal.IobCurvePoint
import tk.glucodata.data.journal.IobDose
import tk.glucodata.data.journal.JournalIobMath
import tk.glucodata.mod.iob.ModIobCalc
import tk.glucodata.mod.iob.ModIobCheck
import tk.glucodata.mod.iob.ModIobCurve
import tk.glucodata.mod.iob.ModIobSelfCheck
import tk.glucodata.mod.iob.ModIobInputs
import tk.glucodata.mod.iob.ModIobMode
import tk.glucodata.mod.iob.ModPumpDose
import tk.glucodata.mod.iob.ModPumpReading

/**
 * JugglucoNGmod: the phone's own active insulin (02.12) - the pump's curve, the number between the pump's readings,
 * the border boluses told apart by the number, the shown and hidden limits, the app's way and the pens, the active
 * insulin time found from the pump's numbers. Pure rules; made-up doses and numbers only.
 */
class ModIobCalcTest {

    private val t = 1_800_000_000_000L
    private val minute = 60_000L
    private val eps = 1e-9

    private fun rem(minutes: Double, dia: Int = 300) = ModIobCurve.remaining(minutes, dia)

    /** A bolus of [units] ending [endMin] minutes after [t] (negative - before), delivered at 40 s a unit. */
    private fun bolus(endMin: Double, units: Double): ModPumpDose {
        val end = t + (endMin * minute).toLong()
        return ModPumpDose(end - (units * 40_000L).toLong(), end, units)
    }

    private fun pump(units: Double, doses: List<ModPumpDose> = emptyList(), dia: Int? = 300, pens: List<IobDose> = emptyList()) =
        ModIobInputs(ModIobMode.PUMP, ModPumpReading(t, units), doses, dia, pens)

    /** A simple made-up insulin action: up to 1 at 60 min, down to 0 at 180 min. */
    private val triangle = listOf(IobCurvePoint(0, 0f), IobCurvePoint(60, 1f), IobCurvePoint(180, 0f))

    // ---------------------------------------------------------------- the curve

    @Test
    fun theCurveTableHas61PointsFromOneToZero() {
        assertEquals(61, ModIobCurve.TABLE.size)
        assertEquals(1.0, ModIobCurve.TABLE.first(), 0.0)
        assertEquals(0.0, ModIobCurve.TABLE.last(), 0.0)
        for (i in 1 until ModIobCurve.TABLE.size) assertTrue("point $i", ModIobCurve.TABLE[i] <= ModIobCurve.TABLE[i - 1])
    }

    @Test
    fun theShareStillActive() {
        assertEquals(1.0, rem(0.0), eps)
        assertEquals(1.0, rem(-5.0), eps)
        assertEquals(0.0, rem(300.0), eps)
        assertEquals(0.0, rem(400.0), eps)
        assertEquals(0.432, rem(150.0), eps)
        // between two points - linear
        assertEquals((0.432 + 0.411) / 2, rem(152.5), eps)
        // another active insulin time - the same curve stretched in time
        assertEquals(rem(150.0, 300), rem(120.0, 240), eps)
        assertEquals(0.0, rem(240.0, 240), eps)
        // a time that is not positive, a broken moment
        assertEquals(0.0, rem(10.0, 0), eps)
        assertEquals(0.0, rem(Double.NaN), eps)
    }

    // ---------------------------------------------------------------- shown: when there is a number

    @Test
    fun noReadingNoNumber() {
        assertNull(ModIobCalc.shown(ModIobInputs(ModIobMode.PUMP, null, diaMinutes = 300), t))
        assertNull(ModIobCalc.shown(ModIobInputs(ModIobMode.APP, null, appDoses = emptyList()), t))
    }

    @Test
    fun withoutTheTimeThePumpsNumberAloneForThirtyMinutes() {
        val pens = listOf(IobDose(t - 30 * minute, 1f, triangle))
        val noTime = pump(2.0, dia = null)
        assertEquals(2.0, ModIobCalc.shown(noTime, t + 10 * minute)!!.units, eps)
        val exactly = ModIobCalc.shown(noTime, t + ModIobCalc.PLAIN_MS)!!
        assertEquals(2.0, exactly.units, eps)
        assertFalse(exactly.stale)
        assertEquals(t, exactly.lastReadAtMs)
        // the pens are added
        val now = t + 10 * minute
        val pen = JournalIobMath.compute(pens, now).iobUnits.toDouble()
        assertTrue(pen > 0.0)
        assertEquals(2.0 + pen, ModIobCalc.shown(pump(2.0, dia = null, pens = pens), now)!!.units, 1e-6)
        // past 30 minutes nothing: the number cannot be carried on without the time
        assertNull(ModIobCalc.shown(noTime, t + ModIobCalc.PLAIN_MS + 1))
    }

    @Test
    fun withTheTimeTheNumberFallsByThePumpsCurveFromTheReading() {
        val old = bolus(-60.0, 3.0)
        val atReading = 3.0 * rem(60.0)
        val inputs = pump(atReading, listOf(old))
        assertEquals(atReading, ModIobCalc.shown(inputs, t)!!.units, eps)
        assertEquals(3.0 * rem(90.0), ModIobCalc.shown(inputs, t + 30 * minute)!!.units, eps)
        assertEquals(3.0 * rem(180.0), ModIobCalc.shown(inputs, t + 120 * minute)!!.units, eps)
        assertTrue(ModIobCalc.shown(inputs, t + 120 * minute)!!.units < ModIobCalc.shown(inputs, t + 30 * minute)!!.units)
        // the pump's number is kept, the curve's error does not add up: a number off the curve moves by the curve
        val off = pump(atReading + 0.2, listOf(old))
        assertEquals(3.0 * rem(90.0) + 0.2, ModIobCalc.shown(off, t + 30 * minute)!!.units, eps)
    }

    @Test
    fun aBolusEndedAfterTheReadingIsAdded() {
        val old = bolus(-60.0, 1.0)
        val later = bolus(15.0, 1.0)
        val inputs = pump(rem(60.0), listOf(old, later))
        // during its delivery nothing yet (the pump counts it from the end)
        assertEquals(rem(74.0), ModIobCalc.shown(inputs, t + 14 * minute)!!.units, eps)
        assertEquals(rem(85.0) + rem(10.0), ModIobCalc.shown(inputs, t + 25 * minute)!!.units, eps)
    }

    @Test
    fun aNumberTheHistoryDoesNotExplainIsShownAloneForThirtyMinutes() {
        // 2 U on the pump, no bolus known (a pump new to the phone, a history not read): not carried on by the curve
        val unexplained = pump(2.0)
        assertFalse(ModIobCalc.curveCarries(ModPumpReading(t, 2.0), emptyList(), 300, t + minute))
        assertEquals(2.0, ModIobCalc.shown(unexplained, t + 20 * minute)!!.units, eps)
        assertNull(ModIobCalc.shown(unexplained, t + ModIobCalc.PLAIN_MS + 1))
        // the other way too: the curve says much more than the pump
        val lower = pump(0.5, listOf(bolus(-60.0, 3.0)))
        assertEquals(0.5, ModIobCalc.shown(lower, t + 20 * minute)!!.units, eps)
        assertNull(ModIobCalc.shown(lower, t + ModIobCalc.PLAIN_MS + 1))
    }

    @Test
    fun nearASquareOrDualBolusThePumpsNumberAlone() {
        val old = bolus(-60.0, 2.0)
        val square = ModPumpDose(t - 30 * minute, t + 30 * minute, 2.0, extended = true)
        val inputs = pump(2.0 * rem(60.0) + 0.5, listOf(old, square))
        assertEquals(2.0 * rem(60.0) + 0.5, ModIobCalc.shown(inputs, t + 20 * minute)!!.units, eps)
        assertNull(ModIobCalc.shown(inputs, t + ModIobCalc.PLAIN_MS + 1))
        // ended long before the reading: carried on by the curve again
        val done = ModPumpDose(t - 180 * minute, t - 120 * minute, 2.0, extended = true)
        val later = pump(2.0 * rem(60.0) + 2.0 * rem(120.0), listOf(old, done))
        assertEquals(2.0 * rem(90.0) + 2.0 * rem(150.0), ModIobCalc.shown(later, t + 30 * minute)!!.units, eps)
    }

    @Test
    fun thePumpsClockAheadABolusAlreadyInTheNumberIsNotCountedTwice() {
        // by the pump's clock the bolus ended before the reading, by the phone's 2 minutes after; the number has it
        val b = bolus(2.0, 2.0)
        val inputs = pump(2.0, listOf(b))
        assertEquals(listOf(b to t), ModIobCalc.effectiveEnds(ModPumpReading(t, 2.0), listOf(b), 300))
        assertEquals(2.0, ModIobCalc.shown(inputs, t)!!.units, eps)
        assertEquals(2.0 * rem(30.0), ModIobCalc.shown(inputs, t + 30 * minute)!!.units, eps)
    }

    @Test
    fun thePumpsClockBehindABolusNotYetInTheNumberIsAddedAfterTheReadingOnce() {
        // by the phone's clock the bolus ended 2 minutes before the reading, but the number does not have it yet
        val old = bolus(-120.0, 1.0)
        val b = bolus(-2.0, 2.0)
        val atReading = rem(120.0)
        val reading = ModPumpReading(t, atReading)
        val ends = ModIobCalc.effectiveEnds(reading, listOf(old, b), 300)
        assertEquals(old.endMs, ends[0].second)
        assertEquals(t + 1, ends[1].second)
        val inputs = pump(atReading, listOf(old, b))
        assertEquals(atReading, ModIobCalc.shown(inputs, t)!!.units, eps)
        val now = t + 30 * minute
        val expected = atReading + (rem(150.0) - rem(120.0)) + 2.0 * rem((30 * minute - 1) / minute.toDouble())
        assertEquals(expected, ModIobCalc.shown(inputs, now)!!.units, eps)
    }

    @Test
    fun thirtyMinutesAfterTheReadingTheNumberIsStale() {
        val inputs = pump(2.0 * rem(60.0), listOf(bolus(-60.0, 2.0)))
        assertFalse(ModIobCalc.shown(inputs, t + ModIobCalc.PLAIN_MS)!!.stale)
        assertTrue(ModIobCalc.shown(inputs, t + ModIobCalc.PLAIN_MS + 1)!!.stale)
    }

    @Test
    fun nothingPastFiveHoursOrFromTheFuture() {
        val inputs = pump(2.0 * rem(10.0), listOf(bolus(-10.0, 2.0)))
        assertNotNull(ModIobCalc.shown(inputs, t + ModIobCalc.HIDE_MS))
        assertNull(ModIobCalc.shown(inputs, t + ModIobCalc.HIDE_MS + 1))
        assertNotNull(ModIobCalc.shown(inputs, t - ModIobCalc.FUTURE_MS))
        assertNull(ModIobCalc.shown(inputs, t - ModIobCalc.FUTURE_MS - 1))
        // a broken reading
        assertNull(ModIobCalc.shown(pump(Double.NaN), t))
        assertNull(ModIobCalc.shown(pump(-0.1), t))
    }

    @Test
    fun neverBelowZero() {
        // the pump's number a little lower than the curve says (within 0.3 U): carried on, it would go below 0
        val inputs = pump(rem(200.0) - 0.2, listOf(bolus(-200.0, 1.0)))
        assertEquals(0.0, ModIobCalc.shown(inputs, t + 100 * minute)!!.units, 0.0)
        assertEquals(0.0, ModIobCalc.pumpPart(ModPumpReading(t, 0.1), listOf(bolus(-60.0, 3.0)), 300, t + 60 * minute), 0.0)
    }

    @Test
    fun byTheAppsInsulinTheJournalsComputation() {
        val reading = ModPumpReading(t, 5.0)
        assertNull(ModIobCalc.shown(ModIobInputs(ModIobMode.APP, reading, appDoses = null), t))
        val doses = listOf(IobDose(t - 30 * minute, 2f, triangle), IobDose(t - 90 * minute, 1f, triangle))
        val now = t + 10 * minute
        val shown = ModIobCalc.shown(ModIobInputs(ModIobMode.APP, reading, diaMinutes = 300, appDoses = doses), now)!!
        assertEquals(JournalIobMath.compute(doses, now).iobUnits.toDouble(), shown.units, 1e-6)
        assertEquals(t, shown.lastReadAtMs)
        assertEquals(0.0, ModIobCalc.shown(ModIobInputs(ModIobMode.APP, reading, appDoses = emptyList()), now)!!.units, 0.0)
    }

    @Test
    fun penDosesAreAddedAsOnThePump() {
        val pens = listOf(IobDose(t - 40 * minute, 1.5f, triangle))
        val now = t + 20 * minute
        val pen = JournalIobMath.compute(pens, now).iobUnits.toDouble()
        val withPen = ModIobCalc.shown(pump(2.0, pens = pens), now)!!.units
        val without = ModIobCalc.shown(pump(2.0), now)!!.units
        assertTrue(pen > 0.0)
        assertEquals(without + pen, withPen, 1e-6)
    }

    // ---------------------------------------------------------------- the active insulin time

    private val known = t
    private val doses = (0 until 16).map { k ->
        val start = t + k * 180 * minute
        val units = 2.0 + (k % 4) * 0.8
        ModPumpDose(start, start + (units * 40_000L).toLong(), units)
    }

    /** The pump's numbers every 5 minutes as the curve at [dia] gives them, rounded to 0.1 as the pump shows them. */
    private fun readings(dia: Int): List<ModPumpReading> {
        val out = ArrayList<ModPumpReading>()
        var at = t + ModIobCalc.DIA_MAX * minute
        while (at <= t + 48 * 60 * minute) {
            out += ModPumpReading(at, Math.round(ModIobCalc.curve(doses, dia, at) * 10) / 10.0)
            at += 5 * minute
        }
        return out
    }

    @Test
    fun theTimeIsFoundFromThePumpsNumbers() {
        val five = ModIobCalc.fitDia(readings(300), doses, known)
        assertEquals(300, five.minutes)
        assertTrue(five.usable >= ModIobCalc.FIT_MIN_READINGS)
        assertTrue(five.rms!! <= ModIobCalc.FIT_MAX_RMS)
        assertEquals(240, ModIobCalc.fitDia(readings(240), doses, known).minutes)
    }

    @Test
    fun readingsDuringAndJustAfterABolusAreNotUsed() {
        val r = readings(300)
        val usable = ModIobCalc.fitDia(r, doses, known).usable
        assertTrue(usable < r.size)
        val near = r.filter { x -> doses.any { x.atMs >= it.startMs - minute && x.atMs <= it.endMs + ModIobCalc.FIT_AFTER_BOLUS_MS } }
        assertEquals(r.size - near.size, usable)
    }

    @Test
    fun readingsWithinTheLongestTimeAfterASquareBolusAreNotUsed() {
        val r = readings(300)
        val usable = ModIobCalc.fitDia(r, doses, known).usable
        // one of the boluses a square one: the readings up to 8 h after it go too
        val square = doses[8].copy(extended = true)
        val withSquare = doses.toMutableList().also { it[8] = square }
        val fewer = ModIobCalc.fitDia(r, withSquare, known).usable
        assertTrue(fewer < usable)
        assertTrue(r.filter { it.atMs > square.endMs && it.atMs <= square.endMs + ModIobCalc.DIA_MAX * minute }.isNotEmpty())
    }

    @Test
    fun tooFewReadingsNoTime() {
        val few = readings(300).filter { x ->
            doses.none { x.atMs >= it.startMs - minute && x.atMs <= it.endMs + ModIobCalc.FIT_AFTER_BOLUS_MS }
        }.take(ModIobCalc.FIT_MIN_READINGS - 1)
        val fit = ModIobCalc.fitDia(few, doses, known)
        assertNull(fit.minutes)
        assertEquals(ModIobCalc.FIT_MIN_READINGS - 1, fit.usable)
    }

    @Test
    fun numbersTheCurveDoesNotExplainNoTime() {
        val zeros = readings(300).map { it.copy(units = 0.0) }
        val fit = ModIobCalc.fitDia(zeros, doses, known)
        assertNull(fit.minutes)
        assertTrue(fit.rms!! > ModIobCalc.FIT_MAX_RMS)
    }

    @Test
    fun bolusesNotKnownFarEnoughBackNoUsableReadings() {
        val r = readings(300)
        val fit = ModIobCalc.fitDia(r, doses, r.last().atMs)
        assertNull(fit.minutes)
        assertEquals(0, fit.usable)
        assertNull(ModIobCalc.fitDia(r, doses, null).minutes)
    }

    // ---------------------------------------------------------------- the set time (02.12)

    @Test
    fun theTimesThePumpWindowCanHold() {
        assertEquals(300, ModIobCalc.DIA_DEFAULT)
        assertEquals(120, ModIobCalc.validDia(120))
        assertEquals(285, ModIobCalc.validDia(285))
        assertEquals(480, ModIobCalc.validDia(480))
        assertNull(ModIobCalc.validDia(105))
        assertNull(ModIobCalc.validDia(495))
        assertNull(ModIobCalc.validDia(290))
        assertNull(ModIobCalc.validDia(0))
        assertNull(ModIobCalc.validDia(null))
        assertEquals(25, (ModIobCalc.DIA_MIN..ModIobCalc.DIA_MAX step ModIobCalc.DIA_STEP).count())
    }

    @Test
    fun theSetTimeCarriesTheNumberFromTheFirstReading() {
        // 4:00 set: the same bolus falls faster than with 5:00, from the first reading on (no time to be found first)
        val old = bolus(-60.0, 3.0)
        val four = pump(3.0 * rem(60.0, 240), listOf(old), dia = 240)
        assertEquals(3.0 * rem(90.0, 240), ModIobCalc.shown(four, t + 30 * minute)!!.units, eps)
        val five = pump(3.0 * rem(60.0), listOf(old))
        assertTrue(ModIobCalc.shown(four, t + 30 * minute)!!.units < ModIobCalc.shown(five, t + 30 * minute)!!.units)
    }

    @Test
    fun aFailedSelfCheckShowsThePumpsNumberAsIs() {
        val old = bolus(-60.0, 3.0)
        val failed = pump(3.0 * rem(60.0), listOf(old)).copy(checkFailed = true)
        assertEquals(3.0 * rem(60.0), ModIobCalc.shown(failed, t + 20 * minute)!!.units, eps)
        assertNull(ModIobCalc.shown(failed, t + ModIobCalc.PLAIN_MS + 1))
        // passed: by the curve again
        assertEquals(3.0 * rem(80.0), ModIobCalc.shown(failed.copy(checkFailed = false), t + 20 * minute)!!.units, eps)
        // the app's way does not look at it
        val doses = listOf(IobDose(t - 30 * minute, 2f, triangle))
        val app = ModIobInputs(ModIobMode.APP, ModPumpReading(t, 5.0), appDoses = doses, checkFailed = true)
        assertEquals(JournalIobMath.compute(doses, t).iobUnits.toDouble(), ModIobCalc.shown(app, t)!!.units, 1e-6)
    }

    // ---------------------------------------------------------------- the self-check (02.12)

    /** The history is known from long before every test bolus. */
    private val longKnown = t - 24 * 60 * minute

    /**
     * The pump's numbers every 10 minutes from [fromMin] to [toMin] after [t] as its own curve at [pumpDia] gives them
     * (rounded to 0.1 as the pump shows them), the phone's self-check with [dia] set: the last state and the longest run
     * of misses.
     */
    private fun selfCheck(
        boluses: List<ModPumpDose>, pumpDia: Int, dia: Int, fromMin: Int = 0, toMin: Int = 600, known: Long? = longKnown,
        step: Int = 10,
    ): Pair<ModIobCheck, Boolean> {
        var check: ModIobCheck? = null
        var everFailed = false
        val kept = ArrayList<ModPumpReading>()
        for (m in fromMin..toMin step step) {
            val at = t + m * minute
            val r = ModPumpReading(at, Math.round(ModIobCalc.curve(boluses, pumpDia, at) * 10) / 10.0)
            kept += r
            val judged = ModIobSelfCheck.judge(kept, r, boluses, dia, known)
            check = ModIobSelfCheck.next(check, dia, judged?.off, at)
            everFailed = everFailed || check.failed
        }
        return check!! to everFailed
    }

    /** A day of boluses: 2.0 to 4.4 U every 3 hours, and an 8 U one. */
    private val day = (0 until 4).map { k ->
        val end = t + k * 180 * minute
        val units = 2.0 + (k % 4) * 0.8
        ModPumpDose(end - (units * 40_000L).toLong(), end, units)
    } + bolus(12 * 60.0, 8.0)

    @Test
    fun theRightTimeNeverFails() {
        for (dia in listOf(180, 240, 300, 360, 480)) {
            val (check, everFailed) = selfCheck(day, pumpDia = dia, dia = dia, toMin = 20 * 60)
            assertFalse("time $dia", everFailed)
            assertEquals("time $dia", 0, check.misses)
        }
    }

    @Test
    fun aWrongTimeFails() {
        // 5:00 set (the default), the pump at 3:00 or 4:00: found after a 5 U bolus
        assertTrue(selfCheck(listOf(bolus(0.0, 5.0)), pumpDia = 180, dia = 300).second)
        assertTrue(selfCheck(listOf(bolus(0.0, 5.0)), pumpDia = 240, dia = 300).second)
        // the pump at 6:00
        assertTrue(selfCheck(listOf(bolus(0.0, 5.0)), pumpDia = 360, dia = 300).second)
        // and over a day of usual boluses with the pump at 3:00
        assertTrue(selfCheck(day, pumpDia = 180, dia = 300, toMin = 20 * 60).second)
    }

    @Test
    fun fifteenMinutesOffIsNotCalledWrong() {
        assertFalse(selfCheck(listOf(bolus(0.0, 5.0)), pumpDia = 285, dia = 300).second)
        assertFalse(selfCheck(listOf(bolus(0.0, 5.0)), pumpDia = 315, dia = 300).second)
        assertFalse(selfCheck(day, pumpDia = 285, dia = 300, toMin = 20 * 60).second)
    }

    @Test
    fun withoutInsulinOnBoardNothingIsJudged() {
        val kept = (0..6).map { ModPumpReading(t + it * 10 * minute, 0.0) }
        assertNull(ModIobSelfCheck.judge(kept, kept.last(), emptyList(), 300, longKnown))
        // a little insulin barely moving: not judged either (it would pass a wrong time again overnight)
        val small = listOf(bolus(-240.0, 1.0))
        val r = (0..6).map { m -> ModPumpReading(t + m * 10 * minute, ModIobCalc.curve(small, 180, t + m * 10 * minute)) }
        assertNull(ModIobSelfCheck.judge(r, r.last(), small, 300, longKnown))
    }

    @Test
    fun whatIsNotJudged() {
        val b = bolus(-120.0, 5.0)
        fun at(m: Int) = ModPumpReading(t + m * minute, ModIobCalc.curve(listOf(b), 180, t + m * minute))
        val kept = listOf(at(0), at(10), at(20), at(30), at(40))
        // judged: the reading 30-60 minutes back is the oldest such one
        val judged = ModIobSelfCheck.judge(kept, kept.last(), listOf(b), 300, longKnown)!!
        assertEquals(t, judged.base.atMs)
        assertTrue(judged.off > ModIobSelfCheck.OFF_U)
        // no reading 30-60 minutes back
        assertNull(ModIobSelfCheck.judge(listOf(at(20), at(40)), at(40), listOf(b), 300, longKnown))
        assertNull(ModIobSelfCheck.judge(listOf(at(-30), at(40)), at(40), listOf(b), 300, longKnown))
        // the history not known the set time back from that reading: a missing bolus would be to blame
        assertNull(ModIobSelfCheck.judge(kept, kept.last(), listOf(b), 300, t - 299 * minute))
        assertNull(ModIobSelfCheck.judge(kept, kept.last(), listOf(b), 300, null))
        assertNotNull(ModIobSelfCheck.judge(kept, kept.last(), listOf(b), 300, t - 300 * minute))
        // a bolus delivered within the span, or ended less than 20 minutes before its start
        val inSpan = bolus(25.0, 1.0)
        assertNull(ModIobSelfCheck.judge(kept, kept.last(), listOf(b, inSpan), 300, longKnown))
        val justBefore = bolus(-15.0, 1.0)
        assertNull(ModIobSelfCheck.judge(kept, kept.last(), listOf(b, justBefore), 300, longKnown))
        // a square or dual bolus within the set time before
        val square = ModPumpDose(t - 200 * minute, t - 170 * minute, 2.0, extended = true)
        assertNull(ModIobSelfCheck.judge(kept, kept.last(), listOf(b, square), 300, longKnown))
        // a broken number
        assertNull(ModIobSelfCheck.judge(kept, ModPumpReading(t + 40 * minute, Double.NaN), listOf(b), 300, longKnown))
    }

    @Test
    fun threeMissesFailSixMatchesPassANewTimeStartsAfresh() {
        var at = t
        fun tick(): Long {
            at += 10 * minute
            return at
        }
        var c = ModIobSelfCheck.next(null, 300, 0.3, tick())
        assertEquals(ModIobCheck(300, misses = 1, judgedAtMs = at), c)
        c = ModIobSelfCheck.next(c, 300, null, tick()) // not judged: as it was
        assertEquals(ModIobCheck(300, misses = 1, judgedAtMs = at - 10 * minute), c)
        c = ModIobSelfCheck.next(c, 300, 0.25, tick())
        assertFalse(c.failed)
        c = ModIobSelfCheck.next(c, 300, 0.21, tick())
        assertTrue(c.failed)
        // exactly 0.2 is a match; a match breaks the run of misses
        assertEquals(
            ModIobCheck(300, misses = 0, matches = 1, judgedAtMs = t),
            ModIobSelfCheck.next(ModIobCheck(300, misses = 2), 300, 0.2, t),
        )
        repeat(ModIobSelfCheck.PASS_COUNT - 1) {
            c = ModIobSelfCheck.next(c, 300, 0.05, tick())
            assertTrue(c.failed)
        }
        c = ModIobSelfCheck.next(c, 300, 0.05, tick())
        assertFalse(c.failed)
        // a miss among the matches starts the count again
        var f = ModIobCheck(300, misses = 3, failed = true)
        repeat(5) { f = ModIobSelfCheck.next(f, 300, 0.0, tick()) }
        f = ModIobSelfCheck.next(f, 300, 0.5, tick())
        assertTrue(f.failed)
        assertEquals(0, f.matches)
        // another time set: afresh
        assertEquals(ModIobCheck(240), ModIobSelfCheck.next(ModIobCheck(300, misses = 3, failed = true), 240, null, tick()))
        assertEquals(
            ModIobCheck(240, misses = 1, judgedAtMs = tick()),
            ModIobSelfCheck.next(ModIobCheck(300, misses = 3, failed = true), 240, 0.9, at),
        )
    }

    @Test
    fun judgedAtMostOnceInTenMinutes() {
        val c = ModIobSelfCheck.next(null, 300, 0.5, t)
        // readings 2 and 9 minutes later are not judged again: the same error must not count twice
        assertEquals(c, ModIobSelfCheck.next(c, 300, 0.5, t + 2 * minute))
        assertEquals(c, ModIobSelfCheck.next(c, 300, 0.5, t + 10 * minute - 1))
        assertEquals(2, ModIobSelfCheck.next(c, 300, 0.5, t + 10 * minute).misses)
        // the phone's clock set back: judged again
        assertEquals(2, ModIobSelfCheck.next(c, 300, 0.5, t - 60 * minute).misses)
    }

    /** The same error is not counted again by readings closer than 10 minutes (one phase of the readings). */
    @Test
    fun readingsMoreOftenThanEveryTenMinutesAreNotCountedAgain() {
        for (step in listOf(2, 5)) {
            assertFalse("step $step, 5:15", selfCheck(listOf(bolus(0.0, 8.0)), pumpDia = 315, dia = 300, step = step).second)
            assertFalse("step $step, 4:45", selfCheck(listOf(bolus(0.0, 8.0)), pumpDia = 285, dia = 300, step = step).second)
            assertFalse("step $step, day", selfCheck(day, pumpDia = 315, dia = 300, toMin = 20 * 60, step = step).second)
            assertFalse("step $step, right", selfCheck(day, pumpDia = 300, dia = 300, toMin = 20 * 60, step = step).second)
            // a wrong time is still found
            assertTrue("step $step, 3:00", selfCheck(listOf(bolus(0.0, 5.0)), pumpDia = 180, dia = 300, step = step).second)
        }
    }

    @Test
    fun aRisingPumpNumberOrABolusByTheAheadPumpClockIsNotJudged() {
        val b = bolus(-120.0, 5.0)
        fun at(m: Int, plus: Double = 0.0) = ModPumpReading(t + m * minute, ModIobCalc.curve(listOf(b), 180, t + m * minute) + plus)
        val kept = listOf(at(0), at(10), at(20), at(30))
        assertNotNull(ModIobSelfCheck.judge(kept, at(40), listOf(b), 300, longKnown))
        // the pump's number higher than 40 minutes before: a bolus the history does not have yet
        val risen = ModPumpReading(t + 40 * minute, kept[0].units + 0.1)
        assertNull(ModIobSelfCheck.judge(kept + risen, risen, listOf(b), 300, longKnown))
        // a bolus 5 minutes after the reading by the pump's clock (it may run ahead): not judged
        val ahead = bolus(45.0, 1.0)
        assertNull(ModIobSelfCheck.judge(kept + at(40), at(40), listOf(b, ahead), 300, longKnown))
        // 11 minutes after: judged
        val later = bolus(51.0 + 2.0 / 3.0, 1.0)
        assertNotNull(ModIobSelfCheck.judge(kept + at(40), at(40), listOf(b, later), 300, longKnown))
    }

    @Test
    fun theFoundTimeIsHintedAtOnlyHalfAnHourApart() {
        assertNull(ModIobCalc.hintDia(null, 300))
        assertNull(ModIobCalc.hintDia(300, 300))
        assertNull(ModIobCalc.hintDia(285, 300))
        assertNull(ModIobCalc.hintDia(315, 300))
        assertEquals(270, ModIobCalc.hintDia(270, 300))
        assertEquals(330, ModIobCalc.hintDia(330, 300))
        assertEquals(180, ModIobCalc.hintDia(180, 300))
        // after a failed self-check any other found time is told; the same one never
        assertEquals(285, ModIobCalc.hintDia(285, 300, checkFailed = true))
        assertEquals(315, ModIobCalc.hintDia(315, 300, checkFailed = true))
        assertNull(ModIobCalc.hintDia(300, 300, checkFailed = true))
        assertNull(ModIobCalc.hintDia(null, 300, checkFailed = true))
    }
}
