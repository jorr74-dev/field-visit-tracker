package com.ec.visits.sim

import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.FootprintQuality
import com.ec.visits.engine.Json
import com.ec.visits.engine.TransitionKind
import com.ec.visits.engine.VisitStatus
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Every scenario through the real engine with contract-default EngineConfig. */
class ScenarioTest {
    private fun run(key: String): ScenarioResult = Scenarios.run(Scenarios.byKey(key))

    private fun assertWithin(limitS: Double, errS: Double?, what: String) {
        val e = assertNotNull(errS, "$what: missing")
        assertTrue(abs(e) <= limitS, "$what error ${e}s exceeds ${limitS}s")
    }

    private fun describe(r: ScenarioResult): String =
        "actual=${r.actualLabel()} visits=${r.visits} truth=${r.truth}"

    private fun hasEnter(r: ScenarioResult) = r.transitions.any { it.kind == TransitionKind.INSIDE_ENTER }

    @Test
    fun a_normalVisitWithFootprint() {
        val r = run("a")
        val v = r.visits.single()
        assertEquals(VisitStatus.CONFIRMED, v.status, describe(r))
        assertEquals("site_a", v.siteId)
        assertEquals(1, v.insideIntervals.size, describe(r))
        assertFalse(v.ambiguous)
        assertWithin(60.0, r.insideStartErrS(), "inside start")
        assertWithin(60.0, r.insideEndErrS(), "inside end")
    }

    @Test
    fun b_lotLoiterIsLotOnly() {
        val r = run("b")
        val v = r.visits.single()
        assertEquals(VisitStatus.LOT_ONLY, v.status, describe(r))
        assertEquals(0L, v.insideSeconds)
        assertFalse(hasEnter(r))
        assertTrue(v.lotSeconds >= 18 * 60, "lot seconds ${v.lotSeconds}")
    }

    @Test
    fun c_driveByProducesNothing() {
        val r = run("c")
        assertTrue(r.visits.isEmpty(), describe(r))
        assertTrue(r.transitions.isEmpty())
    }

    @Test
    fun d_plazaWithoutWifiIsAmbiguous() {
        val r = run("d")
        val v = r.visits.single()
        assertTrue(v.ambiguous, describe(r))
        assertEquals(VisitStatus.UNVERIFIED, v.status)
        assertTrue(v.insideSeconds > 0)
        assertEquals(setOf("site_p1", "site_p2"), v.candidates.map { it.siteId }.toSet())
    }

    @Test
    fun e_plazaWithLearnedWifiPicksTheRightStore() {
        val r = run("e")
        val v = r.visits.single()
        assertEquals("site_p1", v.siteId, describe(r))
        assertFalse(v.ambiguous, describe(r))
        assertEquals(VisitStatus.CONFIRMED, v.status)
        assertTrue("wifi" in v.signalsUsed)
        assertWithin(60.0, r.insideStartErrS(), "inside start")
        assertWithin(60.0, r.insideEndErrS(), "inside end")
    }

    @Test
    fun f_stepOutIsOneVisitTwoIntervals() {
        val r = run("f")
        val v = r.visits.single()
        assertEquals(2, v.insideIntervals.size, describe(r))
        assertEquals(VisitStatus.CONFIRMED, v.status)
        val truth = r.truth.single().intervals
        assertEquals(2, truth.size)
        for (k in 0..1) {
            assertWithin(60.0, (v.insideIntervals[k].first - truth[k].first) / 1000.0, "interval $k start")
            assertWithin(60.0, (v.insideIntervals[k].second - truth[k].second) / 1000.0, "interval $k end")
        }
    }

    @Test
    fun g_noFootprintEntranceRadiusFallback() {
        val r = run("g")
        val v = r.visits.single()
        assertEquals(VisitStatus.CONFIRMED, v.status, describe(r))
        assertEquals(1, v.insideIntervals.size)
        assertTrue("geo" in v.signalsUsed)
        assertWithin(60.0, r.insideStartErrS(), "inside start")
        assertWithin(60.0, r.insideEndErrS(), "inside end")
    }

    @Test
    fun h_darkTabletClosesWithTrackingGap() {
        val r = run("h")
        assertTrue(r.visits.isNotEmpty(), describe(r))
        val first = r.visits[0]
        assertEquals(VisitStatus.TRACKING_GAP, first.status, describe(r))
        assertTrue(first.gapSeconds >= 2700, "gap ${first.gapSeconds}")
        assertTrue(r.transitions.any { it.kind == TransitionKind.GAP_START })
        assertWithin(60.0, r.insideStartErrS(), "inside start")
    }

    @Test
    fun i_heavyDriftStaysOneInterval() {
        val r = run("i")
        val v = r.visits.single()
        assertEquals(1, v.insideIntervals.size, describe(r))
        assertEquals(1, r.transitions.count { it.kind == TransitionKind.INSIDE_EXIT })
    }

    @Test
    fun j_mockFixesNoVisitButHealth() {
        val r = run("j")
        assertTrue(r.visits.isEmpty(), describe(r))
        assertTrue(r.transitions.isEmpty())
        assertTrue(r.health.isNotEmpty())
    }

    @Test
    fun k_redLightIsAtMostShortLotOnly() {
        val r = run("k")
        assertFalse(hasEnter(r), describe(r))
        assertTrue(r.visits.size <= 1, describe(r))
        for (v in r.visits) {
            assertEquals(VisitStatus.LOT_ONLY, v.status)
            assertTrue(v.lotSeconds <= 120, "lot seconds ${v.lotSeconds}")
        }
    }

    @Test
    fun l_wifiLearningProposesTheStoreAp() {
        val r = run("l")
        assertEquals(3, r.visits.size, describe(r))
        assertEquals(3, r.proposals.size, describe(r))
        assertEquals(3, r.proposals.map { it.visitId }.toSet().size)
        for (p in r.proposals) {
            assertEquals("site_a", p.siteId)
            assertEquals(listOf(Scenarios.STORE_AP), p.bssids)
            assertFalse(REP_PHONE_HOTSPOT in p.bssids)
        }
        for (v in r.visits) assertEquals(VisitStatus.CONFIRMED, v.status, describe(r))
    }

    @Test
    fun runsAreDeterministic() {
        val r1 = run("f")
        val r2 = run("f")
        assertEquals(r1.events, r2.events)
    }

    @Test
    fun writesEventsAndTruthJson() {
        val r = run("a")
        val dir = Files.createTempDirectory("simtest").toFile()
        try {
            Output.writeScenario(r, dir)
            val batch = Json.parse(File(dir, "events.json").readText()) as Map<*, *>
            val events = batch["events"] as List<*>
            assertEquals(r.events.size, events.size)
            val types = events.map { (it as Map<*, *>)["type"] }.toSet()
            assertTrue("TRANSITION" in types && "VISIT_CLOSED" in types && "TRACK_SAMPLE" in types)
            val truth = Json.parse(File(dir, "truth.json").readText()) as Map<*, *>
            assertEquals(1, (truth["visits"] as List<*>).size)
            assertTrue(Output.formatTable(listOf(r)).contains("CONFIRMED"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dayModeStitchesSeveralStops() {
        val frame = Frame(Scenarios.ORIGIN_LAT, Scenarios.ORIGIN_LON)
        val sites = (0 until 4).map { i ->
            val o = Vec(i * 2000.0, 0.0)
            makeSite(
                frame, "day_$i", "Day $i", o + Vec(0.0, 18.0), o, rect(-25.0, 0.0, 25.0, 36.0).map { it + o },
                FootprintQuality.UNIT,
            )
        }
        val r = DayMode.run(sites, Scenarios.T0, seed = 7L, maxStops = 4)
        assertEquals(4, r.stops.size)
        val visits = r.visits
        assertTrue(visits.size >= 3, "visits=$visits")
        assertTrue(visits.any { it.status == VisitStatus.CONFIRMED }, "visits=$visits")
        assertTrue(visits.any { it.status == VisitStatus.LOT_ONLY }, "visits=$visits")
        assertTrue(r.events.any { it is EngineEvent.TrackSample })
    }
}
