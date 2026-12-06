package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Regression tests for fix batch F1 (L2, L3, GNSS baseline age, jitter-robust derived speed). */
class F1FixesTest {
    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))

    // ---- L2
    @Test
    fun lotOnlyStopBetweenTwoSitesIsNotAmbiguous() {
        val f = feeder(testSite("s1"), testSite("s2", at = off(10.0, 0.0)))
        f.act(0, Activity.STILL)
        for (t in 60..1260 step 5) f.fix(t, off(5.0, -60.0))
        f.act(1265, Activity.IN_VEHICLE)
        for (t in 1265..1500 step 5) f.fix(t, off(5.0, -60.0 - (t - 1265) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertEquals(VisitStatus.LOT_ONLY, v.status)
        assertEquals(0L, v.insideSeconds)
        assertFalse(v.ambiguous)
        assertEquals(2, v.candidates.size) // still reported for review
    }

    // ---- L3
    @Test
    fun afterGapEndInsideNeedsANewSustainedRun() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 200)
        for (t in 230..590 step 30) f.tick(t)
        // GAP_START closed the open interval at the last good fix
        assertEquals(TrackerState.ON_LOT, f.engine.currentStatus().state)
        for (t in 600..630 step 5) { // only 30 s of high score after GAP_END
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        assertEquals(TrackerState.ON_LOT, f.engine.currentStatus().state)
        for (t in 635..760 step 5) {
            f.gnss(t, 40f)
            f.fix(t, off(0.0, 45.0))
        }
        f.act(765, Activity.IN_VEHICLE)
        for (t in 765..900 step 5) f.fix(t, off(0.0, 45.0 + (t - 765) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertEquals(listOf(Pair(125_000L, 200_000L)), v.insideIntervals)
        assertEquals(75L, v.insideSeconds)
        assertEquals(400L, v.gapSeconds)
        assertEquals(1, f.transitions(TransitionKind.INSIDE_ENTER).size)
    }

    // ---- GNSS baseline age cap
    private fun baselineThenStill(f: Feeder) {
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 1, 5, stepS = 1)
        f.act(6, Activity.ON_FOOT) // out of the car (an F3 vehicle latch would gate a STILL rep)
    }

    @Test
    fun gnssBaselineOlderThanTwoHoursIsUnknown() {
        val fresh = feeder(testSite("s1"))
        baselineThenStill(fresh)
        fresh.gnss(7000, 25f)
        fresh.fix(7001, off(0.0, 25.0))
        assertEquals((0.45 * 0.5 + 0.20) / 0.65, fresh.score()!!, 1e-3)

        val old = feeder(testSite("s1"))
        baselineThenStill(old)
        old.gnss(7250, 25f)
        old.fix(7251, off(0.0, 25.0))
        assertEquals(0.5, old.score()!!, 1e-3) // geo only

        // same after a snapshot/restore (e.g. yesterday's state restored this morning)
        val a = feeder(testSite("s1"))
        baselineThenStill(a)
        val restored = feeder(testSite("s1"))
        restored.engine.restore(EngineStateJson.decode(EngineStateJson.encode(a.engine.snapshot())))
        restored.gnss(9000, 25f)
        restored.fix(9001, off(0.0, 25.0))
        assertEquals(0.5, restored.score()!!, 1e-3)
    }

    // ---- derived speed
    @Test
    fun nullSpeedIndoorJitterDoesNotBlockInside() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..120 step 5) {
            f.gnss(t, 40f)
            f.fix(t, PARK, acc = 5f, speed = null)
        }
        // indoors: 24 m jumps every 5 s (4.8 m/s pairwise) with 25 m accuracy and no reported speed
        for (t in 125..400 step 5) {
            f.gnss(t, 25f)
            f.fix(t, if ((t / 5) % 2 == 0) off(12.0, 0.0) else off(-12.0, 0.0), acc = 25f, speed = null)
        }
        assertEquals(1, f.transitions(TransitionKind.LOT_ARRIVE).size)
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single()
        // F6 (N6): displacement release at 155 s (far fixes 125..155 s); entry is never backdated before it
        // (was 125 s, the first far fix, before F6)
        assertEquals(155_000L, enter.tMs)
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
    }

    @Test
    fun nullSpeedDriveByStillRejected() {
        val f = feeder(testSite("s1"))
        // no activity information at all: speed alone must reject the drive-by
        for (k in 0..13) f.fix(5 * k, off(0.0, -400.0 + 60.0 * k), acc = 15f, speed = null)
        assertTrue(f.events.none { it is EngineEvent.Transition }, "events=${f.events}")
    }

    @Test
    fun nullSpeedRedLightNeverInside() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        for (k in 0..6) f.fix(5 * k, off(-360.0 + 60.0 * k, -40.0), acc = 8f, speed = null) // arrive at (0,-40) at 30 s
        for (t in 35..80 step 5) f.fix(t, off(0.0, -40.0), acc = 8f, speed = null) // red light
        for (k in 1..40) f.fix(80 + 5 * k, off(60.0 * k, -40.0), acc = 8f, speed = null)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
        for (v in f.closed()) {
            assertEquals(VisitStatus.LOT_ONLY, v.status)
            assertEquals(0L, v.insideSeconds)
        }
    }

    @Test
    fun preF1SnapshotWithoutRecentFixesStillDecodes() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 200)
        val json = EngineStateJson.encode(f.engine.snapshot())
        val start = json.indexOf(",\"recent_fixes\":")
        assertTrue(start > 0)
        val legacy = json.substring(0, start) + "}" // recent_fixes is the last key
        val decoded = EngineStateJson.decode(legacy)
        assertTrue(decoded.recentFixes.isEmpty())
        assertEquals(f.engine.snapshot().visit, decoded.visit)
        val g = feeder(testSite("s1"))
        g.engine.restore(decoded)
        g.gnss(205, 25f)
        g.fix(205, BASE)
        assertEquals(TrackerState.INSIDE, g.engine.currentStatus().state)
    }
}
