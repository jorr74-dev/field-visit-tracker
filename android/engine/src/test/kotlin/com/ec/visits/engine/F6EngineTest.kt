package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fix batch F6 (review r3: N1, N2, N3/N7, N5, N6, N11, N12, lastInsideEvidenceMs). */
class F6EngineTest {
    private val ap = "3c:52:82:11:22:33"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun visit(f: Feeder): VisitData = f.engine.snapshot().visit!!
    private fun latched(f: Feeder) = f.engine.snapshot().vehicleLatched

    private fun driveOff(f: Feeder, fromS: Int, from: LatLon = PARK) {
        f.act(fromS, Activity.IN_VEHICLE)
        for (t in fromS..fromS + 200 step 5) f.fix(t, off(0.0, -60.0 - (t - fromS) * 10.0, from), speed = 10f)
    }

    // ------------------------------------------------------------------ 1: N1 latched-but-stopped tablet use

    /** Never released (missed walk, rep near the car): tablet on 100..100+useS s. */
    private fun latchedStopWithTabletUse(useS: Int): Feeder {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..400 step 5) {
            if (t == 100) f.use(100, true)
            if (t == 100 + useS) f.use(t, false)
            f.fix(t, PARK)
        }
        return f
    }

    @Test
    fun latchedStoppedTabletUseIsNeverLotOnlyButAddsNothingElse() {
        val f = latchedStopWithTabletUse(150)
        assertTrue(latched(f))
        val v = visit(f)
        assertEquals(150_000L, v.inUseLatchedStoppedMs)
        assertEquals(0L, v.inUseOutOfVehicleMs) // never seeding, never roof
        assertEquals(0L, v.inUseRoofMs)
        assertTrue(v.tabletWifiCounts.isEmpty())
        driveOff(f, 405)
        val s = f.closed().single()
        assertEquals(VisitStatus.UNVERIFIED, s.status)
        assertEquals(0L, s.insideSeconds) // never inside time
        assertTrue("tablet_use" in s.signalsUsed)
        assertTrue(f.events.none { it is EngineEvent.WifiProposal })
        // below tabletUseMinS it stays LOT_ONLY
        val g = latchedStopWithTabletUse(100)
        driveOff(g, 405)
        assertEquals(VisitStatus.LOT_ONLY, g.closed().single().status)
    }

    @Test
    fun latchedTabletUseWhileMovingIsNotCounted() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK) // visit opens at 40 s
        for (t in 65..200 step 5) {
            f.fix(t, off(0.0, -60.0 + (t - 60) * 0.1), speed = 2.0f) // creeping: >= stopSpeedMps (1.5 m/s)
            if (t == 65) f.use(66, true) // screen on once the car is already creeping
        }
        assertTrue(latched(f))
        assertEquals(0L, visit(f).inUseLatchedStoppedMs)
    }

    // ------------------------------------------------------------------ 2: N2 late / stray IN_VEHICLE

    @Test
    fun strayInVehicleWhileInsideArmsAndNeverAnchorsInTheStore() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300) // inside since 125 s
        f.act(305, Activity.IN_VEHICLE) // late transition stamped while the rep is inside
        assertFalse(latched(f))
        assertTrue(f.engine.snapshot().vehicleArmed)
        for (t in 305..420 step 5) {
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        assertFalse(latched(f))
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty()) // interval not cut, score not gated
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
        // F8 (R4 H1): after armedLatchAfterS (120 s) without ON_FOOT or steps the open interval ends at the arm time.
        // F11 (R5 H-A; changed by design, approved): the rep still looks inside (possible-inside run, indoor C/N0),
        // so the engine stays armed instead of latching with a park anchor inside the store (F8 asserted
        // parkAnchor == BASE here, which is what let a real visit end LOT_ONLY).
        f.gnss(425, 25f)
        f.fix(425, BASE)
        assertFalse(latched(f))
        assertTrue(f.engine.snapshot().vehicleArmed)
        assertEquals(305_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
        assertNull(f.engine.snapshot().parkAnchor)
        val statusOnlyBefore = visit(f).possibleStatusOnlyMs
        for (t in 430..600 step 5) {
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        assertFalse(latched(f)) // still armed: the gate stays, the status-only accumulator keeps crediting
        assertTrue(visit(f).possibleStatusOnlyMs > statusOnlyBefore)
        assertEquals(1, f.transitions(TransitionKind.INSIDE_ENTER).size)
        assertTrue(f.engine.snapshot().parkedCn0.all { it == 40f }) // only the parked (drive) level, never indoor
    }

    @Test
    fun armedStateLatchesAtOnceWhenTheCarReallyMoves() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300)
        f.act(305, Activity.IN_VEHICLE)
        f.fix(310, off(0.0, 40.0), speed = 8f) // above the vehicle gate
        assertTrue(latched(f))
        assertEquals(305_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
    }

    @Test
    fun inVehicleLongAfterReleaseArmsButShortlyAfterLatches() {
        fun run(inVehicleAt: Int, lastSpeed: Float = 0f): Feeder {
            val f = feeder(testSite("s1"))
            f.act(0, Activity.IN_VEHICLE)
            for (t in 10..60 step 5) f.fix(t, PARK)
            f.act(62, Activity.ON_FOOT)
            val away = off(0.0, -35.0) // not inside, 25 m from the car
            for (t in 65 until inVehicleAt step 5) f.fix(t, away, speed = if (t + 5 >= inVehicleAt) lastSpeed else 0f)
            f.act(inVehicleAt, Activity.IN_VEHICLE)
            return f
        }
        // released 38 s ago but moving (2 m/s, at/above stopSpeedMps): F6-F11 latched here. F12 (changed by design,
        // orchestrator principle): the ON_FOOT release proved the rep left the car and no fix above the vehicle gate
        // has been seen since, so the IN_VEHICLE only arms; the first fix above the gate latches
        val moving = run(100, lastSpeed = 2.0f)
        assertFalse(latched(moving))
        assertTrue(moving.engine.snapshot().vehicleArmed)
        moving.fix(105, off(0.0, 20.0), speed = 8f)
        assertTrue(latched(moving))
        // F7 (item 3): released 38 s ago and stopped: arms only (F6 latched here; changed by design)
        val stoppedSoon = run(100)
        assertFalse(latched(stoppedSoon))
        assertTrue(stoppedSoon.engine.snapshot().vehicleArmed)
        val armed = run(205) // released 143 s ago: arms only
        assertFalse(latched(armed))
        assertTrue(armed.engine.snapshot().vehicleArmed)
    }

    // ------------------------------------------------------------------ 3: N7 re-latch clears seeding evidence

    @Test
    fun reLatchClearsTabletSeedingEvidence() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK) // anchor 10 s
        f.use(62, true)
        for (t in 65..200 step 5) { // released by displacement at 95 s
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.fix(t, BASE)
        }
        assertFalse(latched(f))
        assertTrue(visit(f).tabletWifiCounts.isNotEmpty() && visit(f).tabletGeoN > 0)
        for (t in 205..215 step 5) f.fix(t, PARK) // back at the car: F4 re-latch at the third fix
        assertTrue(latched(f))
        assertTrue(visit(f).tabletWifiCounts.isEmpty())
        assertEquals(0, visit(f).tabletGeoN)
        assertEquals(0.0, visit(f).tabletGeoSum, 0.0)
    }

    // ------------------------------------------------------------------ 6: N11 fresh engine is not protected

    @Test
    fun freshEngineLatchesOnTheFirstFastFixOrInVehicle() {
        val f = feeder(testSite("s1"))
        f.fix(0, off(0.0, -500.0), speed = 8f) // no activity, never released
        assertTrue(latched(f))
        val g = feeder(testSite("s1"))
        g.act(0, Activity.IN_VEHICLE)
        assertTrue(latched(g))
        assertFalse(g.engine.snapshot().vehicleArmed)
    }

    // ------------------------------------------------------------------ 7: N12 baseline speed threshold

    @Test
    fun baselineAcceptsThreeToFiveMetresPerSecondAndRejectsBelowThree() {
        fun baselineSizeAfter(speed: Float): Int {
            val f = feeder(testSite("s1"))
            f.act(0, Activity.IN_VEHICLE)
            f.fix(10, off(0.0, -600.0), speed = speed)
            f.gnss(11, 40f)
            return f.engine.snapshot().gnssBaseline.size
        }
        assertEquals(1, baselineSizeAfter(4.0f)) // lot crawl in a car: same sky as driving
        assertEquals(1, baselineSizeAfter(4.9f))
        assertEquals(0, baselineSizeAfter(2.9f))
        assertEquals(0, baselineSizeAfter(0f)) // parked
    }

    // ------------------------------------------------------------------ 8: lastInsideEvidenceMs

    @Test
    fun lastInsideEvidenceFollowsInsideIntervalsAndCredits() {
        val f = feeder(testSite("s1"))
        assertNull(f.engine.currentStatus().lastInsideEvidenceMs) // no visit
        driveParkAndGoInside(f, 120)
        assertNull(f.engine.currentStatus().lastInsideEvidenceMs) // visit open on the lot, no evidence yet
        for (t in 125..300 step 5) {
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        assertEquals(300_000L, f.engine.currentStatus().lastInsideEvidenceMs) // inside interval open: "now"
        for (t in 305..420 step 5) {
            f.gnss(t, 40f)
            f.fix(t, off(0.0, 45.0))
        }
        assertEquals(305_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
        // interval end 305 s; the last possible-inside credit is also at 305 s (smoothed 0.65 there)
        assertEquals(305_000L, f.engine.currentStatus().lastInsideEvidenceMs)
    }

    @Test
    fun lastInsideEvidenceIgnoresLatchedTabletUse() {
        // F8 item 6 (changed by design; was 250 s in F6): a tablet used in a parked car must not keep tracking
        // alive past the work window, so latched (or armed) tablet time is not inside evidence
        val f = latchedStopWithTabletUse(150)
        assertNull(f.engine.currentStatus().lastInsideEvidenceMs)
        assertEquals(150_000L, visit(f).inUseLatchedStoppedMs) // still counts for the status rule
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun f6StateRoundTripsAndOldSnapshotsDecode() {
        val f = latchedStopWithTabletUse(150)
        f.act(401, Activity.IN_VEHICLE)
        val snap = f.engine.snapshot()
        val json = EngineStateJson.encode(snap)
        assertEquals(snap, EngineStateJson.decode(json))
        // visit-level F6 keys are the last block of the visit object
        val i = json.indexOf(",\"in_use_latched_stopped_ms\":")
        val j = json.indexOf('}', json.indexOf("\"last_tablet_credit_ms\":"))
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertEquals(0L, old.visit!!.inUseLatchedStoppedMs)
        assertNull(old.visit!!.lastTabletCreditMs)
        val k = json.indexOf(",\"vehicle_armed\":")
        val k2 = json.indexOf(",\"recent_fixes\":")
        assertTrue(k > 0 && k2 > k)
        assertFalse(EngineStateJson.decode(json.substring(0, k) + json.substring(k2)).vehicleArmed)
    }
}
