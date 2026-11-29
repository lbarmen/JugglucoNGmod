// SPDX-License-Identifier: GPL-3.0-or-later
// Based on iPump-mini (https://github.com/sgitaize/iPump-mini, commit 29aa932),
// core/MiniMedKitKotlin/src/main/kotlin/de/sgitaize/minimedkit/ReadOnlyPolicy.kt, by Simon Gutjahr.
// Modified for JugglucoNGmod: package name; English reasons; CGM RACP and CGM subscriptions removed (the trial does
// not read the Medtronic sensor); IDD Features readable; DevModeGuard removed; the pump's NOS port readable and
// subscribable (build 25) and two exact NOS writes allowed - link parameters and "terminate connection" (link probe,
// builds 24-25).
//
// Read only. Every GATT write towards the pump has to pass this policy. It is an allowlist:
// anything that is not listed here explicitly is blocked. Writes are checked on the
// plaintext, i.e. before SAKE encryption. Characteristic reads and enabling
// notifications/indications do not change the pump state and are handled by their own lists.
// If in doubt whether a message writes, it is forbidden.
package tk.glucodata.mod.pumpbt.core

/** A write the app wants to send to the pump, in plaintext (before encryption). */
class WriteRequest(service: String, characteristic: String, val plaintext: ByteArray) {
    val service: String = PumpUuid.normalize(service)
    val characteristic: String = PumpUuid.normalize(characteristic)
}

/** Result of the policy check: allowed, or blocked with a reason for the log. */
sealed class PolicyDecision {
    data class Allowed(val reason: String) : PolicyDecision()
    data class Blocked(val reason: String) : PolicyDecision()

    val isAllowed: Boolean get() = this is Allowed
}

/**
 * The app only reads. Every write to the pump must pass [check]; only report/read requests on the allowlist are
 * allowed, everything else is blocked.
 */
object ReadOnlyPolicy {
    /**
     * Characteristics we may subscribe to (CCCD write). Subscribing only asks the pump to
     * report values and does not change therapy or settings.
     */
    val subscribable: Set<String> = setOf(
        PumpUuid.RECORD_ACCESS_CP,
        PumpUuid.IDD_STATUS_READER_CP, PumpUuid.IDD_STATUS_CHANGED,
        PumpUuid.GST_BATTERY_LEVEL, PumpUuid.BATTERY_LEVEL, PumpUuid.IDD_HISTORY_DATA,
        // the pump's NOS port (link probe, build 25): its answers come as notifications - without them the pump refuses writes (253)
        PumpUuid.NOS_PORT,
    ).map(PumpUuid::normalize).toSet()

    /** Characteristics we may read. */
    val readable: Set<String> = setOf(
        PumpUuid.IDD_STATUS, PumpUuid.IDD_STATUS_CHANGED, PumpUuid.IDD_FEATURES, PumpUuid.CGM_SESSION_START_TIME,
        PumpUuid.CGM_SESSION_RUN_TIME, PumpUuid.CGM_FEATURE, PumpUuid.SERIAL_NUMBER,
        PumpUuid.FIRMWARE_REVISION, PumpUuid.MODEL_NUMBER, PumpUuid.BATTERY_LEVEL,
        PumpUuid.GST_BATTERY_LEVEL, PumpUuid.SENSOR_EXPIRATION, PumpUuid.NOS_PORT,
    ).map(PumpUuid::normalize).toSet()

    private val iddService = PumpUuid.normalize(PumpUuid.IDD_SERVICE)
    private val racp = PumpUuid.normalize(PumpUuid.RECORD_ACCESS_CP)
    private val srcp = PumpUuid.normalize(PumpUuid.IDD_STATUS_READER_CP)
    private val nosService = PumpUuid.normalize(PumpUuid.NOS_SERVICE)
    private val nosPort = PumpUuid.normalize(PumpUuid.NOS_PORT)

    /** NOS write: opcode and four 16-bit fields (OpenMinimed nos-service.md). */
    private const val NOS_SIZE = 9

    /**
     * The pump's NOS port (link probe, build 24). These writes change the radio link only - never therapy, settings or
     * history: "Observation Mode" (0x01) with link parameters a Bluetooth link can have (intervals from 6 up to 4000,
     * the smaller first, latency at most 10, a timeout from 10 up to 32000 - limits that hold in Bluetooth units and in
     * milliseconds alike), and "Terminate Connection" (0x03) with all other
     * fields zero - the pump ends the link and comes back as after a signal loss. Active Mode (0x00), Get Effective MTU
     * (0x04), other lengths and anything else stay blocked.
     */
    private fun checkNos(p: ByteArray): PolicyDecision {
        if (p.size != NOS_SIZE) return PolicyDecision.Blocked("NOS: unexpected length ${p.size}")
        fun u16(i: Int) = p.u8(i) or (p.u8(i + 1) shl 8)
        return when (p.u8(0)) {
            0x03 -> if ((1 until NOS_SIZE).all { p.u8(it) == 0 }) PolicyDecision.Allowed("NOS: terminate connection (link probe)")
            else PolicyDecision.Blocked("NOS: terminate connection with fields ${p.toHex()}")
            0x01 -> {
                val min = u16(1)
                val max = u16(3)
                val latency = u16(5)
                val timeout = u16(7)
                if (min >= 6 && max >= min && max <= 4000 && latency <= 10 && timeout >= 10 && timeout <= 32000) {
                    PolicyDecision.Allowed("NOS: link parameters $min/$max/$latency/$timeout (link probe)")
                } else {
                    PolicyDecision.Blocked("NOS: link parameters out of range ${p.toHex()}")
                }
            }
            else -> PolicyDecision.Blocked("NOS: opcode 0x%02x not allowed".format(p.u8(0)))
        }
    }

    /**
     * The only write allowed before the pump's serial number was read on the link: NOS "terminate connection" (link
     * probe, build 24: asked during the pump's walk through the phone's database, before encryption). It only ends the
     * link; without a session there is nothing to encrypt it with.
     */
    fun mayWriteBeforeSerial(request: WriteRequest): Boolean =
        request.service == nosService && request.characteristic == nosPort &&
            request.plaintext.size == NOS_SIZE && request.plaintext.u8(0) == 0x03 && check(request).isAllowed

    /** Decides whether a write may be sent. Unknown characteristics or opcodes are always blocked. */
    fun check(request: WriteRequest): PolicyDecision {
        val p = request.plaintext
        val s = request.service
        val c = request.characteristic
        return when {
            // IDD Record Access Control Point (pump history, IDS opcodes). Allowed are only
            // the reporting commands with filter type "sequence number" (0x0F), as used by
            // the official app: Report Stored Records (0x33) with Last (0x69),
            // First (0x66) or Within Range (0x5A + two u32), and Report Number of Stored
            // Records (0x5A) for All (0x33). Delete Stored Records (0x3C) and Abort (0x55)
            // are blocked.
            s == iddService && c == racp -> when {
                p.contentEquals(bytesOf(0x33, 0x69, 0x0F)) -> PolicyDecision.Allowed("IDD RACP: last history record")
                p.contentEquals(bytesOf(0x33, 0x66, 0x0F)) -> PolicyDecision.Allowed("IDD RACP: first history record")
                p.contentEquals(bytesOf(0x5A, 0x33, 0x0F)) -> PolicyDecision.Allowed("IDD RACP: number of history records")
                p.size == 11 && p.u8(0) == 0x33 && p.u8(1) == 0x5A && p.u8(2) == 0x0F ->
                    PolicyDecision.Allowed("IDD RACP: history range")
                else -> PolicyDecision.Blocked("IDD RACP: command not allowed ${p.toHex()}")
            }

            // IDD Status Reader Control Point: only the read-only "Get …" opcodes of
            // StatusReaderOpcode, without parameters. Reset Status (0x030C) is blocked.
            s == iddService && c == srcp -> {
                if (p.size != 2) return PolicyDecision.Blocked("IDD SRCP: unexpected length ${p.size}")
                val opcode = p.u8(0) or (p.u8(1) shl 8)
                val op = StatusReaderOpcode.of(opcode)
                if (op != null) PolicyDecision.Allowed("IDD SRCP: $op")
                else PolicyDecision.Blocked("IDD SRCP: opcode 0x%04x not allowed".format(opcode))
            }

            // NOS port: only the two link writes of checkNos (link probe, build 24).
            s == nosService && c == nosPort -> checkNos(p)

            // Includes the CGM RACP, IDD Command Control Point (bolus, basal, suspend, settings, …),
            // CGM Specific Ops (calibration, session start/stop), session start time
            // writes, History & Trace, other NOS writes, SSE, certificate and firmware services, Current Time.
            else -> PolicyDecision.Blocked("writing ${request.characteristic} is not allowed")
        }
    }

    /** Whether reading this characteristic is allowed. */
    fun mayRead(characteristic: String): Boolean = PumpUuid.normalize(characteristic) in readable

    /** Whether subscribing to notifications/indications of this characteristic is allowed. */
    fun maySubscribe(characteristic: String): Boolean = PumpUuid.normalize(characteristic) in subscribable
}
