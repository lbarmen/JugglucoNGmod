package tk.glucodata.mod.health

import android.content.Context
import tk.glucodata.mod.watch.ModWatchLog

/**
 * JugglucoNGmod, watch block (build 31, battery item 2 of 03.12.2026): heart rate and steps collection on the watch
 * can be switched off, and is off by default - also after an update from build 30 (the owner, 03.12: "it's unclear
 * whether I'll use heart rate at all... can we freeze it for now?"). The switch is on our watch page
 * ([HealthActivity]); turning it on again needs no new build.
 *
 * Off:
 * - the Health Services subscription is dropped once ([freeze]: [HealthSource.unsubscribe]) and never made again - not
 *   at start, not after a watch restart ([tk.glucodata.mod.health.hs.ModHealthBootReceiver]), not by the retry task
 *   ([HealthRegisterRetryWorker]), not by a tick ([HealthSource.maintain] does nothing);
 * - the phone's tick does nothing for health once frozen: no early collection, no WorkManager task, no send
 *   ([tk.glucodata.mod.watch.HealthTick]); the history hole check and the phone battery and active insulin of the tick
 *   go on as before;
 * - a delivery that still comes is dropped, never queued or sent ([HealthIntake.deliver]);
 * - what was queued before goes to the phone once, with the freeze (never lost silently); after it nothing goes.
 * On: as build 30, but a batch goes at most every [HealthConfig.SEND_AFTER_DATA_GAP_MS] (30 minutes) and a tick never
 * asks Health Services for an early delivery ([HealthHandOver]).
 *
 * Kept in our health preferences ([HealthState.PREFS]): [KEY_ON] (absent - off) and [KEY_FROZEN] (the freeze is done
 * since the last switch-off). Reads are plain preference reads, cheap enough for every tick.
 */
object HealthCollect {

    /** Collection on (absent - off, build 31's default). */
    const val KEY_ON = "collectOn"

    /** Off and frozen: the subscription is dropped and the queue went once since the switch went off. */
    const val KEY_FROZEN = "collectFrozen"

    /** Failed attempts to drop the subscription since the switch went off. */
    const val KEY_FREEZE_FAILS = "collectFreezeFails"

    /**
     * After this many failed attempts (one a tick) the freeze holds anyway (critic of build 31, M1: never a wake-up
     * every 5 minutes for ever); a delivery that still comes drops the subscription again ([HealthIntake.deliver]).
     */
    const val FREEZE_ATTEMPTS = 3

    /** Tests only: the sink of a freeze started by the switch ([turnOff]) instead of the Data Layer. */
    @Volatile
    internal var testSink: HealthSender.Sink? = null

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(HealthState.PREFS, Context.MODE_PRIVATE)

    /** Whether heart rate and steps are collected (off by default). */
    fun isOn(context: Context): Boolean = prefs(context).getBoolean(KEY_ON, false)

    /** Off, with the freeze done: nothing at all is left to do for health. */
    fun idle(context: Context): Boolean {
        val p = prefs(context)
        return !p.getBoolean(KEY_ON, false) && p.getBoolean(KEY_FROZEN, false)
    }

    /** The page's switch on: subscribes again on our thread (the subscription, the hand-over as in build 30). */
    fun turnOn(context: Context) {
        val app = context.applicationContext ?: context
        prefs(app).edit().putBoolean(KEY_ON, true).putBoolean(KEY_FROZEN, false).remove(KEY_FREEZE_FAILS).commit()
        ModWatchLog.i("health collection on")
        val source = HealthSources.current ?: return
        HealthCore.executor.execute {
            try {
                source.register(app, "on")
            } catch (t: Throwable) {
                ModWatchLog.w("health register after on failed: ${t.javaClass.simpleName}")
            }
        }
    }

    /** The page's switch off: the freeze on our thread. */
    fun turnOff(context: Context) {
        val app = context.applicationContext ?: context
        prefs(app).edit().putBoolean(KEY_ON, false).putBoolean(KEY_FROZEN, false).remove(KEY_FREEZE_FAILS).commit()
        ModWatchLog.i("health collection off")
        val source = HealthSources.current ?: return
        HealthCore.executor.execute { freeze(app, source, "off") }
    }

    /**
     * The freeze (blocking, on [HealthCore.executor]): drops the subscription, closes the heart rate windows ended by
     * now, sends what was queued once ([sink], by default the Data Layer, not urgent) and marks it done. Nothing when
     * collection is on or the freeze is done; when the subscription could not be dropped nothing is marked - the next
     * tick tries again, up to [FREEZE_ATTEMPTS] attempts in all; the last one freezes anyway. Returns whether it froze now; [coreGiven] - a test's core. Never throws.
     */
    fun freeze(
        context: Context,
        source: HealthSource,
        reason: String,
        sink: HealthSender.Sink? = null,
        coreGiven: HealthCore? = null,
    ): Boolean {
        val app = context.applicationContext ?: context
        return try {
            if (isOn(app) || idle(app)) return false
            if (!source.unsubscribe(app, reason)) {
                val fails = prefs(app).getInt(KEY_FREEZE_FAILS, 0) + 1
                prefs(app).edit().putInt(KEY_FREEZE_FAILS, fails).commit()
                if (fails < FREEZE_ATTEMPTS) return false
                ModWatchLog.w("health freeze: subscription not dropped after $fails attempts, frozen anyway")
            }
            val core = coreGiven ?: HealthCore.get(app)
            val now = core.clock()
            core.closeHeartRate(now, HealthConfig.HR_GRACE_REFRESH_MS)
            val sent = HealthSender.send(core, source, sink ?: testSink ?: HealthSender.dataClient(core.context), now,
                budgetMs = HealthConfig.FREEZE_SEND_BUDGET_MS)
            // a failed send leaves its files for the day collection is on again (never lost); the freeze holds
            prefs(app).edit().putBoolean(KEY_FROZEN, true).commit()
            ModWatchLog.i("health frozen reason=$reason rows=${sent.samples} failed=${sent.failed}")
            true
        } catch (t: Throwable) {
            ModWatchLog.w("health freeze failed reason=$reason: ${t.javaClass.simpleName}")
            false
        }
    }
}
