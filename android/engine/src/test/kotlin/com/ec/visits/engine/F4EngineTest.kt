package com.ec.visits.engine

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Fix batch F4: latch hardening, tablet use, Wi-Fi seeding from tablet use, no cutoff. */
class F4EngineTest {
    private val ap = "3c:52:82:11:22:33"
    private val hotspot = "da:a1:19:6b:2c:01"
    private val weakAp = "11:22:33:44:55:66"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))
    private fun visit(f: Feeder): VisitData = f.engine.snapshot().visit!!
    private fun latched(f: Feeder) = f.engine.snapshot().vehicleLatched

    // ------------------------------------------------------------------ 1a: displacement must persist

    @Test
    fun displacementReleaseNeedsThirtySecondsOfFarFixes() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        f.fix(10, PARK) // anchor
        for (t in 15..40 step 5) f.fix(t, BASE) // 6 far fixes spanning 25 s
        assertTrue(latched(f))
        f.fix(45, BASE) // span 30 s
        assertFalse(latched(f))
    }

    // ------------------------------------------------------------------ 1b: re-latch

    /** Latched at PARK, walks to the anchor (geo-only score 1) and gets released by displacement at 95 s. */
    private fun releasedByDisplacement(onFootAt: Int? = null): Feeder {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..60 step 5) f.fix(t, PARK) // anchor at 10 s; LOT_ARRIVE at 40 s
        if (onFootAt != null) f.act(onFootAt, Activity.ON_FOOT)
        f.use(62, true)
        for (t in 65..300 step 5) f.fix(t, BASE)
        return f
    }

    @Test
    fun returningToTheCarReLatchesAndDiscardsCreditSinceRelease() {
        val f = releasedByDisplacement()
        assertFalse(latched(f))
        assertEquals(95_000L, f.engine.snapshot().latchReleasedAtMs)
        assertTrue(visit(f).possibleInsideMs > 0)
        assertTrue(visit(f).inUseOutOfVehicleMs > 0)
        f.fix(305, PARK)
        f.fix(310, PARK)
        assertFalse(latched(f))
        f.fix(315, PARK) // third conclusive fix back at the car
        assertTrue(latched(f))
        assertEquals(PARK, f.engine.snapshot().parkAnchor)
        assertEquals(0L, visit(f).possibleInsideMs) // nothing had been credited before the release
        assertEquals(0L, visit(f).inUseOutOfVehicleMs)
        assertEquals(0L, visit(f).inUseRoofMs)
    }

    @Test
    fun inaccurateFixesNearTheCarDoNotReLatch() {
        val f = releasedByDisplacement()
        // F6 (N5) raised the limit from 15 m to 25 m accuracy; 30 m is still too vague to say "at the car"
        for (t in 305..400 step 5) f.fix(t, PARK, acc = 30f)
        assertFalse(latched(f))
    }

    @Test
    fun moderatelyAccurateFixesBesideTheCarReLatch() {
        // F6 (N5): accuracy 20 m (beside a wall / under a canopy), 18 m from the anchor: within max(15, 20)
        val f = releasedByDisplacement()
        f.fix(305, off(0.0, -60.0 + 18.0), acc = 20f)
        f.fix(310, off(0.0, -60.0 + 18.0), acc = 20f)
        assertFalse(latched(f))
        f.fix(315, off(0.0, -60.0 + 18.0), acc = 20f)
        assertTrue(latched(f))
        // 18 m away with 10 m accuracy is not at the car: max(15, 10) = 15 < 18
        val g = releasedByDisplacement()
        for (t in 305..400 step 5) g.fix(t, off(0.0, -60.0 + 18.0), acc = 10f)
        assertFalse(latched(g))
    }

    // F5 replaced the F4 test "onFootReleaseNeverReLatches": an ON_FOOT release now re-latches too, but only
    // after the rep has stayed back at the car (good fixes) for relatchStayS with no further ON_FOOT.
    @Test
    fun onFootReleaseReLatchesOnlyAfterSixtySecondsBackAtTheCar() {
        val f = releasedByDisplacement(onFootAt = 63)
        assertFalse(latched(f))
        val useBeforeReturn = visit(f).inUseOutOfVehicleMs
        assertTrue(useBeforeReturn > 0)
        for (t in 305..360 step 5) f.fix(t, PARK) // return begins at 305 s
        assertFalse(latched(f)) // 55 s at the car
        val useAtReturn = f.engine.snapshot().tabletAtReturnMs
        f.fix(365, PARK) // 60 s
        assertTrue(latched(f))
        assertEquals(PARK, f.engine.snapshot().parkAnchor)
        assertEquals(useAtReturn, visit(f).inUseOutOfVehicleMs) // credit since the return began is discarded
        assertTrue(visit(f).inUseOutOfVehicleMs >= useBeforeReturn)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isNotEmpty()) // inside time recorded is kept
        // walking away again releases by displacement (30 s of far fixes)
        for (t in 370..400 step 5) f.fix(t, BASE)
        assertFalse(latched(f))
    }

    @Test
    fun anotherOnFootRestartsTheReturnRun() {
        val f = releasedByDisplacement(onFootAt = 63)
        for (t in 305..335 step 5) f.fix(t, PARK)
        f.act(338, Activity.ON_FOOT) // fetching something from the boot: still moving around
        for (t in 340..395 step 5) f.fix(t, PARK)
        assertFalse(latched(f)) // return restarted at 340 s: only 55 s
        f.fix(400, PARK)
        assertTrue(latched(f))
    }

    // ------------------------------------------------------------------ 1c: speed spikes

    @Test
    fun singleSpeedSpikeDoesNotLatchWhileInsideButSustainedMotionDoes() {
        val f = feeder(testSite("s1"))
        driveParkAndGoInside(f, 300) // inside since 125 s, released by ON_FOOT at 122 s
        f.fix(305, BASE, speed = 8f) // multipath spike, no displacement
        assertFalse(latched(f))
        f.fix(310, off(0.0, 40.0), speed = 8f)
        f.fix(315, off(0.0, 80.0), speed = 8f)
        assertFalse(latched(f))
        f.fix(320, off(0.0, 120.0), speed = 8f) // third consecutive fast fix moving at that speed
        assertTrue(latched(f))
    }

    @Test
    fun speedSpikeLatchesOnlyShortlyAfterRelease() {
        fun run(spikeAt: Int): Boolean {
            val f = feeder(testSite("s1"))
            f.act(0, Activity.IN_VEHICLE)
            for (t in 10..60 step 5) f.fix(t, PARK)
            f.act(62, Activity.ON_FOOT)
            // stays 25 m from the car (F5: standing at the car for 60 s would re-latch by itself)
            val away = off(0.0, -35.0)
            for (t in 65 until spikeAt step 5) f.fix(t, away)
            f.fix(spikeAt, away, speed = 8f)
            return latched(f)
        }
        assertTrue(run(100)) // released 38 s ago, not inside: old behaviour
        assertFalse(run(205)) // released 143 s ago: one spike is not enough
    }

    // ------------------------------------------------------------------ 2: tablet-use accrual

    @Test
    fun tabletUseAccruesOutOfVehicleWithA30sCap() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL) // never in a vehicle
        for (t in 0..40 step 5) f.fix(t, PARK) // visit opens at 30 s
        f.use(45, true)
        f.fix(50, PARK)
        f.fix(55, PARK)
        assertEquals(10_000L, visit(f).inUseOutOfVehicleMs)
        f.fix(115, PARK) // 60 s without input: only 30 s credited
        assertEquals(40_000L, visit(f).inUseOutOfVehicleMs)
        f.use(120, false)
        f.fix(125, PARK)
        assertEquals(45_000L, visit(f).inUseOutOfVehicleMs)
    }

    @Test
    fun tabletUseInTheCarIsNotCredited() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.act(5, Activity.STILL)
        for (t in 10..40 step 5) f.fix(t, PARK)
        f.use(45, true)
        for (t in 50..400 step 5) f.fix(t, PARK)
        assertEquals(0L, visit(f).inUseOutOfVehicleMs)
    }

    // ------------------------------------------------------------------ 3: status rule

    private fun lotStopWithTabletUse(useS: Int): VisitSummary {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..400 step 5) {
            if (t == 100) f.use(100, true)
            if (t == 100 + useS) f.use(t, false)
            f.fix(t, PARK)
        }
        f.act(405, Activity.IN_VEHICLE)
        for (t in 405..600 step 5) f.fix(t, off(0.0, -60.0 - (t - 405) * 10.0), speed = 10f)
        return f.closed().single()
    }

    @Test
    fun tabletUseOfTwoMinutesIsNeverLotOnlyButAddsNoInsideTime() {
        val v = lotStopWithTabletUse(150)
        assertEquals(VisitStatus.UNVERIFIED, v.status)
        assertEquals(0L, v.insideSeconds)
        assertTrue("tablet_use" in v.signalsUsed)
        val short = lotStopWithTabletUse(100)
        assertEquals(VisitStatus.LOT_ONLY, short.status)
        assertFalse("tablet_use" in short.signalsUsed)
    }

    // ------------------------------------------------------------------ 4: Wi-Fi seeding from tablet use

    /**
     * Tablet in use 120..400 s at [spot], scans every 30 s. Default spot off(0, 24): just inside the 25 m inside
     * radius (geo = 0.63, meets the F5 geometry floor) with a score of ~0.67 (never INSIDE, so the
     * confirmed-visit path stays quiet). off(0, 30) is 5 m outside (geo = 0.05: the sidewalk case).
     */
    private fun tabletSession(
        site: Site = testSite("s1"),
        cn0: Float = 34f,
        inCar: Boolean = false,
        zeroSatellites: Boolean = false,
        withBaseline: Boolean = true,
        spot: LatLon = off(0.0, 24.0),
    ): Feeder {
        val f = feeder(site)
        f.act(0, Activity.IN_VEHICLE)
        if (withBaseline) driveWithBaseline(f, 0, 50)
        f.act(55, if (inCar) Activity.STILL else Activity.ON_FOOT)
        for (t in 60..400 step 5) {
            if (t == 120) f.use(120, true)
            if (t % 30 == 0) f.wifi(t, ap to -60, hotspot to -40, weakAp to -75)
            if (zeroSatellites) f.engine.onGnss(GnssSnapshot(t * 1000L, 0, 0f)) else f.gnss(t, cn0)
            f.fix(t, spot)
        }
        return f
    }

    private fun tabletProposals(f: Feeder) =
        f.events.filterIsInstance<EngineEvent.WifiProposal>().filter { it.source == WifiProposalSource.TABLET_IN_USE }

    @Test
    fun tabletUseUnderARoofSeedsTheStoreAp() {
        val f = tabletSession()
        val p = tabletProposals(f).single()
        assertEquals(listOf(ap), p.bssids) // hotspot (locally administered) and weak AP excluded
        assertEquals("s1", p.siteId)
        assertTrue(p.tMs >= 240_000L, "needs tabletUseMinS of use")
        assertTrue(f.events.filterIsInstance<EngineEvent.WifiProposal>().none { it.source == WifiProposalSource.CONFIRMED_VISIT })
    }

    @Test
    fun zeroSatelliteSnapshotCountsAsRoofEvenWithoutBaseline() {
        // zero satellites = roof evidence with no baseline at all; the geometry floor is met at off(0, 24)
        val f = tabletSession(zeroSatellites = true, withBaseline = false)
        assertEquals(1, tabletProposals(f).size)
        // F6 (N3): zero satellites no longer bypass the geometry floor (was: proposal 5 m outside under F5)
        val outside = tabletSession(zeroSatellites = true, withBaseline = false, spot = off(0.0, 30.0))
        assertTrue(tabletProposals(outside).isEmpty())
    }

    @Test
    fun noSeedingWhenTheGeometryFloorFails() {
        // F5: the same session 5 m outside the inside radius (the storefront-canopy case) proposes nothing
        val f = tabletSession(spot = off(0.0, 30.0))
        assertTrue(tabletProposals(f).isEmpty())
        val v = visit(f)
        assertTrue(v.inUseOutOfVehicleMs >= 120_000L && v.inUseRoofMs >= 60_000L) // only the floor is missing
        assertTrue(v.tabletGeoSum / v.tabletGeoN < 0.5)
    }

    @Test
    fun noSeedingWithoutRoofInTheCarOrWhenAlreadyKnown() {
        assertTrue(tabletProposals(tabletSession(cn0 = 40f)).isEmpty()) // open sky
        assertTrue(tabletProposals(tabletSession(inCar = true)).isEmpty()) // latched in the car
        assertTrue(tabletProposals(tabletSession(site = testSite("s1", wifi = listOf(ap)))).isEmpty())
    }

    @Test
    fun wireFormatWritesTheProposalSource() {
        val p = EngineEvent.WifiProposal("s1", "v1", listOf(ap), 5L, WifiProposalSource.TABLET_IN_USE)
        val m = Json.parse(WireFormat.eventToJson(p, "e1", 0)) as Map<*, *>
        assertEquals("TABLET_IN_USE", (m["payload"] as Map<*, *>)["source"])
        val d = Json.parse(WireFormat.eventToJson(EngineEvent.WifiProposal("s1", "v1", listOf(ap), 5L), "e2", 0)) as Map<*, *>
        assertEquals("CONFIRMED_VISIT", (d["payload"] as Map<*, *>)["source"])
    }

    @Test
    fun tabletStateRoundTripsAndOldSnapshotsDecode() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..40 step 5) f.fix(t, PARK)
        f.use(45, true)
        f.wifi(50, ap to -60)
        for (t in 50..100 step 5) f.fix(t, PARK)
        val snap = f.engine.snapshot()
        assertTrue(snap.deviceInUse && snap.visit!!.inUseOutOfVehicleMs > 0 && snap.visit!!.tabletWifiCounts.isNotEmpty())
        val json = EngineStateJson.encode(snap)
        assertEquals(snap, EngineStateJson.decode(json))
        // drop the visit-level F4 block (contiguous, last in the visit object)
        val i = json.indexOf(",\"in_use_out_of_vehicle_ms\":")
        val j = json.indexOf('}', json.indexOf("\"tablet_proposed\":"))
        assertTrue(i > 0 && j > i)
        val old = EngineStateJson.decode(json.substring(0, i) + json.substring(j))
        assertEquals(0L, old.visit!!.inUseOutOfVehicleMs)
        assertTrue(old.visit!!.tabletWifiCounts.isEmpty())
    }

    // ------------------------------------------------------------------ 5: no cutoff

    @Test
    fun fiveHourVisitAcrossNineteenHundredAndMidnightIsOneVisit() {
        val zone = ZoneId.of("America/Phoenix")
        // arrive 18:57 local; inside 18:59:05 .. 00:01:05 next day (5 h 2 min)
        val start = ZonedDateTime.of(2026, 11, 22, 18, 57, 0, 0, zone).toInstant().toEpochMilli()
        fun at(s: Int) = start + s * 1000L
        val e = VisitEngine(EngineConfig(), listOf(testSite("venue")), idSeq())
        val events = ArrayList<EngineEvent>()
        events += e.onActivity(ActivityUpdate(at(0), Activity.IN_VEHICLE))
        for (s in 0..50 step 5) events += e.onGnss(GnssSnapshot(at(s), 10, 40f))
        events += e.onActivity(ActivityUpdate(at(55), Activity.ON_FOOT))
        for (s in 60..120 step 5) events += e.onLocation(LocationFix(at(s), PARK.lat, PARK.lon, 4f, 0f))
        val insideEnd = 125 + 5 * 3600 + 120 // inside 5 h 2 min from 125 s
        var nextTick = 30
        for (s in 125 until insideEnd step 10) {
            events += e.onGnss(GnssSnapshot(at(s), 6, 25f))
            events += e.onLocation(LocationFix(at(s), BASE.lat, BASE.lon, 6f, 0f))
            if (s >= nextTick) {
                events += e.onTick(at(s))
                nextTick = s + 30
            }
        }
        for (s in insideEnd..insideEnd + 120 step 5) events += e.onLocation(LocationFix(at(s), PARK.lat, PARK.lon, 4f, 0f))
        events += e.onActivity(ActivityUpdate(at(insideEnd + 125), Activity.IN_VEHICLE))
        for (s in insideEnd + 125..insideEnd + 400 step 5) {
            events += e.onLocation(LocationFix(at(s), PARK.lat, PARK.lon + (s - insideEnd - 125) * 0.0001, 4f, 10f))
        }
        val closed = events.filterIsInstance<EngineEvent.VisitClosed>().map { it.summary }
        val v = closed.single()
        assertEquals(1, v.insideIntervals.size)
        assertEquals(at(125), v.insideIntervals[0].first)
        assertEquals(at(insideEnd), v.insideIntervals[0].second)
        assertEquals(5L * 3600L + 120L, v.insideSeconds)
        assertTrue(v.status != VisitStatus.TRACKING_GAP)
        // the visit really crosses 19:00 and local midnight; local-date handling is the server's job
        val startLocal = Instant.ofEpochMilli(v.insideIntervals[0].first).atZone(zone)
        val endLocal = Instant.ofEpochMilli(v.insideIntervals[0].second).atZone(zone)
        assertEquals(18, startLocal.hour)
        assertEquals(startLocal.toLocalDate().plusDays(1), endLocal.toLocalDate())
        assertNotEquals(startLocal.toLocalDate(), endLocal.toLocalDate())
    }
}
