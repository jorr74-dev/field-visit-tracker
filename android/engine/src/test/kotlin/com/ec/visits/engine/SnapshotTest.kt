package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotTest {
    private fun newFeeder(prefix: String = "visit") =
        Feeder(VisitEngine(EngineConfig(), listOf(testSite("s1")), idSeq(prefix)))

    @Test
    fun roundTripMidVisitContinuesIdentically() {
        val steps = standardVisitScript()
        val a = newFeeder()
        val split = steps.size / 2
        for (i in 0 until split) steps[i](a)
        val nA = a.events.size

        val snap = a.engine.snapshot()
        val visit = assertNotNull(snap.visit)
        assertNotNull(visit.insideStartMs, "split point should be mid inside interval")

        val json = EngineStateJson.encode(snap)
        val decoded = EngineStateJson.decode(json)
        assertEquals(snap, decoded)
        assertEquals(json, EngineStateJson.encode(decoded))

        val c = newFeeder("unused")
        c.engine.restore(decoded)
        for (i in split until steps.size) {
            steps[i](a)
            steps[i](c)
        }
        assertEquals(a.events.subList(nA, a.events.size), c.events)
        assertTrue(c.closed().isNotEmpty())
        assertEquals(a.engine.snapshot(), c.engine.snapshot())
    }

    @Test
    fun snapshotIsADeepCopy() {
        val steps = standardVisitScript()
        val a = newFeeder()
        for (i in 0 until 150) steps[i](a)
        val snap = a.engine.snapshot()
        val frozen = EngineStateJson.encode(snap)
        for (i in 150 until 200) steps[i](a)
        assertEquals(frozen, EngineStateJson.encode(snap))
    }

    @Test
    fun emptyStateRoundTrip() {
        val s = EngineState()
        val d = EngineStateJson.decode(EngineStateJson.encode(s))
        assertEquals(s, d)
        assertNull(d.visit)
    }

    @Test
    fun extremeValuesRoundTrip() {
        val s = EngineState(
            newestFixMs = Long.MAX_VALUE - 1,
            lastFix = LocationFix(123L, 33.123456789012345, -111.98765432109876, 0.1f, null, true),
            lastSpeedMps = 1.0E-7f,
            nearestSiteDistM = 1.0 / 3.0,
            activity = Activity.ON_FOOT,
            lastScore = 0.30000000000000004,
        )
        s.ema["weird \"id\"\n\u0001"] = 2.0E-300
        s.recentScans.add(WifiScan(5L, listOf(WifiObservation("aa:bb:cc:dd:ee:ff", -91))))
        s.gnssBaseline.add(GnssSnapshot(7L, 12, 41.25f))
        val d = EngineStateJson.decode(EngineStateJson.encode(s))
        assertEquals(s, d)
    }
}
