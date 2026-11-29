// SPDX-License-Identifier: GPL-3.0-or-later
// JugglucoNGmod, pump over Bluetooth: the link probe of build 24 ("the phone forgets the pump", 2026-11-29).
package tk.glucodata.mod.pumpbt.ble

import java.util.Locale
import kotlin.math.abs

/** The three switches of the link probe in the diagnostics; all off by default (decision of 2026-11-29). */
internal data class PumpProbeSwitches(val longTimeout: Boolean = false, val dropOnce: Boolean = false, val earlyClient: Boolean = false)

/** Which probe switch the window turns. */
internal enum class PumpProbe { LONG_TIMEOUT, DROP_ONCE, EARLY_CLIENT }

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
        priority: String?, fast: String?, drop: String?,
    ): String {
        val failed = if (rssiFailed > 0) " ($rssiFailed reads failed)" else ""
        val signal = if (rssi.isEmpty()) "signal not read$failed"
        else "signal ${rssi.joinToString(" ")} dBm (every ${RSSI_EVERY_MS / 1000} s)$failed"
        val extra = listOfNotNull(priority, fast, drop).filter { it.isNotEmpty() }
        return (listOf("probe walk of $device: $ending at ${s1(endMs)} s; $signal") + extra).joinToString("; ")
    }

    /** [switches] - the probe's switches when the link ended (the journal is cut at 2 MB: their own lines may be gone). */
    fun linkLine(device: String, lastedMs: Long, status: Int, params: PumpConnParams?, nos: String?, switches: PumpProbeSwitches): String =
        "link of $device ended after ${lastedMs / 60_000} min ${(lastedMs / 1000) % 60} s (status $status); signal-loss timeout then: " +
            (if (params != null) "${params.timeoutMs} ms (Android's report)" else "not reported by Android (3000 ms in the record of 2026-11-28)") +
            (if (nos != null) "; $nos" else "") + "; " + switchesText(switches)

    fun switchesText(s: PumpProbeSwitches): String {
        fun on(b: Boolean) = if (b) "on" else "off"
        return "probe switches: timeout ${on(s.longTimeout)}, drop ${on(s.dropOnce)}, early ${on(s.earlyClient)}"
    }
}
