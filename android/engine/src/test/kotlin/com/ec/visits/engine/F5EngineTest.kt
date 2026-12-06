package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Fix batch F5: baseline only while moving fast; exit backdating not delayed by the 60 s Wi-Fi memory. */
class F5EngineTest {
    private val ap = "3c:52:82:11:22:33"

    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))

    // ------------------------------------------------------------------ 1: GNSS baseline contamination

    @Test
    fun parkedSamplesWithInVehicleStillShowingNeverEnterTheBaseline() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE) // never changes: activity recognition lags after parking
        for (t in 0..60 step 5) {
            f.gnss(t, 37f)
            f.fix(t, PARK) // parked, reported speed 0
        }
        for (t in 61..65) f.gnss(t, 37f)
        assertTrue(f.engine.snapshot().gnssBaseline.isEmpty())
        // driving faster than gnssBaselineMinSpeedMps (3 m/s by default; reported speed here) is accepted
        f.fix(70, off(0.0, -600.0), speed = 12f)
        f.gnss(71, 40f)
        assertEquals(listOf(40f), f.engine.snapshot().gnssBaseline.map { it.avgCn0DbHzTop4 })
    }

    @Test
    fun derivedSpeedQualifiesWhenNoneIsReported() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.IN_VEHICLE)
        for (k in 0..4) {
            f.fix(5 * k, off(0.0, -1100.0 + 60.0 * k), acc = 5f, speed = null) // 12 m/s, no speed field
            f.gnss(5 * k + 1, 40f)
        }
        // the first fix has no derived speed (no earlier fix); the next four do (~10.6 m/s after accuracy)
        assertEquals(4, f.engine.snapshot().gnssBaseline.size)
        // crawling at 2 m/s with null speed does not qualify
        val g = feeder(testSite("s1"))
        g.act(0, Activity.IN_VEHICLE)
        for (k in 0..6) {
            g.fix(5 * k, off(0.0, -1100.0 + 10.0 * k), acc = 5f, speed = null)
            g.gnss(5 * k + 1, 40f)
        }
        assertTrue(g.engine.snapshot().gnssBaseline.isEmpty())
    }

    // ------------------------------------------------------------------ 2: exit backdating with Wi-Fi

    @Test
    fun insideExitIsBackdatedToTheFirstOutdoorScanNotTheEndOfTheWifiWindow() {
        val f = feeder(testSite("s1", wifi = listOf(ap)))
        f.act(0, Activity.STILL)
        for (t in 0..300 step 5) { // inside at the anchor; store AP strong
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.fix(t, BASE)
        }
        for (t in 305..500 step 5) { // walked out to the car 60 m away; AP weak through the wall
            if (t % 30 == 0) f.wifi(t, ap to -85)
            f.fix(t, PARK)
        }
        val exit = f.transitions(TransitionKind.INSIDE_EXIT).single()
        // contract score keeps wifi = 1.0 until the 300 s scan ages out (360 s): raw 0.44 > 0.30 until 365 s.
        // The backdate uses the latest scan: the first outdoor scan (330 s) already reads weak -> 330 s.
        assertEquals(330_000L, exit.tMs)
        assertEquals(0L, f.transitions(TransitionKind.INSIDE_ENTER).single().tMs)
    }

    @Test
    fun withoutAFingerprintTheExitRunIsUnchanged() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        for (t in 0..300 step 5) {
            if (t % 30 == 0) f.wifi(t, ap to -55)
            f.fix(t, BASE)
        }
        for (t in 305..500 step 5) f.fix(t, PARK)
        assertEquals(305_000L, f.transitions(TransitionKind.INSIDE_EXIT).single().tMs)
    }
}
