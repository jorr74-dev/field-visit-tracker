package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WifiLearningTest {
    private val storeAp = "3c:52:82:11:22:33"
    private val hotspot = "da:a1:19:6b:2c:01" // locally administered
    private val weakAp = "11:22:33:44:55:66"

    /** Park 60..120 s, inside at the anchor 125..[endS] s (geo-only score ~1), scans every 30 s from 60 s. */
    private fun run(sites: List<Site>, insideAt: LatLon = BASE, parkAt: LatLon = PARK, endS: Int = 900): Feeder {
        val f = Feeder(VisitEngine(EngineConfig(), sites, idSeq()))
        f.act(0, Activity.STILL)
        var nextScan = 60
        for (t in 60..endS step 5) {
            if (t >= nextScan) {
                f.wifi(t, storeAp to -55, hotspot to -40, weakAp to -80)
                nextScan = t + 30
            }
            f.fix(t, if (t < 125) parkAt else insideAt)
        }
        return f
    }

    @Test
    fun proposesStableStrongApOncePerVisitAfterMinInsideTime() {
        val f = run(listOf(testSite("s1")))
        val enter = f.transitions(TransitionKind.INSIDE_ENTER).single()
        assertEquals(125_000L, enter.tMs)
        val props = f.events.filterIsInstance<EngineEvent.WifiProposal>()
        assertEquals(1, props.size)
        val p = props[0]
        assertEquals(listOf(storeAp), p.bssids)
        assertEquals("s1", p.siteId)
        assertEquals("visit-0", p.visitId)
        assertTrue(p.tMs >= enter.tMs + 300_000L, "needs wifiLearnMinInsideS of inside time")
    }

    @Test
    fun noProposalBeforeMinInsideTime() {
        val f = run(listOf(testSite("s1")), endS = 400)
        assertTrue(f.events.none { it is EngineEvent.WifiProposal })
    }

    @Test
    fun knownBssidsAreNotProposed() {
        val f = run(listOf(testSite("s1", wifi = listOf(storeAp))))
        assertTrue(f.events.none { it is EngineEvent.WifiProposal })
    }

    @Test
    fun ambiguousVisitDoesNotLearn() {
        val sites = listOf(testSite("s1"), testSite("s2", at = off(10.0, 0.0)))
        val f = run(sites, insideAt = off(5.0, 0.0), parkAt = off(5.0, -60.0))
        assertEquals(1, f.transitions(TransitionKind.INSIDE_ENTER).size)
        assertTrue(f.events.none { it is EngineEvent.WifiProposal })
    }

    @Test
    fun lotOnlyVisitDoesNotLearn() {
        val f = run(listOf(testSite("s1")), insideAt = PARK)
        assertTrue(f.transitions(TransitionKind.LOT_ARRIVE).isNotEmpty())
        assertTrue(f.events.none { it is EngineEvent.WifiProposal })
    }

    @Test
    fun locallyAdministeredDetection() {
        assertTrue(VisitEngine.isLocallyAdministered(hotspot))
        assertTrue(VisitEngine.isLocallyAdministered("02:00:00:00:00:00"))
        assertTrue(VisitEngine.isLocallyAdministered("not-a-mac"))
        assertFalse(VisitEngine.isLocallyAdministered(storeAp))
        assertFalse(VisitEngine.isLocallyAdministered("00:11:22:33:44:55"))
        assertFalse(VisitEngine.isLocallyAdministered("F4:F2:6D:AA:BB:CC"))
    }
}
