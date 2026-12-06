package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fix batch F12: ao (never-released latch at the counter), the "left the car" state, ap (glass-front counter). */
class F12EngineTest {
    private val ap = "a0:00:00:00:00:01"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun snap(f: Feeder): EngineState = f.engine.snapshot()
    private fun steps(f: Feeder, tS: Int, n: Int) = f.engine.onSteps(StepUpdate(tS * 1000L, n)).also { f.events.addAll(it) }
    private fun act(f: Feeder, tS: Int, a: Activity, eventS: Int?) =
        f.engine.onActivity(ActivityUpdate(tS * 1000L, a, eventS?.let { it * 1000L })).also { f.events.addAll(it) }

    private val car = off(0.0, -12.0) // 12 m from the counter: never a displacement release

    /**
     * ao as the simulator produces it: drive (parked level 36), walk to the counter missed by activity recognition
     * with only 8 detected steps (no step release), so the drive's latch is never released; at the counter the
     * tablet reads [standC/N0]; an IN_VEHICLE (event time after the walk) arrives at 255 s; 3 steps per 30 s.
     */
    private fun ao(standAt: LatLon, standCn0: Float, standAcc: Float): Feeder {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..120 step 5) { // 12 parked samples (65..120 s): the level is full, then frozen
            f.gnss(t, 36f)
            f.fix(t, car)
        }
        steps(f, 122, 4)
        steps(f, 127, 4) // 8 steps: below latchReleaseSteps
        for (t in 130..1100 step 5) {
            if (t == 255) act(f, 255, Activity.IN_VEHICLE, eventS = 250)
            if (t >= 200 && t % 30 == 0) steps(f, t, 3) // shuffling: never 10 steps in 30 s
            f.gnss(t, standCn0)
            f.fix(t, standAt, acc = standAcc)
        }
        return f
    }

    @Test
    fun aoNeverReleasedRepAtTheCounterIsNeverLotOnly() {
        val f = ao(BASE, standCn0 = 32f, standAcc = 20f)
        val s0 = snap(f)
        assertTrue(s0.vehicleLatched) // never released: walk missed, 8 steps, 12 m
        assertEquals(car, s0.parkAnchor) // F11: the IN_VEHICLE re-latched here, anchored at the counter
        assertTrue(s0.parkedCn0.isNotEmpty() && s0.parkedCn0.all { it == 36f }) // F11: cleared by that re-latch
        assertTrue(s0.visit!!.possibleStatusOnlyMs >= 300_000L)
        f.events.addAll(f.engine.closeOpenVisitNow(1_100_000L))
        val s = f.closed().single()
        assertEquals(VisitStatus.UNVERIFIED, s.status) // F11: LOT_ONLY
        assertEquals(0L, s.insideSeconds) // never inside time
    }

    @Test
    fun repSittingInTheCarAtTheParkedLevelGetsNoCredit() {
        // the control: the same inputs with the tablet in the car (C/N0 at the parked level) stay LOT_ONLY
        val f = ao(car, standCn0 = 36f, standAcc = 8f)
        assertEquals(0L, snap(f).visit!!.possibleStatusOnlyMs)
        f.events.addAll(f.engine.closeOpenVisitNow(1_100_000L))
        assertEquals(VisitStatus.LOT_ONLY, f.closed().single().status)
    }

    @Test
    fun leftCarStateEndsOnlyWithAFixAboveTheVehicleGate() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..115 step 5) f.fix(t, PARK)
        steps(f, 118, 6)
        steps(f, 122, 6) // step release: the rep left the car
        assertTrue(snap(f).leftCarNoDrive)
        f.fix(125, PARK, speed = 2.0f) // walking briskly by the car (below the vehicle gate)
        act(f, 128, Activity.IN_VEHICLE, eventS = 127) // released 6 s ago, moving: F11 latched here
        assertFalse(snap(f).vehicleLatched)
        assertTrue(snap(f).vehicleArmed)
        f.fix(130, off(0.0, -40.0), speed = 8f) // a real drive
        assertTrue(snap(f).vehicleLatched)
        assertFalse(snap(f).leftCarNoDrive)
    }

    // ------------------------------------------------------------------ ap

    @Test
    fun aDriftingIndoorFixNearTheCarDoesNotCutAtAGlassFrontCounter() {
        // ap: drop seen at the back (25 vs parked 34), walk to a counter by the glass reading the parked level (34),
        // one indoor fix drifts onto the car (accuracy 20 m) inside the return window. F11 cut the interval at the
        // walk on that single fix; F12 needs a majority of >= 3 fixes conclusively at the car.
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..115 step 5) {
            f.gnss(t, 34f)
            f.fix(t, PARK)
        }
        steps(f, 118, 6)
        steps(f, 122, 6)
        f.act(124, Activity.ON_FOOT)
        for (t in 125..595 step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        val counter = off(0.0, -20.0) // inside the 25 m radius, by the "glass"
        for (t in 600..900 step 5) {
            if (t in 600..610) steps(f, t, 6)
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.gnss(t, if (t <= 610) 25f else 34f)
            if (t == 650) f.fix(t, PARK, acc = 20f) else f.fix(t, if (t <= 610) BASE else counter, acc = 20f)
        }
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty())
        assertFalse(snap(f).parkedReturnBlocked)
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
    }

    @Test
    fun f12StateRoundTripsAndOldSnapshotsDecode() {
        val f = ao(BASE, standCn0 = 32f, standAcc = 20f)
        act(f, 1101, Activity.ON_FOOT, eventS = 1101)
        val s = snap(f)
        assertTrue(s.leftCarNoDrive)
        val json = EngineStateJson.encode(s)
        assertEquals(s, EngineStateJson.decode(json))
        val i = json.indexOf(",\"left_car_no_drive\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertFalse(old.leftCarNoDrive)
        assertEquals(0, old.returnWinFixes)
        assertNull(old.returnWalkStartMs)
    }
}
