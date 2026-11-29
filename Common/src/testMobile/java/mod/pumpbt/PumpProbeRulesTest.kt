package mod.pumpbt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.mod.pumpbt.ble.EarlyNos
import tk.glucodata.mod.pumpbt.ble.NosUnits
import tk.glucodata.mod.pumpbt.ble.NosValue
import tk.glucodata.mod.pumpbt.ble.PumpConnParams
import tk.glucodata.mod.pumpbt.ble.PumpProbeRules
import tk.glucodata.mod.pumpbt.ble.PumpProbeSwitches
import tk.glucodata.mod.pumpbt.core.toHex
import java.util.Locale

/**
 * JugglucoNGmod, pump over Bluetooth: the link probe of build 24 - the pump's NOS values, their units, the write that
 * asks a longer signal-loss timeout, whether it was taken, and the journal lines; build 25 - the switches, the early
 * NOS subscription, "drop once" after it, "rescue the pairing" and the long-range PHY. Made-up devices only.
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
    fun terminateIsANewArrayEveryTime() {
        val a = PumpProbeRules.nosTerminate()
        val b = PumpProbeRules.nosTerminate()
        assertNotSame(a, b)
        assertArrayEquals(hex("030000000000000000"), a)
        a[1] = 7
        assertArrayEquals(hex("030000000000000000"), PumpProbeRules.nosTerminate())
        assertEquals(PumpProbeRules.NOS_SIZE, b.size)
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
                "device-1", "encrypted", 21_300, listOf(-71, -73), 1, "fast interval asked at 0.4 s: sent", null, "drop asked at 5.0 s: queued",
            )
            assertTrue(walk, walk.startsWith("probe walk of device-1: encrypted at 21.3 s; signal -71 -73 dBm (every 3 s)"))
            assertTrue(walk, walk.contains("1 reads failed"))
            assertTrue(walk, walk.contains("; fast interval asked at 0.4 s: sent; drop asked at 5.0 s: queued"))
            assertFalse(walk, walk.contains("null"))
            val unread = PumpProbeRules.walkLine("device-1", "30 s without encryption", 30_500, emptyList(), 2, null, "", null)
            assertEquals("probe walk of device-1: 30 s without encryption at 30.5 s; signal not read (2 reads failed)", unread)

            val link = PumpProbeRules.linkLine(
                "device-1", 125_000, 8, PumpConnParams(100, 0, 2000, 0), "NOS asked 20000 ms: taken", PumpProbeSwitches(longTimeout = true),
            )
            assertEquals(
                "link of device-1 ended after 2 min 5 s (status 8, signal lost); signal-loss timeout then: 20000 ms (Android's report); " +
                    "NOS asked 20000 ms: taken; probe switches: timeout on, drop off, early off, rescue off, long range off",
                link,
            )
            val unreported = PumpProbeRules.linkLine("device-1", 59_999, 19, null, null, PumpProbeSwitches(dropOnce = true, earlyClient = true))
            assertEquals(
                "link of device-1 ended after 0 min 59 s (status 19, the pump ended the link); signal-loss timeout then: not reported by Android " +
                    "(3000 ms in the record of 2026-11-28); probe switches: timeout off, drop on, early on, rescue off, long range off",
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

    // MARK: - Build 25

    private fun german(block: () -> Unit) {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            block()
        } finally {
            Locale.setDefault(before)
        }
    }

    /** An early NOS part of a link that connected at 0 ms. */
    private fun early(
        subscribeAt: Long? = 100, status: Int? = null, answerAt: Long? = null, sakeAt: Long? = null,
        walkEndedAt: Long? = null, walkEnding: String? = null,
    ) = EarlyNos("device-1", 0).also {
        it.subscribeAtMs = subscribeAt
        it.subscribeStatus = status
        it.subscribeAnswerAtMs = answerAt
        it.sakeAtMs = sakeAt
        it.walkEndedAtMs = walkEndedAt
        it.walkEnding = walkEnding
    }

    @Test
    fun switchesSayWhatTheyNeed() {
        val off = PumpProbeSwitches()
        assertFalse(off.needsEarlyClient)
        assertFalse(off.watchesWalk)
        val rescue = PumpProbeSwitches(rescue = true)
        assertTrue(rescue.needsEarlyClient)
        assertTrue(rescue.watchesWalk)
        val coded = PumpProbeSwitches(codedPhy = true)
        assertFalse(coded.needsEarlyClient)
        assertTrue(coded.watchesWalk)
        for (s in listOf(PumpProbeSwitches(earlyClient = true), PumpProbeSwitches(dropOnce = true))) {
            assertTrue(s.needsEarlyClient)
            assertTrue(s.watchesWalk)
        }
    }

    @Test
    fun dropOnceOnlyAfterTheSubscription() = german {
        val keep = PumpProbeRules.DropStep.KEEP_ON
        fun step(e: EarlyNos?, client: Boolean = true, port: Boolean = true, since: Long = 5_000) =
            PumpProbeRules.dropStep(e, client, port, since)

        val noEarly = step(null)
        assertEquals(keep, noEarly.first)
        assertTrue(noEarly.second, noEarly.second.contains("NOS port"))
        val noClient = step(early(status = 0, answerAt = 400), client = false)
        assertEquals(keep, noClient.first)
        assertTrue(noClient.second, noClient.second.contains("no early client"))
        assertEquals(keep, step(early(status = 0, answerAt = 400), port = false).first)
        val notAsked = step(early(subscribeAt = null))
        assertEquals(keep, notAsked.first)
        assertTrue(notAsked.second, notAsked.second.contains("not asked"))
        assertEquals(PumpProbeRules.DropStep.WAIT, step(early()).first)
        val unanswered = step(early(), since = 25_001)
        assertEquals(keep, unanswered.first)
        assertTrue(unanswered.second, unanswered.second.contains("unanswered at 25.0 s"))
        val pendingAfterWalk = step(early(walkEndedAt = 6_000, walkEnding = "walk complete (MTU 185)"), since = 6_000)
        assertEquals(keep, pendingAfterWalk.first)
        assertTrue(pendingAfterWalk.second, pendingAfterWalk.second.contains("unanswered at 6.0 s"))
        val notStarted = step(early(status = PumpProbeRules.NOT_STARTED, answerAt = 200))
        assertEquals(keep, notStarted.first)
        assertTrue(notStarted.second, notStarted.second.contains("not started on the phone"))
        val refused = step(early(status = 15, answerAt = 400))
        assertEquals(PumpProbeRules.DropStep.SWITCH_OFF, refused.first)
        assertTrue(refused.second, refused.second.contains("status 15"))
        val late = step(early(status = 0, answerAt = 21_000, sakeAt = 20_800))
        assertEquals(PumpProbeRules.DropStep.SWITCH_OFF, late.first)
        assertTrue(late.second, late.second.contains("only after its SAKE subscription"))
        val walkOver = step(
            early(subscribeAt = 17_000, status = 0, answerAt = 18_500, walkEndedAt = 18_000, walkEnding = "walk complete (MTU 185)"),
        )
        assertEquals(keep, walkOver.first)
        assertTrue(walkOver.second, walkOver.second.contains("walk had ended (walk complete (MTU 185))"))
        // build 25, round 3: only a prompt answer (within 3 s of the request) lets the drop go
        val slow = step(early(subscribeAt = 100, status = 0, answerAt = 3_600))
        assertEquals(keep, slow.first)
        assertTrue(slow.second, slow.second.contains("only after 3.5 s"))
        assertEquals(PumpProbeRules.DropStep.ASK, step(early(subscribeAt = 100, status = 0, answerAt = 3_000)).first)
        assertEquals(PumpProbeRules.DropStep.ASK, step(early(status = 0, answerAt = 400, sakeAt = 21_000)).first)
        val tooLate = step(early(status = 0, answerAt = 400), since = 26_000)
        assertEquals(keep, tooLate.first)
        assertTrue(tooLate.second, tooLate.second.contains("too late (26.0 s)"))
        val asked = early(status = 0, answerAt = 400).also {
            it.terminateAtMs = 24_000
            it.terminateWhy = "rescue"
        }
        val again = step(asked)
        assertEquals(keep, again.first)
        assertTrue(again.second, again.second.contains("(rescue)"))
    }

    @Test
    fun rescueNeedsTheSubscription() {
        assertNull(PumpProbeRules.rescueBlocked(early(status = 0, answerAt = 400), true, true))
        assertEquals("no early client on the pump's link", PumpProbeRules.rescueBlocked(early(status = 0, answerAt = 400), false, true))
        assertEquals("the pump's NOS port was not found", PumpProbeRules.rescueBlocked(early(status = 0, answerAt = 400), true, false))
        assertEquals("the pump's NOS port was not found", PumpProbeRules.rescueBlocked(null, true, true))
        assertEquals("the NOS subscription was not asked", PumpProbeRules.rescueBlocked(early(subscribeAt = null), true, true))
        assertEquals("the NOS subscription is unanswered", PumpProbeRules.rescueBlocked(early(), true, true))
        assertEquals(
            "the NOS subscription was not started on the phone",
            PumpProbeRules.rescueBlocked(early(status = PumpProbeRules.NOT_STARTED, answerAt = 200), true, true),
        )
        assertEquals("the pump refused the NOS subscription (status 5)", PumpProbeRules.rescueBlocked(early(status = 5, answerAt = 400), true, true))
        val asked = early(status = 0, answerAt = 400).also {
            it.terminateAtMs = 5_000
            it.terminateWhy = "drop once"
        }
        assertEquals("the link end was asked already (drop once)", PumpProbeRules.rescueBlocked(asked, true, true))
    }

    @Test
    fun earlyNosLines() = german {
        assertEquals(
            "probe: subscribing to the pump's NOS port during its walk (0.1 s after it connected): queued",
            PumpProbeRules.earlySubscribeLine(120, true),
        )
        val before = PumpProbeRules.earlySubscribedLine(early(subscribeAt = 150, status = 0, answerAt = 400))
        assertTrue(before, before.endsWith("during its walk)"))
        assertTrue(before, before.contains("status 0 after 250 ms (0.4 s after it connected"))
        val after = PumpProbeRules.earlySubscribedLine(early(subscribeAt = 150, status = 0, answerAt = 21_000, sakeAt = 20_800))
        assertTrue(after, after.contains("after its SAKE subscription - Android may have held it until encryption"))
        val afterWalk = PumpProbeRules.earlySubscribedLine(
            early(subscribeAt = 150, status = 0, answerAt = 18_500, walkEndedAt = 18_000, walkEnding = "walk complete (MTU 185)"),
        )
        assertTrue(afterWalk, afterWalk.contains("after its walk ended (walk complete (MTU 185), at 18.0 s), before its SAKE subscription"))

        assertEquals(
            "probe: asking the pump to end the link (NOS 0x03, rescue) 24.0 s after it connected, before its SAKE subscription: queued",
            PumpProbeRules.terminateAskLine("rescue", 24_000, true),
        )
        assertEquals(
            "probe: the pump answered the drop once request with status 0 after 260 ms",
            PumpProbeRules.terminateAnswerLine("drop once", 0, 260),
        )
        assertEquals("probe rescue: the pump is not asked to end the link - x", PumpProbeRules.rescueNotLine("x"))

        assertEquals("early NOS: not subscribed", PumpProbeRules.earlyText(early(subscribeAt = null), 10_000))
        assertEquals("early NOS: subscription unanswered", PumpProbeRules.earlyText(early(), 10_000))
        assertEquals(
            "early NOS: subscription not started on the phone",
            PumpProbeRules.earlyText(early(status = PumpProbeRules.NOT_STARTED, answerAt = 200), 10_000),
        )
        assertTrue(PumpProbeRules.earlyText(early(status = 0, answerAt = 21_000, sakeAt = 20_800), 30_000).endsWith("(after the SAKE subscription)"))
        val rescued = early(status = 0, answerAt = 400).also {
            it.terminateWhy = "rescue"
            it.terminateAtMs = 24_000
            it.terminateQueued = true
            it.terminateStatus = 0
            it.terminateAnswerAtMs = 24_260
        }
        assertEquals(
            "early NOS: subscription status 0 at 0.4 s; rescue asked at 24.0 s, answered status 0 after 260 ms; " +
                "the link ended 0.9 s after the request",
            PumpProbeRules.earlyText(rescued, 24_900),
        )
        val notSent = early(status = 0, answerAt = 400).also {
            it.terminateWhy = "drop once"
            it.terminateAtMs = 5_000
            it.terminateQueued = false
        }
        val text = PumpProbeRules.earlyText(notSent, 6_000)
        assertTrue(text, text.contains("(not sent)") && text.contains("no answer"))
    }

    @Test
    fun phyLines() = german {
        assertEquals("LE 1M", PumpProbeRules.phyName(1))
        assertEquals("LE 2M", PumpProbeRules.phyName(2))
        assertEquals("LE Coded", PumpProbeRules.phyName(3))
        assertEquals("PHY 9", PumpProbeRules.phyName(9))
        assertTrue(PumpProbeRules.phyAskLine(2000, null).endsWith("handed to Android"))
        assertTrue(PumpProbeRules.phyAskLine(2000, "SecurityException").endsWith("not asked (SecurityException)"))
        assertEquals(
            "probe PHY of device-1: now tx LE Coded, rx LE Coded (status 0, server), 2400 ms after it connected",
            PumpProbeRules.phyLine("device-1", 3, 3, 0, 2400, "server", false),
        )
        assertTrue(PumpProbeRules.phyLine("device-1", 1, 1, 0, null, "client", true).contains("reads"))
        assertEquals("the pump took the long-range mode at 2.4 s", PumpProbeRules.phyOutcome(3, 3, 0, 2400))
        assertEquals("PHY at 2.4 s: tx LE 1M, rx LE 1M", PumpProbeRules.phyOutcome(1, 1, 0, 2400))
        assertEquals("PHY change refused at 2.4 s (status 26)", PumpProbeRules.phyOutcome(3, 3, 0x1A, 2400))
        assertEquals("PHY then: tx LE Coded, rx LE Coded (Android's report)", PumpProbeRules.phyThen(3, 3))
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
    fun walkAndLinkLinesCarryBuild25() = german {
        val walk = PumpProbeRules.walkLine(
            "device-1", "encrypted", 21_300, listOf(-71), 0, null, null, null, phy = "the pump took the long-range mode at 2.4 s",
        )
        assertTrue(walk, walk.endsWith("; the pump took the long-range mode at 2.4 s"))
        val link = PumpProbeRules.linkLine(
            "device-1", 60_000, 8, null, null, PumpProbeSwitches(),
            early = "early NOS: not subscribed", phy = "PHY then: tx LE 1M, rx LE 1M (Android's report)",
        )
        assertTrue(link, link.contains("; early NOS: not subscribed; PHY then: tx LE 1M, rx LE 1M (Android's report); probe switches:"))
        val bonded = PumpProbeRules.linkLine("device-1", 60_000, 22, null, null, PumpProbeSwitches(), bond = "bonded")
        assertTrue(bonded, bonded.contains("(status 22, this phone ended the link); bond bonded; signal-loss timeout then: "))
        val unnamed = PumpProbeRules.linkLine("device-1", 60_000, 133, null, null, PumpProbeSwitches())
        assertTrue(unnamed, unnamed.contains("(status 133); signal-loss timeout then: "))
    }

    @Test
    fun pendingEarlyRequests() {
        val e = EarlyNos("device-1", 0)
        assertEquals(0, PumpProbeRules.pendingEarlyOps(e))
        e.subscribeAtMs = 100
        assertEquals(1, PumpProbeRules.pendingEarlyOps(e))
        e.subscribeStatus = 0
        e.subscribeAnswerAtMs = 400
        assertEquals(0, PumpProbeRules.pendingEarlyOps(e))
        e.terminateAtMs = 5_000
        e.terminateQueued = true
        assertEquals(1, PumpProbeRules.pendingEarlyOps(e))
        e.terminateStatus = 0
        assertEquals(0, PumpProbeRules.pendingEarlyOps(e))
    }
}
