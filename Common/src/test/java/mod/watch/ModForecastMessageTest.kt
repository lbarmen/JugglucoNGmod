package mod.watch

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.mod.watch.ModWatchMessages
import tk.glucodata.mod.watch.ModWatchMessages.Forecast
import tk.glucodata.mod.watch.ModWatchMessages.ForecastPoint
import tk.glucodata.mod.watch.ModWatchMessages.PumpIob

/**
 * JugglucoNGmod, build 32: the byte format of `/mod/forecast` - the phone's forecast line and active insulin for the
 * watch face (runs in both test tasks). Made-up values.
 */
class ModForecastMessageTest {

    private val base = 1_800_000_000_000L
    private val minute = 60_000L

    /** 120 minutes in 5-minute steps, as upstream's default horizon: 25 points with the first. */
    private fun line(n: Int = 25, start: Float = 6.4f) = (0 until n).map { ForecastPoint(base + it * 5 * minute, start + it * 0.1f) }

    private fun on(points: List<ForecastPoint> = line(), iob: PumpIob? = PumpIob(23, 0)) =
        Forecast(ModWatchMessages.FORECAST_ON, base + 1_500L, true, ModWatchMessages.LANE_AUTO, points, iob)

    @Test
    fun aLineRoundTripsWithItsActiveInsulin() {
        val f = on()
        val bytes = ModWatchMessages.encodeForecast(f)
        assertEquals(ModWatchMessages.VERSION, bytes[0].toInt())
        assertEquals(1 + 21 + 25 * 8 + 9, bytes.size)
        assertEquals(f, ModWatchMessages.decodeForecast(bytes))
        assertEquals(ForecastPoint(base, 6.4f), ModWatchMessages.decodeForecast(bytes)!!.base)
    }

    @Test
    fun withoutTheActiveInsulinItIsNone() {
        val f = on(iob = null)
        assertEquals(f, ModWatchMessages.decodeForecast(ModWatchMessages.encodeForecast(f)))
        // a dim number goes with the tick's age, as a tick
        val dim = on(iob = PumpIob(5, 900))
        assertEquals(dim, ModWatchMessages.decodeForecast(ModWatchMessages.encodeForecast(dim)))
    }

    @Test
    fun theWholeHorizonGoesNotOnlyTheAlwaysOnDisplays45Minutes() {
        // the face's 6-hour window shows 90 minutes ahead; upstream's horizon is up to 6 hours in 3-minute steps
        val long = (0..120).map { ForecastPoint(base + it * 3 * minute, 120f + it) }
        val f = Forecast(ModWatchMessages.FORECAST_ON, base, false, ModWatchMessages.LANE_RAW, long)
        val back = ModWatchMessages.decodeForecast(ModWatchMessages.encodeForecast(f))!!
        assertEquals(121, back.points.size)
        assertEquals(base + 360 * minute, back.points.last().atMs)
        assertEquals(false, back.isMmol)
        assertEquals(ModWatchMessages.LANE_RAW, back.lane)
    }

    @Test
    fun offCarriesNoLineButStillTheActiveInsulin() {
        val off = Forecast(ModWatchMessages.FORECAST_OFF, base, true, ModWatchMessages.LANE_AUTO, line(), PumpIob(7, 0))
        val back = ModWatchMessages.decodeForecast(ModWatchMessages.encodeForecast(off))!!
        assertEquals(ModWatchMessages.FORECAST_OFF, back.state)
        assertTrue(back.points.isEmpty())
        assertNull(back.base)
        assertEquals(PumpIob(7, 0), back.iob)
    }

    @Test
    fun aBrokenMessageIsNullNeverAnException() {
        val good = ModWatchMessages.encodeForecast(on())
        assertNotNull(ModWatchMessages.decodeForecast(good))
        for (bad in listOf(null, ByteArray(0), byteArrayOf(1), good.copyOf(10), good.copyOf(1 + 21 + 8))) {
            assertNull(ModWatchMessages.decodeForecast(bad))
        }
        // a newer version, an unknown state, units or lane
        assertNull(ModWatchMessages.decodeForecast(good.copyOf().also { it[0] = 9 }))
        assertNull(ModWatchMessages.decodeForecast(good.copyOf().also { it[1] = 7 }))
        assertNull(ModWatchMessages.decodeForecast(good.copyOf().also { it[10] = 3 }))
        assertNull(ModWatchMessages.decodeForecast(good.copyOf().also { it[11] = 9 }))
        // one point is no line
        assertNull(ModWatchMessages.decodeForecast(ModWatchMessages.encodeForecast(on(line(1)))))
    }

    @Test
    fun pointsOutOfOrderOrNotGlucoseAreRefused() {
        fun withPoint(i: Int, offsetSec: Int, value: Float): ByteArray {
            val bytes = ModWatchMessages.encodeForecast(on(iob = null))
            ByteBuffer.wrap(bytes).putInt(1 + 21 + i * 8, offsetSec).putFloat(1 + 21 + i * 8 + 4, value)
            return bytes
        }
        assertNotNull(ModWatchMessages.decodeForecast(withPoint(1, 300, 6.5f)))
        assertNull(ModWatchMessages.decodeForecast(withPoint(0, 60, 6.4f))) // the first is not the reading
        assertNull(ModWatchMessages.decodeForecast(withPoint(2, 300, 6.5f))) // not after the one before
        assertNull(ModWatchMessages.decodeForecast(withPoint(24, 8 * 3600, 6.5f))) // past the horizon
        assertNull(ModWatchMessages.decodeForecast(withPoint(3, 900, Float.NaN)))
        assertNull(ModWatchMessages.decodeForecast(withPoint(3, 900, 0f)))
        assertNull(ModWatchMessages.decodeForecast(withPoint(3, 900, 5000f)))
    }

    @Test
    fun thePathAndCapabilityAreOurs() {
        assertTrue(ModWatchMessages.PATH_FORECAST.startsWith(ModWatchMessages.PATH_PREFIX))
        assertTrue(ModWatchMessages.CAPABILITY_FORECAST != ModWatchMessages.CAPABILITY_WATCH)
    }
}
