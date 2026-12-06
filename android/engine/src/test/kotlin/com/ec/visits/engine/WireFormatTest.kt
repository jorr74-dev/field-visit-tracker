package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WireFormatTest {
    private fun obj(json: String): Map<*, *> = Json.parse(json) as Map<*, *>
    private fun num(m: Map<*, *>, k: String): JsonNumber = m[k] as JsonNumber

    @Test
    fun transitionEvent() {
        val t = EngineEvent.Transition(
            TransitionKind.INSIDE_ENTER, "v1", "s1", 1_795_000_000_000L, 1_795_000_045_000L,
            0.8312f, listOf(Candidate("s1", 0.8312f, 6.14f)),
        )
        val m = obj(WireFormat.eventToJson(t, "e1", -420))
        assertEquals("e1", m["event_id"])
        assertEquals("TRANSITION", m["type"])
        assertEquals(1_795_000_000_000L, num(m, "t_ms").toLong())
        assertEquals(-420, num(m, "tz_offset_min").toInt())
        assertEquals("v1", m["visit_id"])
        assertEquals("s1", m["site_id"])
        val p = m["payload"] as Map<*, *>
        assertEquals("INSIDE_ENTER", p["kind"])
        assertEquals(1_795_000_045_000L, num(p, "detected_at_ms").toLong())
        assertEquals(0.831, num(p, "score").toDouble(), 1e-9)
        val c = (p["candidates"] as List<*>)[0] as Map<*, *>
        assertEquals("s1", c["site_id"])
        assertEquals(6.1, num(c, "distance_m").toDouble(), 1e-9)
    }

    @Test
    fun visitClosedEvent() {
        val s = VisitSummary(
            "v1", "s1", 1000L, 9000L, listOf(Pair(2000L, 8000L)), 6L, 8L, VisitStatus.CONFIRMED, 0.86f,
            listOf("geo", "gnss"), false, emptyList(), 0L,
        )
        val m = obj(WireFormat.eventToJson(EngineEvent.VisitClosed(s), "e2", -420))
        assertEquals("VISIT_CLOSED", m["type"])
        assertEquals(9000L, num(m, "t_ms").toLong())
        val p = m["payload"] as Map<*, *>
        val iv = (p["inside_intervals"] as List<*>)[0] as List<*>
        assertEquals(2000L, (iv[0] as JsonNumber).toLong())
        assertEquals(8000L, (iv[1] as JsonNumber).toLong())
        assertEquals("CONFIRMED", p["status"])
        assertEquals(listOf("geo", "gnss"), p["signals_used"])
        assertEquals(false, p["ambiguous"])
        assertEquals(0.86, num(p, "confidence").toDouble(), 1e-9)
        assertEquals(6L, num(p, "inside_seconds").toLong())
        assertEquals(8L, num(p, "lot_seconds").toLong())
        assertEquals(0L, num(p, "gap_seconds").toLong())
        assertTrue((p["candidates"] as List<*>).isEmpty())
    }

    @Test
    fun trackSampleProposalAndHealth() {
        val fix = LocationFix(5000L, 33.5, -111.8, 7.5f, null)
        val ts = obj(WireFormat.eventToJson(EngineEvent.TrackSample("v1", "s1", fix, 0.81f, "INSIDE"), "e3", 0))
        assertEquals("TRACK_SAMPLE", ts["type"])
        val tp = ts["payload"] as Map<*, *>
        assertEquals(33.5, num(tp, "lat").toDouble(), 0.0)
        assertTrue(tp.containsKey("speed_mps") && tp["speed_mps"] == null)
        assertEquals("INSIDE", tp["state"])

        val wp = obj(WireFormat.eventToJson(EngineEvent.WifiProposal("s1", "v1", listOf("3c:52:82:11:22:33"), 7000L), "e4", 0))
        assertEquals("WIFI_PROPOSAL", wp["type"])
        assertEquals(7000L, num(wp, "t_ms").toLong())
        assertEquals(listOf("3c:52:82:11:22:33"), (wp["payload"] as Map<*, *>)["bssids"])

        val h = obj(WireFormat.eventToJson(EngineEvent.Health(HealthKind.MOCK_LOCATION, 9000L, null), "e5", 0))
        assertEquals("HEALTH", h["type"])
        assertTrue(h.containsKey("visit_id"))
        assertNull(h["visit_id"])
        assertEquals("MOCK_LOCATION", (h["payload"] as Map<*, *>)["kind"])
    }

    @Test
    fun batchBodyAssignsOneIdPerEvent() {
        val events = listOf<EngineEvent>(
            EngineEvent.Health(HealthKind.MOCK_LOCATION, 1L, null),
            EngineEvent.Health(HealthKind.MOCK_LOCATION, 2L, "x"),
        )
        var n = 0
        val m = obj(WireFormat.batchToJson("b1", 99L, events, { "id-${n++}" }, -420))
        assertEquals("b1", m["batch_id"])
        assertEquals(99L, num(m, "sent_at_ms").toLong())
        val evs = m["events"] as List<*>
        assertEquals(listOf("id-0", "id-1"), evs.map { (it as Map<*, *>)["event_id"] })
    }

    @Test
    fun jsonParserAndWriter() {
        val s = "a\"b\\c\n\t\u0001é/"
        assertEquals(s, Json.parse(Json.write(s)))
        val parsed = Json.parse("""{"a": [1, -2.5e3, true, null, "xA"], "b": {}}""") as Map<*, *>
        val a = parsed["a"] as List<*>
        assertEquals(JsonNumber("1"), a[0])
        assertEquals(-2500.0, (a[1] as JsonNumber).toDouble(), 0.0)
        assertEquals(true, a[2])
        assertNull(a[3])
        assertEquals("xA", a[4])
        assertTrue((parsed["b"] as Map<*, *>).isEmpty())
    }

    @Test
    fun siteJsonReader() {
        val text = """
            {"version": 17, "sites": [
              {"site_id": "jimmy_1", "name": "EXAMPLE CIGAR LOUNGE", "tier": "C", "lat": 33.5812108, "lon": -111.8788535,
               "entrance": {"lat": 33.58121, "lon": -111.87885},
               "footprint": [[33.5811, -111.8790], [33.5811, -111.8786], [33.5814, -111.8786], [33.5811, -111.8790]],
               "footprint_quality": "UNIT", "footprint_source": "osm:way/1",
               "lot_radius_m": 150, "inside_radius_m": 20, "wifi": ["AA:BB:CC:DD:EE:FF"], "active": true},
              {"site_id": "jimmy_2", "name": "X", "lat": 33.0, "lon": -111.0, "entrance": null, "footprint": null,
               "footprint_quality": "NONE", "lot_radius_m": 120, "inside_radius_m": 25, "wifi": [], "active": false}
            ]}
        """.trimIndent()
        val sites = SiteJson.parseSites(text)
        assertEquals(2, sites.size)
        val s = sites[0]
        assertEquals("jimmy_1", s.siteId)
        assertEquals(LatLon(33.58121, -111.87885), s.entrance)
        assertEquals(4, s.footprint!!.size)
        assertEquals(FootprintQuality.UNIT, s.footprintQuality)
        assertEquals(150.0, s.lotRadiusM, 0.0)
        assertEquals(listOf("aa:bb:cc:dd:ee:ff"), s.wifi)
        assertEquals(false, sites[1].active)
        assertNull(sites[1].footprint)
    }
}
