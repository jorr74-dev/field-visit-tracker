package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fix batch F8 (R4): stale IN_VEHICLE, armed-state limits, status-only possible-inside, steps, carry-over. */
class F8EngineTest {
    private val ap = "3c:52:82:11:22:33"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun visit(f: Feeder): VisitData = f.engine.snapshot().visit!!
    private fun latched(f: Feeder) = f.engine.snapshot().vehicleLatched
    private fun armed(f: Feeder) = f.engine.snapshot().vehicleArmed
    private fun steps(f: Feeder, tS: Int, n: Int) = f.engine.onSteps(StepUpdate(tS * 1000L, n)).also { f.events.addAll(it) }
    private fun act(f: Feeder, tS: Int, a: Activity, eventS: Int?) =
        f.engine.onActivity(ActivityUpdate(tS * 1000L, a, eventS?.let { it * 1000L })).also { f.events.addAll(it) }

    /** IN_VEHICLE, STILL (walk missed), parked at PARK (anchor 10 s), released by 12 steps at 62 s. */
    private fun stepReleasedAtPark(): Feeder {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK)
        steps(f, 62, 12)
        assertFalse(latched(f))
        return f
    }

    // ------------------------------------------------------------------ 1: stale IN_VEHICLE

    @Test
    fun lateInVehicleFromTheDriveIsIgnored() {
        val f = stepReleasedAtPark()
        for (t in 65..85 step 5) f.fix(t, BASE)
        act(f, 88, Activity.IN_VEHICLE, eventS = 8) // delivered late; really happened during the drive
        assertFalse(latched(f))
        assertFalse(armed(f))
        assertEquals(Activity.ON_FOOT, f.engine.snapshot().activity) // ignored completely
        for (t in 90..300 step 5) f.fix(t, BASE)
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
    }

    @Test
    fun inVehicleTimedBeforeALaterOnFootIsIgnored() {
        val f = feeder(testSite("s1")) // fresh: an IN_VEHICLE would normally latch at once (N11)
        f.act(0, Activity.STILL)
        for (t in 0..40 step 5) f.fix(t, BASE)
        act(f, 50, Activity.ON_FOOT, eventS = 48)
        act(f, 52, Activity.IN_VEHICLE, eventS = 45)
        assertFalse(latched(f))
        assertFalse(armed(f))
    }

    @Test
    fun inVehicleTimedAfterTheReleaseIsHandledNormally() {
        val f = stepReleasedAtPark()
        for (t in 65..85 step 5) f.fix(t, BASE)
        act(f, 88, Activity.IN_VEHICLE, eventS = 87) // genuinely new: released + stopped -> arms
        assertTrue(armed(f))
        val g = stepReleasedAtPark()
        act(g, 63, Activity.IN_VEHICLE, eventS = null) // no event time: as before F8
        assertTrue(armed(g))
    }

    // ------------------------------------------------------------------ 2: armed state limits

    @Test
    fun armedTabletUseIsStatusOnlyAndNeverSeeds() {
        val f = stepReleasedAtPark()
        f.use(64, true)
        for (t in 65..85 step 5) f.fix(t, BASE)
        val outBefore = visit(f).inUseOutOfVehicleMs
        assertTrue(outBefore > 0)
        act(f, 88, Activity.IN_VEHICLE, eventS = 88)
        assertTrue(armed(f))
        val evidenceAtArm = visit(f).lastTabletCreditMs
        for (t in 90..200 step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.fix(t, BASE)
        }
        val v = visit(f)
        assertTrue(armed(f))
        assertEquals(outBefore + 3_000L, v.inUseOutOfVehicleMs) // 85..88 s only (before the arm)
        assertTrue(v.inUseLatchedStoppedMs >= 100_000L) // armed time counts for the status floor
        assertTrue(v.tabletWifiCounts.isEmpty()) // no seeding evidence while armed
        assertEquals(evidenceAtArm, v.lastTabletCreditMs) // item 6: not inside evidence
        assertTrue(f.events.none { it is EngineEvent.WifiProposal })
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
    }

    @Test
    fun armedStateLatchesOnDisplacementAndReAnchorsWhereTheCarStops() {
        val f = stepReleasedAtPark()
        for (t in 65..80 step 5) f.fix(t, PARK) // back in the car at the anchor (no 60 s stay yet)
        act(f, 82, Activity.IN_VEHICLE, eventS = 82)
        assertTrue(armed(f))
        // re-parking 50 m along the strip at 2.5 m/s (below the 3 m/s vehicle gate)
        for (k in 1..4) f.fix(80 + 5 * k, off(12.5 * k, -60.0), speed = 2.5f)
        assertTrue(latched(f)) // > 15 m from the arm position at > stopSpeedMps
        assertNull(f.engine.snapshot().parkAnchor) // moving: re-anchor at the next stopped fix
        f.fix(105, off(50.0, -60.0))
        assertEquals(off(50.0, -60.0), f.engine.snapshot().parkAnchor)
    }

    // ------------------------------------------------------------------ 3: status-only possible-inside

    @Test
    fun armedPossibleInsideTimeCountsTowardTheStatusFloorOnly() {
        val f = stepReleasedAtPark()
        val spot = off(0.0, 24.0) // just inside the 25 m radius: geo-only score ~0.63 (possible, never inside)
        for (t in 65..340 step 5) f.fix(t, spot)
        val before = visit(f).possibleInsideMs
        assertTrue(before in 1L until 300_000L)
        act(f, 342, Activity.IN_VEHICLE, eventS = 342) // arms (released, stopped)
        for (t in 345..455 step 5) f.fix(t, spot) // armed for 113 s; the time-out falls at 465
        val v = visit(f)
        assertEquals(before, v.possibleInsideMs) // nothing more as possible-inside proper
        assertTrue(v.possibleStatusOnlyMs > 0)
        assertTrue(v.possibleInsideMs + v.possibleStatusOnlyMs >= 300_000L)
        for (t in 460..470 step 5) f.fix(t, spot)
        // F11 (R5 H-A; consequence of item 1): the possible-inside run is still active at the time-out, so the
        // engine stays armed (F8 latched here). Status-only credit continues; the drive below then latches.
        assertFalse(latched(f))
        assertTrue(armed(f))
        assertEquals(before, visit(f).possibleInsideMs)
        for (t in 475..700 step 5) f.fix(t, off(0.0, 24.0 - (t - 475) * 10.0), speed = 10f)
        val s = f.closed().single()
        assertEquals(VisitStatus.UNVERIFIED, s.status) // LOT_ONLY without the status-only accumulator
        assertEquals(0L, s.insideSeconds)
    }

    // ------------------------------------------------------------------ 4: steps (R4 M5)

    @Test
    fun stepsWhileCrawlingAboveStopSpeedAreIgnored() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        for (t in 10..60 step 5) f.fix(t, PARK)
        f.fix(65, off(0.0, -50.0), speed = 2.0f) // crawling over a speed bump
        steps(f, 66, 15)
        assertTrue(latched(f))
    }

    @Test
    fun noStepReleaseWhileLatchedWithoutAParkAnchor() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE) // latched; no fix yet, so no park anchor (and no last speed)
        steps(f, 5, 15)
        assertTrue(latched(f))
        assertNull(f.engine.snapshot().parkAnchor)
        assertTrue(f.engine.snapshot().stepWindow.isEmpty())
        // once the car has stopped (anchor taken) the same steps release
        f.fix(10, PARK)
        steps(f, 12, 15)
        assertFalse(latched(f))
    }

    // ------------------------------------------------------------------ 7: carry the latch across a rebuild

    @Test
    fun carryVehicleLatchFromKeepsLatchAnchorAndArmedState() {
        val a = feeder(testSite("s1"))
        a.act(0, Activity.IN_VEHICLE)
        for (t in 10..60 step 5) a.fix(t, PARK)
        val b = feeder(testSite("s1"))
        b.engine.carryVehicleLatchFrom(a.engine.snapshot())
        assertTrue(latched(b))
        assertEquals(PARK, b.engine.snapshot().parkAnchor)
        // a rep sitting in the car after the rebuild stays gated
        for (t in 1000..1100 step 5) b.fix(t, PARK)
        assertEquals(0.0, b.score()!!, 1e-9)

        val c = stepReleasedAtPark()
        for (t in 65..85 step 5) c.fix(t, BASE)
        act(c, 88, Activity.IN_VEHICLE, eventS = 88)
        val d = feeder(testSite("s1"))
        d.engine.carryVehicleLatchFrom(c.engine.snapshot())
        assertTrue(armed(d))
        assertNull(d.engine.snapshot().armedAtMs) // other timebase: the timer restarts at the next input
        d.fix(5000, BASE)
        assertEquals(5_000_000L, d.engine.snapshot().armedAtMs)
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun f8StateRoundTripsAndOldSnapshotsDecode() {
        val f = stepReleasedAtPark()
        for (t in 65..85 step 5) f.fix(t, BASE)
        act(f, 88, Activity.IN_VEHICLE, eventS = 88)
        for (t in 90..200 step 5) f.fix(t, BASE)
        val snap = f.engine.snapshot()
        assertTrue(snap.vehicleArmed && snap.armedAtMs != null && snap.armedPos != null)
        val json = EngineStateJson.encode(snap)
        assertEquals(snap, EngineStateJson.decode(json))
        val i = json.indexOf(",\"armed_at_ms\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertNull(old.armedAtMs)
        assertNull(old.lastOnFootEventMs)
        val k = json.indexOf(",\"possible_status_only_ms\":")
        val k2 = json.indexOf('}', k)
        assertTrue(k > 0)
        assertEquals(0L, EngineStateJson.decode(json.substring(0, k) + json.substring(k2)).visit!!.possibleStatusOnlyMs)
    }
}
