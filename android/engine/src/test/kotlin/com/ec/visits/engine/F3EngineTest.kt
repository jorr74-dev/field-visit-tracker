package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fix batch F3: vehicle latch (H1), possible-inside runs (M1), departure accuracy (M2), inradius (M3), L1-L4. */
class F3EngineTest {
    private val ap = "3c:52:82:00:00:01"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))

    private fun baseline(f: Feeder) {
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50) // F5: the baseline needs fixes faster than gnssBaselineMinSpeedMps (3 m/s)
    }

    // ------------------------------------------------------------------ H1 vehicle latch

    /** Car parked 10 m from a small no-footprint "store" (inside radius 5 m), Wi-Fi strong, full GNSS drop. */
    private fun parkedCarWithStrongEvidence(activityAfterParking: Activity): Feeder {
        val f = feeder(testSite("s1", wifi = listOf(ap), insideRadiusM = 5.0))
        baseline(f)
        f.act(55, activityAfterParking)
        val car = off(0.0, -10.0)
        for (t in 60..660 step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -60)
            f.gnss(t, 30f)
            f.fix(t, car, acc = 10f)
        }
        return f
    }

    @Test
    fun latchGatesARepSittingInTheParkedCar() {
        val f = parkedCarWithStrongEvidence(Activity.STILL)
        assertTrue(f.engine.snapshot().vehicleLatched)
        assertEquals(0.0, f.score()!!, 1e-9)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
        assertEquals(0L, f.engine.snapshot().visit!!.possibleInsideMs)
        f.act(665, Activity.IN_VEHICLE)
        for (t in 665..900 step 5) f.fix(t, off(0.0, -10.0 - (t - 665) * 10.0), acc = 10f, speed = 10f)
        val v = f.closed().single()
        assertEquals(VisitStatus.LOT_ONLY, v.status)
        assertEquals(0L, v.insideSeconds)
    }

    @Test
    fun withoutTheLatchTheSameEvidenceWouldReadInside() {
        // control for the test above: proves the latch, not the score, is what keeps the car outside
        val f = parkedCarWithStrongEvidence(Activity.ON_FOOT)
        assertFalse(f.engine.snapshot().vehicleLatched)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isNotEmpty())
    }

    @Test
    fun displacementReleaseWithMissedWalkAndBackdateFloor() {
        val f = feeder(testSite("s1"))
        baseline(f)
        f.act(55, Activity.STILL) // never ON_FOOT: activity recognition missed the walk
        for (t in 60..120 step 5) {
            f.gnss(t, 40f)
            f.fix(t, PARK) // anchor = PARK (0, -60)
        }
        f.gnss(125, 40f)
        f.fix(125, off(0.0, -40.0)) // 20 m from the anchor: far #1 (first far fix)
        f.gnss(130, 40f)
        f.fix(130, off(0.0, -25.0)) // far #2
        assertTrue(f.engine.snapshot().vehicleLatched)
        assertEquals(0.0, f.score()!!, 1e-9)
        for (t in 135..300 step 5) {
            f.gnss(t, 25f)
            f.fix(t, BASE) // far #3 at 135 s; F4 hold: the far fixes must span 30 s, so release at 155 s
        }
        assertFalse(f.engine.snapshot().vehicleLatched)
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single()
        // F6 (N6): never before the release itself (155 s); was 125 s (first far fix) before F6
        assertEquals(155_000L, enter.tMs)
        // F4: was 190 s under F3 (release at 135 s); scoring resumes at 155 s, smoothed run starts at 165 s
        assertEquals(210_000L, enter.detectedAtMs)
    }

    @Test
    fun inconclusiveFixDoesNotResetButNearFixDoes() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        f.fix(10, PARK) // anchor
        f.fix(15, off(0.0, -40.0)) // far #1
        f.fix(20, off(0.0, -35.0)) // far #2
        f.fix(25, off(0.0, -30.0), acc = 30f) // 30 m away but 1.5 x 30 = 45 m: inconclusive, skipped
        assertEquals(2, f.engine.snapshot().latchFarCount)
        f.fix(30, PARK) // back at the car: reset
        assertEquals(0, f.engine.snapshot().latchFarCount)
        assertNull(f.engine.snapshot().latchFirstFarMs)
        assertTrue(f.engine.snapshot().vehicleLatched)
    }

    @Test
    fun speedAloneSetsTheLatchWhenNoActivityIsAvailable() {
        val f = feeder(testSite("s1"))
        for (k in 0..6) f.fix(5 * k, off(-360.0 + 60.0 * k, -60.0), speed = 12f) // no activity updates at all
        assertTrue(f.engine.snapshot().vehicleLatched)
        for (t in 35..120 step 5) f.fix(t, PARK) // parked; anchor taken at 35 s
        assertEquals(PARK, f.engine.snapshot().parkAnchor)
        assertEquals(0.0, f.score()!!, 1e-9)
        for (t in 125..155 step 5) f.fix(t, BASE) // F4: far fixes must span 30 s (125..155)
        assertFalse(f.engine.snapshot().vehicleLatched) // released by displacement only
        // moving again (5 s after the release, not inside) re-latches and drops the anchor
        f.fix(160, BASE, speed = 8f)
        assertTrue(f.engine.snapshot().vehicleLatched)
        assertNull(f.engine.snapshot().parkAnchor)
    }

    @Test
    fun latchSurvivesSnapshotAndOldSnapshotsDecodeUnlatched() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.fix(10, PARK)
        f.fix(15, off(0.0, -40.0))
        val snap = f.engine.snapshot()
        assertTrue(snap.vehicleLatched)
        val json = EngineStateJson.encode(snap)
        assertEquals(snap, EngineStateJson.decode(json))
        // the F3 keys are written as one block just before "recent_fixes": cut the whole block
        val i = json.indexOf(",\"vehicle_latched\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        val legacy = json.substring(0, i) + json.substring(j)
        assertFalse(legacy.contains("park_anchor") || legacy.contains("possible_pending_ms"))
        val old = EngineStateJson.decode(legacy)
        assertFalse(old.vehicleLatched)
        assertNull(old.parkAnchor)
        assertEquals(0L, old.possiblePendingMs)
    }

    // ------------------------------------------------------------------ M1

    @Test
    fun scatteredHighScoresEarnNoPossibleInsideCredit() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        // alternate anchor (raw 1) and 60 m out (raw 0): smoothed oscillates ~0.39 / ~0.61 around 0.45
        for (t in 0..1200 step 5) f.fix(t, if ((t / 5) % 2 == 0) BASE else PARK)
        val v = f.engine.snapshot().visit!!
        assertEquals(0L, v.possibleInsideMs)
        f.act(1205, Activity.IN_VEHICLE)
        for (t in 1205..1400 step 5) f.fix(t, off(0.0, -60.0 - (t - 1205) * 10.0), speed = 10f)
        val s = f.closed().single()
        assertEquals(VisitStatus.LOT_ONLY, s.status)
        assertEquals(0L, s.insideSeconds)
    }

    @Test
    fun runShorterThanSixtySecondsIsNotCredited() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..40 step 10) f.fix(t, PARK) // raw 0; visit opens at 30 s
        for (t in 50..100 step 10) f.fix(t, off(0.0, 25.0)) // raw 0.5: run starts when smoothed >= 0.45
        assertEquals(0L, f.engine.snapshot().visit!!.possibleInsideMs)
        f.fix(110, PARK) // run broken before 60 s
        assertEquals(0L, f.engine.snapshot().visit!!.possibleInsideMs)
        assertEquals(0L, f.engine.snapshot().possiblePendingMs)
    }

    // ------------------------------------------------------------------ M2

    @Test
    fun wideFixFarAwayDoesNotDepartOrExit() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300)
        for (t in 310..400 step 10) { // 90 s of 150 m / 600 m-accuracy fixes (cell/Wi-Fi database fallback)
            f.gnss(t, 25f)
            f.fix(t, off(0.0, 150.0), acc = 600f)
        }
        assertNull(f.engine.snapshot().visit!!.departRunStartMs)
        for (t in 410..500 step 10) {
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        assertTrue(f.transitions(TransitionKind.LOT_DEPART).isEmpty())
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty())
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
    }

    private fun departWithMiddleFix(middle: LatLon, middleAcc: Float): Long {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..100 step 5) f.fix(t, PARK)
        f.fix(105, off(0.0, 140.0)) // clearly outside (140 - 4 > 120): departure run starts
        f.fix(110, middle, acc = middleAcc)
        for (t in 115..300 step 5) f.fix(t, off(0.0, 140.0))
        return f.transitions(TransitionKind.LOT_DEPART).single().tMs
    }

    @Test
    fun fixSpanningTheLotBoundaryNeitherStartsNorResetsDeparture() {
        assertEquals(105_000L, departWithMiddleFix(off(0.0, 115.0), 10f)) // 105..125: spans -> neutral
        assertEquals(115_000L, departWithMiddleFix(off(0.0, 100.0), 4f)) // 96..104: clearly in -> reset
    }

    // ------------------------------------------------------------------ M3

    @Test
    fun inradiusUsesInteriorDepthGrid() {
        val l = listOf(off(0.0, 0.0), off(60.0, 0.0), off(60.0, 10.0), off(10.0, 10.0), off(10.0, 60.0), off(0.0, 60.0))
        assertEquals(5.0, SiteGeom(testSite("L", footprint = l)).inradiusM, 0.01) // centroid estimate gave ~12
        val line = listOf(off(0.0, 0.0), off(10.0, 0.0), off(20.0, 0.0))
        val g = SiteGeom(testSite("line", footprint = line))
        assertFalse(g.hasFootprint)
        assertEquals(25.0, g.inradiusM, 0.0)
        val tiny = listOf(off(0.0, 0.0), off(2.0, 0.0), off(2.0, 2.0), off(0.0, 2.0)) // 4 m2
        val tg = SiteGeom(testSite("tiny", at = off(50.0, 50.0), footprint = tiny))
        assertFalse(tg.hasFootprint)
        assertEquals(off(50.0, 50.0), tg.anchor) // anchor falls back to lat/lon
    }

    // ------------------------------------------------------------------ L1

    @Test
    fun visitSurvivesItsSiteDisappearingFromARefresh() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300)
        f.engine.updateSites(emptyList())
        for (t in 305..500 step 5) {
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        assertTrue(f.transitions(TransitionKind.LOT_DEPART).isEmpty())
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
        f.act(505, Activity.IN_VEHICLE)
        for (t in 505..700 step 5) f.fix(t, off(0.0, (t - 505) * 10.0), speed = 10f)
        assertEquals("s1", f.closed().single().siteId)
        // after the close the site is really gone
        f.act(705, Activity.STILL)
        for (t in 705..800 step 5) f.fix(t, PARK)
        assertEquals(1, f.transitions(TransitionKind.LOT_ARRIVE).size)
    }

    // ------------------------------------------------------------------ L2

    @Test
    fun siteJsonClampsRadiiAndDropsFarFootprints() {
        val near = "[[33.5811, -111.8790], [33.5811, -111.8786], [33.5814, -111.8786]]"
        val swapped = "[[-111.8790, 33.5811], [-111.8786, 33.5811], [-111.8786, 33.5814]]"
        fun site(id: String, lot: String, inside: String, fp: String) =
            """{"site_id": "$id", "name": "x", "lat": 33.5812, "lon": -111.8788, "lot_radius_m": $lot,
               "inside_radius_m": $inside, "footprint": $fp, "footprint_quality": "UNIT"}"""
        val sites = SiteJson.parseSites(
            "[" + listOf(
                site("a", "1200", "1000", near),
                site("b", "5", "0.5", swapped),
                site("c", "150", "20", near),
            ).joinToString(",") + "]",
        )
        assertEquals(400.0, sites[0].lotRadiusM, 0.0)
        assertEquals(300.0, sites[0].insideRadiusM, 0.0)
        assertEquals(20.0, sites[1].lotRadiusM, 0.0)
        assertEquals(3.0, sites[1].insideRadiusM, 0.0)
        assertNull(sites[1].footprint)
        assertEquals(3, sites[0].footprint!!.size)
        assertEquals(150.0, sites[2].lotRadiusM, 0.0)
        assertEquals(20.0, sites[2].insideRadiusM, 0.0)
    }

    // ------------------------------------------------------------------ L3

    @Test
    fun nonFiniteInputsAreIgnoredAndNeverStored() {
        val f = feeder(testSite("s1"))
        f.fix(10, PARK)
        assertTrue(f.fix(15, PARK, acc = Float.NaN).isEmpty())
        assertTrue(f.fix(16, PARK, acc = Float.POSITIVE_INFINITY).isEmpty())
        assertTrue(f.engine.onLocation(LocationFix(17_000L, Double.NaN, BASE.lon, 4f, 0f)).isEmpty())
        assertTrue(f.engine.onLocation(LocationFix(18_000L, BASE.lat, Double.POSITIVE_INFINITY, 4f, 0f)).isEmpty())
        assertEquals(10_000L, f.engine.snapshot().lastFix!!.tMs)
        f.gnss(19, 30f)
        f.engine.onGnss(GnssSnapshot(20_000L, 8, Float.NaN))
        assertEquals(19_000L, f.engine.snapshot().lastGnss!!.tMs)
        val s = f.engine.snapshot()
        assertEquals(s, EngineStateJson.decode(EngineStateJson.encode(s)))
    }

    // ------------------------------------------------------------------ L4

    @Test
    fun derivedSpeedUsesCombinedAccuracyAndTrueMedian() {
        val f = feeder(testSite("s1"))
        for (k in 0..6) f.fix(5 * k, off(0.0, -100.0 + 15.0 * k), acc = 10f, speed = null) // 3 m/s crawl
        // pairs dt 5..30 s: (15k - hypot(10,10)) / 5k -> 0.17, 1.59, 2.06, 2.29, 2.43, 2.53; median 2.175
        assertEquals(2.175, f.engine.snapshot().lastSpeedMps!!.toDouble(), 0.01)
    }

    // ------------------------------------------------------------------ H2 pin

    @Test
    fun noSatelliteSnapshotIsFullIndoorEvidenceAndNotBaseline() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 1, 5, stepS = 1)
        f.engine.onGnss(GnssSnapshot(6_000L, 0, 0f)) // while driving: must not enter the baseline
        assertTrue(f.engine.snapshot().gnssBaseline.all { it.avgCn0DbHzTop4 > 0f })
        assertEquals(5, f.engine.snapshot().gnssBaseline.size)
        f.act(7, Activity.ON_FOOT)
        f.engine.onGnss(GnssSnapshot(8_000L, 0, 0f)) // indoors, nothing tracked (app H2 fix)
        f.fix(9, off(0.0, 25.0)) // geo 0.5
        assertEquals((0.45 * 0.5 + 0.20 * 1.0) / 0.65, f.score()!!, 1e-3)
    }
}
