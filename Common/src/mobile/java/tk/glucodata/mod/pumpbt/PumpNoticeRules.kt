package tk.glucodata.mod.pumpbt

import tk.glucodata.mod.pumpbt.core.HistoryEvent
import tk.glucodata.mod.pumpbt.core.MedFloat
import tk.glucodata.mod.pumpbt.core.RawHistoryRecord
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

/**
 * JugglucoNGmod, pump signals (09.12): what the pump announced in its history (records 0xF010, Annunciation
 * Consolidated) turned into quiet notifications on the phone - the pump sounds by itself, the phone only shows what it
 * was. No Android here. Types and their aux data from OpenMinimed idd-service.md (D 37ac341f9); the list there is not
 * complete, the rest gets a common text with the code.
 *
 * Which records: those 0xF010 of this cycle numbered above the kept mark ("decided up to"), one per annunciation id,
 * never older than [MAX_AGE_HOURS] by the signal's time (a long gap does not pour out old signals); with no mark (first
 * run) or another pump (its numbers below the mark) the age limit alone. Sensor and SmartGuard types (0xF3xx; the
 * owner's sensor is not Medtronic's) are only written to the link journal. After the cycle the mark is its highest
 * record number, shown or not (a channel turned off gives no repeats later).
 */
internal object PumpNoticeRules {

    const val ANNUNCIATION = 0xF010
    const val MAX_AGE_HOURS = 12L

    /** Units remaining are shown within these bounds, else the text has no number. */
    const val MAX_UNITS = 400.0
    const val MAX_DAYS = 60

    private val EPOCH_2000: LocalDateTime = LocalDateTime.of(2000, 1, 1, 0, 0, 0)
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    private val DAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm")

    /** The type as sent: the old form without it is taken as Medtronic's own (0xF0xx). */
    fun fullType(a: HistoryEvent.Annunciation): Int = a.rawType ?: (0xF000 or a.type)

    /** Sensor and SmartGuard types: not told. */
    fun sensorType(a: HistoryEvent.Annunciation): Boolean = fullType(a) and 0xFF00 == 0xF300

    /** The kind of notification of a pump type; [PumpNoticeKind.OTHER] for every type not named. */
    fun kind(fullType: Int): PumpNoticeKind = when (fullType) {
        0xF069, 0xF06A -> PumpNoticeKind.LOW_RESERVOIR
        0xF06D -> PumpNoticeKind.SET_CHANGE
        0xF06C -> PumpNoticeKind.PERSONAL_REMINDER
        0xF067 -> PumpNoticeKind.CHECK_BG
        0xF007 -> PumpNoticeKind.NO_DELIVERY
        0xF02B -> PumpNoticeKind.PUMP_ERROR
        0xF03A -> PumpNoticeKind.BATTERY_FAILED
        0xF033 -> PumpNoticeKind.BOLUS_STOPPED
        0xF047, 0xF048 -> PumpNoticeKind.MAX_FILL
        0xF075 -> PumpNoticeKind.IOB_CLEARED
        else -> PumpNoticeKind.OTHER
    }

    /** 0xF069: AuxInfo3-4 = units remaining, IEEE-11073 FLOAT (AuxInfo3 the low word); null - not there or out of bounds. */
    fun unitsRemaining(a: HistoryEvent.Annunciation): Double? {
        if (fullType(a) != 0xF069) return null
        val low = a.aux3 ?: return null
        val high = a.aux4 ?: return null
        val units = MedFloat.decode32OrNull(low.toLong() or (high.toLong() shl 16)) ?: return null
        return units.takeIf { !it.isNaN() && it in 0.0..MAX_UNITS }
    }

    /** 0xF06D: the low byte of AuxInfo3 = days since the set change; null - not there or out of bounds. */
    fun daysSinceChange(a: HistoryEvent.Annunciation): Int? {
        if (fullType(a) != 0xF06D) return null
        return a.aux3?.let { it and 0xFF }?.takeIf { it in 0..MAX_DAYS }
    }

    /** The pump's clock of a timestamp (seconds since 2000-01-01, pump-local); null - none or unreadable. */
    fun pumpTime(timestamp: Long?): LocalDateTime? = try {
        timestamp?.let { EPOCH_2000.plusSeconds(it) }
    } catch (_: RuntimeException) {
        null
    }

    /** "04:22" on [today], else "08.12 04:22". */
    fun timeText(at: LocalDateTime, today: LocalDate): String =
        (if (at.toLocalDate() == today) TIME else DAY_TIME).format(at)

    /** Up to one decimal, with the separator of [locale]: 18, 18.5 (en), 18,5 (ru). */
    fun unitsText(units: Double, locale: Locale): String {
        val tenths = (units * 10).roundToLong() / 10.0
        return DecimalFormat("0.#", DecimalFormatSymbols.getInstance(locale)).format(tenths)
    }

    /** The code of the common text: 0x0XX (the type without 0xF000, as in the link journal). */
    fun codeText(type: Int): String = "0x%03X".format(type and 0x0FFF)

    /**
     * The signals of one cycle. [mark] - the kept "decided up to" number (null - none yet); [newPump] / [newestOnPump]
     * below the mark - another pump or its numbers started again: the mark does not count. [readAtMs] in [zone] - the
     * phone's clock at the end of the cycle (the signal's time when the record has none, and "now" of the age limit).
     */
    fun decide(
        records: List<RawHistoryRecord>,
        mark: Long?,
        newPump: Boolean,
        newestOnPump: Long?,
        readAtMs: Long,
        zone: ZoneId,
    ): PumpNoticePlan {
        val reset = newPump || (mark != null && newestOnPump != null && newestOnPump < mark)
        val from = if (reset) null else mark
        val readAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(readAtMs), zone)
        val oldest = readAt.minusHours(MAX_AGE_HOURS)
        val seen = HashSet<Int>()
        val decisions = records
            .filter { it.type == ANNUNCIATION && (from == null || it.sequence > from) }
            .sortedBy { it.sequence }
            .mapNotNull { r -> (r.parse().event as? HistoryEvent.Annunciation)?.let { r.sequence to it } }
            .filter { (_, a) -> seen.add(a.id) }
            .map { (seq, a) ->
                val pumpAt = pumpTime(a.timestamp)
                val at = pumpAt ?: readAt
                val full = fullType(a)
                val outcome = when {
                    sensorType(a) -> PumpNoticeOutcome.SKIP_SENSOR
                    at.isBefore(oldest) -> PumpNoticeOutcome.SKIP_OLD
                    else -> PumpNoticeOutcome.SHOW
                }
                val whenMs = at.atZone(zone).toInstant().toEpochMilli()
                PumpNoticeDecision(
                    seq, outcome,
                    PumpNotice(kind(full), a.type, at, pumpAt != null, readAt, whenMs, unitsRemaining(a), daysSinceChange(a)),
                )
            }
        val newMark = records.maxOfOrNull { it.sequence }?.let { maxOf(it, from ?: Long.MIN_VALUE) } ?: from
        return PumpNoticePlan(decisions, newMark)
    }
}

/** Kinds of pump signals; each its own notification id (common text: one id, its text replaced). Add only at the end. */
internal enum class PumpNoticeKind {
    LOW_RESERVOIR, SET_CHANGE, PERSONAL_REMINDER, CHECK_BG, NO_DELIVERY, PUMP_ERROR, BATTERY_FAILED, BOLUS_STOPPED,
    MAX_FILL, IOB_CLEARED, OTHER,
}

internal enum class PumpNoticeOutcome { SHOW, SKIP_OLD, SKIP_SENSOR }

/**
 * One pump signal to tell. [type] without 0xF000; [at] - the pump's time of the signal ([fromPump]) or the read time;
 * [readAt] - the phone's clock of the cycle ("today" of the text); [whenMs] - [at] as the notification's time.
 */
internal data class PumpNotice(
    val kind: PumpNoticeKind,
    val type: Int,
    val at: LocalDateTime,
    val fromPump: Boolean,
    val readAt: LocalDateTime,
    val whenMs: Long,
    val units: Double? = null,
    val days: Int? = null,
)

internal data class PumpNoticeDecision(val sequence: Long, val outcome: PumpNoticeOutcome, val notice: PumpNotice)

/** The decisions of a cycle (by record number) and the mark to keep (null - none yet). */
internal data class PumpNoticePlan(val decisions: List<PumpNoticeDecision>, val mark: Long?)

/** What became of a signal to show. */
internal enum class PumpNoticeResult(val journal: String) {
    SHOWN("shown"),
    CHANNEL_OFF("not shown (channel off)"),
    NOTIFICATIONS_OFF("not shown (notifications off)"),
    FAILED("not shown (failed)"),
    NO_NOTIFIER("not shown (no notifier)"),
}
