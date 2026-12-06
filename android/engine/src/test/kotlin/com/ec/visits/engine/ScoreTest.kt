package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Inside-score formula (contract 2): geo 0.45 / wifi 0.35 / gnss 0.20, renormalised over known signals.
 * The first scored fix initialises the EMA, so currentStatus().score equals the raw score there.
 * A fix 25 m from a no-footprint anchor with inside radius 25 m has d = 0 -> geo = 0.5.
 */
class ScoreTest {
    private val ap = "3c:52:82:00:00:01"
    private val edge: LatLon get() = off(0.0, 25.0)

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))

    private fun withGnssBaseline(f: Feeder, currentCn0: Float, atS: Int = 7) {
        f.act(0, Activity.IN_VEHICLE)
        driveWithBaseline(f, 1, 5, stepS = 1)
        f.act(6, Activity.ON_FOOT) // out of the car on foot (an F3 vehicle latch would gate a STILL rep)
        f.gnss(atS, currentCn0)
    }

    @Test
    fun geoOnly() {
        val f = feeder(testSite("s1"))
        f.fix(10, edge)
        assertEquals(0.5, f.score()!!, 1e-3)
    }

    @Test
    fun geoAndGnss() {
        val f = feeder(testSite("s1"))
        withGnssBaseline(f, 32f) // drop 8 dB = full indoor evidence
        f.fix(8, edge)
        assertEquals((0.45 * 0.5 + 0.20 * 1.0) / 0.65, f.score()!!, 1e-3)
    }

    @Test
    fun partialGnssDrop() {
        val f = feeder(testSite("s1"))
        withGnssBaseline(f, 36f) // drop 4 dB = 0.5
        f.fix(8, edge)
        assertEquals((0.45 * 0.5 + 0.20 * 0.5) / 0.65, f.score()!!, 1e-3)
    }

    @Test
    fun geoAndStrongWifi() {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        f.wifi(5, ap.uppercase() to -60)
        f.fix(8, edge)
        assertEquals((0.45 * 0.5 + 0.35 * 1.0) / 0.80, f.score()!!, 1e-3)
    }

    @Test
    fun weakWifiCountsHalf() {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        f.wifi(5, ap to -80)
        f.fix(8, edge)
        assertEquals((0.45 * 0.5 + 0.35 * 0.5) / 0.80, f.score()!!, 1e-3)
    }

    @Test
    fun fingerprintNotSeenCountsZero() {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        f.wifi(5, "3c:52:82:99:99:99" to -50)
        f.fix(8, edge)
        assertEquals((0.45 * 0.5) / 0.80, f.score()!!, 1e-3)
    }

    @Test
    fun staleWifiAndGnssAreUnknown() {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        withGnssBaseline(f, 32f)
        f.wifi(7, ap to -50)
        f.fix(80, edge) // both older than 60 s
        assertEquals(0.5, f.score()!!, 1e-3)
    }

    @Test
    fun allThreeSignals() {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        withGnssBaseline(f, 30f)
        f.wifi(7, ap to -55)
        f.fix(8, edge)
        assertEquals(0.45 * 0.5 + 0.35 + 0.20, f.score()!!, 1e-3)
    }

    @Test
    fun noBaselineMeansGnssUnknown() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        f.gnss(5, 20f) // not driving: not a baseline sample
        f.fix(8, edge)
        assertEquals(0.5, f.score()!!, 1e-3)
    }

    @Test
    fun inVehicleGatesToZero() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        f.fix(5, BASE)
        assertEquals(0.0, f.score()!!, 1e-9)
    }

    @Test
    fun speedGate() {
        val fast = feeder(testSite("s1"))
        fast.fix(5, edge, speed = 3.5f) // > 2 * stopSpeed
        assertEquals(0.0, fast.score()!!, 1e-9)
        val slow = feeder(testSite("s1"))
        slow.fix(5, edge, speed = 2.9f)
        assertEquals(0.5, slow.score()!!, 1e-3)
    }

    @Test
    fun outsideLotRadiusIsNotACandidate() {
        val f = feeder(testSite("s1", lotRadiusM = 120.0))
        f.fix(5, off(0.0, 130.0))
        assertNull(f.engine.currentStatus().score)
        assertEquals(TrackerState.NEAR, f.engine.currentStatus().state)
    }

    @Test
    fun footprintGeometryDrivesGeo() {
        // 40 x 40 m footprint centred on BASE; a fix exactly on the boundary -> 0.5, deep inside -> ~1
        val fp = listOf(off(-20.0, -20.0), off(20.0, -20.0), off(20.0, 20.0), off(-20.0, 20.0))
        val f1 = feeder(testSite("s1", footprint = fp))
        f1.fix(5, off(0.0, 20.0))
        assertEquals(0.5, f1.score()!!, 1e-3)
        val f2 = feeder(testSite("s1", footprint = fp))
        f2.fix(5, BASE, acc = 4f) // d = -20, sigma = 3
        assertEquals(1.0, f2.score()!!, 1e-6)
        val f3 = feeder(testSite("s1", footprint = fp))
        f3.fix(5, off(0.0, 30.0), acc = 10f) // d = +10, sigma = 7
        assertEquals(Geo.normalCdf(-10.0 / 7.0), f3.score()!!, 1e-3)
    }

    @Test
    fun emaSmoothing() {
        val f = feeder(testSite("s1"))
        f.fix(5, edge) // raw 0.5
        f.fix(10, BASE) // raw ~1.0
        assertEquals(0.35 * 1.0 + 0.65 * 0.5, f.score()!!, 1e-3)
    }
}
