// SPDX-License-Identifier: GPL-3.0-or-later
// JugglucoNGmod, pump over Bluetooth: the link probe of build 24 ("the phone forgets the pump", 2026-11-29) and its
// second round, build 25: the NOS port's notifications before a write, "rescue the pairing", the long-range PHY.
package tk.glucodata.mod.pumpbt.ble

import java.util.Locale
import kotlin.math.abs

/** The switches of the link probe in the diagnostics; all off by default (decisions of 2026-11-29). */
internal data class PumpProbeSwitches(
    val longTimeout: Boolean = false,
    val dropOnce: Boolean = false,
    val earlyClient: Boolean = false,
    /** Build 25: no encryption 24 s after the paired pump connected - the pump is asked to end the link (NOS terminate). */
    val rescue: Boolean = false,
    /** Build 25: the long-range PHY (LE Coded) asked at every return of the pump. */
    val codedPhy: Boolean = false,
) {
    /** Our GATT client joins the pump's link during its walk. */
    val needsEarlyClient: Boolean get() = earlyClient || dropOnce || rescue

    /** The pump's walk is watched (a line at its end). */
    val watchesWalk: Boolean get() = needsEarlyClient || codedPhy
}

/** Which probe switch the window turns. */
internal enum class PumpProbe { LONG_TIMEOUT, DROP_ONCE, EARLY_CLIENT, RESCUE, CODED_PHY }

/**
 * Build 25: the early client's NOS part on one link of the returning pump - the subscription to the port's
 * notifications (in build 24 the pump answered NOS writes with 253, "notifications not configured"), then at most one
 * "end the link" request: "drop once" or "rescue". Times are elapsedRealtime; main thread.
 */
internal class EarlyNos(val address: String, val connectedAtMs: Long) {
    /** When the subscription was queued; null - not asked. */
    var subscribeAtMs: Long? = null

    /** The pump's answer to the subscription; null - none yet. */
    var subscribeStatus: Int? = null
    var subscribeAnswerAtMs: Long? = null

    /** When the pump subscribed to SAKE on this link (about 0.25 s after encryption); null - not yet. */
    var sakeAtMs: Long? = null

    /** When the pump's walk ended (its MTU, encryption, SAKE, a drop, a limit) and how; null - still under way. */
    var walkEndedAtMs: Long? = null
    var walkEnding: String? = null

    /** "Drop once" is due and waits for the subscription's answer. */
    var dropWaiting = false

    /** The one "end the link" request of this link: "drop once" or "rescue"; null - none. */
    var terminateWhy: String? = null
    var terminateAtMs: Long? = null
    var terminateQueued = false
    var terminateStatus: Int? = null
    var terminateAnswerAtMs: Long? = null

    /** The subscription waits for its answer. */
    val subscribePending: Boolean get() = subscribeAtMs != null && subscribeStatus == null

    /** The subscription was answered only after the pump subscribed to SAKE - after encryption. */
    val answeredAfterEncryption: Boolean
        get() {
            val sake = sakeAtMs ?: return false
            val answer = subscribeAnswerAtMs ?: return false
            return sake <= answer
        }
}

/** Link parameters as Android reports them: interval in 1.25 ms, latency in connection events, timeout in 10 ms. */
internal data class PumpConnParams(val interval: Int, val latency: Int, val timeout: Int, val status: Int) {
    val intervalMs: Double get() = interval * 1.25
    val timeoutMs: Int get() = timeout * 10
}

/** A value of the pump's NOS port: opcode and four 16-bit fields (OpenMinimed nos-service.md). */
internal data class NosValue(val opcode: Int, val minInterval: Int, val maxInterval: Int, val latency: Int, val timeout: Int)

/** Units of the NOS fields - not documented ("???"); told apart by the link's known parameters. */
internal enum class NosUnits(private val intervalMicros: Int, private val timeoutMillis: Int) {
    BLUETOOTH(1250, 10),      // Bluetooth's own: interval 1.25 ms, timeout 10 ms
    MILLISECONDS(1000, 1);

    fun intervalMs(v: Int): Double = v * intervalMicros / 1000.0
    fun timeoutMs(v: Int): Int = v * timeoutMillis
    fun interval(ms: Double): Int = Math.round(ms * 1000.0 / intervalMicros).toInt()
    fun timeout(ms: Int): Int = ms / timeoutMillis
}

/**
 * The link probe's rules and journal lines (no Android - tested on the JVM). The probe only reads the pump's NOS port,
 * asks it for a longer signal-loss timeout and, once, asks it to end the link before encryption; what the pump does is
 * written to the journal.
 */
internal object PumpProbeRules {
    /** The pump's link on 2026-11-28 (radio capture): interval 125 ms, latency 0, signal-loss timeout 3000 ms. */
    val DEFAULT_PARAMS = PumpConnParams(100, 0, 300, 0)

    /** Signal-loss timeouts asked of the pump one after the other (the person's "10-20 s"). */
    val NOS_TIMEOUTS_MS = listOf(20_000, 10_000)

    /** A NOS value: opcode and four 16-bit fields. */
    const val NOS_SIZE = 9

    /** SeqCrypt adds a sequence byte and a 2-byte MAC to the ciphertext. */
    const val SAKE_OVERHEAD = 3

    /** "Drop once": NOS terminate this long after the pump connected (before encryption, well before Android's 30 s). */
    const val DROP_AT_MS = 5_000L

    /** The early client reads the signal level this often during the walk. */
    const val RSSI_EVERY_MS = 3_000L

    /** A walk longer than this ends without encryption (Android removes the bond at 30 s). */
    const val WALK_LIMIT_MS = 30_500L

    /** After a NOS write the port is read back this much later (the pump may change the link in between). */
    const val NOS_READ_BACK_MS = 4_000L

    /** After this the drop is not asked any more: too close to Android's 30 s. */
    const val DROP_LATEST_MS = 25_000L

    private const val OP_ACTIVE = 0x00
    private const val OP_OBSERVATION = 0x01
    private const val OP_TRANSITION = 0x02
    private const val OP_TERMINATE = 0x03
    private const val OP_MTU = 0x04

    /** NOS "terminate connection": opcode 0x03 and eight zero bytes; a new array every time. */
    fun nosTerminate(): ByteArray = ByteArray(NOS_SIZE).also { it[0] = OP_TERMINATE.toByte() }

    /** A NOS value read from the pump: exactly [NOS_SIZE] bytes, a known opcode, 16-bit fields little-endian. */
    fun parseNos(b: ByteArray): NosValue? {
        if (b.size != NOS_SIZE) return null
        val op = b[0].toInt() and 0xFF
        if (op !in setOf(OP_ACTIVE, OP_OBSERVATION, OP_TRANSITION, OP_MTU)) return null
        fun u16(i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
        return NosValue(op, u16(1), u16(3), u16(5), u16(7))
    }

    /**
     * The units of [v], found by comparing it with the link's parameters - first [actual] when Android reported them
     * (status 0), then [DEFAULT_PARAMS] (the port may still hold the link's usual set while a fast interval runs): the
     * first units in which the largest interval and the timeout are those parameters. null - a value that is no link
     * parameter set, or no units fit.
     */
    fun units(v: NosValue, actual: PumpConnParams?): NosUnits? {
        if (v.opcode !in OP_ACTIVE..OP_TRANSITION || v.minInterval > v.maxInterval) return null
        for (a in listOfNotNull(actual?.takeIf { it.status == 0 }, DEFAULT_PARAMS)) {
            NosUnits.entries.firstOrNull {
                abs(it.intervalMs(v.maxInterval) - a.intervalMs) < 1.3 && it.timeoutMs(v.timeout) == a.timeoutMs
            }?.let { return it }
        }
        return null
    }

    /** Bluetooth's rule for a signal-loss timeout: at most 32 s and longer than (1 + latency) × the largest interval × 2. */
    fun timeoutValid(timeoutMs: Int, maxIntervalMs: Double, latency: Int): Boolean =
        timeoutMs <= 32_000 && timeoutMs > (1 + latency) * maxIntervalMs * 2

    /**
     * The NOS "observation mode" write that asks for [timeoutMs]: the intervals and latency as read, except a fast
     * interval taken on this link (under 100 ms - it drains the pump's battery), which is asked back as 125 ms.
     * null - the result would not be a valid Bluetooth link or a field does not fit 16 bits.
     */
    fun observation(read: NosValue, units: NosUnits, timeoutMs: Int): ByteArray? {
        var min = read.minInterval
        var max = read.maxInterval
        if (units.intervalMs(read.maxInterval) < 100.0) {
            min = units.interval(125.0)
            max = min
        }
        val timeout = units.timeout(timeoutMs)
        if (!timeoutValid(units.timeoutMs(timeout), units.intervalMs(max), read.latency)) return null
        val fields = listOf(min, max, read.latency, timeout)
        if (fields.any { it !in 0..0xFFFF }) return null
        val out = ByteArray(NOS_SIZE)
        out[0] = OP_OBSERVATION.toByte()
        for ((i, f) in fields.withIndex()) {
            out[1 + 2 * i] = (f and 0xFF).toByte()
            out[2 + 2 * i] = ((f shr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Whether the pump took the asked timeout: Android's report of the link after the write decides when there is one
     * (status 0), else the port read back; null - neither tells.
     */
    fun applied(askedMs: Int, update: PumpConnParams?, readBack: NosValue?, units: NosUnits?): Boolean? =
        when (verdict(askedMs, update, readBack, units)) {
            NosVerdict.TAKEN_ANDROID, NosVerdict.TAKEN_PORT -> true
            NosVerdict.NOT_TAKEN -> false
            NosVerdict.CANNOT_TELL -> null
        }

    /** What decided [applied], with its words for the journal. */
    enum class NosVerdict(val text: String) {
        /** Android reported the link with the asked timeout (status 0). */
        TAKEN_ANDROID("taken (Android reported the new timeout)"),

        /** Only the pump's port read back holds the asked timeout. */
        TAKEN_PORT("the pump's port says taken, Android reported no change"),

        /** Android's report, or else the port, holds another timeout. */
        NOT_TAKEN("not taken"),

        /** Neither Android's report nor the port tells. */
        CANNOT_TELL("cannot tell"),
    }

    /** Whether the pump took the asked timeout and which source decided it (see [applied]). */
    fun verdict(askedMs: Int, update: PumpConnParams?, readBack: NosValue?, units: NosUnits?): NosVerdict = when {
        update != null && update.status == 0 ->
            if (update.timeoutMs == askedMs) NosVerdict.TAKEN_ANDROID else NosVerdict.NOT_TAKEN
        readBack != null && units != null ->
            if (units.timeoutMs(readBack.timeout) == askedMs) NosVerdict.TAKEN_PORT else NosVerdict.NOT_TAKEN
        else -> NosVerdict.CANNOT_TELL
    }

    /** NOS write statuses that mean "never": write not permitted, authentication, authorization, encryption. */
    val NOS_REFUSED_FOR_GOOD = setOf(3, 5, 8, 15)

    /** After a refused NOS write the next timeout is asked unless the refusal was for good. */
    fun askNextAfterRefusal(status: Int, targetsLeft: Boolean): Boolean = targetsLeft && status !in NOS_REFUSED_FOR_GOOD

    /** The walk does not end at an MTU exchange earlier than this after the connection (it comes at its end, about 20 s). */
    const val WALK_MTU_MIN_MS = 10_000L

    // MARK: - Build 25: the early NOS subscription, "drop once" after it, "rescue the pairing"

    /** What "drop once" does now (build 25: only once the pump took the NOS subscription). */
    enum class DropStep { ASK, WAIT, KEEP_ON, SWITCH_OFF }

    /** The NOS subscription could not be started on the phone (no CCCD in Android's copy of the pump's services, or the GATT queue dropped it). */
    const val NOT_STARTED = -1

    /** "Drop once" goes only when the pump answered the NOS subscription within this time: a later answer may have come after encryption. */
    const val SUBSCRIBE_PROMPT_MS = 3_000L

    /** The probe's subscription after the handshake waits this long for its answer. */
    const val NOS_SUBSCRIBE_TIMEOUT_MS = 10_000L

    /** Early NOS requests that Android still holds unanswered: the subscription, the "end the link" request. */
    fun pendingEarlyOps(e: EarlyNos): Int =
        (if (e.subscribePending) 1 else 0) + (if (e.terminateQueued && e.terminateStatus == null) 1 else 0)

    /** What a link's end status means, where known (Bluetooth disconnect reasons). */
    fun endName(status: Int): String? = when (status) {
        8 -> "signal lost"
        19 -> "the pump ended the link"
        22 -> "this phone ended the link"
        else -> null
    }

    /**
     * "Drop once" [sinceMs] after the pump connected: asked when the pump took the NOS subscription before encryption and
     * promptly ([SUBSCRIBE_PROMPT_MS]), while its walk is still under way; waits while the subscription is unanswered (during the walk, up to
     * [DROP_LATEST_MS]); the switch goes off when the answer is known without the request (the subscription refused, or
     * answered only after the SAKE subscription); it stays on when nothing could be tried (no early client, no NOS port,
     * not started, no answer, the walk over, too late). The text says why, for the journal.
     */
    fun dropStep(e: EarlyNos?, clientOnLink: Boolean, nosPortKnown: Boolean, sinceMs: Long): Pair<DropStep, String> {
        val asked = e?.terminateAtMs
        return when {
            asked != null -> DropStep.KEEP_ON to "the link end was asked already (${e?.terminateWhy})"
            !clientOnLink -> DropStep.KEEP_ON to "no early client on the pump's link"
            e == null || !nosPortKnown -> DropStep.KEEP_ON to "the pump's NOS port was not found"
            e.subscribeAtMs == null -> DropStep.KEEP_ON to "the NOS subscription was not asked"
            e.subscribeStatus == NOT_STARTED -> DropStep.KEEP_ON to "the NOS subscription was not started on the phone"
            e.subscribeStatus == null ->
                if (e.subscribePending && e.walkEndedAtMs == null && sinceMs <= DROP_LATEST_MS) {
                    DropStep.WAIT to "waiting for the NOS subscription's answer"
                } else {
                    DropStep.KEEP_ON to "the NOS subscription is unanswered at ${s1(sinceMs)} s"
                }
            e.subscribeStatus != 0 -> DropStep.SWITCH_OFF to "the pump refused the NOS subscription (status ${e.subscribeStatus})"
            e.answeredAfterEncryption -> DropStep.SWITCH_OFF to "the pump answered the NOS subscription only after its SAKE subscription"
            (e.subscribeAnswerAtMs ?: 0L) - (e.subscribeAtMs ?: 0L) > SUBSCRIBE_PROMPT_MS -> DropStep.KEEP_ON to
                "the pump answered the NOS subscription only after ${s1((e.subscribeAnswerAtMs ?: 0L) - (e.subscribeAtMs ?: 0L))} s - it may have come after encryption"
            e.walkEndedAtMs != null -> DropStep.KEEP_ON to
                "the pump's walk had ended (${e.walkEnding}) before the subscription's answer - a drop now could come after encryption"
            sinceMs > DROP_LATEST_MS -> DropStep.KEEP_ON to "too late (${s1(sinceMs)} s)"
            else -> DropStep.ASK to "the pump took the NOS subscription"
        }
    }

    /**
     * Why "rescue the pairing" cannot ask the pump to end the link at the 24 s check (build 25); null - it can: our early
     * client is on the pump's link and the pump took the NOS subscription.
     */
    fun rescueBlocked(e: EarlyNos?, clientOnLink: Boolean, nosPortKnown: Boolean): String? {
        val asked = e?.terminateAtMs
        return when {
            asked != null -> "the link end was asked already (${e?.terminateWhy})"
            !clientOnLink -> "no early client on the pump's link"
            e == null || !nosPortKnown -> "the pump's NOS port was not found"
            e.subscribeAtMs == null -> "the NOS subscription was not asked"
            e.subscribeStatus == NOT_STARTED -> "the NOS subscription was not started on the phone"
            e.subscribeStatus == null -> "the NOS subscription is unanswered"
            e.subscribeStatus != 0 -> "the pump refused the NOS subscription (status ${e.subscribeStatus})"
            else -> null
        }
    }

    // MARK: - Build 25: the long-range PHY

    /** The long-range PHY is asked this long after the pump connected (Android reads the pump's features first). */
    const val PHY_ASK_AT_MS = 2_000L

    /** Android's value of the long-range PHY in the PHY callbacks (BluetoothDevice.PHY_LE_CODED). */
    const val PHY_CODED = 3

    /** Android's PHY values in the PHY callbacks (BluetoothDevice.PHY_LE_1M / PHY_LE_2M / PHY_LE_CODED). */
    fun phyName(phy: Int): String = when (phy) {
        1 -> "LE 1M"
        2 -> "LE 2M"
        PHY_CODED -> "LE Coded"
        else -> "PHY $phy"
    }

    // MARK: - Journal lines

    /** Milliseconds with two decimals and a point ("125.00"). */
    fun ms2(v: Double): String = String.format(Locale.ROOT, "%.2f", v)

    /** Seconds with one decimal and a point ("5.0"). */
    fun s1(ms: Long): String = String.format(Locale.ROOT, "%.1f", ms / 1000.0)

    private fun opName(op: Int): String = when (op) {
        OP_ACTIVE -> "active"
        OP_OBSERVATION -> "observation"
        OP_TRANSITION -> "transition"
        OP_MTU -> "MTU"
        else -> "opcode 0x%02x".format(op)
    }

    private fun unitsName(u: NosUnits): String = when (u) {
        NosUnits.BLUETOOTH -> "bluetooth units"
        NosUnits.MILLISECONDS -> "milliseconds"
    }

    private fun raw(v: NosValue): String = "${v.minInterval}/${v.maxInterval}/${v.latency}/${v.timeout}"

    private fun inMs(v: NosValue, u: NosUnits): String =
        "interval ${ms2(u.intervalMs(v.minInterval))}-${ms2(u.intervalMs(v.maxInterval))} ms, latency ${v.latency}, " +
            "signal-loss timeout ${u.timeoutMs(v.timeout)} ms (${unitsName(u)})"

    private fun params(p: PumpConnParams): String =
        "interval ${ms2(p.intervalMs)} ms, latency ${p.latency}, signal-loss timeout ${p.timeoutMs} ms"

    fun connLine(device: String, p: PumpConnParams, afterMs: Long?, side: String): String =
        "link parameters of $device: ${params(p)} (status ${p.status}, $side)" +
            (if (afterMs != null) ", $afterMs ms after it connected" else "")

    fun priorityLine(sent: Boolean, afterMs: Long): String =
        "probe: fast interval asked of the pump (requestConnectionPriority HIGH) $afterMs ms after it connected: " +
            if (sent) "Android sent it" else "Android refused to send it"

    /** [rawHex] - the bytes as they came (radio-link parameters, no secret; their format is not confirmed by the documentation). */
    fun nosReadLine(v: NosValue, encrypted: Boolean, units: NosUnits?, rawHex: String): String =
        "probe NOS: the pump's port reads ${opName(v.opcode)} ${raw(v)} (${if (encrypted) "SAKE-encrypted" else "plain"}, raw $rawHex); " +
            if (units != null) inMs(v, units) else "units unknown (not 125 ms and 3000 ms of the link): nothing asked"

    fun nosAskLine(askedMs: Int, bytesHex: String, encrypted: Boolean): String =
        "probe NOS: asking the pump for a signal-loss timeout of $askedMs ms: $bytesHex (${if (encrypted) "SAKE-encrypted" else "plain"})"

    fun nosWrittenLine(status: Int, afterMs: Long): String =
        "probe NOS: the pump answered the write with status $status after $afterMs ms"

    fun nosAfterLine(
        askedMs: Int, update: PumpConnParams?, readBack: NosValue?, units: NosUnits?, verdict: NosVerdict, rawHex: String?,
    ): String {
        val report = update?.let { "${params(it)}, status ${it.status}" } ?: "none"
        val port = readBack?.let { v -> "${opName(v.opcode)} ${raw(v)}" + (units?.let { u -> " = ${inMs(v, u)}" } ?: "") } ?: "not read"
        return "probe NOS: asked $askedMs ms - ${verdict.text} (Android's report: $report; the pump's port now: $port" +
            (if (rawHex != null) ", raw $rawHex" else "") + ")"
    }

    fun walkLine(
        device: String, ending: String, endMs: Long, rssi: List<Int>, rssiFailed: Int,
        priority: String?, fast: String?, drop: String?, phy: String? = null,
    ): String {
        val failed = if (rssiFailed > 0) " ($rssiFailed reads failed)" else ""
        val signal = if (rssi.isEmpty()) "signal not read$failed"
        else "signal ${rssi.joinToString(" ")} dBm (every ${RSSI_EVERY_MS / 1000} s)$failed"
        val extra = listOfNotNull(priority, fast, drop, phy).filter { it.isNotEmpty() }
        return (listOf("probe walk of $device: $ending at ${s1(endMs)} s; $signal") + extra).joinToString("; ")
    }

    /**
     * [switches] - the probe's switches when the link ended (the journal is cut at 2 MB: their own lines may be gone);
     * [early] - [earlyText] of the link, [phy] - its last PHY report, [bond] - the bond state Android reported at the end
     * (build 25).
     */
    fun linkLine(
        device: String, lastedMs: Long, status: Int, params: PumpConnParams?, nos: String?, switches: PumpProbeSwitches,
        early: String? = null, phy: String? = null, bond: String? = null,
    ): String =
        "link of $device ended after ${lastedMs / 60_000} min ${(lastedMs / 1000) % 60} s (status $status" +
            (endName(status)?.let { ", $it" } ?: "") + ")" + (if (bond != null) "; bond $bond" else "") +
            "; signal-loss timeout then: " +
            (if (params != null) "${params.timeoutMs} ms (Android's report)" else "not reported by Android (3000 ms in the record of 2026-11-28)") +
            (if (nos != null) "; $nos" else "") + (if (early != null) "; $early" else "") + (if (phy != null) "; $phy" else "") +
            "; " + switchesText(switches)

    fun switchesText(s: PumpProbeSwitches): String {
        fun on(b: Boolean) = if (b) "on" else "off"
        return "probe switches: timeout ${on(s.longTimeout)}, drop ${on(s.dropOnce)}, early ${on(s.earlyClient)}, " +
            "rescue ${on(s.rescue)}, long range ${on(s.codedPhy)}"
    }

    // MARK: - Journal lines of build 25

    fun nosSubscribeLine(): String =
        "probe NOS: subscribing to the port's notifications before the write (without them the pump answered 253 in build 24)"

    fun nosSubscribedLine(status: Int, afterMs: Long): String =
        "probe NOS: the subscription was answered with status $status after $afterMs ms"

    /** A notification of the NOS port; [v] null - not understood. */
    fun nosNotifiedLine(v: NosValue?, encrypted: Boolean, units: NosUnits?, rawHex: String, size: Int): String =
        if (v == null) "probe NOS: the pump's port notified $size bytes not understood (raw $rawHex)"
        else "probe NOS: the pump's port notified ${opName(v.opcode)} ${raw(v)} (${if (encrypted) "SAKE-encrypted" else "plain"}, raw $rawHex)" +
            (units?.let { " = ${inMs(v, it)}" } ?: "")

    fun earlySubscribeLine(afterMs: Long, queued: Boolean): String =
        "probe: subscribing to the pump's NOS port during its walk (${s1(afterMs)} s after it connected): " + if (queued) "queued" else "not queued"

    fun earlySubscribedLine(e: EarlyNos): String {
        val asked = e.subscribeAtMs ?: e.connectedAtMs
        val answer = e.subscribeAnswerAtMs ?: asked
        return "probe: the pump answered the NOS subscription with status ${e.subscribeStatus} after ${answer - asked} ms " +
            "(${s1(answer - e.connectedAtMs)} s after it connected, " +
            when {
                e.answeredAfterEncryption -> "after its SAKE subscription - Android may have held it until encryption"
                e.walkEndedAtMs != null -> "after its walk ended (${e.walkEnding}, at ${s1((e.walkEndedAtMs ?: 0) - e.connectedAtMs)} s), before its SAKE subscription"
                else -> "during its walk"
            } + ")"
    }

    fun terminateAskLine(why: String, afterMs: Long, queued: Boolean): String =
        "probe: asking the pump to end the link (NOS 0x03, $why) ${s1(afterMs)} s after it connected, before its SAKE subscription: " +
            if (queued) "queued" else "not sent"

    fun terminateAnswerLine(why: String, status: Int, afterMs: Long): String =
        "probe: the pump answered the $why request with status $status after $afterMs ms"

    fun rescueNotLine(why: String): String =
        "probe rescue: the pump is not asked to end the link - $why"

    /** The early client's NOS part of one link, for the link's last line; [endedAtMs] - when the link ended. */
    fun earlyText(e: EarlyNos, endedAtMs: Long): String {
        val sub = when {
            e.subscribeAtMs == null -> "not subscribed"
            e.subscribeStatus == null -> "subscription unanswered"
            e.subscribeStatus == NOT_STARTED -> "subscription not started on the phone"
            else -> "subscription status ${e.subscribeStatus} at ${s1((e.subscribeAnswerAtMs ?: e.connectedAtMs) - e.connectedAtMs)} s" +
                if (e.answeredAfterEncryption) " (after the SAKE subscription)" else ""
        }
        val at = e.terminateAtMs ?: return "early NOS: $sub"
        val answer = e.terminateStatus?.let { "answered status $it after ${(e.terminateAnswerAtMs ?: at) - at} ms" } ?: "no answer"
        return "early NOS: $sub; ${e.terminateWhy} asked at ${s1(at - e.connectedAtMs)} s" + (if (e.terminateQueued) "" else " (not sent)") +
            ", $answer; the link ended ${s1(endedAtMs - at)} s after the request"
    }

    /** [error] - why Android did not take the request; null - it did. */
    fun phyAskLine(afterMs: Long, error: String?): String =
        "probe PHY: long-range mode (LE Coded, S8) asked for the link with the pump $afterMs ms after it connected: " +
            if (error == null) "handed to Android" else "not asked ($error)"

    fun phyLine(device: String, tx: Int, rx: Int, status: Int, afterMs: Long?, side: String, read: Boolean): String =
        "probe PHY of $device: " + (if (read) "reads" else "now") + " tx ${phyName(tx)}, rx ${phyName(rx)} (status $status, $side)" +
            (if (afterMs != null) ", $afterMs ms after it connected" else "")

    /** One PHY change Android reported during the walk, for the walk's line. */
    fun phyOutcome(tx: Int, rx: Int, status: Int, afterMs: Long): String = when {
        status != 0 -> "PHY change refused at ${s1(afterMs)} s (status $status)"
        tx == PHY_CODED && rx == PHY_CODED -> "the pump took the long-range mode at ${s1(afterMs)} s"
        else -> "PHY at ${s1(afterMs)} s: tx ${phyName(tx)}, rx ${phyName(rx)}"
    }

    /** The link's PHY for its last line: the last report Android gave with status 0. */
    fun phyThen(tx: Int, rx: Int): String = "PHY then: tx ${phyName(tx)}, rx ${phyName(rx)} (Android's report)"
}
