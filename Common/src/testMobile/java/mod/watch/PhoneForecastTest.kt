package mod.watch

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.NotificationPredictionSeries
import tk.glucodata.mod.watch.ForecastLine
import tk.glucodata.mod.watch.ForecastSendRule
import tk.glucodata.mod.watch.ForecastSendRule.Decision
import tk.glucodata.mod.watch.ModWatchMessages
import tk.glucodata.mod.watch.ModWatchMessages.ForecastPoint

/**
 * JugglucoNGmod, build 32: the phone side of `/mod/forecast` - a message only for a new reading and at most once in
 * 30 s (a reading inside the gap waits for its end), "off" when the forecast is off, nothing with the notification
 * chart's forecast off, the always-on display's line of upstream's forecast, only to watches that take it and never
 * as a tick. Pure rules and the code itself. Made-up values.
 */
class PhoneForecastTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    @Test
    fun aMessageOnlyForANewReading() {
        val rule = ForecastSendRule()
        val reading = now - 2_000L
        assertEquals(Decision.Send, rule.decide(reading, now))
        rule.sent(reading, now)
        // the same reading again (upstream's refresh bus fires for history, journal, other sensors): nothing
        assertEquals(Decision.Skip, rule.decide(reading, now + 40_000L))
        // an older one (a backfill): nothing
        assertEquals(Decision.Skip, rule.decide(reading - minute, now + 40_000L))
        // the next reading a minute later
        assertEquals(Decision.Send, rule.decide(reading + minute, now + minute))
        // no reading time: nothing
        assertEquals(Decision.Skip, rule.decide(0L, now))
    }

    @Test
    fun atMostOnceIn30SecondsAndAReadingInsideTheGapWaitsForItsEnd() {
        val rule = ForecastSendRule()
        rule.sent(now - 1_000L, now)
        // two readings in one burst: the second goes when the gap is over, it is not lost
        assertEquals(Decision.Later(20_000L), rule.decide(now + 5_000L, now + 10_000L))
        assertEquals(Decision.Send, rule.decide(now + 5_000L, now + ForecastSendRule.MIN_GAP_MS))
        assertEquals(30_000L, ForecastSendRule.MIN_GAP_MS)
    }

    @Test
    fun aReadingWithNoWatchOrNothingToSendIsHandledOnce() {
        val rule = ForecastSendRule()
        rule.handled(now - 1_000L)
        assertEquals(Decision.Skip, rule.decide(now - 1_000L, now))
        // nothing went, so no gap holds the next reading back
        assertEquals(Decision.Send, rule.decide(now + 59_000L, now + 1_000L))
    }

    @Test
    fun aClockSetBackStartsAfresh() {
        val rule = ForecastSendRule()
        rule.sent(now, now)
        assertEquals(Decision.Skip, rule.decide(now - 5 * minute, now + minute))
        assertEquals(Decision.Send, rule.decide(now - 11 * minute, now + minute))
    }

    @Test
    fun offWhenTheForecastIsOffNothingWhenOnlyTheNotificationChartsIs() {
        assertEquals(ModWatchMessages.FORECAST_ON, ForecastLine.state(enabled = true, chart = true))
        assertEquals(ModWatchMessages.FORECAST_OFF, ForecastLine.state(enabled = false, chart = true))
        assertEquals(ModWatchMessages.FORECAST_OFF, ForecastLine.state(enabled = false, chart = false))
        // upstream's call answers nothing then: the watch keeps its own line
        assertNull(ForecastLine.state(enabled = true, chart = false))
    }

    private fun pts(start: Float) = (0..3).map { ForecastPoint(now + it * 5 * minute, start + it) }

    @Test
    fun theAlwaysOnDisplaysLine() {
        val auto = NotificationPredictionSeries.KIND_AUTO to pts(6f)
        val raw = NotificationPredictionSeries.KIND_RAW to pts(7f)
        val cal = NotificationPredictionSeries.KIND_CALIBRATED to pts(8f)
        // auto in the auto view modes, raw in the raw ones (1, 3)
        assertEquals(ModWatchMessages.LANE_AUTO to pts(6f), ForecastLine.primary(listOf(raw, auto), 0))
        assertEquals(ModWatchMessages.LANE_AUTO to pts(6f), ForecastLine.primary(listOf(raw, auto), 2))
        assertEquals(ModWatchMessages.LANE_RAW to pts(7f), ForecastLine.primary(listOf(raw, auto), 1))
        assertEquals(ModWatchMessages.LANE_RAW to pts(7f), ForecastLine.primary(listOf(raw, auto), 3))
        // the calibrated one whenever there is one
        assertEquals(ModWatchMessages.LANE_CALIBRATED to pts(8f), ForecastLine.primary(listOf(raw, auto, cal), 1))
        // nothing of the main lane, or too little: nothing
        assertNull(ForecastLine.primary(listOf(raw), 0))
        assertNull(ForecastLine.primary(emptyList(), 0))
        assertNull(ForecastLine.primary(listOf(NotificationPredictionSeries.KIND_AUTO to pts(6f).take(1)), 0))
        // unusable points dropped
        val holes = listOf(ForecastPoint(now, 6f), ForecastPoint(now + minute, Float.NaN), ForecastPoint(now + 2 * minute, 7f))
        assertEquals(2, ForecastLine.primary(listOf(NotificationPredictionSeries.KIND_AUTO to holes), 0)!!.second.size)
    }

    @Test
    fun itIsSentOnItsOwnPathOnlyToWatchesThatTakeItNeverAsATick() {
        val code = withoutComments(file("mobile/java/tk/glucodata/mod/watch/PhoneForecast.kt"))
        assertTrue(code.contains("ModWatchMessages.CAPABILITY_FORECAST"))
        assertTrue(code.contains("ModWatchMessages.PATH_FORECAST"))
        assertTrue(code.contains("MessageSender.outgoingAllowed()"))
        assertFalse(code.contains("CAPABILITY_WATCH"))
        assertFalse(code.contains("WatchTicker"))
        // the always-on display's call, off the main thread (journal), with the live reading added
        assertTrue(code.contains("NotificationPredictionAccess.buildPredictionSeries"))
        assertTrue(code.contains("WidgetDisplaySource.resolveChartHistory(current"))
        assertTrue(code.contains("newSingleThreadScheduledExecutor"))
        // started with the rest of the phone's watch code
        assertTrue(withoutComments(file("mobile/java/tk/glucodata/mod/watch/ModWatchStarter.kt")).contains("PhoneForecast.start(app)"))
    }

    private fun withoutComments(code: String) =
        code.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")

    private fun file(path: String) =
        listOf(File("src/$path"), File("Common/src/$path")).first { it.isFile }.readText()
}
