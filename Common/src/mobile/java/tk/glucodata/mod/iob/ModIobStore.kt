package tk.glucodata.mod.iob

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.mod.pumpbt.core.BolusEvent
import tk.glucodata.mod.pumpbt.core.PumpEvent

/**
 * JugglucoNGmod: the pump window's choices of active insulin (file `mod_iob_settings`): how it is computed and the active
 * insulin time set as on the pump.
 */
class ModIobSettings(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** [ModIobMode.PUMP] unless "by the app's insulin" was chosen (the owner's default, 02.12). */
    var mode: ModIobMode
        get() = if (prefs.getString(KEY_MODE, null) == APP) ModIobMode.APP else ModIobMode.PUMP
        set(value) {
            prefs.edit().putString(KEY_MODE, if (value == ModIobMode.APP) APP else PUMP).apply()
        }

    /**
     * The active insulin time set as on the pump, minutes (2:00-8:00 by 15 min); [ModIobCalc.DIA_DEFAULT] (5:00) until
     * one is set or when the saved one is not a time the pump can hold (the owner's decision 02.12).
     */
    var diaMinutes: Int
        get() = ModIobCalc.validDia(prefs.getInt(KEY_DIA, ModIobCalc.DIA_DEFAULT)) ?: ModIobCalc.DIA_DEFAULT
        set(value) {
            prefs.edit().putInt(KEY_DIA, ModIobCalc.validDia(value) ?: ModIobCalc.DIA_DEFAULT).apply()
        }

    companion object {
        const val PREFS = "mod_iob_settings"
        const val KEY_MODE = "mode"
        const val KEY_DIA = "dia_minutes"
        private const val PUMP = "pump"
        private const val APP = "app"
    }
}

/**
 * What the phone keeps of the pump's active insulin: its numbers of the last [ModIobReadings.KEEP_MS] ([readings], by
 * time), the active insulin time found from them ([fittedDia], null - not yet; only a hint since 02.12), when the pump
 * source was last turned off ([clearedAtMs]: a reading not later than it is not shown) and the self-check of the set
 * time ([check], null - none yet).
 */
internal data class ModIobSaved(
    val readings: List<ModPumpReading> = emptyList(),
    val fittedDia: Int? = null,
    val clearedAtMs: Long? = null,
    val check: ModIobCheck? = null,
)

/**
 * The file `noBackupFilesDir/mod-iob/pump-iob.json` (out of upstream's settings backup and of Android's backup; it holds
 * the pump's numbers - only here). Written through a temporary file and a rename; a file that cannot be read is an empty
 * memory (the readings come again with the pump, the time is found again).
 */
internal class ModIobStore(private val file: File) {

    constructor(context: Context) : this(File(File(context.applicationContext.noBackupFilesDir, DIR), FILE))

    fun load(): ModIobSaved = try {
        if (file.isFile) fromJson(JSONObject(file.readText(Charsets.UTF_8))) else ModIobSaved()
    } catch (_: Throwable) {
        ModIobSaved()
    }

    fun save(saved: ModIobSaved) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "$FILE.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(toJson(saved).toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("active insulin memory not moved into place")
        }
    }

    companion object {
        const val DIR = "mod-iob"
        const val FILE = "pump-iob.json"
        private const val VERSION = 1

        internal fun toJson(s: ModIobSaved): JSONObject = JSONObject().apply {
            put("v", VERSION)
            put("readings", JSONArray().apply {
                s.readings.forEach { put(JSONArray().put(it.atMs).put(it.units)) }
            })
            putOpt("dia", s.fittedDia)
            putOpt("clearedAt", s.clearedAtMs)
            s.check?.let { c ->
                put("check", JSONArray().put(c.forDia).put(c.misses).put(c.matches).put(c.failed).apply {
                    c.judgedAtMs?.let { at -> put(at) }
                })
            }
        }

        /** Throws on what it cannot read: the caller takes the file as empty. */
        internal fun fromJson(o: JSONObject): ModIobSaved {
            if (o.getInt("v") != VERSION) throw IOException("unknown version")
            val a = o.getJSONArray("readings")
            val readings = (0 until a.length()).map { i ->
                val r = a.getJSONArray(i)
                ModPumpReading(r.getLong(0), r.getDouble(1))
            }.filter { it.atMs > 0L && it.units.isFinite() && it.units >= 0.0 }.sortedBy { it.atMs }.distinctBy { it.atMs }
            val dia = if (o.has("dia") && !o.isNull("dia")) o.getInt("dia") else null
            val cleared = if (o.has("clearedAt") && !o.isNull("clearedAt")) o.getLong("clearedAt") else null
            return ModIobSaved(
                readings,
                ModIobCalc.validDia(dia),
                cleared,
                check(o.optJSONArray("check")),
            )
        }

        /** The self-check as kept (added 02.12; a file of build 28 has none); what it cannot read - none. */
        private fun check(a: JSONArray?): ModIobCheck? = try {
            a?.let {
                val dia = ModIobCalc.validDia(it.getInt(0)) ?: return@let null
                val misses = it.getInt(1)
                val matches = it.getInt(2)
                val judgedAt = if (it.length() > 4 && !it.isNull(4)) it.getLong(4) else null
                if (misses < 0 || matches < 0) null else ModIobCheck(dia, misses, matches, it.getBoolean(3), judgedAt)
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/** The rules of the kept readings (pure). */
internal object ModIobReadings {

    /** Readings are kept this long (the active insulin time is found from them). */
    const val KEEP_MS = 48 * 3_600_000L

    /**
     * [readings] with [reading] added at [nowMs]; null - not added: broken, or not later than the last one (a late
     * answer of an older cycle). Readings more than [ModIobCalc.FUTURE_MS] ahead of [nowMs] go first (the phone's clock
     * was set back: they would refuse every new one); older than [KEEP_MS] before [nowMs] are dropped, the new one
     * always stays.
     */
    fun add(readings: List<ModPumpReading>, reading: ModPumpReading, nowMs: Long): List<ModPumpReading>? {
        if (reading.atMs <= 0L || !reading.units.isFinite() || reading.units < 0.0) return null
        val kept = readings.filter { it.atMs <= nowMs + ModIobCalc.FUTURE_MS }
        val last = kept.lastOrNull()
        if (last != null && reading.atMs <= last.atMs) return null
        val all = kept + reading
        return all.filterIndexed { i, r -> i == all.lastIndex || r.atMs >= nowMs - KEEP_MS }
    }

    /** [a] and [b] together by time, one reading per moment ([b]'s wins). */
    fun merge(a: List<ModPumpReading>, b: List<ModPumpReading>): List<ModPumpReading> =
        (b + a).distinctBy { it.atMs }.sortedBy { it.atMs }
}

/** The pump's boluses from its history events (pure). */
internal object ModIobPumpDoses {

    /** The pump delivers a normal bolus at about this speed (≈ 1.5 U a minute; analysis 02.12). */
    const val MS_PER_UNIT = 40_000L

    /**
     * Each bolus of [events] as the pump counts it, times in [zone] (the pump's local time): a delivered one - its
     * delivered units from the end of its delivery (the "delivered" record), nothing when 0 (cancelled); a running one -
     * its programmed units from its expected end ([expectedLengthMs] after the start).
     */
    fun from(events: List<PumpEvent>, zone: ZoneId): List<ModPumpDose> = events.mapNotNull { e ->
        val b = e as? BolusEvent ?: return@mapNotNull null
        val at = b.at.atZone(zone).toInstant().toEpochMilli()
        val extended = extended(b)
        if (b.completed) {
            val units = b.deliveredUnits?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
            val end = (b.deliveredAt ?: b.at).atZone(zone).toInstant().toEpochMilli()
            val start = if (b.timeFromDelivery) end - expectedLengthMs(b, units) else minOf(at, end)
            ModPumpDose(start, end, units, extended)
        } else {
            val units = b.programmedUnits?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapNotNull null
            ModPumpDose(at, at + expectedLengthMs(b, units), units, extended)
        }
    }

    /** A square (0x3C) or dual (0xFF) bolus, or one with an extended part. */
    fun extended(b: BolusEvent): Boolean =
        b.bolusType == 0x3C || b.bolusType == 0xFF ||
            (b.programmedExtendedUnits ?: 0.0) > 0.0 || (b.deliveredExtendedUnits ?: 0.0) > 0.0

    /** How long a bolus of [units] takes: its extended duration when it has one, else [MS_PER_UNIT] per unit. */
    fun expectedLengthMs(b: BolusEvent, units: Double): Long {
        val minutes = b.durationMinutes?.takeIf { it > 0 }
        val extended = (b.programmedExtendedUnits ?: b.deliveredExtendedUnits ?: 0.0) > 0.0
        return if (minutes != null && extended) minutes * 60_000L else (units * MS_PER_UNIT).toLong()
    }

    /** A journal dose this close to a pump bolus (before its start or after its end) may be a copy of it. */
    const val COPY_WINDOW_MS = 2 * 60_000L

    /** ... with the same dose within this (units; the pump's smallest step is 0.025 U, the journal keeps a float). */
    const val COPY_UNITS = 0.05

    /**
     * A journal insulin dose of [units] at [atMs] that is not a pump row repeats one of the pump's boluses [pump]: the
     * same dose within [COPY_UNITS] from [COPY_WINDOW_MS] before its start to [COPY_WINDOW_MS] after its end (the same
     * bolus typed in by hand, or come from Nightscout or Clone under another key; the owner's word 02.12). It is then not
     * counted: the pump's own row and number hold it already.
     */
    fun isCopy(atMs: Long, units: Double, pump: List<ModPumpDose>): Boolean =
        units.isFinite() && units > 0.0 && pump.any { d ->
            kotlin.math.abs(d.units - units) <= COPY_UNITS + 1e-6 &&
                atMs >= d.startMs - COPY_WINDOW_MS && atMs <= d.endMs + COPY_WINDOW_MS
        }

    /** From when every bolus is known: the oldest event's time in [zone]; null - no events. */
    fun knownSince(events: List<PumpEvent>, zone: ZoneId): Long? =
        events.minOfOrNull { it.at.atZone(zone).toInstant().toEpochMilli() }
}
