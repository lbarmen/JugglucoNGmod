package mod.iob

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.drivers.api.ApiIobSnapshot
import tk.glucodata.mod.carelink.CareLinkClock
import tk.glucodata.mod.iob.ModIob
import tk.glucodata.mod.iob.ModIobMode
import tk.glucodata.mod.iob.ModIobNow

/**
 * JugglucoNGmod: the phone's own active insulin engine (02.12) without a context - a pump reading goes into upstream's
 * remote snapshot with the time of the computation (mode "as on the pump" by default), a newer one replaces it, an
 * older one is not taken, "source off" takes ours away. Made-up numbers and times only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ModIobTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private var clock = now

    @Before
    fun setUp() {
        ModIob.resetForTest()
        ApiIobSnapshot.clear()
        clock = now
        CareLinkClock.now = { clock }
    }

    @After
    fun tearDown() {
        ModIob.resetForTest()
        ApiIobSnapshot.clear()
        CareLinkClock.now = { System.currentTimeMillis() }
    }

    @Test
    fun aPumpReadingGoesToUpstreamsSnapshotWithTheTimeOfTheComputation() {
        ModIob.onPumpReading(2.4, now - 3 * minute)
        val s = ApiIobSnapshot.fresh(now)!!
        assertEquals(2.4f, s.iobUnits, 1e-6f)
        assertEquals(now, s.timestampMillis)
        assertTrue("their own eIOB stays", s.eiobUnits.isNaN())
        assertTrue("their own COB stays", s.cobGrams.isNaN())
        val inputs = ModIobNow.inputs!!
        assertEquals(ModIobMode.PUMP, inputs.mode)
        assertEquals(now - 3 * minute, inputs.anchor!!.atMs)
        // the active insulin time is not found from one reading: the pump's number alone
        assertNull(ModIob.diaMinutes())
        assertEquals(2.4, ModIobNow.at(now + minute)!!.units, 1e-9)
    }

    @Test
    fun aNewerReadingReplacesItAnOlderOneIsNotTaken() {
        ModIob.onPumpReading(2.4, now - 3 * minute)
        clock = now + 5 * minute
        ModIob.onPumpReading(1.9, now + 2 * minute)
        assertEquals(1.9f, ApiIobSnapshot.fresh(clock)!!.iobUnits, 1e-6f)
        assertEquals(clock, ApiIobSnapshot.fresh(clock)!!.timestampMillis)
        // a late answer of an older cycle
        ModIob.onPumpReading(3.0, now)
        assertEquals(1.9f, ApiIobSnapshot.fresh(clock)!!.iobUnits, 1e-6f)
        assertEquals(now + 2 * minute, ModIobNow.inputs!!.anchor!!.atMs)
    }

    @Test
    fun sourceOffTakesOurNumberAway() {
        ModIob.onPumpReading(2.4, now)
        assertNotNull(ApiIobSnapshot.fresh(now))
        ModIob.clear()
        assertNull(ApiIobSnapshot.fresh(now))
        assertNull(ModIobNow.inputs)
        assertNull(ModIobNow.at(now))
    }

    @Test
    fun clearLeavesASnapshotThatIsNotOurs() {
        ModIob.onPumpReading(2.4, now)
        // upstream's HTTP API follower put a newer one of its own
        val theirs = ApiIobSnapshot.RemoteIob(5f, Float.NaN, Float.NaN, now + minute)
        assertTrue(ApiIobSnapshot.update(theirs))
        ModIob.clear()
        assertEquals(theirs, ApiIobSnapshot.fresh(now + minute))
    }
}
