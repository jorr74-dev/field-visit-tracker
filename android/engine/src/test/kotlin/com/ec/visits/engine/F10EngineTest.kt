package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fix batch F10: parked-GNSS-level return after a walk (ak), step-release seeding and the late ON_FOOT of the walk
 * that caused a step release (ae), geometry vetoed at the parked level (aj seed 7), persistence.
 */
class F10EngineTest {
    private val ap = "a0:00:00:00:00:01"
    private val ap2 = "a0:00:00:00:00:02"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun snap(f: Feeder): EngineState = f.engine.snapshot()
    private fun steps(f: Feeder, tS: Int, n: Int) = f.engine.onSteps(StepUpdate(tS * 1000L, n)).also { f.events.addAll(it) }
    private fun act(f: Feeder, tS: Int, a: Activity, eventS: Int?) =
        f.engine.onActivity(ActivityUpdate(tS * 1000L, a, eventS?.let { it * 1000L })).also { f.events.addAll(it) }

    // ------------------------------------------------------------------ item 1: return to the parked level

    /**
     * Drive (baseline 40), park at PARK latched with C/N0 [parked] (the parked level), walk in (steps 118/122 s,
     * ON_FOOT 124 s), inside at the anchor with C/N0 [indoor] 125..[untilS] s (INSIDE_ENTER backdated to 125 s).
     */
    private fun visit(parked: Float, indoor: Float, untilS: Int): Feeder {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..115 step 5) {
            f.gnss(t, parked)
            f.fix(t, PARK)
        }
        steps(f, 118, 6)
        steps(f, 122, 6)
        f.act(124, Activity.ON_FOOT)
        for (t in 125..untilS step 5) {
            f.gnss(t, indoor)
            f.fix(t, BASE)
        }
        assertEquals(parked.toDouble(), snap(f).parkedCn0.map { it.toDouble() }.average(), 1e-6)
        return f
    }

    /** Same fix as inside (car at the glass); steps at the given times; C/N0 [cn0]. */
    private fun at(f: Feeder, from: Int, to: Int, cn0: Float, stepsAt: Map<Int, Int> = emptyMap()) {
        for (t in from..to step 5) {
            stepsAt[t]?.let { steps(f, t, it) }
            f.gnss(t, cn0)
            f.fix(t, BASE)
        }
    }

    private val walkOut = mapOf(1000 to 6, 1005 to 6, 1010 to 6)

    /**
     * F11 (M-1): back in the car at PARK with a good fix (20 m: the vehicle-side signal), the store AP through the
     * glass keeps the score ~0.5 (interval open), C/N0 [cn0]. The F10 versions of these tests used the indoor fix for
     * the car; without a vehicle-side fix the cut no longer applies (see carAtTheGlassWithoutAGoodFixIsNeverCut).
     */
    private fun carAtPark(f: Feeder, from: Int, to: Int, cn0: Float) {
        for (t in from..to step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -65)
            f.gnss(t, cn0)
            f.fix(t, PARK, acc = 20f)
        }
    }

    /** Walk out (steps 1000..1010, still at the anchor with indoor C/N0 [indoor]). */
    private fun walkOutFrom(f: Feeder, indoor: Float) = at(f, 1000, 1010, indoor, walkOut)

    @Test
    fun backAtTheParkedLevelAfterTheWalkEndsTheIntervalAtTheWalk() {
        val f = visit(parked = 34f, indoor = 25f, untilS = 995)
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single().tMs
        walkOutFrom(f, 25f)
        carAtPark(f, 1015, 1095, 34f) // sitting in the car at the parked level
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty()) // window 1010..1100 not complete yet
        carAtPark(f, 1100, 1300, 34f)
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(1_000_000L, exit.tMs) // start of the walk (F9: open until the drive-off)
        assertEquals(1_100_000L, exit.detectedAtMs)
        assertEquals(1, f.transitions(TransitionKind.INSIDE_ENTER).size) // no re-entry from the car
        assertTrue(snap(f).parkedReturnBlocked)
        f.events.addAll(f.engine.closeOpenVisitNow(1_300_000L))
        val s = f.closed().single()
        assertEquals(listOf(enter to 1_000_000L), s.insideIntervals)
        assertEquals((1_000_000L - enter) / 1000L, s.insideSeconds)
        assertEquals(VisitStatus.CONFIRMED, s.status)
    }

    @Test
    fun goingBackInAfterTheCutReEntersNotBeforeTheDropReturns() {
        val f = visit(parked = 34f, indoor = 25f, untilS = 995)
        walkOutFrom(f, 25f)
        carAtPark(f, 1015, 1395, 34f)
        assertEquals(1, f.transitions(TransitionKind.INSIDE_EXIT).size)
        at(f, 1400, 1600, 25f) // back inside: the indoor drop again (re-latched at the car: displacement release)
        assertFalse(snap(f).parkedReturnBlocked)
        val enters = f.transitions(TransitionKind.INSIDE_ENTER)
        assertEquals(2, enters.size)
        assertTrue(enters[1].tMs >= 1_400_000L) // never backdated over the time in the car
    }

    @Test
    fun inStoreWalkWithTheDropPersistingDoesNotCut() {
        val f = visit(parked = 34f, indoor = 25f, untilS = 595)
        at(f, 600, 900, 25f, mapOf(600 to 6, 605 to 6, 610 to 6))
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty())
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
    }

    @Test
    fun storeWithoutAMeasurableDropIsNeverCut() {
        // glass-fronted unit: inside is only 2 dB below the parked level, so the drop was never shown. F11: the car
        // inputs now carry the vehicle-side fix, so only the missing drop stops the cut at its 1100 s evaluation
        // (the return-to-car re-latch at 1075 s closes the interval later by the normal exit; not checked here)
        val f = visit(parked = 34f, indoor = 32f, untilS = 995)
        assertEquals(1, f.transitions(TransitionKind.INSIDE_ENTER).size)
        walkOutFrom(f, 32f)
        carAtPark(f, 1015, 1100, 34f)
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty())
        assertNull(snap(f).indoorDropSeenMs)
        assertFalse(snap(f).parkedReturnBlocked)
    }

    @Test
    fun carAtTheGlassWithoutAGoodFixIsNeverCut() {
        // F11 (R5 M-1): drop seen, back at the parked level, but no fix <= 25 m at the park anchor (the indoor fix,
        // as for a tablet at a glass-front counter or ak's 28-32 m fixes): the parked-level cut does nothing
        val f = visit(parked = 34f, indoor = 25f, untilS = 995)
        at(f, 1000, 1300, 34f, walkOut)
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty())
        assertFalse(snap(f).parkedReturnBlocked)
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
    }

    // ------------------------------------------------------------------ item 2 (ae) and item 3 (aj seed 7)

    private val car = off(0.0, -22.0)
    private fun smallUnit() = testSite("u1", insideRadiusM = 5.0, wifi = listOf(ap))

    private fun parkedInput(f: Feeder, t: Int, cn0: Float, at: LatLon = car) {
        if (t % 30 == 0) f.wifi(t, ap to -55, ap2 to -60)
        f.gnss(t, cn0)
        f.fix(t, at, acc = 26f) // > 25 m: never "at the car", the return-to-car re-latch never completes
    }

    /** Drive, park at [car] latched with C/N0 30 (the parked level) until 200 s, handling burst releases at 205 s. */
    private fun stepReleasedInTheCar(): Feeder {
        val f = feeder(smallUnit())
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..200 step 5) parkedInput(f, t, 30f)
        steps(f, 205, 12)
        assertTrue(snap(f).stepReleased)
        return f
    }

    private fun tabletProposals(f: Feeder) =
        f.events.filterIsInstance<EngineEvent.WifiProposal>().filter { it.source == WifiProposalSource.TABLET_IN_USE }

    @Test
    fun aeTabletInTheCarAfterAStepReleaseNeverSeeds() {
        // ae seeds 10/16/29 (code reading): one step release outlived 120 s (no completed return to the car), the
        // geometry term at the car beside the glass passed F9's corroboration, roof evidence came from the car's
        // own C/N0 vs the driving baseline, and the late ON_FOOT of the walk that caused the release could clear the
        // step-release flag. F9 proposed here; the re-latch rollback came too late to undo it.
        val f = stepReleasedInTheCar()
        f.use(206, true)
        for (t in 210..600 step 5) {
            if (t == 240) act(f, 240, Activity.ON_FOOT, eventS = 200) // the walk that caused the release, late
            parkedInput(f, t, 30f, at = off(0.0, -15.0)) // geo 0.29 >= seedMinGeo
        }
        val s = snap(f)
        assertTrue(s.stepReleased) // the late ON_FOOT did not clear it
        val v = s.visit!!
        assertTrue(v.inUseOutOfVehicleMs >= 120_000L && v.inUseRoofMs >= 60_000L)
        assertTrue(v.tabletGeoSum / v.tabletGeoN >= 0.2)
        assertTrue(tabletProposals(f).isEmpty())
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty()) // item 3: geometry vetoed at the parked level
    }

    @Test
    fun stepReleaseSeedsOnceTheParkedDropIsShown() {
        val f = stepReleasedInTheCar()
        f.use(206, true)
        for (t in 210..600 step 5) parkedInput(f, t, 26f, at = off(0.0, -15.0)) // 4 dB below the parked level
        assertTrue(snap(f).stepDropMs >= 60_000L)
        assertEquals(listOf(ap2), tabletProposals(f).single().bssids)
    }

    @Test
    fun onFootAfterTheStepReleaseStillClearsIt() {
        val f = stepReleasedInTheCar()
        act(f, 230, Activity.ON_FOOT, eventS = 220) // a new walk, timed after the release
        assertFalse(snap(f).stepReleased)
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun f10StateRoundTripsAndOldSnapshotsDecode() {
        val f = visit(parked = 34f, indoor = 25f, untilS = 995)
        walkOutFrom(f, 25f)
        carAtPark(f, 1015, 1300, 34f)
        val s = snap(f)
        assertTrue(s.recentGnss.isNotEmpty() && s.indoorDropSeenMs != null && s.parkedReturnBlocked && s.lastWalkEndMs != null)
        val json = EngineStateJson.encode(s)
        assertEquals(s, EngineStateJson.decode(json))
        val i = json.indexOf(",\"last_walk_end_ms\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertTrue(old.recentGnss.isEmpty())
        assertNull(old.indoorDropSeenMs)
        assertFalse(old.parkedReturnBlocked)
        assertNull(old.returnWalkStartMs)
        assertEquals(0L, old.stepDropMs)
    }

    @Test
    fun configDefaults() {
        val c = EngineConfig()
        assertEquals(120, c.armedLatchAfterS)
        assertEquals(3.0, c.parkedDropDb)
        assertEquals(90, c.parkedReturnWindowS)
        assertEquals(1.5, c.parkedReturnDb)
    }
}
