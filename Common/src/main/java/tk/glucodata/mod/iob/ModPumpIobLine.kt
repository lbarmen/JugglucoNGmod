package tk.glucodata.mod.iob

import android.content.Context
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import tk.glucodata.R
import tk.glucodata.mod.watch.ModWatchMessages

/**
 * JugglucoNGmod: the pump's part of the small line as one short text - "IOB 2,4", "IOB 0", "IOB 2,4 (16:40)", with the
 * reservoir "IOB 2,4 · Res 85" - for the phone's always-on block (`mod/aod/ModAodBlock`) and our home-screen widget
 * (`mod/widget`), one rule for both (the owner's decisions 27.11, 29.11, 02.12 and 03.12): one line, "IOB 0" at zero,
 * nothing without the pump. The active insulin is the phone's own number ([ModIobNow], computed every time it is asked:
 * it does not freeze without the link); up to [OLD_MS] after the pump's last reading it stands alone, then with that
 * reading's time (boluses after it are not known), past [ModIobCalc.HIDE_MS] nothing. The reservoir ([ModReservoirNow])
 * follows the same freshness by its own reading time, in whole units rounded down. One time at the end when both come
 * from the same reading, else each its own. Code shared by every build (the watch builds compile it and never call it).
 */
object ModPumpIobLine {

    /** Past this after the pump's last reading the text shows that reading's time: "IOB 2,4 (16:40)". */
    const val OLD_MS = ModIobCalc.PLAIN_MS

    /** A pump time further ahead of the phone's clock is not believed (as our CareLink code, `CareLinkPumpNow`). */
    const val FUTURE_MS = ModIobCalc.FUTURE_MS

    /** The reservoir's units shown at most: three digits (the 740G holds 300 U). */
    const val RESERVOIR_MAX = 999

    /** A pump number such as 84.99999 (a float's tail) still counts as 85. */
    private const val ROUND_EPS = 1e-6

    /**
     * The text for [nowMs] from the phone's computed number ([ModIobNow]) and the reservoir ([ModReservoirNow]), with
     * the phone's language ([R.string.mod_aod_iob], [R.string.mod_aod_reservoir]), clock format and time zone; null -
     * nothing to show. [reservoir] false - the active insulin alone (a widget too narrow for the whole line). Never
     * throws.
     */
    fun current(context: Context, nowMs: Long, reservoir: Boolean = true): String? = try {
        val locale = Locale.getDefault()
        val iob = try {
            ModIobNow.at(nowMs)?.let {
                iobPart(it.units.toFloat(), it.lastReadAtMs, nowMs, locale, context.getString(R.string.mod_aod_iob))
            }
        } catch (_: Throwable) {
            null
        }
        val left = if (!reservoir) null else try {
            ModReservoirNow.reading?.let {
                reservoirPart(it.units, it.atMs, nowMs, context.getString(R.string.mod_aod_reservoir))
            }
        } catch (_: Throwable) {
            null
        }
        val parts = listOfNotNull(iob, left)
        if (parts.isEmpty()) null else line(parts, ZoneId.systemDefault(), clockPattern(context, locale), locale)
    } catch (_: Throwable) {
        null
    }

    /** The phone's own hour and minute pattern ("HH:mm" or "h:mm a" in the phone's language). */
    fun clockPattern(context: Context, locale: Locale): String {
        val hour24 = android.text.format.DateFormat.is24HourFormat(context)
        return android.text.format.DateFormat.getBestDateTimePattern(locale, if (hour24) "Hm" else "hm")
    }

    /**
     * The clock time of [timeMs] in the phone's own format ([pattern] from Android, "HH:mm" or "h:mm a"); a pattern
     * letter java.time does not know falls back to the plain 24- or 12-hour form.
     */
    fun clock(timeMs: Long, zone: ZoneId, pattern: String, locale: Locale): String {
        val at = Instant.ofEpochMilli(timeMs).atZone(zone)
        return try {
            DateTimeFormatter.ofPattern(pattern, locale).format(at)
        } catch (_: RuntimeException) {
            DateTimeFormatter.ofPattern(if (pattern.contains('H') || pattern.contains('k')) "HH:mm" else "h:mm a", locale).format(at)
        }
    }

    /**
     * One part of the line: [body] ("IOB 2,4", "Res 85") of a reading at [atMs]; [old] - more than [OLD_MS] before now:
     * the reading's time goes with it.
     */
    data class Part(val body: String, val atMs: Long, val old: Boolean)

    /**
     * The active insulin [units]: "IOB 2,4" ([label] is "IOB" or the phone's language), "IOB 0" for zero tenths,
     * "IOB 2,4 (16:40)" when the pump's last reading [atMs] is more than [OLD_MS] before [nowMs] (time as [clock]); null -
     * no number, a broken one, a reading past [ModIobCalc.HIDE_MS] or more than [FUTURE_MS] ahead of the clock (a time
     * ahead by less counts as new). The tenths are the watch face's (`PumpIobPhone`, `FaceText.iob`): rounded half up,
     * the same upper limit, the locale's decimal separator.
     */
    fun text(
        units: Float?,
        atMs: Long?,
        nowMs: Long,
        zone: ZoneId,
        pattern: String,
        locale: Locale,
        label: String,
    ): String? = iobPart(units, atMs, nowMs, locale, label)?.let { line(listOf(it), zone, pattern, locale) }

    /** The active insulin's part of [text] (its time not yet added); null - nothing to show. */
    fun iobPart(units: Float?, atMs: Long?, nowMs: Long, locale: Locale, label: String): Part? {
        if (units == null || !units.isFinite() || units < 0f || atMs == null) return null
        val age = age(atMs, nowMs) ?: return null
        val tenths = (units * 10f).roundToInt().coerceAtMost(ModWatchMessages.IOB_MAX_TENTHS)
        val separator = DecimalFormatSymbols.getInstance(locale).decimalSeparator
        val number = if (tenths == 0) "0" else "${tenths / 10}$separator${tenths % 10}"
        return Part("$label $number", atMs, age > OLD_MS)
    }

    /**
     * The reservoir's part: "Res 85" ([label] is "Res" or the phone's language), whole units rounded down (85.4 -> 85,
     * 0.6 -> 0), at most [RESERVOIR_MAX]; the same freshness as the active insulin ([iobPart]) by its own reading [atMs].
     * Null - no number, a broken one, a reading too old or too far ahead.
     */
    fun reservoirPart(units: Double?, atMs: Long?, nowMs: Long, label: String): Part? {
        if (units == null || !units.isFinite() || units < 0.0 || atMs == null) return null
        val age = age(atMs, nowMs) ?: return null
        val whole = floor(units + ROUND_EPS).coerceIn(0.0, RESERVOIR_MAX.toDouble()).toInt()
        return Part("$label $whole", atMs, age > OLD_MS)
    }

    /**
     * The parts joined by " · ". The time of an old reading ([Part.old]) goes once at the very end when every part is
     * old and all come from one reading ("IOB 2,4 · Res 85 (16:40)"); else each old part carries its own time
     * ("IOB 2,4 (16:40) · Res 85"). Null - no parts.
     */
    fun line(parts: List<Part>, zone: ZoneId, pattern: String, locale: Locale): String? {
        if (parts.isEmpty()) return null
        val first = parts[0]
        val oneReading = parts.size > 1 && parts.all { it.old && it.atMs == first.atMs }
        if (oneReading) return parts.joinToString(" · ") { it.body } + " (${clock(first.atMs, zone, pattern, locale)})"
        return parts.joinToString(" · ") { p -> if (p.old) "${p.body} (${clock(p.atMs, zone, pattern, locale)})" else p.body }
    }

    /** The age of a reading at [atMs]; null - no time, too old ([ModIobCalc.HIDE_MS]) or more than [FUTURE_MS] ahead. */
    private fun age(atMs: Long, nowMs: Long): Long? {
        if (atMs <= 0L) return null
        val age = nowMs - atMs
        return if (age > ModIobCalc.HIDE_MS || -age > FUTURE_MS) null else age
    }
}
