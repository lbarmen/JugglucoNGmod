package mod.watch

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.mod.iob.ModIobShown
import tk.glucodata.mod.watch.ModWatchMessages
import tk.glucodata.mod.watch.PumpIobPhone
import tk.glucodata.mod.watch.PumpIobPhone.Reading
import tk.glucodata.mod.watch.PumpIobTicks
import tk.glucodata.mod.watch.WatchTicker

/**
 * JugglucoNGmod, watch face (20.11; the phone's own number since 02.12): the active insulin on the phone side - the
 * phone's computed number as tenths and fresh or dim, the tick field (age 0 or the watch's fresh limit), the extra tick
 * on a change for the eye at most once a minute. Pure rules. Made-up values.
 */
class PumpIobPhoneTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    private fun shown(units: Double, stale: Boolean = false) = ModIobShown(units, now - minute, stale)

    @Test
    fun theComputedNumberAsTenthsAndItsDimState() {
        assertEquals(Reading(23, false), PumpIobPhone.reading(shown(2.3)))
        assertEquals(Reading(23, true), PumpIobPhone.reading(shown(2.3, stale = true)))
        assertEquals(Reading(0, false), PumpIobPhone.reading(shown(0.04)))
        // rounded half up, as the face
        assertEquals(Reading(1, false), PumpIobPhone.reading(shown(0.05)))
        assertEquals(Reading(125, false), PumpIobPhone.reading(shown(12.5)))
        assertEquals(ModWatchMessages.IOB_MAX_TENTHS, PumpIobPhone.reading(shown(1e9))!!.tenths)
        // broken
        assertNull(PumpIobPhone.reading(shown(Double.NaN)))
        assertNull(PumpIobPhone.reading(shown(-0.5)))
        assertNull(PumpIobPhone.reading(shown(Double.POSITIVE_INFINITY)))
    }

    @Test
    fun theTickCarriesAgeZeroWhenFreshAndTheWatchsFreshLimitWhenDim() {
        assertEquals(ModWatchMessages.PumpIob(23, 0), PumpIobPhone.toMessage(Reading(23, false)))
        assertEquals(ModWatchMessages.PumpIob(23, 15 * 60), PumpIobPhone.toMessage(Reading(23, true)))
        assertEquals(900, PumpIobPhone.STALE_AGE_SEC)
    }

    @Test
    fun thePhonesOwnNumberIsTheOnlySourceNeverTheJournalAlone() {
        // the phone side of the face reads the computed number and never upstream's journal or merged remote IOB
        val code = withoutComments(file("mobile/java/tk/glucodata/mod/watch/PumpIobPhone.kt"))
        assertTrue(code.contains("ModIobNow"))
        for (name in listOf("JournalIobAccess", "RemoteIobSnapshot", "CloneIobSnapshot", "NightscoutFollower",
            "ApiIobSnapshot", "WearJournalIob", "JournalSnapshotAccess")) {
            assertFalse("PumpIobPhone.kt uses $name", code.contains(name))
        }
        val ticker = withoutComments(file("mobile/java/tk/glucodata/mod/watch/WatchTicker.kt"))
        for (name in listOf("JournalIobAccess", "RemoteIobSnapshot", "CloneIobSnapshot", "NightscoutFollower",
            "WearJournalIob", "JournalSnapshotAccess")) {
            assertFalse("WatchTicker.kt uses $name", ticker.contains(name))
        }
    }

    @Test
    fun aChangeForTheEyeSendsAnExtraTickAtMostOnceAMinute() {
        val ticks = PumpIobTicks()
        val a = Reading(23, false)
        val b = Reading(31, false)
        // before any tick of the process: nothing (the tick that finds a watch carries it)
        assertFalse(ticks.due(b, now, 0L))
        ticks.sent(a)
        // the same number, also with time going on: nothing
        assertFalse(ticks.due(a, now + 10 * minute, now))
        // the slow fall between readings, a tenth: nothing (the cycle tick carries it)
        assertFalse(ticks.due(Reading(22, false), now + 10 * minute, now))
        // a bolus or a reading that moved it: an extra tick, but not within a minute of any tick
        assertFalse(ticks.due(b, now + WatchTicker.MIN_EXTRA_GAP_MS - 1, now))
        assertTrue(ticks.due(b, now + WatchTicker.MIN_EXTRA_GAP_MS, now))
        // turned dim
        assertTrue(ticks.due(Reading(23, true), now + minute, now))
        // gone: a tick that removes it on the watch
        assertTrue(ticks.due(null, now + minute, now))
        // claimed: not asked again every minute, even without a watch
        ticks.sent(b)
        assertFalse(ticks.due(b, now + 3 * minute, now))
        // came after none
        ticks.sent(null)
        assertTrue(ticks.due(a, now + 3 * minute, now))
        assertFalse(ticks.due(null, now + 3 * minute, now))
    }

    @Test
    fun theDifferenceRule() {
        assertFalse(PumpIobTicks.differs(null, null))
        assertTrue(PumpIobTicks.differs(null, Reading(0, false)))
        assertTrue(PumpIobTicks.differs(Reading(0, false), null))
        assertFalse(PumpIobTicks.differs(Reading(23, false), Reading(23, false)))
        assertFalse(PumpIobTicks.differs(Reading(23, false), Reading(24, false)))
        assertFalse(PumpIobTicks.differs(Reading(23, false), Reading(22, false)))
        // a rise of 2 tenths (a bolus, a reading) sends one; the curve's own fall of 2-4 tenths does not, 5 does
        assertTrue(PumpIobTicks.differs(Reading(23, false), Reading(21, false)))
        assertFalse(PumpIobTicks.differs(Reading(23, false), Reading(25, false)))
        assertFalse(PumpIobTicks.differs(Reading(23, false), Reading(27, false)))
        assertTrue(PumpIobTicks.differs(Reading(23, false), Reading(28, false)))
        assertEquals(2, PumpIobTicks.MIN_STEP_TENTHS)
        assertEquals(5, PumpIobTicks.MIN_DROP_TENTHS)
        // fresh and dim differ even with the same tenths
        assertTrue(PumpIobTicks.differs(Reading(23, false), Reading(23, true)))
    }

    private fun withoutComments(code: String) =
        code.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""//[^\n]*"""), "")

    private fun file(path: String) =
        listOf(File("src/$path"), File("Common/src/$path")).first { it.isFile }.readText()
}
