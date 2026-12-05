package tk.glucodata.mod.pumpbt

/**
 * JugglucoNGmod, pump pairing insurance (Bluetooth helper, step 1): the helper's protocol and the pure decisions of the
 * pump window's item - no Android here, so JVM tests reach all of it ([ModBtHelper] does the Android side).
 *
 * The helper (`mod/bthelper`, package [PACKAGE], targetSdk 30) may still turn Bluetooth off and on; JugglucoNGmod
 * (target 36) may not. It is bound with an explicit component and answers two binder calls. The numbers are the same as
 * in `mod/bthelper/src/main/java/tk/glucodata/ng/mod/bthelper/Protocol.java`: change both together and never give an
 * old number a new meaning (an older JugglucoNGmod may meet a newer helper, and the other way round).
 */
internal object ModBtHelperRules {

    const val PACKAGE = "tk.glucodata.ng.mod.bthelper"
    const val SERVICE = "tk.glucodata.ng.mod.bthelper.RestartService"
    /** The signed helper inside the phone `mod` APK (mod/mod-init.gradle); no such asset - not a `mod` build. */
    const val ASSET = "mod_bthelper.apk"

    const val DESCRIPTOR = "tk.glucodata.ng.mod.bthelper.IRestart"
    const val CODE_RESTART = 1 // IBinder.FIRST_CALL_TRANSACTION
    const val CODE_STATUS = 2

    // answers (the first int of every reply)
    const val OK = 0
    const val BUSY = 1
    const val DISABLE_REFUSED = 2
    const val NO_BLUETOOTH = 3
    const val WAS_OFF = 4
    const val NOT_OURS = 5

    // outcomes of one off-and-on cycle in the helper's STATUS
    const val RUNNING = 0
    const val DONE_OK = 1
    const val NOT_OFF = 2
    const val NOT_ON = 3
    const val REFUSED = 4
    const val ENABLE_REFUSED = 5

    /** The STATUS layouts this build understands. */
    const val STATUS_FORMAT = 1
    const val RECORD_LONGS = 6
    const val MAX_RECORDS = 10

    /** The check gives up waiting for Bluetooth after this long (the helper waits 15 s for off and 15 s for on). */
    const val CHECK_TIMEOUT_MS = 40_000L
    /** "Insurance check in 60 s" (for a try with the phone locked in a pocket). */
    const val DELAYED_CHECK_MS = 60_000L
    /** After Bluetooth is on again the bonded devices are read this much later. */
    const val BOND_READ_DELAY_MS = 1_000L

    /** What the pump window's item says of the helper. */
    enum class Kind {
        /** No helper in this APK's assets: not a `mod` build - the item is not shown. */
        NONE,
        NOT_INSTALLED,
        /** Ours and at least as new as the one inside this APK. */
        WORKS,
        /** Ours, older than the one inside this APK. */
        UPDATE,
        /** Signed with another key: never used. */
        FOREIGN,
    }

    enum class Button { NONE, INSTALL, UPDATE, DELETE }

    /**
     * [bundled] - versionCode inside this APK (null - none), [installed] - of the installed helper (null - none);
     * [sameContent] - the installed APK has the same bytes as the one inside (false with the same versionCode: a changed
     * helper whose versionCode was not raised - it still has to reach the phone, critic 05.12).
     */
    fun kind(bundled: Long?, installed: Long?, ours: Boolean, sameContent: Boolean = true): Kind = when {
        bundled == null -> Kind.NONE
        installed == null -> Kind.NOT_INSTALLED
        !ours -> Kind.FOREIGN
        installed < bundled -> Kind.UPDATE
        installed == bundled && !sameContent -> Kind.UPDATE
        else -> Kind.WORKS
    }

    fun button(kind: Kind): Button = when (kind) {
        Kind.NOT_INSTALLED -> Button.INSTALL
        Kind.UPDATE -> Button.UPDATE
        Kind.FOREIGN -> Button.DELETE
        Kind.NONE, Kind.WORKS -> Button.NONE
    }

    /** "Check now" and the delayed check: an installed helper of ours (an older one works too) with Bluetooth on. */
    fun canCheck(kind: Kind, bluetoothOn: Boolean): Boolean = installedOurs(kind) && bluetoothOn

    fun installedOurs(kind: Kind): Boolean = kind == Kind.WORKS || kind == Kind.UPDATE

    /**
     * One ordinary notification per new helper version inside the APK: an update is due and this [bundled] version was
     * not told yet ([lastNotified] - the version told last, 0 - none).
     */
    fun shouldNotify(kind: Kind, bundled: Long?, lastNotified: Long): Boolean =
        kind == Kind.UPDATE && bundled != null && bundled > lastNotified

    /** Certificates (their SHA-256 in hex) of two packages are the same signer: both known and equal. */
    fun sameSigners(a: Set<String>, b: Set<String>): Boolean = a.isNotEmpty() && a == b

    // MARK: - STATUS

    data class Restart(
        /** Wall clock of the request, ms. */
        val requestAtMs: Long,
        /** disable(): 1 true, 0 false, -1 not called. */
        val disable: Int,
        /** ms from the request until off; -1 - never. */
        val offAfterMs: Long,
        /** enable(): 1 true, 0 false, -1 not called. */
        val enable: Int,
        /** ms from the request until on again; -1 - never. */
        val onAfterMs: Long,
        val outcome: Int,
    )

    data class Status(val format: Int, val version: Long, val running: Boolean, val restarts: List<Restart>)

    sealed class Parsed {
        data class Ok(val status: Status) : Parsed()

        /** A layout this build does not know: the helper is newer - update JugglucoNGmod. */
        data class Newer(val format: Long) : Parsed()

        /** Nothing readable (short, negative counts). */
        data object Broken : Parsed()
    }

    /** STATUS's long[]: [format, versionCode, running, n, n × [RECORD_LONGS] record longs, newest first]. */
    fun parseStatus(a: LongArray?): Parsed {
        if (a == null || a.isEmpty()) return Parsed.Broken
        val format = a[0]
        if (format != STATUS_FORMAT.toLong()) return if (format > STATUS_FORMAT) Parsed.Newer(format) else Parsed.Broken
        if (a.size < 4) return Parsed.Broken
        val n = a[3]
        if (n < 0 || n > MAX_RECORDS || a.size < 4 + n * RECORD_LONGS) return Parsed.Broken
        val restarts = (0 until n.toInt()).map { i ->
            val o = 4 + i * RECORD_LONGS
            Restart(a[o], a[o + 1].toInt(), a[o + 2], a[o + 3].toInt(), a[o + 4], a[o + 5].toInt())
        }
        return Parsed.Ok(Status(format.toInt(), a[1], a[2] != 0L, restarts))
    }

    /** The helper's side of [parseStatus] (Protocol.java writes the same; the tests use it). */
    fun encodeStatus(version: Long, running: Boolean, restarts: List<Restart>): LongArray {
        val out = LongArray(4 + restarts.size * RECORD_LONGS)
        out[0] = STATUS_FORMAT.toLong()
        out[1] = version
        out[2] = if (running) 1 else 0
        out[3] = restarts.size.toLong()
        restarts.forEachIndexed { i, r ->
            val o = 4 + i * RECORD_LONGS
            out[o] = r.requestAtMs
            out[o + 1] = r.disable.toLong()
            out[o + 2] = r.offAfterMs
            out[o + 3] = r.enable.toLong()
            out[o + 4] = r.onAfterMs
            out[o + 5] = r.outcome.toLong()
        }
        return out
    }

    // MARK: - The result of a check

    /** How a check ended, for the item's line (the journal gets the numbers). */
    enum class Verdict {
        /** Off and on again, the pump still among the bonded devices. */
        OK,
        /** Off and on again; the pump's pairing not known (no pump address kept, the bonded list not read). */
        OK_NO_PUMP,
        /** Off and on again, but the pump is no longer among the bonded devices. */
        OK_BOND_LOST,
        NOT_OFF,
        NOT_ON,
        REFUSED,
        BUSY,
        NO_BLUETOOTH,
        WAS_OFF,
        NOT_OURS,
        /** No answer: not bound, gone during the call, an unknown answer. */
        NO_ANSWER,
    }

    /**
     * The check's verdict: [answer] of RESTART (null - none), when Bluetooth went off and on again (ms from the request,
     * null - not seen within [CHECK_TIMEOUT_MS]) and [bonded] (null - not known: no address, no permission).
     */
    fun verdict(answer: Int?, offAfterMs: Long?, onAfterMs: Long?, bonded: Boolean?): Verdict = when (answer) {
        null -> Verdict.NO_ANSWER
        OK -> when {
            offAfterMs == null -> Verdict.NOT_OFF
            onAfterMs == null -> Verdict.NOT_ON
            bonded == false -> Verdict.OK_BOND_LOST
            bonded == null -> Verdict.OK_NO_PUMP
            else -> Verdict.OK
        }
        BUSY -> Verdict.BUSY
        DISABLE_REFUSED -> Verdict.REFUSED
        NO_BLUETOOTH -> Verdict.NO_BLUETOOTH
        WAS_OFF -> Verdict.WAS_OFF
        NOT_OURS -> Verdict.NOT_OURS
        else -> Verdict.NO_ANSWER
    }

    fun answerName(answer: Int?): String = when (answer) {
        null -> "no answer"
        OK -> "accepted"
        BUSY -> "busy"
        DISABLE_REFUSED -> "disable() refused"
        NO_BLUETOOTH -> "no Bluetooth"
        WAS_OFF -> "Bluetooth was off - left off"
        NOT_OURS -> "not our signature"
        else -> "unknown answer $answer"
    }

    fun outcomeName(outcome: Int): String = when (outcome) {
        RUNNING -> "running"
        DONE_OK -> "ok"
        NOT_OFF -> "not off within 15 s"
        NOT_ON -> "not on within 15 s"
        REFUSED -> "refused"
        ENABLE_REFUSED -> "enable() refused"
        else -> "outcome $outcome"
    }

    /** The journal line of a check (prefix `helper:`); [delayed] - the 60 s check. */
    fun checkLine(answer: Int?, offAfterMs: Long?, onAfterMs: Long?, bonded: Boolean?, delayed: Boolean): String {
        val what = if (delayed) "check after 60 s" else "check"
        if (answer != OK) return "helper: $what - ${answerName(answer)}"
        val off = offAfterMs?.let { "off after $it ms" } ?: "not off within ${CHECK_TIMEOUT_MS / 1000} s"
        val on = when {
            offAfterMs == null -> null
            onAfterMs != null -> "on after $onAfterMs ms"
            else -> "not on again within ${CHECK_TIMEOUT_MS / 1000} s"
        }
        val bond = when (bonded) {
            true -> "the pump is still bonded"
            false -> "the pump is NOT among the bonded devices"
            null -> "pump bond not known"
        }
        return "helper: $what - " + listOfNotNull(off, on, bond).joinToString(", ")
    }

    /** The journal line of the helper's STATUS: its version and its own record of the last cycle. */
    fun statusLine(parsed: Parsed, time: (Long) -> String): String = when (parsed) {
        is Parsed.Broken -> "helper: status not readable"
        is Parsed.Newer -> "helper: status format ${parsed.format} is newer than this JugglucoNGmod - update JugglucoNGmod"
        is Parsed.Ok -> {
            val s = parsed.status
            val last = s.restarts.firstOrNull()
            "helper: version ${s.version}" + (if (s.running) ", a cycle is running" else "") + ", " +
                if (last == null) {
                    "no cycle recorded"
                } else {
                    "its last cycle ${time(last.requestAtMs)}: ${outcomeName(last.outcome)}" +
                        (if (last.offAfterMs >= 0) ", off after ${last.offAfterMs} ms" else "") +
                        (if (last.onAfterMs >= 0) ", on after ${last.onAfterMs} ms" else "") +
                        " (${s.restarts.size} recorded)"
                }
        }
    }
}
