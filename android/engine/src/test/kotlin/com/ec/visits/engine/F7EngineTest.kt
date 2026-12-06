package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fix batch F7: armed IN_VEHICLE credit, re-latch tablet rollback, step detector, closeOpenVisitNow. */
class F7EngineTest {
    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun visit(f: Feeder): VisitData = f.engine.snapshot().visit!!
    private fun latched(f: Feeder) = f.engine.snapshot().vehicleLatched
    private fun steps(f: Feeder, tS: Int, n: Int) = f.engine.onSteps(StepUpdate(tS * 1000L, n)).also { f.events.addAll(it) }

    /** Fresh engine, IN_VEHICLE then STILL (walk missed by activity recognition), parked at PARK (anchor 10 s). */
    private fun latchedAtPark(): Feeder {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK) // visit opens at 40 s
        return f
    }

    // ------------------------------------------------------------------ diagnosis 2 (af seed 11)

    @Test
    fun reLatchMovesRolledBackTabletTimeToTheStatusAccumulator() {
        val f = latchedAtPark()
        f.use(62, true)
        for (t in 65..200 step 5) f.fix(t, BASE) // far from 65 s: displacement release at 95 s
        assertFalse(latched(f))
        assertTrue(visit(f).inUseOutOfVehicleMs > 0)
        for (t in 205..215 step 5) f.fix(t, PARK) // F4 re-latch at 215 s rolls back the out-of-vehicle time
        assertTrue(latched(f))
        val v = visit(f)
        assertEquals(0L, v.inUseOutOfVehicleMs) // still never seeding
        // 62..95 s latched (33 s) + 95..215 s rolled back (120 s): F6 lost the 120 s, so 10 min of real use
        // inside a store with repeated false re-latches could end below the 120 s floor (af seed 11)
        assertEquals(153_000L, v.inUseLatchedStoppedMs)
    }

    // ------------------------------------------------------------------ item 2: step detector

    @Test
    fun tenStepsWithinThirtySecondsReleaseLikeOnFoot() {
        val f = latchedAtPark()
        steps(f, 62, 5)
        assertTrue(latched(f))
        steps(f, 66, 4) // 9 steps
        assertTrue(latched(f))
        steps(f, 70, 2) // 11 steps within 30 s
        assertFalse(latched(f))
        val s = f.engine.snapshot()
        assertEquals(Activity.ON_FOOT, s.activity)
        assertTrue(s.releasedByFoot)
        assertEquals(PARK, s.releasedAnchor) // same downstream rules: a return to the car can re-latch
        assertEquals(70_000L, s.latchReleasedAtMs)
        assertTrue(s.stepWindow.isEmpty())
    }

    @Test
    fun stepsSpreadBeyondTheWindowDoNotRelease() {
        val f = latchedAtPark()
        steps(f, 62, 5)
        f.fix(65, PARK)
        f.fix(70, PARK)
        f.fix(90, PARK)
        steps(f, 93, 5) // 5 + 5 but 31 s apart
        assertTrue(latched(f))
    }

    @Test
    fun stepsWhileDrivingAreIgnored() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.fix(10, off(0.0, -500.0), speed = 12f)
        for (t in 11..30) steps(f, t, 2) // road vibration: 40 "steps"
        assertTrue(latched(f))
        assertTrue(f.engine.snapshot().stepWindow.isEmpty())
    }

    @Test
    fun stepReleaseThenReturnToTheCarReLatchesAfterSixtySeconds() {
        val f = latchedAtPark()
        steps(f, 62, 12) // released by steps at 62 s, still standing at the car
        assertFalse(latched(f))
        for (t in 65..120 step 5) f.fix(t, PARK) // 55 s back at the anchor, no further steps
        assertFalse(latched(f))
        f.fix(125, PARK) // 60 s
        assertTrue(latched(f))
    }

    @Test
    fun stepsAreNeverASignal() {
        val f = latchedAtPark()
        steps(f, 62, 12)
        for (t in 65..400 step 5) f.fix(t, BASE)
        f.act(405, Activity.IN_VEHICLE)
        for (t in 405..600 step 5) f.fix(t, off(0.0, (t - 405) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertFalse("steps" in v.signalsUsed)
        assertTrue(v.insideSeconds > 0)
    }

    // ------------------------------------------------------------------ item 3: IN_VEHICLE soon after a release

    @Test
    fun inVehicleSoonAfterAReleaseWhileStoppedOnlyArms() {
        val f = latchedAtPark()
        steps(f, 62, 12) // released, walking in
        for (t in 65..85 step 5) f.fix(t, BASE)
        f.act(88, Activity.IN_VEHICLE) // 26 s after the release, before INSIDE_ENTER, stopped, no event time
        assertFalse(latched(f))
        assertTrue(f.engine.snapshot().vehicleArmed)
        // F8 (R4 H1; changed by design, F7 expected INSIDE by 300 s): while armed there is no new INSIDE_ENTER.
        // F11 (R5 H-A; changed by design, approved): after armedLatchAfterS the rep still has a possible-inside run
        // at the anchor, so the engine stays armed (F8 latched here with parkAnchor == BASE, inside the store)
        for (t in 90..205 step 5) f.fix(t, BASE)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
        assertFalse(latched(f))
        f.fix(210, BASE) // 122 s after arming
        assertFalse(latched(f))
        assertTrue(f.engine.snapshot().vehicleArmed)
        assertNull(f.engine.snapshot().parkAnchor)
        assertTrue(visit(f).possibleStatusOnlyMs > 0) // armed possible-inside time kept for the status floor
        assertEquals(0L, visit(f).possibleInsideMs)
        // F12 (changed by design; F11 asserted a latch here): the step release proved the rep left the car and no fix
        // above the vehicle gate has been seen since, so even without a possible-inside run the time-out never
        // latches; stopped time at the site keeps crediting the status-only accumulator. A real drive latches.
        val before = visit(f).possibleStatusOnlyMs
        for (t in 215..300 step 5) f.fix(t, off(0.0, -100.0))
        assertFalse(latched(f))
        assertTrue(visit(f).possibleStatusOnlyMs > before)
        f.fix(305, off(0.0, -150.0), speed = 8f)
        assertTrue(latched(f))
    }

    // ------------------------------------------------------------------ item 4: closeOpenVisitNow

    @Test
    fun closeOpenVisitNowClosesAtTheLastFix() {
        val f = feeder(testSite("s1"))
        assertTrue(f.engine.closeOpenVisitNow(1_000L).isEmpty()) // no visit: no-op
        driveParkAndGoInside(f, 300)
        // F8 item 5: the default is now "status rule decides"; TRACKING_GAP must be asked for explicitly
        val ev = f.engine.closeOpenVisitNow(3_000_000L, VisitStatus.TRACKING_GAP)
        val exit = ev.filterIsInstance<EngineEvent.Transition>().single { it.kind == TransitionKind.INSIDE_EXIT }
        assertEquals(300_000L, exit.tMs)
        val depart = ev.filterIsInstance<EngineEvent.Transition>().single { it.kind == TransitionKind.LOT_DEPART }
        assertEquals(300_000L, depart.tMs)
        val s = ev.filterIsInstance<EngineEvent.VisitClosed>().single().summary
        assertEquals(VisitStatus.TRACKING_GAP, s.status)
        assertEquals(listOf(Pair(125_000L, 300_000L)), s.insideIntervals)
        assertEquals(300_000L, s.lotDepartMs)
        assertNull(f.engine.snapshot().visit)
        assertTrue(f.engine.closeOpenVisitNow(3_100_000L).isEmpty())
    }

    @Test
    fun closeOpenVisitNowDefaultUsesTheStatusRule() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300) // 175 s of strong inside evidence
        val s = f.engine.closeOpenVisitNow(3_000_000L).filterIsInstance<EngineEvent.VisitClosed>().single().summary
        assertEquals(VisitStatus.CONFIRMED, s.status)
        assertEquals(0L, s.gapSeconds)
    }

    @Test
    fun closeOpenVisitNowAccruesAnOpenGap() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300)
        f.tick(610) // 310 s without a fix: GAP_START (gap from 300 s)
        val s = f.engine.closeOpenVisitNow(900_000L).filterIsInstance<EngineEvent.VisitClosed>().single().summary
        assertEquals(600L, s.gapSeconds)
    }

    @Test
    fun closeOpenVisitNowWithAnExplicitStatus() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300)
        val s = f.engine.closeOpenVisitNow(400_000L, VisitStatus.UNVERIFIED)
            .filterIsInstance<EngineEvent.VisitClosed>().single().summary
        assertEquals(VisitStatus.UNVERIFIED, s.status)
        assertEquals(175L, s.insideSeconds)
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun stepWindowRoundTripsAndOldSnapshotsDecode() {
        val f = latchedAtPark()
        steps(f, 62, 4)
        steps(f, 66, 3)
        val snap = f.engine.snapshot()
        assertEquals(2, snap.stepWindow.size)
        val json = EngineStateJson.encode(snap)
        assertEquals(snap, EngineStateJson.decode(json))
        val i = json.indexOf(",\"step_window\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        assertTrue(EngineStateJson.decode(json.substring(0, i) + json.substring(j)).stepWindow.isEmpty())
    }
}
