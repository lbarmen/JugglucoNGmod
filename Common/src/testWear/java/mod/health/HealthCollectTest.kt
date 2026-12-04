package mod.health

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.mod.health.HealthCollect
import tk.glucodata.mod.health.HealthCore
import tk.glucodata.mod.health.HealthIntake
import tk.glucodata.mod.health.HealthIntake.HeartRate
import tk.glucodata.mod.health.HealthRegisterRetryWorker
import tk.glucodata.mod.health.HealthSender
import tk.glucodata.mod.health.HealthSource
import tk.glucodata.mod.health.HealthSources
import tk.glucodata.mod.health.HealthState
import tk.glucodata.mod.health.ModHealthBatch
import tk.glucodata.mod.health.ModHealthBatch.Sample
import tk.glucodata.mod.watch.HealthTick
import tk.glucodata.mod.watch.PhoneBatteryStore

/**
 * JugglucoNGmod, watch block (build 31, battery item 2 of 03.12.2026): heart rate and steps collection is off by
 * default; off, the subscription is dropped once with one last send of the queue, and then a tick, a delivery and a
 * subscription attempt do nothing. Made-up values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealthCollectTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val t0 = 1_800_000_000_000L
    private val minute = 60_000L
    private lateinit var context: Context
    private lateinit var dir: File

    private class FakeSink : HealthSender.Sink {
        val batches = mutableListOf<ModHealthBatch>()
        override fun put(batch: ModHealthBatch) {
            batches += batch
        }
    }

    private class FakeSource(var unsubscribeWorks: Boolean = true) : HealthSource {
        var unsubscribes = 0
        var registers = 0
        var flushes = 0
        override fun flush(context: Context): Boolean {
            flushes++
            return true
        }
        override fun register(context: Context, reason: String): Boolean {
            registers++
            return HealthCollect.isOn(context)
        }
        override fun unsubscribe(context: Context, reason: String): Boolean {
            unsubscribes++
            return unsubscribeWorks
        }
        override fun statusFields(context: Context) = "perm=hr,act;reg=0"
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(HealthState.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        PhoneBatteryStore.prefs(context).edit().clear().commit()
        dir = tmp.newFolder("q")
        HealthSources.current = null
        HealthTick.resetForTests()
    }

    @After
    fun tearDown() {
        HealthSources.current = null
        HealthCollect.testSink = null
        drain()
    }

    private fun drain() {
        HealthCore.executor.submit {}.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun offByDefaultAlsoAfterAnUpdateFromBuild30() {
        // build 30 left its health preferences (a subscription, a batch number); no switch key yet
        HealthState(context).registeredTypes = "hr,steps"
        assertFalse(HealthCollect.isOn(context))
        assertFalse(HealthCollect.idle(context)) // the freeze is still to come
    }

    @Test
    fun theFreezeDropsTheSubscriptionSendsTheQueueOnceAndHolds() {
        val core = HealthCore(context, dir) { t0 }
        core.buffer.append(listOf(Sample(ModHealthBatch.KIND_HR1, t0 - minute, 66f, "n=1;min=66;max=66")))
        val source = FakeSource()
        val sink = FakeSink()
        assertTrue(freezeWith(core, source, sink))
        assertEquals(1, source.unsubscribes)
        assertEquals(listOf(t0 - minute), sink.batches.flatMap { it.samples }.filter { it.kind == ModHealthBatch.KIND_HR1 }.map { it.timeMs })
        assertEquals(0, core.buffer.count())
        assertTrue(HealthCollect.idle(context))
        // once only
        assertFalse(freezeWith(core, source, sink))
        assertEquals(1, source.unsubscribes)
    }

    @Test
    fun theFreezeSendsTheWholeQueueNotTheFirst20Seconds() {
        // build 32 (critic of build 31, item 2): a slow phone link - every file takes 10 s; a hand-over's 20 s would
        // leave files behind until collection is on again
        var clock = t0
        val core = HealthCore(context, dir) { clock.also { clock += 10_000L } }
        for (i in 0 until 4) {
            core.buffer.append(listOf(Sample(ModHealthBatch.KIND_HR1, t0 - (10 - i) * minute, 60f + i, "n=1;min=60;max=70")))
            core.buffer.takeOutbox(t0 + i)
        }
        val sink = FakeSink()
        assertTrue(freezeWith(core, FakeSource(), sink))
        assertEquals(4, sink.batches.flatMap { it.samples }.count { it.kind == ModHealthBatch.KIND_HR1 })
        assertEquals(0, core.buffer.count())
    }

    @Test
    fun aFailedUnsubscribeIsTriedAgainAndSendsNothingMeanwhile() {
        val core = HealthCore(context, dir) { t0 }
        core.buffer.append(listOf(Sample(ModHealthBatch.KIND_HR1, t0 - minute, 66f, "n=1;min=66;max=66")))
        val source = FakeSource(unsubscribeWorks = false)
        val sink = FakeSink()
        assertFalse(freezeWith(core, source, sink))
        assertTrue(sink.batches.isEmpty())
        assertFalse(HealthCollect.idle(context))
        source.unsubscribeWorks = true
        assertTrue(freezeWith(core, source, sink))
        assertTrue(HealthCollect.idle(context))
    }

    @Test
    fun afterThreeFailedUnsubscribesTheFreezeHoldsAnyway() {
        // critic of build 31, M1: never an attempt on every tick for ever
        val core = HealthCore(context, dir) { t0 }
        val source = FakeSource(unsubscribeWorks = false)
        assertFalse(freezeWith(core, source, FakeSink()))
        assertFalse(freezeWith(core, source, FakeSink()))
        assertTrue(freezeWith(core, source, FakeSink()))
        assertEquals(HealthCollect.FREEZE_ATTEMPTS, source.unsubscribes)
        assertTrue(HealthCollect.idle(context))
    }

    @Test
    fun withCollectionOnThereIsNoFreeze() {
        context.getSharedPreferences(HealthState.PREFS, Context.MODE_PRIVATE).edit().putBoolean(HealthCollect.KEY_ON, true).commit()
        val source = FakeSource()
        assertFalse(freezeWith(HealthCore(context, dir) { t0 }, source, FakeSink()))
        assertEquals(0, source.unsubscribes)
    }

    @Test
    fun frozenATickDoesNothingAtAll() {
        context.getSharedPreferences(HealthState.PREFS, Context.MODE_PRIVATE).edit().putBoolean(HealthCollect.KEY_FROZEN, true).commit()
        val source = FakeSource()
        HealthSources.current = source
        assertFalse(HealthTick.onTick(context, t0))
        // not even the tick's own time is written
        assertFalse(PhoneBatteryStore.prefs(context).contains("health_tick_at"))
        drain()
        assertEquals(0, source.flushes)
        assertEquals(0, source.registers)
        assertEquals(0, source.unsubscribes)
    }

    @Test
    fun offADeliveryIsDroppedAndTheSubscriptionDroppedAgain() {
        val source = FakeSource()
        HealthSources.current = source
        HealthIntake.deliver(context, listOf(HeartRate(t0, 70f)), emptyList())
        drain()
        assertEquals(0, HealthCore.get(context).buffer.count())
        assertEquals(1, source.unsubscribes)
    }

    @Test
    fun theSwitchOnSubscribesAndOffFreezes() {
        HealthCollect.testSink = FakeSink()
        val source = FakeSource()
        HealthSources.current = source
        HealthCollect.turnOn(context)
        drain()
        assertTrue(HealthCollect.isOn(context))
        assertEquals(1, source.registers)
        HealthCollect.turnOff(context)
        drain()
        assertFalse(HealthCollect.isOn(context))
        assertEquals(1, source.unsubscribes)
        assertTrue(HealthCollect.idle(context))
        // on again: no longer frozen
        HealthCollect.turnOn(context)
        drain()
        assertFalse(HealthCollect.idle(context))
    }

    @Test
    fun offTheRetryTaskEndsAtOnce() {
        // the worker checks the switch before attempt(); attempt itself is unchanged
        assertEquals(HealthRegisterRetryWorker.Outcome.DONE,
            HealthRegisterRetryWorker.attempt(registered = true, permsAny = true, runAttempt = 0) { false })
        val worker = File(listOf("src", "Common/src").map { File(it) }.first { it.isDirectory },
            "wear/java/tk/glucodata/mod/health/HealthRegisterRetryWorker.kt").readText()
        assertTrue(worker.contains("if (source == null || !HealthCollect.isOn(app))"))
    }

    /** [HealthCollect.freeze] with the test's core and sink. */
    private fun freezeWith(core: HealthCore, source: HealthSource, sink: HealthSender.Sink): Boolean =
        HealthCollect.freeze(context, source, "test", sink, core)
}
