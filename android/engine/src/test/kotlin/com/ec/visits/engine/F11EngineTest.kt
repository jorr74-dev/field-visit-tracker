package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fix batch F11 (R5): H-A armed time-out at the counter, H-B exit cap episode choice, close with an open gap,
 * glass-front coverage after a step release, debugSnapshot, persistence. M-1 tests are in F10EngineTest.
 */
class F11EngineTest {
    private val ap = "a0:00:00:00:00:01"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun snap(f: Feeder): EngineState = f.engine.snapshot()
    private fun visit(f: Feeder): VisitData = snap(f).visit!!
    private fun steps(f: Feeder, tS: Int, n: Int) = f.engine.onSteps(StepUpdate(tS * 1000L, n)).also { f.events.addAll(it) }
    private fun act(f: Feeder, tS: Int, a: Activity, eventS: Int?) =
        f.engine.onActivity(ActivityUpdate(tS * 1000L, a, eventS?.let { it * 1000L })).also { f.events.addAll(it) }

    /** Drive (baseline 40), park at PARK (parked level [parked]), walk missed by AR, step release at 122 s. */
    private fun stepReleasedAtPark(parked: Float, site: Site = testSite("s1")): Feeder {
        val f = feeder(site)
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..115 step 5) {
            f.gnss(t, parked)
            f.fix(t, PARK)
        }
        steps(f, 118, 6)
        steps(f, 122, 6)
        assertTrue(snap(f).stepReleased)
        return f
    }

    private fun driveOff(f: Feeder, inVehicleAt: Int, until: Int) {
        f.act(inVehicleAt, Activity.IN_VEHICLE)
        for (t in inVehicleAt + 5..until step 5) {
            f.gnss(t, 40f)
            f.fix(t, off(0.0, (t - inVehicleAt) * 10.0), speed = 10f)
        }
    }

    // ------------------------------------------------------------------ item 1: H-A

    @Test
    fun armedTimeoutAtTheCounterStaysArmedAndTheVisitIsNeverLotOnly() {
        // R5 H-A sequence: ag-type visit (no AP, missed walk, step release), an IN_VEHICLE timed after the release
        // arms before INSIDE_ENTER, then fewer than 10 steps per 30 s. F10 latched at the counter at the time-out
        // (anchor inside the store, score gated): ~120 s of status-only time, LOT_ONLY.
        val f = stepReleasedAtPark(parked = 38f)
        for (t in 125..145 step 5) {
            f.gnss(t, 30f)
            f.fix(t, BASE)
        }
        act(f, 150, Activity.IN_VEHICLE, eventS = 148) // after the release: not stale; released + stopped: arms
        assertTrue(snap(f).vehicleArmed)
        for (t in 150..1100 step 5) {
            if (t % 30 == 0) steps(f, t, 3) // shuffling at the counter: never 10 steps in 30 s
            f.gnss(t, 30f)
            f.fix(t, BASE)
        }
        val s0 = snap(f)
        assertFalse(s0.vehicleLatched)
        assertTrue(s0.vehicleArmed)
        assertNull(s0.parkAnchor)
        assertTrue(s0.parkedCn0.all { it == 38f }) // never learned from indoor readings
        assertTrue(visit(f).possibleStatusOnlyMs >= 300_000L)
        f.events.addAll(f.engine.closeOpenVisitNow(1_100_000L))
        val s = f.closed().single()
        assertEquals(VisitStatus.UNVERIFIED, s.status)
        assertEquals(0L, s.insideSeconds)
    }

    @Test
    fun armedTimeoutOutsideAfterAReleaseStaysArmedUntilARealDrive() {
        // F11 asserted a latch at the time-out here. F12 (changed by design, orchestrator principle): the step
        // release proved the rep left the car, so an IN_VEHICLE alone never latches; stopped time at the site
        // keeps crediting the status-only accumulator; the first fix above the vehicle gate latches (a real drive)
        val f = stepReleasedAtPark(parked = 38f)
        val away = off(0.0, -100.0) // in the lot, nowhere near inside
        for (t in 125..145 step 5) {
            f.gnss(t, 38f)
            f.fix(t, away)
        }
        act(f, 150, Activity.IN_VEHICLE, eventS = 148)
        for (t in 150..400 step 5) {
            f.gnss(t, 38f)
            f.fix(t, away)
        }
        val s = snap(f)
        assertFalse(s.vehicleLatched)
        assertTrue(s.vehicleArmed && s.leftCarNoDrive)
        assertTrue(s.visit!!.possibleStatusOnlyMs >= 240_000L) // 150..400 s stopped at the site
        assertTrue(s.parkedCn0.all { it == 38f }) // only the drive's parked level
        driveOff(f, 405, 700)
        assertTrue(snap(f).latchByDrive) // a fix above the vehicle gate is a real drive
        assertFalse(snap(f).leftCarNoDrive)
    }

    @Test
    fun aLatchFromInVehicleAloneNeverLearnsAParkedLevel() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE) // fresh engine: latches, but no fix above the vehicle gate
        for (t in 10..200 step 5) {
            f.gnss(t, 30f)
            f.fix(t, PARK)
        }
        val s = snap(f)
        assertTrue(s.vehicleLatched)
        assertFalse(s.latchByDrive)
        assertTrue(s.parkedCn0.isEmpty())
    }

    // ------------------------------------------------------------------ item 2: H-B

    /** Parked level 40, walk in (steps 118/122, ON_FOOT 124), inside at the anchor with C/N0 25 until [untilS]. */
    private fun insideWithSteps(untilS: Int, stepsAt: (Int) -> Int = { 0 }): Feeder {
        val f = feeder(testSite("s1", wifi = listOf(ap))) // AP learned (only heard where a test scans)
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..115 step 5) {
            f.gnss(t, 40f)
            f.fix(t, PARK)
        }
        steps(f, 118, 6)
        steps(f, 122, 6)
        f.act(124, Activity.ON_FOOT)
        for (t in 125..untilS step 5) {
            val n = stepsAt(t)
            if (n > 0) steps(f, t, n)
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        return f
    }

    @Test
    fun browsingWithStepsEveryTwentySecondsDoesNotPullTheExitBack() {
        // steps every 20 s from 300 s to the walk out (1500..1510 s): one merged episode 300..1510 s
        val f = insideWithSteps(1510) { t -> if ((t in 300..1499 && t % 20 == 0) || t in 1500..1510) 6 else 0 }
        driveOff(f, 1515, 1800)
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(1_420_000L, exit.tMs) // last step 1510 s - 90 s (F9/F10: 300 s, the start of browsing)
        assertEquals(VisitStatus.CONFIRMED, f.closed().single().status)
    }

    @Test
    fun indoorEvidenceAfterEveryWalkMeansNoCap() {
        // the other direction: after the walk the tablet still reads indoor C/N0 at the inside fix (indistinguishable
        // from being inside): fail toward the real visit, the interval runs to the arm time (F9/F10: cut at 1000 s)
        val f = insideWithSteps(1900) { t -> if (t in 1000..1010) 6 else 0 }
        driveOff(f, 1905, 2100)
        assertEquals(1_905_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
    }

    @Test
    fun theEarliestQualifyingWalkIsUsedNotTheLatestBurst() {
        // walk out at 1000 s, then (in the car, no indoor evidence) bursts at 1300 s and 1600 s
        val f = insideWithSteps(1010) { t -> if (t in 1000..1010) 6 else 0 }
        for (t in 1015..1900 step 5) {
            if (t in 1300..1310 || t in 1600..1610) steps(f, t, 4)
            if (t % 30 == 0) f.wifi(t, ap to -65)
            f.gnss(t, 40f) // the parked level
            f.fix(t, off(0.0, -30.0), acc = 30f)
        }
        // still open in the car: the store AP through the glass keeps the score ~0.53, no indoor evidence
        assertTrue(visit(f).insideStartMs != null)
        assertEquals(3, snap(f).intervalWalks.size)
        driveOff(f, 1905, 2100)
        assertEquals(1_000_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
    }

    // ------------------------------------------------------------------ item 4: close with an open gap

    @Test
    fun closeWithAnOpenGapIsTrackingGapUnlessConfirmedInsideExists() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..120 step 5) f.fix(t, PARK) // a stop with no inside time
        f.tick(430) // 310 s without a fix: GAP_START
        val s = f.engine.closeOpenVisitNow(600_000L).filterIsInstance<EngineEvent.VisitClosed>().single().summary
        assertEquals(VisitStatus.TRACKING_GAP, s.status) // F10: LOT_ONLY
        val g = feeder(testSite("s1"))
        driveParkAndGoInside(g, 300) // 175 s confirmed inside
        g.tick(610)
        val c = g.engine.closeOpenVisitNow(900_000L).filterIsInstance<EngineEvent.VisitClosed>().single().summary
        assertEquals(VisitStatus.CONFIRMED, c.status)
    }

    // ------------------------------------------------------------------ item 5: lost coverage (R5)

    @Test
    fun glassFrontStoreWithNoDropAfterAStepReleaseStaysAtLeastUnverified() {
        // small unit, store AP learned, C/N0 inside equal to the parked level (no measurable drop), geometry at the
        // glass vetoed by the parked level: no INSIDE_ENTER, but the visit must not end LOT_ONLY
        val unit = testSite("u1", insideRadiusM = 5.0, wifi = listOf(ap))
        val f = feeder(unit)
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        val car = off(0.0, -22.0)
        for (t in 60..200 step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.gnss(t, 30f)
            f.fix(t, car, acc = 26f)
        }
        steps(f, 205, 12)
        for (t in 210..600 step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.gnss(t, 30f)
            f.fix(t, off(0.0, -15.0), acc = 26f) // just outside the unit, at the glass
        }
        driveOff(f, 605, 900)
        val s = f.closed().single()
        assertNotEquals(VisitStatus.LOT_ONLY, s.status)
        assertTrue(s.status == VisitStatus.UNVERIFIED || s.status == VisitStatus.CONFIRMED)
    }

    // ------------------------------------------------------------------ item 6: debugSnapshot

    @Test
    fun debugSnapshotReportsTheGateState() {
        val f = stepReleasedAtPark(parked = 38f)
        val d = f.engine.debugSnapshot()
        for (k in listOf(
            "latched", "armed", "step_released", "park_anchor", "parked_cn0_level", "top4_cn0", "score",
            "possible_inside_ms", "possible_status_only_ms", "walk_episodes",
        )) assertTrue(k in d, "missing $k")
        assertEquals("false", d["latched"])
        assertEquals("true", d["step_released"])
        assertEquals("38.00", d["parked_cn0_level"])
        assertEquals("0", d["walk_episodes"])
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun f11StateRoundTripsAndOldSnapshotsDecode() {
        val f = insideWithSteps(1010) { t -> if (t in 1000..1010) 6 else 0 }
        val s = snap(f)
        assertTrue(s.latchByDrive && s.intervalWalks.isNotEmpty() && s.lastIndoorEvidenceMs != null && s.lastNearCarFixMs != null)
        val json = EngineStateJson.encode(s)
        assertEquals(s, EngineStateJson.decode(json))
        val i = json.indexOf(",\"latch_by_drive\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertFalse(old.latchByDrive)
        assertTrue(old.intervalWalks.isEmpty())
        assertNull(old.lastIndoorEvidenceMs)
        assertNull(old.lastNearCarFixMs)
    }
}
