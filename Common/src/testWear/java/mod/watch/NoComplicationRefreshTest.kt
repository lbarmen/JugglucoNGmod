package mod.watch

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.GlucoseValueRefresh
import tk.glucodata.GlucoseValueRefreshAccess
import tk.glucodata.glucosecomplication.WearGlucoseValueRefresh
import tk.glucodata.mod.watch.NoComplicationRefresh

/**
 * JugglucoNGmod, watch block (build 31, battery item 1 of 03.12.2026): ours takes upstream's complication-refresh slot;
 * while our face is drawn their complications are not asked and their tile at most once a minute, otherwise their
 * refresh runs as before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NoComplicationRefreshTest {

    private var theirs = 0
    private var tiles = 0
    private var now = 1_000_000L
    private val upstream = object : GlucoseValueRefresh {
        override fun updateAll() {
            theirs++
        }
    }
    private val defaultTile = NoComplicationRefresh.tileUpdate
    private val defaultClock = NoComplicationRefresh.clock

    @Before
    fun setUp() {
        NoComplicationRefresh.resetForTest()
        NoComplicationRefresh.tileUpdate = { tiles++ }
        NoComplicationRefresh.clock = { now }
        GlucoseValueRefreshAccess.register(upstream)
    }

    @After
    fun restore() {
        NoComplicationRefresh.resetForTest()
        NoComplicationRefresh.tileUpdate = defaultTile
        NoComplicationRefresh.clock = defaultClock
        GlucoseValueRefreshAccess.register(WearGlucoseValueRefresh)
    }

    @Test
    fun oursTakesTheSlotOnceAndTakesItBack() {
        assertTrue(NoComplicationRefresh.claim())
        assertSame(NoComplicationRefresh, GlucoseValueRefreshAccess.get())
        assertFalse(NoComplicationRefresh.claim())
        // upstream registered again (their registerBridges): the next claim (a tick, our face) takes it back
        GlucoseValueRefreshAccess.register(upstream)
        assertTrue(NoComplicationRefresh.claim())
        assertSame(NoComplicationRefresh, GlucoseValueRefreshAccess.get())
    }

    @Test
    fun withoutOurFaceUpstreamsRefreshRunsOnEveryCall() {
        NoComplicationRefresh.claim()
        repeat(3) { GlucoseValueRefreshAccess.get()!!.updateAll() }
        assertEquals(3, theirs)
        assertEquals(0, tiles)
    }

    @Test
    fun withOurFaceNoComplicationsAndTheTileAtMostOnceAMinute() {
        NoComplicationRefresh.claim()
        NoComplicationRefresh.faceStarted()
        assertTrue(NoComplicationRefresh.faceOn)
        // a reading: two calls (SuperGattCallback and UiRefreshBus) - one tile request
        GlucoseValueRefreshAccess.get()!!.updateAll()
        GlucoseValueRefreshAccess.get()!!.updateAll()
        assertEquals(0, theirs)
        assertEquals(1, tiles)
        // the next reading a minute later (a little early) - one more
        now += 58_000L
        GlucoseValueRefreshAccess.get()!!.updateAll()
        GlucoseValueRefreshAccess.get()!!.updateAll()
        assertEquals(2, tiles)
        // build 32 (critic of build 31, item 3): a reading well early (45 s) still asks it once
        now += 45_000L
        GlucoseValueRefreshAccess.get()!!.updateAll()
        now += 800L
        GlucoseValueRefreshAccess.get()!!.updateAll()
        assertEquals(3, tiles)
        now += 20_000L
        GlucoseValueRefreshAccess.get()!!.updateAll()
        assertEquals(3, tiles)
        assertEquals(0, theirs)
    }

    @Test
    fun ourFaceGoneUpstreamsRefreshRunsOnceAtOnceAndThenAsBefore() {
        NoComplicationRefresh.claim()
        NoComplicationRefresh.faceStarted()
        NoComplicationRefresh.faceStopped()
        assertFalse(NoComplicationRefresh.faceOn)
        assertEquals(1, theirs)
        GlucoseValueRefreshAccess.get()!!.updateAll()
        assertEquals(2, theirs)
        // a second stop never goes below zero
        NoComplicationRefresh.faceStopped()
        NoComplicationRefresh.faceStarted()
        assertTrue(NoComplicationRefresh.faceOn)
    }

    @Test
    fun theTileGap() {
        assertTrue(NoComplicationRefresh.tileDue(Long.MIN_VALUE, 0L))
        assertFalse(NoComplicationRefresh.tileDue(0L, NoComplicationRefresh.TILE_MIN_GAP_MS - 1))
        assertTrue(NoComplicationRefresh.tileDue(0L, NoComplicationRefresh.TILE_MIN_GAP_MS))
        assertTrue(NoComplicationRefresh.tileDue(10_000L, 0L)) // the clock went back
    }

    @Test
    fun aFailingRefreshNeverThrows() {
        GlucoseValueRefreshAccess.register(object : GlucoseValueRefresh {
            override fun updateAll() = throw IllegalStateException("theirs failed")
        })
        NoComplicationRefresh.claim()
        NoComplicationRefresh.updateAll()
        NoComplicationRefresh.faceStarted()
        NoComplicationRefresh.tileUpdate = { throw IllegalStateException("tile failed") }
        NoComplicationRefresh.updateAll()
        NoComplicationRefresh.faceStopped()
    }
}
