// SPDX-License-Identifier: GPL-3.0-or-later
// JugglucoNGmod, pump over Bluetooth: the link probe of builds 24-26 ("the phone forgets the pump", 2026-11-29): the
// long signal-loss timeout asked after every handshake (always since build 26); the early client for the signal level
// during the walk, off by default.
package tk.glucodata.mod.pumpbt.ble

import java.util.Locale
import kotlin.math.abs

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
 * The link probe's rules and journal lines (no Android - tested on the JVM). After every handshake the probe reads the
 * pump's NOS port and asks it for a longer signal-loss timeout (always since build 26); with its switch on, the early
 * client reads the signal level during the pump's walk. What the pump does is written to the journal.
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

    /** The early client reads the signal level this often during the walk. */
    const val RSSI_EVERY_MS = 3_000L

    /** A walk longer than this ends without encryption (Android removes the bond at 30 s). */
    const val WALK_LIMIT_MS = 30_500L

    /** After a NOS write the port is read back this much later (the pump may change the link in between). */
    const val NOS_READ_BACK_MS = 4_000L

    private const val OP_ACTIVE = 0x00
    private const val OP_OBSERVATION = 0x01
    private const val OP_TRANSITION = 0x02
    private const val OP_MTU = 0x04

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

    /** The probe's subscription after the handshake waits this long for its answer (build 25). */
    const val NOS_SUBSCRIBE_TIMEOUT_MS = 10_000L

    /**
     * Build 26: the NOS probe ends at the latest this long after it started - a read or write Android never answers must
     * not leave a fast interval on the link (the whole probe takes about 10 s, its subscription waits 10 s at most).
     */
    const val NOS_DEADLINE_MS = 60_000L

    /** What the NOS probe ended with when its deadline passed while [step]; [asked] - the timeouts asked so far. */
    fun nosNoAnswerOutcome(asked: List<Int>, step: String): String =
        (if (asked.isEmpty()) "NOS" else "NOS asked ${asked.joinToString(" and ")} ms") +
            ": no answer within ${NOS_DEADLINE_MS / 1000} s ($step)"

    /** What a link's end status means, where known (Bluetooth disconnect reasons). */
    fun endName(status: Int): String? = when (status) {
        8 -> "signal lost"
        19 -> "the pump ended the link"
        22 -> "this phone ended the link"
        else -> null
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
        device: String, ending: String, endMs: Long, rssi: List<Int>, rssiFailed: Int, priority: String?, fast: String?,
    ): String {
        val failed = if (rssiFailed > 0) " ($rssiFailed reads failed)" else ""
        val signal = if (rssi.isEmpty()) "signal not read$failed"
        else "signal ${rssi.joinToString(" ")} dBm (every ${RSSI_EVERY_MS / 1000} s)$failed"
        val extra = listOfNotNull(priority, fast).filter { it.isNotEmpty() }
        return (listOf("probe walk of $device: $ending at ${s1(endMs)} s; $signal") + extra).joinToString("; ")
    }

    /**
     * [earlyClient] - the probe's switch when the link ended (the journal is cut at 2 MB: its own lines may be gone);
     * [bond] - the bond state Android reported at the end (build 25).
     */
    fun linkLine(
        device: String, lastedMs: Long, status: Int, params: PumpConnParams?, nos: String?, earlyClient: Boolean,
        bond: String? = null,
    ): String =
        "link of $device ended after ${lastedMs / 60_000} min ${(lastedMs / 1000) % 60} s (status $status" +
            (endName(status)?.let { ", $it" } ?: "") + ")" + (if (bond != null) "; bond $bond" else "") +
            "; signal-loss timeout then: " +
            (if (params != null) "${params.timeoutMs} ms (Android's report)" else "not reported by Android (3000 ms in the record of 2026-11-28)") +
            (if (nos != null) "; $nos" else "") + "; " + switchesText(earlyClient)

    /** The probe's switches for the journal; the long timeout is asked always since build 26 ("timeout" - the journal is counted by it). */
    fun switchesText(earlyClient: Boolean): String =
        "probe switches: timeout always, early " + if (earlyClient) "on" else "off"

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
}
