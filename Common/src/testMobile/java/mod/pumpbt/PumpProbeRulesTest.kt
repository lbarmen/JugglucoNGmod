package mod.pumpbt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.mod.pumpbt.ble.NosUnits
import tk.glucodata.mod.pumpbt.ble.NosValue
import tk.glucodata.mod.pumpbt.ble.PumpConnParams
import tk.glucodata.mod.pumpbt.ble.PumpProbeRules
import tk.glucodata.mod.pumpbt.core.toHex
import java.util.Locale

/**
 * JugglucoNGmod, pump over Bluetooth: the link probe of builds 24-26 - the pump's NOS values, their units, the write
 * that asks a longer signal-loss timeout, whether it was taken, the probe's deadline and the journal lines (the long
 * timeout always since build 26, the early client's switch). Made-up devices only.
 */
class PumpProbeRulesTest {

    @Test
    fun nosValuesAreNineBytesLittleEndian() {
        assertEquals(NosValue(1, 100, 100, 0, 2000), PumpProbeRules.parseNos(hex("01640064000000d007")))
        assertEquals(NosValue(2, 0x1234, 0x5678, 1, 0xFFFF), PumpProbeRules.parseNos(hex("02341278560100ffff")))
        assertEquals(NosValue(0, 1, 2, 3, 4), PumpProbeRules.parseNos(hex("000100020003000400")))
        assertEquals(4, PumpProbeRules.parseNos(hex("040000000000000000"))?.opcode)
        // other lengths, terminate (a write, not a value) and unknown opcodes
        assertNull(PumpProbeRules.parseNos(hex("01640064000000d0")))
        assertNull(PumpProbeRules.parseNos(hex("01640064000000d00700")))
        assertNull(PumpProbeRules.parseNos(hex("030000000000000000")))
        assertNull(PumpProbeRules.parseNos(hex("05640064000000d007")))
        assertNull(PumpProbeRules.parseNos(ByteArray(0)))
    }

    @Test
    fun unitsByTheLinksKnownParameters() {
        // the link of 2026-11-28: 125 ms, 3000 ms
        assertEquals(NosUnits.BLUETOOTH, PumpProbeRules.units(NosValue(1, 100, 100, 0, 300), null))
        assertEquals(NosUnits.MILLISECONDS, PumpProbeRules.units(NosValue(1, 125, 125, 0, 3000), null))
        assertNull(PumpProbeRules.units(NosValue(1, 80, 80, 0, 600), null))
        // Android's report of this link decides when there is one
        val reported = PumpConnParams(12, 0, 500, 0)
        assertEquals(NosUnits.BLUETOOTH, PumpProbeRules.units(NosValue(0, 12, 12, 0, 500), reported))
        // a fast interval running now while the port holds the usual set: the known parameters still tell
        assertEquals(NosUnits.BLUETOOTH, PumpProbeRules.units(NosValue(1, 100, 100, 0, 300), reported))
        // Android's report first: 156.25 ms / 30 s fits Bluetooth units, the known 125 ms / 3 s would fit milliseconds
        assertEquals(NosUnits.BLUETOOTH, PumpProbeRules.units(NosValue(1, 125, 125, 0, 3000), PumpConnParams(125, 0, 3000, 0)))
        assertEquals(NosUnits.MILLISECONDS, PumpProbeRules.units(NosValue(1, 125, 125, 0, 3000), null))
        // a failed report counts as none
        assertEquals(NosUnits.BLUETOOTH, PumpProbeRules.units(NosValue(1, 100, 100, 0, 300), reported.copy(status = 133)))
        // the smaller interval first, and only link parameter sets
        assertNull(PumpProbeRules.units(NosValue(1, 120, 100, 0, 300), null))
        assertNull(PumpProbeRules.units(NosValue(4, 100, 100, 0, 300), null))
        // the interval within 1.3 ms: 99 × 1.25 = 123.75 ms
        assertEquals(NosUnits.BLUETOOTH, PumpProbeRules.units(NosValue(2, 80, 99, 0, 300), null))
        assertNull(PumpProbeRules.units(NosValue(2, 80, 98, 0, 300), null))
    }

    @Test
    fun unitConversions() {
        assertEquals(125.0, NosUnits.BLUETOOTH.intervalMs(100), 0.0)
        assertEquals(3000, NosUnits.BLUETOOTH.timeoutMs(300))
        assertEquals(100, NosUnits.BLUETOOTH.interval(125.0))
        assertEquals(2000, NosUnits.BLUETOOTH.timeout(20_000))
        assertEquals(125.0, NosUnits.MILLISECONDS.intervalMs(125), 0.0)
        assertEquals(125, NosUnits.MILLISECONDS.interval(125.0))
        assertEquals(20_000, NosUnits.MILLISECONDS.timeout(20_000))
        assertEquals(125.0, PumpProbeRules.DEFAULT_PARAMS.intervalMs, 0.0)
        assertEquals(3000, PumpProbeRules.DEFAULT_PARAMS.timeoutMs)
        assertEquals(listOf(20_000, 10_000), PumpProbeRules.NOS_TIMEOUTS_MS)
    }

    @Test
    fun theObservationWrite() {
        val bt = NosValue(0, 100, 100, 0, 300)
        assertEquals("01640064000000d007", PumpProbeRules.observation(bt, NosUnits.BLUETOOTH, 20_000)?.toHex())
        assertEquals("01640064000000e803", PumpProbeRules.observation(bt, NosUnits.BLUETOOTH, 10_000)?.toHex())
        val ms = NosValue(0, 125, 125, 0, 3000)
        assertEquals("017d007d000000204e", PumpProbeRules.observation(ms, NosUnits.MILLISECONDS, 20_000)?.toHex())
        assertEquals("017d007d0000001027", PumpProbeRules.observation(ms, NosUnits.MILLISECONDS, 10_000)?.toHex())
        // a fast interval taken on this link (15 ms) is asked back as 125 ms
        assertEquals("01640064000000d007", PumpProbeRules.observation(NosValue(0, 12, 12, 0, 500), NosUnits.BLUETOOTH, 20_000)?.toHex())
        // min and latency as read when the interval is slow
        assertEquals("01500064000100d007", PumpProbeRules.observation(NosValue(2, 80, 100, 1, 300), NosUnits.BLUETOOTH, 20_000)?.toHex())
        // no valid link: 200 ms at 125 ms, more than 32 s
        assertNull(PumpProbeRules.observation(bt, NosUnits.BLUETOOTH, 200))
        assertNull(PumpProbeRules.observation(bt, NosUnits.BLUETOOTH, 40_000))
        // a field over 16 bits
        assertNull(PumpProbeRules.observation(NosValue(0, 0x1_0000, 100, 0, 300), NosUnits.BLUETOOTH, 20_000))
    }

    @Test
    fun bluetoothsTimeoutRule() {
        assertTrue(PumpProbeRules.timeoutValid(3000, 125.0, 0))
        assertFalse(PumpProbeRules.timeoutValid(250, 125.0, 0))
        assertTrue(PumpProbeRules.timeoutValid(251, 125.0, 0))
        assertTrue(PumpProbeRules.timeoutValid(32_000, 125.0, 0))
        assertFalse(PumpProbeRules.timeoutValid(32_010, 125.0, 0))
        assertFalse(PumpProbeRules.timeoutValid(1000, 125.0, 3))
        assertTrue(PumpProbeRules.timeoutValid(1010, 125.0, 3))
    }

    @Test
    fun takenOrNot() {
        val taken = PumpConnParams(100, 0, 2000, 0)
        val old = PumpConnParams(100, 0, 300, 0)
        // Android's report decides
        assertEquals(true, PumpProbeRules.applied(20_000, taken, NosValue(1, 100, 100, 0, 300), NosUnits.BLUETOOTH))
        assertEquals(false, PumpProbeRules.applied(20_000, old, NosValue(1, 100, 100, 0, 2000), NosUnits.BLUETOOTH))
        // no report (or a failed one): the port read back
        assertEquals(true, PumpProbeRules.applied(20_000, null, NosValue(1, 100, 100, 0, 2000), NosUnits.BLUETOOTH))
        assertEquals(false, PumpProbeRules.applied(20_000, null, NosValue(1, 100, 100, 0, 300), NosUnits.BLUETOOTH))
        assertEquals(true, PumpProbeRules.applied(10_000, taken.copy(status = 59), NosValue(1, 125, 125, 0, 10_000), NosUnits.MILLISECONDS))
        // nothing tells
        assertNull(PumpProbeRules.applied(20_000, null, null, NosUnits.BLUETOOTH))
        assertNull(PumpProbeRules.applied(20_000, null, NosValue(1, 100, 100, 0, 2000), null))
        assertNull(PumpProbeRules.applied(20_000, taken.copy(status = 59), null, null))
    }

    @Test
    fun whoDecidedTaken() {
        val bt = NosUnits.BLUETOOTH
        assertEquals(PumpProbeRules.NosVerdict.TAKEN_ANDROID, PumpProbeRules.verdict(20_000, PumpConnParams(100, 0, 2000, 0), null, bt))
        assertEquals(PumpProbeRules.NosVerdict.TAKEN_PORT, PumpProbeRules.verdict(20_000, null, NosValue(1, 100, 100, 0, 2000), bt))
        assertEquals(PumpProbeRules.NosVerdict.TAKEN_PORT, PumpProbeRules.verdict(20_000, PumpConnParams(100, 0, 2000, 59), NosValue(1, 100, 100, 0, 2000), bt))
        assertEquals(PumpProbeRules.NosVerdict.NOT_TAKEN, PumpProbeRules.verdict(20_000, PumpConnParams(100, 0, 300, 0), NosValue(1, 100, 100, 0, 2000), bt))
        assertEquals(PumpProbeRules.NosVerdict.NOT_TAKEN, PumpProbeRules.verdict(20_000, null, NosValue(1, 100, 100, 0, 300), bt))
        assertEquals(PumpProbeRules.NosVerdict.CANNOT_TELL, PumpProbeRules.verdict(20_000, null, NosValue(1, 100, 100, 0, 2000), null))
        assertEquals("taken (Android reported the new timeout)", PumpProbeRules.NosVerdict.TAKEN_ANDROID.text)
        assertEquals("the pump's port says taken, Android reported no change", PumpProbeRules.NosVerdict.TAKEN_PORT.text)
    }

    @Test
    fun aRefusedWriteAsksTheNextUnlessItIsForGood() {
        assertTrue(PumpProbeRules.askNextAfterRefusal(0x80, targetsLeft = true))
        assertTrue(PumpProbeRules.askNextAfterRefusal(133, targetsLeft = true))
        assertFalse(PumpProbeRules.askNextAfterRefusal(0x80, targetsLeft = false))
        for (never in listOf(3, 5, 8, 15)) assertFalse("$never", PumpProbeRules.askNextAfterRefusal(never, targetsLeft = true))
        assertEquals(10_000L, PumpProbeRules.WALK_MTU_MIN_MS)
    }

    @Test
    fun theNosProbeEndsAtItsDeadline() {
        // longer than the whole probe (about 10 s) and than its subscription's own wait
        assertEquals(60_000L, PumpProbeRules.NOS_DEADLINE_MS)
        assertTrue(PumpProbeRules.NOS_DEADLINE_MS > PumpProbeRules.NOS_SUBSCRIBE_TIMEOUT_MS + 2 * PumpProbeRules.NOS_READ_BACK_MS)
        assertEquals("NOS: no answer within 60 s (read)", PumpProbeRules.nosNoAnswerOutcome(emptyList(), "read"))
        assertEquals(
            "NOS asked 20000 and 10000 ms: no answer within 60 s (write)",
            PumpProbeRules.nosNoAnswerOutcome(listOf(20_000, 10_000), "write"),
        )
    }

    @Test
    fun journalLinesWithAPointWhateverTheLocale() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            val conn = PumpProbeRules.connLine("device-1", PumpConnParams(100, 0, 300, 0), 1500, "server")
            assertTrue(conn, conn.startsWith("link parameters of device-1: interval 125.00 ms, latency 0, signal-loss timeout 3000 ms"))
            assertTrue(conn, conn.contains("(status 0, server)"))
            assertTrue(conn, conn.endsWith(", 1500 ms after it connected"))
            val fast = PumpProbeRules.connLine("device-1", PumpConnParams(6, 0, 500, 0), null, "client")
            assertTrue(fast, fast.contains("interval 7.50 ms") && fast.endsWith("(status 0, client)"))

            val walk = PumpProbeRules.walkLine(
                "device-1", "encrypted", 21_300, listOf(-71, -73), 1, "fast interval asked at 0.4 s: sent",
                "the pump took a fast interval: 15.00 ms at 0.6 s",
            )
            assertTrue(walk, walk.startsWith("probe walk of device-1: encrypted at 21.3 s; signal -71 -73 dBm (every 3 s)"))
            assertTrue(walk, walk.contains("1 reads failed"))
            assertTrue(walk, walk.endsWith("; fast interval asked at 0.4 s: sent; the pump took a fast interval: 15.00 ms at 0.6 s"))
            assertFalse(walk, walk.contains("null"))
            val unread = PumpProbeRules.walkLine("device-1", "30 s without encryption", 30_500, emptyList(), 2, null, "")
            assertEquals("probe walk of device-1: 30 s without encryption at 30.5 s; signal not read (2 reads failed)", unread)

            val link = PumpProbeRules.linkLine(
                "device-1", 125_000, 8, PumpConnParams(100, 0, 2000, 0), "NOS asked 20000 ms: taken", earlyClient = false,
            )
            assertEquals(
                "link of device-1 ended after 2 min 5 s (status 8, signal lost); signal-loss timeout then: 20000 ms (Android's report); " +
                    "NOS asked 20000 ms: taken; probe switches: timeout always, early off",
                link,
            )
            val unreported = PumpProbeRules.linkLine("device-1", 59_999, 19, null, null, earlyClient = true)
            assertEquals(
                "link of device-1 ended after 0 min 59 s (status 19, the pump ended the link); signal-loss timeout then: not reported by Android " +
                    "(3000 ms in the record of 2026-11-28); probe switches: timeout always, early on",
                unreported,
            )
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun probeLinesSayWhatHappened() {
        assertTrue(PumpProbeRules.priorityLine(true, 420).endsWith("420 ms after it connected: Android sent it"))
        assertTrue(PumpProbeRules.priorityLine(false, 420).endsWith("Android refused to send it"))

        val read = PumpProbeRules.nosReadLine(NosValue(1, 100, 100, 0, 300), false, NosUnits.BLUETOOTH, "016400640000002c01")
        assertTrue(read, read.contains("observation 100/100/0/300 (plain, raw 016400640000002c01)"))
        assertTrue(read, read.contains("interval 125.00-125.00 ms, latency 0, signal-loss timeout 3000 ms (bluetooth units)"))
        val unknown = PumpProbeRules.nosReadLine(NosValue(0, 80, 80, 0, 600), true, null, "00")
        assertTrue(unknown, unknown.contains("active 80/80/0/600 (SAKE-encrypted, raw 00)"))
        assertTrue(unknown, unknown.endsWith("units unknown (not 125 ms and 3000 ms of the link): nothing asked"))
        assertTrue(PumpProbeRules.nosReadLine(NosValue(2, 1, 1, 0, 10), false, null, "").contains("transition"))
        assertTrue(PumpProbeRules.nosReadLine(NosValue(4, 0, 0, 0, 0), false, null, "").contains("MTU"))

        assertTrue(PumpProbeRules.nosAskLine(20_000, "01640064000000d007", false).contains("20000 ms: 01640064000000d007 (plain)"))
        assertTrue(PumpProbeRules.nosWrittenLine(0, 85).contains("status 0 after 85 ms"))

        val after = PumpProbeRules.nosAfterLine(
            20_000, PumpConnParams(100, 0, 2000, 0), null, NosUnits.BLUETOOTH, PumpProbeRules.NosVerdict.TAKEN_ANDROID, null,
        )
        assertTrue(after, after.startsWith("probe NOS: asked 20000 ms - taken (Android reported the new timeout) (Android's report: "))
        assertTrue(after, after.contains("signal-loss timeout 20000 ms") && after.endsWith("the pump's port now: not read)"))
        val port = PumpProbeRules.nosAfterLine(20_000, null, NosValue(1, 100, 100, 0, 2000), NosUnits.BLUETOOTH, PumpProbeRules.NosVerdict.TAKEN_PORT, "01640064000000d007")
        assertTrue(port, port.contains("the pump's port says taken, Android reported no change") && port.endsWith(", raw 01640064000000d007)"))
        val notTaken = PumpProbeRules.nosAfterLine(10_000, null, NosValue(1, 100, 100, 0, 300), NosUnits.BLUETOOTH, PumpProbeRules.NosVerdict.NOT_TAKEN, null)
        assertTrue(notTaken, notTaken.contains("not taken (Android's report: none; the pump's port now: observation 100/100/0/300 = "))
        assertTrue(PumpProbeRules.nosAfterLine(10_000, null, null, null, PumpProbeRules.NosVerdict.CANNOT_TELL, null).contains("cannot tell"))
    }

    // MARK: - Builds 25-26

    private fun german(block: () -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            block()
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun switchesText() {
        // "timeout" stays in the text: the journal is counted by it
        assertEquals("probe switches: timeout always, early off", PumpProbeRules.switchesText(false))
        assertEquals("probe switches: timeout always, early on", PumpProbeRules.switchesText(true))
    }

    @Test
    fun nosSubscriptionAndNotificationLines() = german {
        assertTrue(PumpProbeRules.nosSubscribeLine().startsWith("probe NOS: subscribing to the port's notifications before the write"))
        assertEquals("probe NOS: the subscription was answered with status 0 after 240 ms", PumpProbeRules.nosSubscribedLine(0, 240))
        val notified = PumpProbeRules.nosNotifiedLine(NosValue(1, 100, 100, 0, 2000), false, NosUnits.BLUETOOTH, "01640064000000d007", 9)
        assertTrue(notified, notified.contains("notified observation 100/100/0/2000 (plain, raw 01640064000000d007) = interval 125.00-125.00 ms"))
        assertTrue(notified, notified.contains("signal-loss timeout 20000 ms"))
        assertEquals(
            "probe NOS: the pump's port notified 2 bytes not understood (raw 0102)",
            PumpProbeRules.nosNotifiedLine(null, false, null, "0102", 2),
        )
    }

    @Test
    fun linkLinesTellTheBondAndTheEnd() = german {
        val bonded = PumpProbeRules.linkLine("device-1", 60_000, 22, null, null, false, bond = "bonded")
        assertTrue(bonded, bonded.contains("(status 22, this phone ended the link); bond bonded; signal-loss timeout then: "))
        assertTrue(bonded, bonded.endsWith("; probe switches: timeout always, early off"))
        val unnamed = PumpProbeRules.linkLine("device-1", 60_000, 133, null, null, false)
        assertTrue(unnamed, unnamed.contains("(status 133); signal-loss timeout then: "))
        assertEquals("signal lost", PumpProbeRules.endName(8))
        assertNull(PumpProbeRules.endName(133))
    }
}
