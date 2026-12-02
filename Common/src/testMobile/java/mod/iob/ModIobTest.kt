package mod.iob

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.drivers.api.ApiIobSnapshot
import tk.glucodata.mod.carelink.CareLinkClock
import tk.glucodata.mod.iob.ModIob
import tk.glucodata.mod.iob.ModIobMode
import tk.glucodata.mod.iob.ModIobNow
import tk.glucodata.mod.iob.ModIobPumpDoses
import tk.glucodata.mod.iob.ModIobSettings
import tk.glucodata.mod.iob.ModPumpDose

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
        // the set time (5:00 by default) from the first reading; no bolus known explains 2.4: the pump's number alone
        assertEquals(300, inputs.diaMinutes)
        assertEquals(false, inputs.checkFailed)
        assertEquals(ModIob.Status(fittedDia = null, checkedDia = 300, checkFailed = false), ModIob.status.value)
        assertEquals(2.4, ModIobNow.at(now + minute)!!.units, 1e-9)
    }

    @Test
    fun theJournalOffIsToldToThePumpWindow() {
        // nothing read yet: not known, not "off"
        assertEquals(false, ModIob.status.value.journalOff)
        ModIob.onPumpReading(2.4, now)
        ModIob.takeJournalForTest(ModIob.JournalDoses(emptyList(), null), now)
        assertEquals(true, ModIob.status.value.journalOff)
        ModIob.takeJournalForTest(ModIob.JournalDoses(emptyList(), emptyList()), now)
        assertEquals(false, ModIob.status.value.journalOff)
    }

    private fun entry(at: Long, units: Float, key: String? = null, type: JournalEntryType = JournalEntryType.INSULIN) =
        JournalEntry(
            id = at, timestamp = at, sensorSerial = null, type = type, title = "", note = null, amount = units,
            glucoseValueMgDl = null, durationMinutes = null, intensity = null, insulinPresetId = 1L, foodId = null,
            proteinGrams = null, fatGrams = null, source = JournalEntrySource.MANUAL, sourceRecordId = key,
            createdAt = at, updatedAt = at,
        )

    @Test
    fun aJournalDoseRepeatingAPumpBolusIsNotCountedTwice() {
        // the pump's bolus: 2.0 U delivered from 80 s before now to now
        val pump = listOf(ModPumpDose(now - 80_000L, now, 2.0))
        val copyBefore = entry(now - 80_000L - 2 * minute, 2.0f)
        val copyAfter = entry(now + 2 * minute, 2.04f)
        val tooLate = entry(now + 2 * minute + 1, 2.0f)
        val otherDose = entry(now, 2.5f)
        val pumpRow = entry(now - 80_000L, 2.0f, key = "carelink:bt:1")
        val carbs = entry(now, 2.0f, type = JournalEntryType.CARBS)
        val all = listOf(copyBefore, copyAfter, tooLate, otherDose, pumpRow, carbs)
        assertEquals(listOf(tooLate, otherDose, pumpRow, carbs), ModIob.journalCopiesOut(all, pump))
        // no pump bolus known: all stay
        assertEquals(all, ModIob.journalCopiesOut(all, emptyList()))
        // a broken amount is never a copy
        assertTrue(!ModIobPumpDoses.isCopy(now, Double.NaN, pump))
        assertTrue(!ModIobPumpDoses.isCopy(now, 0.0, listOf(ModPumpDose(now - 1, now, 0.0))))
    }

    @Test
    fun theSetTimeIsKeptAsThePumpCanHoldIt() {
        val c = ApplicationProvider.getApplicationContext<Application>()
        c.getSharedPreferences(ModIobSettings.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        val s = ModIobSettings(c)
        assertEquals(300, s.diaMinutes)
        s.diaMinutes = 240
        assertEquals(240, ModIobSettings(c).diaMinutes)
        s.diaMinutes = 480
        assertEquals(480, ModIobSettings(c).diaMinutes)
        // not a time of the pump: 5:00
        s.diaMinutes = 290
        assertEquals(300, ModIobSettings(c).diaMinutes)
        c.getSharedPreferences(ModIobSettings.PREFS, Context.MODE_PRIVATE).edit().putInt(ModIobSettings.KEY_DIA, 600).commit()
        assertEquals(300, ModIobSettings(c).diaMinutes)
        // the mode is its own setting
        assertEquals(ModIobMode.PUMP, s.mode)
        c.getSharedPreferences(ModIobSettings.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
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
