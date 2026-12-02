package tk.glucodata.mod.iob

import android.content.Context
import java.text.DecimalFormatSymbols
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import tk.glucodata.R
import tk.glucodata.mod.watch.ModWatchMessages

/**
 * JugglucoNGmod: the active insulin as one short text - "IOB 2,4", "IOB 0", "IOB 2,4 (16:40)" - for the phone's
 * always-on block (`mod/aod/ModAodBlock`) and our home-screen widget (`mod/widget`), one rule for both (the owner's
 * decisions 27.11, 29.11 and 02.12): one line, "IOB 0" at zero, nothing without the pump. The number is the phone's own
 * ([ModIobNow], computed every time it is asked: it does not freeze without the link); up to [OLD_MS] after the pump's
 * last reading it stands alone, then with that reading's time (boluses after it are not known), past
 * [ModIobCalc.HIDE_MS] nothing. Code shared by every build (the watch builds compile it and never call it).
 */
object ModPumpIobLine {

    /** Past this after the pump's last reading the text shows that reading's time: "IOB 2,4 (16:40)". */
    const val OLD_MS = ModIobCalc.PLAIN_MS

    /** A pump time further ahead of the phone's clock is not believed (as our CareLink code, `CareLinkPumpNow`). */
    const val FUTURE_MS = ModIobCalc.FUTURE_MS

    /**
     * The text for [nowMs] from the phone's computed number ([ModIobNow]), with the phone's language
     * ([R.string.mod_aod_iob]), clock format and time zone; null - nothing to show. Never throws.
     */
    fun current(context: Context, nowMs: Long): String? = try {
        ModIobNow.at(nowMs)?.let {
            val locale = Locale.getDefault()
            text(it.units.toFloat(), it.lastReadAtMs, nowMs, ZoneId.systemDefault(), clockPattern(context, locale), locale,
                context.getString(R.string.mod_aod_iob))
        }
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
    ): String? {
        if (units == null || !units.isFinite() || units < 0f || atMs == null || atMs <= 0L) return null
        val age = nowMs - atMs
        if (age > ModIobCalc.HIDE_MS || -age > FUTURE_MS) return null
        val tenths = (units * 10f).roundToInt().coerceAtMost(ModWatchMessages.IOB_MAX_TENTHS)
        val separator = DecimalFormatSymbols.getInstance(locale).decimalSeparator
        val number = if (tenths == 0) "0" else "${tenths / 10}$separator${tenths % 10}"
        val old = if (age > OLD_MS) " (${clock(atMs, zone, pattern, locale)})" else ""
        return "$label $number$old"
    }
}
