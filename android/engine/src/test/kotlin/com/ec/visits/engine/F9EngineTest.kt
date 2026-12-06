package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fix batch F9: exit backdating to the walk to the car, the f_stepOut armed-latch end, step-release corroboration
 * (INSIDE_ENTER, possible-inside, TABLET_IN_USE proposals), stale ON_FOOT, step-release rollback, persistence.
 */
class F9EngineTest {
    private val ap = "a0:00:00:00:00:01"
    private val ap2 = "a0:00:00:00:00:02"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun snap(f: Feeder): EngineState = f.engine.snapshot()
    private fun visit(f: Feeder): VisitData = snap(f).visit!!
    private fun latched(f: Feeder) = snap(f).vehicleLatched
    private fun steps(f: Feeder, tS: Int, n: Int) = f.engine.onSteps(StepUpdate(tS * 1000L, n)).also { f.events.addAll(it) }
    private fun act(f: Feeder, tS: Int, a: Activity, eventS: Int?) =
        f.engine.onActivity(ActivityUpdate(tS * 1000L, a, eventS?.let { it * 1000L })).also { f.events.addAll(it) }

    // ------------------------------------------------------------------ item 2: walk-to-the-car backdating

    /**
     * Drive (baseline 40 dB-Hz), park at PARK, walk in (steps from 118 s release the latch at 122 s, ON_FOOT at
     * 124 s), inside at the anchor with indoor C/N0 125..[untilS] s (INSIDE_ENTER backdated to 125 s).
     */
    private fun insideWithSteps(f: Feeder, untilS: Int) {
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
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
    }

    /** Inside at the anchor with indoor C/N0, with optional steps per time. */
    private fun atBase(f: Feeder, from: Int, to: Int, stepsAt: Map<Int, Int> = emptyMap()) {
        for (t in from..to step 5) {
            stepsAt[t]?.let { steps(f, t, it) }
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
    }

    /**
     * F11: in the car at the glass. 30 m from the anchor with 30 m accuracy (geo 0.41, never "at the car"), the
     * store AP through the glass, C/N0 at the parked level (40): the score stays ~0.53 (interval kept open), but
     * there is no indoor evidence. (F9 used the indoor fix and C/N0 here; under R5 H-B that is indistinguishable
     * from being inside and, failing toward the real visit, is no longer cut: see F11EngineTest.)
     */
    private fun inCar(f: Feeder, from: Int, to: Int, stepsAt: Map<Int, Int> = emptyMap()) {
        for (t in from..to step 5) {
            stepsAt[t]?.let { steps(f, t, it) }
            if (t % 30 == 0) f.wifi(t, ap to -65)
            f.gnss(t, 40f)
            f.fix(t, off(0.0, -30.0), acc = 30f)
        }
    }

    private fun wifiSite() = testSite("s1", wifi = listOf(ap))

    private fun driveOff(f: Feeder, inVehicleAt: Int, until: Int) {
        f.act(inVehicleAt, Activity.IN_VEHICLE) // inside interval open: only arms (N2)
        assertTrue(snap(f).vehicleArmed)
        for (t in inVehicleAt + 5..until step 5) {
            f.gnss(t, 40f)
            f.fix(t, off(0.0, (t - inVehicleAt) * 10.0), speed = 10f)
        }
    }

    @Test
    fun sittingInTheCarFifteenMinutesThenDrivingOffEndsTheIntervalAtTheWalk() {
        val f = feeder(wifiSite())
        insideWithSteps(f, 995)
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single().tMs
        atBase(f, 1000, 1010, mapOf(1000 to 6, 1005 to 6, 1010 to 6)) // walk out (18 steps)
        inCar(f, 1015, 1900) // then 15 min in the car (F11: car-side inputs, see inCar)
        assertTrue(f.transitions(TransitionKind.INSIDE_EXIT).isEmpty()) // the car at the glass still scores ~0.53
        driveOff(f, 1905, 2100)
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(1_000_000L, exit.tMs) // start of the walk to the car (F8: the arm time, 1905 s)
        assertEquals(1_910_000L, exit.detectedAtMs)
        val s = f.closed().single()
        assertEquals(listOf(enter to 1_000_000L), s.insideIntervals)
        assertEquals((1_000_000L - enter) / 1000L, s.insideSeconds) // total corrected before VISIT_CLOSED
        assertEquals(VisitStatus.CONFIRMED, s.status)
    }

    @Test
    fun walksInsideTheStoreDoNotCutTheIntervalOnlyTheFinalWalkDoes() {
        val f = feeder(testSite("s1"))
        insideWithSteps(f, 295)
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single().tMs
        // two walks around the store (300 s, 600 s), then the final walk out at 1000 s and an immediate drive-off
        atBase(f, 300, 1010, mapOf(300 to 6, 305 to 6, 310 to 6, 600 to 6, 605 to 6, 610 to 6, 1000 to 6, 1005 to 6, 1010 to 6))
        driveOff(f, 1015, 1200)
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(1_000_000L, exit.tMs)
        assertEquals(listOf(enter to 1_000_000L), f.closed().single().insideIntervals)
    }

    @Test
    fun stepBurstInTheCarFiveMinutesLaterIsNoLongerTakenForTheWalk() {
        // F9 asserted 1300 s here (the burst was taken for the walk: 300 s overrun). F11 (R5 H-B, changed by design):
        // the cap is the earliest episode after which no indoor evidence was seen, i.e. the walk out at 1000 s.
        val f = feeder(wifiSite())
        insideWithSteps(f, 995)
        atBase(f, 1000, 1010, mapOf(1000 to 6, 1005 to 6, 1010 to 6))
        inCar(f, 1015, 1600, mapOf(1300 to 4, 1305 to 4, 1310 to 4)) // 12-step handling burst in the car
        driveOff(f, 1605, 1800)
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(1_000_000L, exit.tMs)
    }

    @Test
    fun noStepsAndNoLaterOnFootKeepsTheOldEnd() {
        // the only ON_FOOT (122 s) precedes the interval: no walk cap, the armed latch ends it at the arm time
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 600)
        driveOff(f, 605, 800)
        assertEquals(605_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
    }

    @Test
    fun withoutStepInputTheLastOnFootIsTheWalk() {
        val f = feeder(wifiSite())
        driveParkAndGoInside(f, 600)
        f.act(602, Activity.ON_FOOT) // walking out (no step detector on this tablet)
        inCar(f, 605, 900) // F11: car-side inputs (see inCar)
        driveOff(f, 905, 1100)
        assertEquals(602_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
    }

    // ------------------------------------------------------------------ item 1: f_stepOut

    @Test
    fun armedLatchEndsTheIntervalAtTheLowScoreRunNotAtTheArmTime() {
        // f_stepOut interval 1 (+83 s): the rep walked out, the score fell, then a lagged IN_VEHICLE armed and the
        // first fast fix latched before the 60 s exit dwell ran out; F8 ended the interval at the arm time
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300)
        for (t in 305..315 step 5) {
            f.gnss(t, 40f)
            f.fix(t, off(0.0, 45.0)) // outdoors 45 m out: raw score ~0 from 305 s
        }
        f.act(318, Activity.IN_VEHICLE)
        assertTrue(snap(f).vehicleArmed)
        f.fix(320, off(0.0, 60.0), speed = 10f)
        assertTrue(latched(f))
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(305_000L, exit.tMs) // start of the low run (F8: 318 s)
    }

    // ------------------------------------------------------------------ item 4: corroboration after a step release

    private val car = off(0.0, -22.0) // 17 m outside a 5 m unit; at 26 m accuracy geo = 0.175 < seedMinGeo
    private fun smallUnit() = testSite("u1", insideRadiusM = 5.0, wifi = listOf(ap))

    private fun parkedInput(f: Feeder, t: Int, cn0: Float, sats: Int = 10, at: LatLon = car) {
        if (t % 30 == 0) f.wifi(t, ap to -55, ap2 to -60)
        f.gnss(t, cn0, sats)
        f.fix(t, at, acc = 26f) // > 25 m: never "at the car", so no return-to-car re-latch in these tests
    }

    /** Drive, park at [car] (anchor 60 s), sit latched with C/N0 30 (the parked level) until 200 s. */
    private fun parkedAtTheGlass(): Feeder {
        val f = feeder(smallUnit())
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 0, 50)
        f.act(55, Activity.STILL)
        for (t in 60..200 step 5) parkedInput(f, t, 30f)
        assertTrue(latched(f))
        assertEquals(12, snap(f).parkedCn0.size)
        return f
    }

    @Test
    fun stepReleaseWithWifiAloneGivesNoInsideOnlyStatusOnlyTime() {
        val f = parkedAtTheGlass()
        steps(f, 205, 12) // handling burst in the car
        assertFalse(latched(f))
        assertTrue(snap(f).stepReleased)
        for (t in 210..600 step 5) parkedInput(f, t, 30f)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
        assertEquals(0L, visit(f).possibleInsideMs)
        assertTrue(visit(f).possibleStatusOnlyMs > 0) // still counts for the UNVERIFIED floor
        assertNull(visit(f).lastPossibleCreditMs) // not inside evidence for the app
    }

    @Test
    fun onFootReleaseNeedsNoCorroboration() {
        val f = parkedAtTheGlass()
        act(f, 205, Activity.ON_FOOT, eventS = 205)
        for (t in 210..600 step 5) parkedInput(f, t, 30f)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isNotEmpty()) // Wi-Fi + GNSS score ~0.85
        assertTrue(visit(f).possibleInsideMs > 0)
    }

    @Test
    fun aGnssDropBelowTheParkedLevelCorroborates() {
        fun run(cn0: Float, sats: Int = 10): Boolean {
            val f = parkedAtTheGlass()
            steps(f, 205, 12)
            for (t in 210..600 step 5) parkedInput(f, t, cn0, sats)
            return f.transitions(TransitionKind.INSIDE_ENTER).isNotEmpty()
        }
        assertTrue(run(26f)) // 4 dB below the parked 30
        assertTrue(run(27f)) // exactly parkedDropDb
        assertFalse(run(28f)) // 2 dB: not enough
        assertTrue(run(0f, sats = 0)) // zero-satellite snapshot
    }

    @Test
    fun geometryCorroborates() {
        // F10 (by design, F9 fed C/N0 30 here): geometry corroborates only while C/N0 is NOT at the parked level, so
        // this uses 28 dB-Hz: 2 dB below the parked 30 (not at the level: > parkedReturnDb; not a drop: < parkedDropDb)
        val f = parkedAtTheGlass()
        steps(f, 205, 12)
        for (t in 210..600 step 5) parkedInput(f, t, 28f, at = off(0.0, -15.0)) // geo 0.29 at 26 m accuracy
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isNotEmpty())
    }

    // ------------------------------------------------------------------ item 5: TABLET_IN_USE after a step release

    private fun tabletAfterRelease(release: (Feeder) -> Unit): Feeder {
        val f = parkedAtTheGlass()
        release(f)
        for (t in 210..300 step 5) parkedInput(f, t, 30f, at = off(0.0, -40.0)) // geo ~0.03
        f.use(302, true)
        for (t in 305..600 step 5) parkedInput(f, t, 30f, at = off(0.0, -18.0)) // geo ~0.24 while in use
        return f
    }

    @Test
    fun tabletProposalAfterAStepReleaseNeedsCorroboration() {
        val f = tabletAfterRelease { steps(it, 205, 12) }
        val v = visit(f)
        assertTrue(v.inUseOutOfVehicleMs >= 120_000L && v.inUseRoofMs >= 60_000L)
        assertTrue(v.tabletGeoSum / v.tabletGeoN >= 0.2) // the F5 floor alone would allow it
        assertTrue(f.events.none { it is EngineEvent.WifiProposal && it.source == WifiProposalSource.TABLET_IN_USE })
        // the same with an ON_FOOT release proposes the unknown store AP
        val g = tabletAfterRelease { act(it, 205, Activity.ON_FOOT, eventS = 205) }
        val p = g.events.filterIsInstance<EngineEvent.WifiProposal>().single { it.source == WifiProposalSource.TABLET_IN_USE }
        assertEquals(listOf(ap2), p.bssids)
    }

    // ------------------------------------------------------------------ stale ON_FOOT, return run, rollback

    @Test
    fun onFootTimedBeforeTheLatchingEventIsIgnored() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..40 step 5) f.fix(t, PARK)
        act(f, 45, Activity.IN_VEHICLE, eventS = 44) // fresh: latches at once
        assertTrue(latched(f))
        assertEquals(44_000L, snap(f).latchSetAtMs)
        act(f, 60, Activity.ON_FOOT, eventS = 30) // the walk to the car, delivered after the car latched
        assertTrue(latched(f))
        assertEquals(Activity.IN_VEHICLE, snap(f).activity)
        act(f, 70, Activity.ON_FOOT, eventS = 69)
        assertFalse(latched(f))
    }

    @Test
    fun lateOnFootFromBeforeTheReturnDoesNotRestartIt() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK)
        act(f, 62, Activity.ON_FOOT, eventS = 62)
        for (t in 65..200 step 5) f.fix(t, BASE)
        for (t in 205..225 step 5) f.fix(t, PARK) // the return begins at 205 s
        act(f, 230, Activity.ON_FOOT, eventS = 190) // the walk back, reported late
        for (t in 230..260 step 5) f.fix(t, PARK)
        assertFalse(latched(f)) // 55 s
        f.fix(265, PARK)
        assertTrue(latched(f)) // 60 s after 205 s (with eventS = null it would restart at 230 s: F4 test)
    }

    @Test
    fun returnAfterAStepReleaseRollsBackToTheRelease() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK) // visit opens at 40 s
        f.use(61, true) // catalogue on the tablet in the car
        steps(f, 62, 12) // handling burst: step release
        for (t in 65..200 step 5) f.fix(t, PARK, acc = 30f) // too vague to be "at the car": no return run yet
        assertTrue(visit(f).inUseOutOfVehicleMs >= 120_000L)
        for (t in 205..265 step 5) f.fix(t, PARK, acc = 8f) // return 205 s, re-latch at 265 s
        assertTrue(latched(f))
        val v = visit(f)
        assertEquals(0L, v.inUseOutOfVehicleMs) // F8 kept the 143 s before the return run (seeding-eligible)
        assertEquals(204_000L, v.inUseLatchedStoppedMs) // 1 s latched + 203 s rolled back: status rule only
        assertTrue(v.tabletWifiCounts.isEmpty())
    }

    // ------------------------------------------------------------------ persistence

    @Test
    fun f9StateRoundTripsAndOldSnapshotsDecode() {
        val f = parkedAtTheGlass()
        steps(f, 205, 12)
        for (t in 210..300 step 5) parkedInput(f, t, 30f)
        val s = snap(f)
        assertTrue(s.stepReleased && s.stepsSeen && s.stepGeoN > 0 && s.parkedCn0.isNotEmpty() && s.latchSetAtMs != null)
        val json = EngineStateJson.encode(s)
        assertEquals(s, EngineStateJson.decode(json))
        val i = json.indexOf(",\"latch_set_at_ms\":")
        val j = json.indexOf(",\"recent_fixes\":")
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertNull(old.latchSetAtMs)
        assertFalse(old.stepReleased)
        assertFalse(old.stepsSeen)
        assertTrue(old.parkedCn0.isEmpty())
        assertNull(old.lastWalkStartMs)
        assertEquals(0L, old.tabletAtStepReleaseMs)
    }
}
