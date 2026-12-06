package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StateMachineTest {
    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))

    @Test
    fun driveByThroughLotNeverArrives() {
        for (speed in listOf<Float?>(12f, null)) { // explicit speed and derived speed
            val f = feeder(testSite("s1"))
            f.act(0, Activity.IN_VEHICLE)
            for (k in 0..10) f.fix(5 * k, off(0.0, -300.0 + 60.0 * k), acc = 6f, speed = speed)
            assertTrue(f.events.none { it is EngineEvent.Transition }, "speed=$speed")
            assertTrue(f.closed().isEmpty())
        }
    }

    @Test
    fun shortStopDoesNotArrive() {
        val f = feeder(testSite("s1"))
        for (t in 0..25 step 5) f.fix(t, PARK)
        for (t in 30..60 step 5) f.fix(t, off(0.0, -60.0 - (t - 25) * 10.0), speed = 10f)
        assertTrue(f.transitions(TransitionKind.LOT_ARRIVE).isEmpty())
    }

    @Test
    fun lotArriveIsBackdatedToFirstStoppedSample() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 120)
        val arrive = f.transitions(TransitionKind.LOT_ARRIVE).single()
        assertEquals(60_000L, arrive.tMs)
        assertEquals(90_000L, arrive.detectedAtMs)
        assertEquals("s1", arrive.siteId)
        assertEquals("visit-0", arrive.visitId)
        assertEquals(TrackerState.ON_LOT, f.engine.currentStatus().state)
    }

    @Test
    fun standardVisitBackdatingHysteresisAndDeparture() {
        val f = feeder(testSite("s1"))
        for (step in standardVisitScript()) step(f)

        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single()
        assertEquals(125_000L, enter.tMs) // first sample of the sustained run (backdated)
        assertEquals(180_000L, enter.detectedAtMs) // 45 s after the smoothed run started at 135 s

        // between thresholds (score ~0.31) for 3 minutes: no exit (hysteresis); exit only after going outdoors
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        assertEquals(485_000L, exit.tMs)
        assertEquals(545_000L, exit.detectedAtMs)

        val depart = f.transitions(TransitionKind.LOT_DEPART).single()
        assertEquals(605_000L, depart.tMs)
        assertEquals(695_000L, depart.detectedAtMs)

        val v = f.closed().single()
        assertEquals(listOf(Pair(125_000L, 485_000L)), v.insideIntervals)
        assertEquals(360L, v.insideSeconds)
        assertEquals(545L, v.lotSeconds)
        assertEquals(60_000L, v.lotArriveMs)
        assertEquals(605_000L, v.lotDepartMs)
        assertFalse(v.ambiguous)
        assertEquals(listOf("geo", "gnss"), v.signalsUsed)
        assertEquals(0L, v.gapSeconds)

        // TRACK_SAMPLE: only while the visit is open and near the account, rate-limited to 15 s
        val samples = f.events.filterIsInstance<EngineEvent.TrackSample>()
        assertTrue(samples.isNotEmpty())
        for (k in 1 until samples.size) assertTrue(samples[k].fix.tMs - samples[k - 1].fix.tMs >= 15_000L)
        assertTrue(samples.all { it.fix.tMs in 90_000L..695_000L })
        assertEquals(SamplingMode.FAR, f.engine.samplingMode()) // ~2 km away at the end of the script
        assertEquals(TrackerState.IDLE, f.engine.currentStatus().state)
    }

    @Test
    fun statusAndSamplingModeWhileInside() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 200)
        val st = f.engine.currentStatus()
        assertEquals(TrackerState.INSIDE, st.state)
        assertEquals(125_000L, st.insideSinceMs)
        assertEquals("s1", st.siteId)
        assertEquals("visit-0", st.visitId)
        assertEquals(SamplingMode.INSIDE, f.engine.samplingMode())
    }

    @Test
    fun samplingModeFarNear() {
        val f = feeder(testSite("s1"))
        assertEquals(SamplingMode.FAR, f.engine.samplingMode())
        f.fix(0, off(0.0, 300.0), speed = 12f)
        assertEquals(SamplingMode.NEAR, f.engine.samplingMode())
        f.fix(60, off(0.0, 500.0), speed = 12f)
        assertEquals(SamplingMode.FAR, f.engine.samplingMode())
        f.fix(120, off(0.0, 100.0), speed = 12f)
        assertEquals(SamplingMode.NEAR, f.engine.samplingMode())
    }

    @Test
    fun longGapWithTicksClosesVisitAsTrackingGap() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 200)
        for (t in 230..3000 step 30) f.tick(t)
        val gs = f.transitions(TransitionKind.GAP_START).single()
        assertEquals(200_000L, gs.tMs)
        assertEquals(500_000L, gs.detectedAtMs)
        val v = f.closed().single()
        assertEquals(VisitStatus.TRACKING_GAP, v.status)
        assertEquals(200_000L, v.lotDepartMs)
        assertEquals(listOf(Pair(125_000L, 200_000L)), v.insideIntervals)
        assertEquals(2700L, v.gapSeconds)
        assertEquals(2_900_000L, f.transitions(TransitionKind.LOT_DEPART).single().detectedAtMs)
    }

    @Test
    fun shortGapKeepsTheVisit() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 200)
        for (t in 230..590 step 30) f.tick(t)
        assertEquals(1, f.transitions(TransitionKind.GAP_START).size)
        for (t in 600..700 step 5) {
            f.gnss(t, 25f)
            f.fix(t, BASE)
        }
        val ge = f.transitions(TransitionKind.GAP_END).single()
        assertEquals(600_000L, ge.tMs)
        assertEquals(TrackerState.INSIDE, f.engine.currentStatus().state)
        for (t in 705..800 step 5) {
            f.gnss(t, 40f)
            f.fix(t, off(0.0, 45.0))
        }
        f.act(805, Activity.IN_VEHICLE)
        for (t in 805..1000 step 5) f.fix(t, off(0.0, 45.0 + (t - 805) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertEquals(400L, v.gapSeconds)
        // L3: the gap is not inside time; the interval closes at the last good fix (200 s) and a new one
        // opens only through the sustained-score rule after GAP_END (run starts 600 s, detected 645 s)
        assertEquals(listOf(Pair(125_000L, 200_000L), Pair(600_000L, 705_000L)), v.insideIntervals)
        assertEquals(180L, v.insideSeconds)
        assertTrue(v.status != VisitStatus.TRACKING_GAP)
        val exits = f.transitions(TransitionKind.INSIDE_EXIT)
        assertEquals(200_000L, exits[0].tMs)
        assertEquals(500_000L, exits[0].detectedAtMs)
    }

    @Test
    fun gapDetectedOnNextInputAfterProcessDeath() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 200)
        val ev = f.gnss(3200, 25f) // first input 50 min later, no ticks in between
        assertTrue(ev.any { it is EngineEvent.Transition && it.kind == TransitionKind.GAP_START })
        val v = f.closed().single()
        assertEquals(VisitStatus.TRACKING_GAP, v.status)
        assertEquals(3000L, v.gapSeconds)
        assertEquals(200_000L, v.lotDepartMs)
    }

    @Test
    fun twoSitesSameScoreAreAmbiguous() {
        val f = feeder(testSite("s1"), testSite("s2", at = off(10.0, 0.0)))
        f.act(0, Activity.STILL)
        for (t in 60..120 step 5) f.fix(t, off(5.0, -60.0))
        for (t in 125..300 step 5) f.fix(t, off(5.0, 0.0)) // equidistant: identical scores
        for (t in 305..420 step 5) f.fix(t, off(5.0, -60.0))
        f.act(425, Activity.IN_VEHICLE)
        for (t in 425..600 step 5) f.fix(t, off(5.0, -60.0 - (t - 425) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertTrue(v.ambiguous)
        assertEquals(VisitStatus.UNVERIFIED, v.status)
        assertEquals(setOf("s1", "s2"), v.candidates.map { it.siteId }.toSet())
        assertEquals(1, v.insideIntervals.size)
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single()
        assertEquals(2, enter.candidates.size)
    }

    @Test
    fun clearWinnerIsNotAmbiguous() {
        val f = feeder(testSite("s1"), testSite("s2", at = off(60.0, 0.0)))
        f.act(0, Activity.STILL)
        for (t in 60..120 step 5) f.fix(t, PARK)
        for (t in 125..400 step 5) f.fix(t, BASE)
        for (t in 405..520 step 5) f.fix(t, PARK)
        f.act(525, Activity.IN_VEHICLE)
        for (t in 525..700 step 5) f.fix(t, off(0.0, -60.0 - (t - 525) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertFalse(v.ambiguous)
        assertEquals("s1", v.siteId)
        assertEquals(VisitStatus.CONFIRMED, v.status)
        assertEquals(listOf(Pair(125_000L, 405_000L)), v.insideIntervals)
        assertTrue(v.confidence >= 0.70f)
    }

    @Test
    fun loiterIsLotOnly() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 60..1260 step 5) f.fix(t, PARK)
        f.act(1265, Activity.IN_VEHICLE)
        for (t in 1265..1500 step 5) f.fix(t, off(0.0, -60.0 - (t - 1265) * 10.0), speed = 10f)
        val v = f.closed().single()
        assertEquals(VisitStatus.LOT_ONLY, v.status)
        assertEquals(0L, v.insideSeconds)
        assertTrue(v.insideIntervals.isEmpty())
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
    }

    @Test
    fun mockFixesIgnoredWithRateLimitedHealth() {
        val f = feeder(testSite("s1"))
        for (t in 0..1200 step 10) f.fix(t, BASE, mock = true)
        val health = f.events.filterIsInstance<EngineEvent.Health>()
        assertEquals(listOf(0L, 600_000L, 1_200_000L), health.map { it.tMs })
        assertTrue(health.all { it.kind == HealthKind.MOCK_LOCATION })
        assertTrue(f.events.none { it is EngineEvent.Transition })
        assertEquals(SamplingMode.FAR, f.engine.samplingMode())
    }

    @Test
    fun staleDuplicateAndOutOfOrderInputsAreTolerated() {
        val f = feeder(testSite("s1"))
        f.fix(100, PARK)
        assertTrue(f.fix(100, PARK).isEmpty()) // duplicate timestamp
        assertTrue(f.fix(90, PARK).isEmpty()) // older than newest fix by > 5 s
        assertTrue(f.gnss(50, 40f).isEmpty())
        assertTrue(f.act(10, Activity.IN_VEHICLE).isEmpty())
        assertTrue(f.wifi(20, "3c:52:82:00:00:01" to -50).isEmpty())
        assertTrue(f.tick(30).isEmpty())
        f.fix(97, PARK) // slightly out of order: processed without crashing
        f.fix(98, PARK.let { LatLon(it.lat, it.lon) }, acc = Float.NaN, speed = Float.NaN)
        f.fix(140, PARK)
        assertEquals(1, f.transitions(TransitionKind.LOT_ARRIVE).size)
        assertEquals(Activity.UNKNOWN, f.engine.snapshot().activity)
    }

    @Test
    fun onlyOneVisitOpenAtATime() {
        val f = feeder(testSite("s1"), testSite("far", at = off(0.0, 300.0)))
        f.act(0, Activity.STILL)
        for (t in 0..100 step 5) f.fix(t, PARK)
        // drive straight to the other site without stopping, park there
        for (t in 105..135 step 5) f.fix(t, off(0.0, -60.0 + (t - 100) * 10.0), speed = 10f)
        for (t in 140..400 step 5) f.fix(t, off(0.0, 300.0))
        val arrivals = f.transitions(TransitionKind.LOT_ARRIVE)
        assertEquals(2, arrivals.size)
        val closed = f.closed()
        assertEquals(1, closed.size)
        assertEquals("s1", closed[0].siteId)
        // the second arrival happens only after the first visit closed
        val firstClose = f.events.indexOfFirst { it is EngineEvent.VisitClosed }
        val secondArrive = f.events.indexOfLast { it is EngineEvent.Transition && it.kind == TransitionKind.LOT_ARRIVE }
        assertTrue(firstClose < secondArrive)
        assertNotNull(f.engine.currentStatus().visitId)
        assertEquals("far", f.engine.currentStatus().siteId)
    }
}
