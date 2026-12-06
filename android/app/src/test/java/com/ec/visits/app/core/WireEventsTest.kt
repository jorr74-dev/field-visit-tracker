package com.ec.visits.app.core

import com.ec.visits.engine.Candidate
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.HealthKind
import com.ec.visits.engine.Json
import com.ec.visits.engine.LocationFix
import com.ec.visits.engine.SamplingMode
import com.ec.visits.engine.TransitionKind
import com.ec.visits.engine.VisitStatus
import com.ec.visits.engine.VisitSummary
import com.ec.visits.engine.WifiProposalSource
import com.ec.visits.engine.WireFormat
import org.junit.Test
import java.util.SimpleTimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class WireEventsTest {

    private val inputs = HeartbeatInputs(
        batteryPct = 81, locationEnabled = true, finePermission = true, backgroundPermission = false,
        batteryOptimizationExempt = true, trackingActive = true, inWorkWindow = true,
        samplingMode = SamplingMode.FAR, appVersion = "0.1.0", queueDepth = 7,
        stepSensor = true, hotspotFilterActive = false,
    )

    @Test
    fun heartbeatCarriesStepSensorAndHotspotFilterFlags() {
        val p = WireEvents.heartbeat("e2", 1L, 0, inputs)["payload"] as Map<*, *>
        assertEquals(true, p["step_sensor"])
        assertEquals(false, p["hotspot_filter_active"])
        val q = WireEvents.heartbeat("e3", 1L, 0, inputs.copy(stepSensor = false, hotspotFilterActive = true))["payload"] as Map<*, *>
        assertEquals(false, q["step_sensor"])
        assertEquals(true, q["hotspot_filter_active"])
        assertEquals(
            listOf(
                "battery_pct", "location_enabled", "fine_permission", "background_permission",
                "battery_optimization_exempt", "tracking_active", "in_work_window", "sampling_mode",
                "app_version", "queue_depth", "step_sensor", "hotspot_filter_active",
            ),
            WireEvents.HEARTBEAT_KEYS,
        )
    }

    @Test
    fun heartbeatHasExactlyTheContractPayload() {
        val m = WireEvents.heartbeat("e1", 1795000000000L, -420, inputs)
        assertEquals(listOf("event_id", "type", "t_ms", "tz_offset_min", "visit_id", "site_id", "payload"), m.keys.toList())
        assertEquals("HEARTBEAT", m["type"])
        assertNull(m["visit_id"])
        assertNull(m["site_id"])
        val p = m["payload"] as Map<*, *>
        assertEquals(WireEvents.HEARTBEAT_KEYS, p.keys.toList())
        assertEquals(81, p["battery_pct"])
        assertEquals(false, p["background_permission"])
        assertEquals("FAR", p["sampling_mode"])
        assertEquals(7, p["queue_depth"])
        val json = WireEvents.toJson(m)
        for (k in listOf("lat", "lon", "accuracy", "speed")) assertFalse(json.contains("\"$k"), "heartbeat must not carry $k")
    }

    @Test
    fun heartbeatUnknownValuesAreNull() {
        val m = WireEvents.heartbeat("e1", 1L, 0, inputs.copy(batteryPct = null, samplingMode = null, trackingActive = false))
        val p = m["payload"] as Map<*, *>
        assertNull(p["battery_pct"])
        assertNull(p["sampling_mode"])
        // Round-trips through the engine JSON writer/parser.
        val back = Json.parse(WireEvents.toJson(m)) as Map<*, *>
        assertEquals("HEARTBEAT", back["type"])
    }

    @Test
    fun healthAndRepConfirm() {
        val h = WireEvents.health("h1", 5L, -420, AppHealthKind.PERMISSION_REVOKED, "ACCESS_BACKGROUND_LOCATION")
        assertEquals("HEALTH", h["type"])
        assertEquals(mapOf("kind" to "PERMISSION_REVOKED", "detail" to "ACCESS_BACKGROUND_LOCATION"), h["payload"])
        val r = WireEvents.repConfirm("r1", 6L, -420, "v1", "site_b")
        assertEquals("REP_CONFIRM", r["type"])
        assertEquals("v1", r["visit_id"])
        assertEquals("site_b", r["site_id"])
        assertEquals(mapOf("note" to null), r["payload"])
    }

    @Test
    fun engineEventTypeAndTimeMatchWireFormat() {
        val fix = LocationFix(1000L, 33.5, -111.8, 7f, 0.2f)
        val summary = VisitSummary(
            "v", "s", 100L, 900L, listOf(Pair(200L, 800L)), 0L, 0L, VisitStatus.LOT_ONLY,
            0.5f, listOf("geo"), false, emptyList(), 0L,
        )
        val events = listOf(
            EngineEvent.Transition(TransitionKind.LOT_ARRIVE, "v", "s", 10L, 40L, 0.5f, listOf(Candidate("s", 0.5f, 3f))),
            EngineEvent.VisitClosed(summary),
            EngineEvent.TrackSample("v", "s", fix, 0.8f, "INSIDE"),
            EngineEvent.WifiProposal(
                siteId = "s", visitId = "v", bssids = listOf("aa:bb:cc:dd:ee:ff"), tMs = 77L,
                source = WifiProposalSource.TABLET_IN_USE,
            ),
            EngineEvent.Health(HealthKind.MOCK_LOCATION, 88L, null),
        )
        for (e in events) {
            val wire = WireFormat.eventToMap(e, "id", -420)
            assertEquals(wire["type"], EngineEvents.wireType(e))
            assertEquals(wire["t_ms"], EngineEvents.timeMs(e))
        }
        // The app never writes WIFI_PROPOSAL itself; the engine's WireFormat carries the source.
        val wifi = WireFormat.eventToMap(events[3], "id", -420)
        val payload = wifi["payload"] as Map<*, *>
        assertEquals(true, payload.containsKey("source") || wifi.containsKey("source"), "WIFI_PROPOSAL must carry its source")
    }

    @Test
    fun newHealthKindsSerialiseByName() {
        val r = WireEvents.health("h2", 5L, 0, AppHealthKind.START_REFUSED, "Android refused to start tracking")
        assertEquals(mapOf("kind" to "START_REFUSED", "detail" to "Android refused to start tracking"), r["payload"])
        val k = WireEvents.health("h3", 5L, 0, AppHealthKind.KEY_LOST, "stored token unreadable")
        assertEquals("KEY_LOST", (k["payload"] as Map<*, *>)["kind"])
    }

    @Test
    fun tzOffset() {
        assertEquals(-420, TimeUtil.tzOffsetMin(0L, SimpleTimeZone(-7 * 3_600_000, "AZ")))
    }
}
