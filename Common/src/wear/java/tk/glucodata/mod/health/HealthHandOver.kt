package tk.glucodata.mod.health

import android.content.Context
import java.util.concurrent.Callable
import java.util.concurrent.Future
import tk.glucodata.mod.watch.ModWatchLog

/**
 * JugglucoNGmod, watch block (part 4): "hand over what was collected" - on a `/mod/tick` from the phone (through
 * HealthTick) and on the "send now" button (part 4b). The button asks the source to deliver what it holds, waits for
 * the data (usually a fraction of a second, at most [HealthConfig.FLUSH_WAIT_MS]), lets the source check its
 * subscription, closes the heart rate windows ended by now and sends (Glucove's Refresher). A tick (build 31, battery
 * item 2 of 03.12.2026) never asks for an early delivery and sends only when no batch went or was tried for
 * [HealthConfig.SEND_AFTER_DATA_GAP_MS] (30 minutes) - otherwise it only lets the source check its subscription, on our
 * thread, with no WorkManager task. The watch stays awake only as long as that takes: a tick's send is held by a
 * WorkManager task ([HealthHandOverWorker]).
 *
 * Collection off ([HealthCollect], build 31's default): a tick runs the freeze once (in the same task), then nothing.
 * Without a registered source ([HealthSources.current]) nothing collects, and nothing is done.
 */
object HealthHandOver {

    /**
     * A tick that passed the filter: always on our own thread ([HealthCore.executor]), never on the Data Layer
     * listener's - the flush, the subscription check and the sends take up to half a minute, and the phone's
     * "snoozed" answer comes through the same listener thread (joints critic, C4). The deliveries the hand-over waits
     * for are still written on Health Services' own callback thread, never queued here ([HealthIntake]).
     *
     * Queued as a WorkManager task ([HealthHandOverWorker], part 5b): the listener returns at once, and the running
     * task keeps the process from being frozen while the hand-over works (critic of part 5, C-5-1). When the task
     * cannot be queued, straight on our thread as before.
     */
    fun onTick(context: Context) {
        val source = HealthSources.current ?: return
        val app = context.applicationContext ?: context
        if (HealthCollect.idle(app)) return
        // build 31: on, and a batch went or was tried within 30 minutes - only the subscription check, on our thread
        if (HealthCollect.isOn(app) && !tickSends(HealthState(app), System.currentTimeMillis())) {
            try {
                HealthCore.executor.execute { maintain(HealthCore.get(app), source) }
            } catch (t: Throwable) {
                ModWatchLog.w("health maintain not queued: ${t.javaClass.simpleName}")
            }
            return
        }
        try {
            HealthHandOverWorker.enqueue(app)
        } catch (t: Throwable) {
            ModWatchLog.w("health hand-over task not queued: ${t.javaClass.simpleName}")
            start(context, source, forceStatus = false)
        }
    }

    /**
     * The tick's hand-over on [HealthCore.executor] for [HealthHandOverWorker] to wait on; `null` when no source is
     * registered (nothing collects).
     */
    internal fun submitTick(context: Context): Future<*>? {
        val source = HealthSources.current ?: return null
        val app = context.applicationContext ?: context
        return HealthCore.executor.submit { safeRun(app, source, forceStatus = false) }
    }

    /** A tick at [nowMs] sends: no batch went or was tried for [HealthConfig.SEND_AFTER_DATA_GAP_MS] (build 31). */
    fun tickSends(state: HealthState, nowMs: Long): Boolean =
        HealthSender.dueAfterData(maxOf(state.lastSentAt, state.lastAttemptAt), nowMs)

    private fun maintain(core: HealthCore, source: HealthSource) {
        try {
            source.maintain(core.context, core.clock())
        } catch (t: Throwable) {
            ModWatchLog.w("health maintain failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * The "send now" button (part 4b): the same hand-over with a fresh status row, always on our thread (the core is
     * built there too - its first build reads the disk). `false` when nothing was queued (no source registered).
     */
    fun sendNow(context: Context): Boolean {
        val source = HealthSources.current ?: return false
        return try {
            val app = context.applicationContext ?: context
            HealthCore.executor.execute { safeRun(app, source, forceStatus = true) }
            true
        } catch (t: Throwable) {
            ModWatchLog.w("health send-now not queued: ${t.javaClass.simpleName}")
            false
        }
    }

    /** [run] on [HealthCore.executor], as the button and a tick do (tests wait on the result). */
    fun submit(
        core: HealthCore,
        source: HealthSource,
        sink: HealthSender.Sink,
        flushWaitMs: Long = HealthConfig.FLUSH_WAIT_MS,
        forceStatus: Boolean = false,
    ): Future<HealthSender.Result> = HealthCore.executor.submit(Callable { run(core, source, sink, flushWaitMs, forceStatus) })

    private fun start(context: Context, source: HealthSource, forceStatus: Boolean) {
        try {
            val app = context.applicationContext ?: context
            HealthCore.executor.execute { safeRun(app, source, forceStatus) }
        } catch (t: Throwable) {
            ModWatchLog.w("health hand-over failed: ${t.javaClass.simpleName}")
        }
    }

    private fun safeRun(context: Context, source: HealthSource, forceStatus: Boolean) {
        try {
            // build 31: collection off - the freeze (once), never a hand-over
            if (!HealthCollect.isOn(context)) {
                HealthCollect.freeze(context, source, "tick")
                return
            }
            val core = HealthCore.get(context)
            // urgent only for "Send now" (forceStatus is set by the button alone): a tick's batches wait for the
            // system's own batching (owner's decision 20.11, HealthSender)
            run(core, source, HealthSender.dataClient(core.context, urgent = forceStatus), forceStatus = forceStatus)
        } catch (t: Throwable) {
            ModWatchLog.w("health hand-over failed: ${t.javaClass.simpleName}")
        }
    }

    /** The hand-over itself (blocking; never on the main thread). */
    fun run(
        core: HealthCore,
        source: HealthSource,
        sink: HealthSender.Sink,
        flushWaitMs: Long = HealthConfig.FLUSH_WAIT_MS,
        forceStatus: Boolean = false,
    ): HealthSender.Result {
        // Build 31: a tick never asks for an early delivery. Within 30 minutes of the last batch or attempt it only
        // checks the subscription; after that it closes the windows no delivery covered (as a delivery does) and
        // sends. "Send now" always runs, with the flush.
        if (!forceStatus) {
            if (!tickSends(core.state, core.clock())) {
                maintain(core, source)
                return HealthSender.Result(0, 0, 0, false)
            }
            core.state.lastAttemptAt = core.clock()
            maintain(core, source)
            val now = core.clock()
            core.closeHeartRate(now, HealthConfig.HR_GRACE_DATA_MS)
            return HealthSender.send(core, source, sink, now, forceStatus = false)
        }
        // A delivery coming in answer to the flush does not send on its own: everything goes in one batch below.
        core.state.lastAttemptAt = core.clock()
        val before = core.dataEvents()
        val flushed = try {
            source.flush(core.context)
        } catch (t: Throwable) {
            ModWatchLog.w("health flush failed: ${t.javaClass.simpleName}")
            false
        }
        if (flushed) core.awaitDataAfter(before, flushWaitMs)
        try {
            source.maintain(core.context, core.clock())
        } catch (t: Throwable) {
            ModWatchLog.w("health maintain failed: ${t.javaClass.simpleName}")
        }
        // The source handed over everything up to now: close the windows ended by this moment.
        val now = core.clock()
        core.closeHeartRate(now, HealthConfig.HR_GRACE_REFRESH_MS)
        return HealthSender.send(core, source, sink, now, forceStatus)
    }
}
