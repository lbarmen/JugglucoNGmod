package tk.glucodata.mod.iob

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt
import tk.glucodata.data.journal.IobDose
import tk.glucodata.data.journal.JournalIobMath

/*
 * JugglucoNGmod: active insulin computed by the phone itself (the owner's decision 02.12) - between the pump's readings
 * the number keeps going down as the pump's own would, and it does not freeze without the link. Two ways, chosen in the
 * pump window ([ModIobMode]): "as on the pump" - the pump's last number less what left it by the pump's own curve since
 * that reading; "by the app's insulin" - upstream's journal computation with the insulin types of the journal. Journal
 * doses that are not the pump's (pens) are added in both. Pure code, shared by every build (the watch builds compile it
 * and never call it); the phone fills [ModIobNow] (`mod/iob/ModIob` in the phone code).
 */

/** How the phone computes active insulin (the pump window's choice); [PUMP] by default. */
enum class ModIobMode { PUMP, APP }

/**
 * One bolus of the pump: [units] delivered (a running one - programmed), from [startMs] to [endMs] (the end of its
 * delivery), phone clock. The pump counts a normal bolus from the end of its delivery. [extended] - a square or dual
 * bolus: how the pump counts its slow part is not known, so near it the pump's number is shown alone ([ModIobCalc.shown]).
 */
data class ModPumpDose(val startMs: Long, val endMs: Long, val units: Double, val extended: Boolean = false)

/** One active insulin number read from the pump: [units] at [atMs] (phone clock at the read). */
data class ModPumpReading(val atMs: Long, val units: Double)

/**
 * What the number is computed from at any moment: the [mode]; the pump's last reading [anchor] (null - none, or the
 * pump source was turned off after it); the pump's boluses from its history [pumpDoses]; the active insulin time
 * [diaMinutes] found from the pump's numbers (null - not found yet); journal doses that are not the pump's [penDoses]
 * (mode [ModIobMode.PUMP]); every journal insulin dose [appDoses] (mode [ModIobMode.APP]; null - the journal is off).
 */
data class ModIobInputs(
    val mode: ModIobMode,
    val anchor: ModPumpReading?,
    val pumpDoses: List<ModPumpDose> = emptyList(),
    val diaMinutes: Int? = null,
    val penDoses: List<IobDose> = emptyList(),
    val appDoses: List<IobDose>? = null,
)

/**
 * The number to show: [units] now, the pump's last reading time [lastReadAtMs]; [stale] - that reading is older than
 * [ModIobCalc.PLAIN_MS] (boluses after it are not known: the time is shown next to the number, the watch dims it).
 */
data class ModIobShown(val units: Double, val lastReadAtMs: Long, val stale: Boolean)

/**
 * The pump's own active insulin curve: the share of a bolus still active 0, 5, 10 ... 300 minutes after the end of its
 * delivery, for the pump's active insulin time of 5 hours. Found from the pump's own numbers (Bluetooth and the
 * CareLink cloud): within 0.1 U of the pump's number in 97 % of the points away from a bolus delivery (analysis
 * 02.12). Another active insulin time - the same curve stretched or squeezed in time (an assumption, checked on 5 hours
 * only). A curve of the pump, not a dose or a glucose value.
 */
object ModIobCurve {

    /** Minutes between two points of [TABLE]. */
    const val STEP_MIN = 5

    /** The active insulin time [TABLE] is for, minutes. */
    const val TABLE_DIA_MIN = 300

    internal val TABLE = doubleArrayOf(
        1.000, 1.000, 0.998, 0.991, 0.979, 0.964, 0.959, 0.937, 0.930, 0.909, 0.895, 0.873, 0.854, 0.837, 0.818,
        0.794, 0.777, 0.748, 0.728, 0.705, 0.677, 0.657, 0.634, 0.607, 0.580, 0.558, 0.531, 0.504, 0.481, 0.455,
        0.432, 0.411, 0.386, 0.365, 0.343, 0.321, 0.301, 0.282, 0.270, 0.245, 0.231, 0.217, 0.203, 0.186, 0.180,
        0.168, 0.151, 0.140, 0.134, 0.119, 0.111, 0.110, 0.110, 0.090, 0.085, 0.079, 0.069, 0.069, 0.048, 0.021,
        0.000,
    )

    /**
     * The share of a bolus still active [minutesAfterEnd] after the end of its delivery for an active insulin time of
     * [diaMinutes]: 1 at the end and before it, 0 from [diaMinutes] on (and for a time that is not positive), linear
     * between the points of the table.
     */
    fun remaining(minutesAfterEnd: Double, diaMinutes: Int): Double {
        if (minutesAfterEnd.isNaN() || diaMinutes <= 0) return 0.0
        if (minutesAfterEnd <= 0.0) return 1.0
        if (minutesAfterEnd >= diaMinutes) return 0.0
        val x = minutesAfterEnd * TABLE_DIA_MIN / diaMinutes / STEP_MIN
        val i = floor(x).toInt().coerceIn(0, TABLE.size - 2)
        val frac = x - i
        return TABLE[i] + (TABLE[i + 1] - TABLE[i]) * frac
    }
}

/** The rules of the computed number (pure; the phone's `mod/iob/ModIob` keeps the inputs). */
object ModIobCalc {

    private const val MINUTE_MS = 60_000L

    /** Up to this after the pump's last reading the number is shown alone (owner's choice 02.12). */
    const val PLAIN_MS = 30 * MINUTE_MS

    /** Past this after the pump's last reading nothing is shown (owner's choice 02.12). */
    const val HIDE_MS = 5 * 60 * MINUTE_MS

    /** A reading further ahead of the phone's clock is not believed (as `CareLinkPumpNow` and the always-on line). */
    const val FUTURE_MS = 5 * MINUTE_MS

    /**
     * A bolus whose delivery ended within this of a reading (either side) may be in that reading's number or not: the
     * pump's clock is not the phone's. Which one is told by the number itself ([effectiveEnds]).
     */
    const val BORDER_MS = 10 * MINUTE_MS

    /** At most this many such boluses are told apart (more - by the clocks alone). */
    const val BORDER_MAX = 3

    /** The active insulin times tried, minutes: the pump's own range and step (2:00-8:00 by 15 min). */
    const val DIA_MIN = 120
    const val DIA_MAX = 480
    const val DIA_STEP = 15

    /** A reading this close after a bolus (and during it) is not used to find the time: its timing is the least sure. */
    const val FIT_AFTER_BOLUS_MS = 20 * MINUTE_MS

    /** The fewest usable readings to find the time from. */
    const val FIT_MIN_READINGS = 20

    /** The found time must explain the pump's numbers within this (root mean square, units) ... */
    const val FIT_MAX_RMS = 0.25

    /** ... and be clearly better than 30 minutes either side: their error at least twice its own plus this. */
    const val FIT_MARGIN = 0.1

    /**
     * The pump's number further than this from the curve of the boluses known at its reading - insulin the history does
     * not explain (a pump new to the phone, a history not read, a bolus without its records): the curve cannot carry it
     * on, so it is shown as before 02.12 (alone, up to [PLAIN_MS]). The curve is within 0.1 U of the pump's number in
     * 97 % of the points away from a delivery.
     */
    const val UNEXPLAINED_U = 0.3

    /** A square or dual bolus: until this after its end the pump's number is shown alone (see [ModPumpDose.extended]). */
    const val EXTENDED_AFTER_MS = 20 * MINUTE_MS

    /**
     * The number at [nowMs], or null - none: no reading, a reading past [HIDE_MS] or more than [FUTURE_MS] ahead, mode
     * [ModIobMode.APP] with the journal off. Mode [ModIobMode.PUMP] carries the pump's number on by the curve
     * ([pumpPart]) once the active insulin time is found; until then, near a square or dual bolus ([EXTENDED_AFTER_MS])
     * and when the history does not explain the number ([UNEXPLAINED_U]) - the pump's number alone, as before 02.12, up
     * to [PLAIN_MS], then nothing. Never below 0.
     */
    fun shown(inputs: ModIobInputs, nowMs: Long): ModIobShown? {
        val a = inputs.anchor ?: return null
        if (!a.units.isFinite() || a.units < 0.0) return null
        val age = nowMs - a.atMs
        if (age < -FUTURE_MS || age > HIDE_MS) return null
        val stale = age > PLAIN_MS
        val units = when (inputs.mode) {
            ModIobMode.PUMP -> {
                val dia = inputs.diaMinutes
                val pump = when {
                    dia != null && curveCarries(a, inputs.pumpDoses, dia, nowMs) -> pumpPart(a, inputs.pumpDoses, dia, nowMs)
                    !stale -> a.units
                    else -> return null
                }
                pump + journal(inputs.penDoses, nowMs)
            }
            ModIobMode.APP -> journal(inputs.appDoses ?: return null, nowMs)
        }
        if (!units.isFinite()) return null
        return ModIobShown(units.coerceAtLeast(0.0), a.atMs, stale)
    }

    /** Upstream's journal computation (classic IOB) of [doses] at [atMs]; none - 0. */
    fun journal(doses: List<IobDose>, atMs: Long): Double =
        if (doses.isEmpty()) 0.0 else JournalIobMath.compute(doses, atMs).iobUnits.toDouble().takeIf { it.isFinite() } ?: 0.0

    /** What the pump would count of a bolus ending at [endMs] at [atMs]: nothing before the end, then the curve. */
    fun share(units: Double, endMs: Long, atMs: Long, dia: Int): Double =
        if (atMs < endMs) 0.0 else units * ModIobCurve.remaining((atMs - endMs) / MINUTE_MS.toDouble(), dia)

    /** The pump's active insulin by the curve alone at [atMs]: every bolus counted from the end of its delivery. */
    fun curve(doses: List<ModPumpDose>, dia: Int, atMs: Long): Double = doses.sumOf { share(it.units, it.endMs, atMs, dia) }

    /**
     * The curve may carry the reading [anchor] on to [nowMs]: no square or dual bolus started by [nowMs] that had not
     * ended [EXTENDED_AFTER_MS] before the reading, and the curve of the known boluses at the reading ([effectiveEnds])
     * within [UNEXPLAINED_U] of the pump's number.
     */
    fun curveCarries(anchor: ModPumpReading, doses: List<ModPumpDose>, dia: Int, nowMs: Long): Boolean {
        if (doses.any { it.extended && it.startMs <= nowMs && it.endMs + EXTENDED_AFTER_MS >= anchor.atMs }) return false
        val expected = effectiveEnds(anchor, doses, dia).sumOf { (d, end) -> share(d.units, end, anchor.atMs, dia) }
        return abs(expected - anchor.units) < UNEXPLAINED_U
    }

    /**
     * The pump part at [nowMs]: the pump's number at its reading [anchor] less what left it by the curve since then, plus
     * the boluses ended after it - `anchor + curve(now) - curve(reading)` over [effectiveEnds]; never below 0. Each new
     * reading puts the number back exactly on the pump's: the curve's error does not add up.
     */
    fun pumpPart(anchor: ModPumpReading, doses: List<ModPumpDose>, dia: Int, nowMs: Long): Double {
        var sum = anchor.units
        for ((d, end) in effectiveEnds(anchor, doses, dia)) {
            sum += share(d.units, end, nowMs, dia) - share(d.units, end, anchor.atMs, dia)
        }
        return sum.coerceAtLeast(0.0)
    }

    /**
     * Each bolus with the end of delivery the reading [anchor] saw. Away from the reading - its own. Within [BORDER_MS]
     * of it (the pump's clock may run apart from the phone's) the pump's number tells: of "in the number" and "not
     * yet" for each such bolus (at most [BORDER_MAX]) the combination whose curve at the reading is closest to the
     * number wins (a tie - by the clocks); a bolus in the number ends at the reading at the latest, one not in it - just
     * after. Without this a bolus ended seconds before the reading by the pump's clock but after it by the phone's would
     * be counted twice until the next reading.
     */
    fun effectiveEnds(anchor: ModPumpReading, doses: List<ModPumpDose>, dia: Int): List<Pair<ModPumpDose, Long>> {
        val at = anchor.atMs
        val border = doses.indices.filter { abs(doses[it].endMs - at) <= BORDER_MS }
        if (border.isEmpty() || border.size > BORDER_MAX) return doses.map { it to it.endMs }
        val borderSet = border.toHashSet()
        val base = doses.indices.filter { it !in borderSet }.sumOf { share(doses[it].units, doses[it].endMs, at, dia) }
        fun inNumber(mask: Int, k: Int) = mask and (1 shl k) != 0
        fun expected(mask: Int) = base + border.indices.sumOf { k ->
            if (inNumber(mask, k)) doses[border[k]].units * ModIobCurve.remaining(
                (at - doses[border[k]].endMs).coerceAtLeast(0L) / MINUTE_MS.toDouble(), dia,
            ) else 0.0
        }
        val byClock = border.indices.fold(0) { m, k -> if (doses[border[k]].endMs <= at) m or (1 shl k) else m }
        var best = byClock
        var bestError = abs(expected(byClock) - anchor.units)
        for (mask in 0 until (1 shl border.size)) {
            val error = abs(expected(mask) - anchor.units)
            if (error < bestError - 1e-9) {
                best = mask
                bestError = error
            }
        }
        val ends = LongArray(doses.size) { doses[it].endMs }
        border.forEachIndexed { k, i ->
            ends[i] = if (inNumber(best, k)) minOf(doses[i].endMs, at) else maxOf(doses[i].endMs, at + 1)
        }
        return doses.mapIndexed { i, d -> d to ends[i] }
    }

    /**
     * The result of [fitDia]: [minutes] - the active insulin time found (null - not found: too few usable readings, the
     * curve does not explain them, or no time is clearly better than the others), [usable] readings, the [rms] error of
     * the best time.
     */
    data class DiaFit(val minutes: Int?, val usable: Int, val rms: Double?)

    /**
     * The pump's active insulin time from its own numbers (the pump does not give the setting over Bluetooth): of
     * [DIA_MIN]..[DIA_MAX] by [DIA_STEP] the time whose curve over the pump's boluses [doses] comes closest to its
     * [readings]. Usable readings - those whose every possible bolus is known ([knownSinceMs] at least [DIA_MAX] before
     * them), not during a bolus or within [FIT_AFTER_BOLUS_MS] after it, and not within [DIA_MAX] after a square or dual
     * one (its slow part is not counted as the pump counts it). Found only with at least [FIT_MIN_READINGS] of them, an
     * error of at most [FIT_MAX_RMS] and the times 30 minutes either side clearly worse ([FIT_MARGIN]).
     */
    fun fitDia(readings: List<ModPumpReading>, doses: List<ModPumpDose>, knownSinceMs: Long?): DiaFit {
        if (knownSinceMs == null) return DiaFit(null, 0, null)
        val usable = readings.filter { r ->
            r.units.isFinite() && r.units >= 0.0 &&
                r.atMs - DIA_MAX * MINUTE_MS >= knownSinceMs &&
                doses.none { d ->
                    val after = if (d.extended) DIA_MAX * MINUTE_MS else FIT_AFTER_BOLUS_MS
                    r.atMs >= d.startMs - MINUTE_MS && r.atMs <= d.endMs + after
                }
        }
        if (usable.size < FIT_MIN_READINGS) return DiaFit(null, usable.size, null)
        val times = (DIA_MIN..DIA_MAX step DIA_STEP).toList()
        val errors = times.map { dia -> usable.sumOf { r -> (curve(doses, dia, r.atMs) - r.units).let { it * it } } }
        var bestIndex = 0
        for (i in errors.indices) if (errors[i] < errors[bestIndex]) bestIndex = i
        val best = errors[bestIndex]
        val rms = sqrt(best / usable.size)
        if (rms > FIT_MAX_RMS) return DiaFit(null, usable.size, rms)
        val apart = 30 / DIA_STEP
        val around = listOfNotNull(errors.getOrNull(bestIndex - apart), errors.getOrNull(bestIndex + apart))
        if (around.isEmpty() || around.min() < 2 * best + FIT_MARGIN) return DiaFit(null, usable.size, rms)
        return DiaFit(times[bestIndex], usable.size, rms)
    }
}

/**
 * The phone's inputs of the computed number for every surface (the always-on display and the widget through
 * [ModPumpIobLine], the watch face through `mod/watch/PumpIobPhone`): filled by the phone's `mod/iob/ModIob`; null -
 * nothing to show (no pump, the source off, the watch builds).
 */
object ModIobNow {

    @Volatile
    var inputs: ModIobInputs? = null

    /** The number at [nowMs] ([ModIobCalc.shown]); null - none. Never throws. */
    fun at(nowMs: Long): ModIobShown? = try {
        inputs?.let { ModIobCalc.shown(it, nowMs) }
    } catch (_: Throwable) {
        null
    }
}
