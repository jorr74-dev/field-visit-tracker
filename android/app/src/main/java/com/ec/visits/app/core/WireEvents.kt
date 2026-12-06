package com.ec.visits.app.core

import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.Json
import com.ec.visits.engine.SamplingMode
import java.util.TimeZone

/**
 * HEALTH kinds of contract section 3 (the engine itself only emits MOCK_LOCATION).
 * START_REFUSED (Android refused to start tracking) and KEY_LOST (the stored device token became
 * unreadable) were added by orchestrator ruling F4; the backend accepts them.
 */
enum class AppHealthKind {
    MOCK_LOCATION, LOCATION_DISABLED, PERMISSION_REVOKED, SERVICE_RESTARTED, BOOT, START_REFUSED, KEY_LOST,
}

/** Every value must be read from the system by the caller, never assumed. */
data class HeartbeatInputs(
    val batteryPct: Int?,
    val locationEnabled: Boolean,
    val finePermission: Boolean,
    val backgroundPermission: Boolean,
    val batteryOptimizationExempt: Boolean,
    val trackingActive: Boolean,
    val inWorkWindow: Boolean,
    val samplingMode: SamplingMode?,
    val appVersion: String,
    val queueDepth: Int,
    /** F8: the device has a step detector (Sensor.TYPE_STEP_DETECTOR). */
    val stepSensor: Boolean,
    /** F8: at least one hotspot BSSID is remembered or one is being dropped right now. */
    val hotspotFilterActive: Boolean,
)

/** Wire events the app creates itself (not engine events). Same envelope as the engine's WireFormat. */
object WireEvents {
    const val TYPE_HEARTBEAT = "HEARTBEAT"
    const val TYPE_HEALTH = "HEALTH"
    const val TYPE_REP_CONFIRM = "REP_CONFIRM"

    /** The exact HEARTBEAT payload keys of the contract. No coordinates, ever. */
    val HEARTBEAT_KEYS: List<String> = listOf(
        "battery_pct", "location_enabled", "fine_permission", "background_permission",
        "battery_optimization_exempt", "tracking_active", "in_work_window", "sampling_mode",
        "app_version", "queue_depth", "step_sensor", "hotspot_filter_active",
    )

    fun heartbeat(eventId: String, tMs: Long, tzOffsetMin: Int, h: HeartbeatInputs): Map<String, Any?> {
        val p = LinkedHashMap<String, Any?>()
        p["battery_pct"] = h.batteryPct
        p["location_enabled"] = h.locationEnabled
        p["fine_permission"] = h.finePermission
        p["background_permission"] = h.backgroundPermission
        p["battery_optimization_exempt"] = h.batteryOptimizationExempt
        p["tracking_active"] = h.trackingActive
        p["in_work_window"] = h.inWorkWindow
        p["sampling_mode"] = h.samplingMode?.name
        p["app_version"] = h.appVersion
        p["queue_depth"] = h.queueDepth
        p["step_sensor"] = h.stepSensor
        p["hotspot_filter_active"] = h.hotspotFilterActive
        return envelope(eventId, TYPE_HEARTBEAT, tMs, tzOffsetMin, null, null, p)
    }

    fun health(eventId: String, tMs: Long, tzOffsetMin: Int, kind: AppHealthKind, detail: String?): Map<String, Any?> {
        val p = LinkedHashMap<String, Any?>()
        p["kind"] = kind.name
        p["detail"] = detail
        return envelope(eventId, TYPE_HEALTH, tMs, tzOffsetMin, null, null, p)
    }

    fun repConfirm(eventId: String, tMs: Long, tzOffsetMin: Int, visitId: String, siteId: String): Map<String, Any?> {
        val p = LinkedHashMap<String, Any?>()
        p["note"] = null
        return envelope(eventId, TYPE_REP_CONFIRM, tMs, tzOffsetMin, visitId, siteId, p)
    }

    fun toJson(m: Map<String, Any?>): String = Json.write(m)

    private fun envelope(
        eventId: String, type: String, tMs: Long, tz: Int,
        visitId: String?, siteId: String?, payload: Map<String, Any?>,
    ): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["event_id"] = eventId
        m["type"] = type
        m["t_ms"] = tMs
        m["tz_offset_min"] = tz
        m["visit_id"] = visitId
        m["site_id"] = siteId
        m["payload"] = payload
        return m
    }
}

/** Type and t_ms of engine events, matching what WireFormat writes. */
object EngineEvents {
    fun wireType(e: EngineEvent): String = when (e) {
        is EngineEvent.Transition -> "TRANSITION"
        is EngineEvent.VisitClosed -> "VISIT_CLOSED"
        is EngineEvent.TrackSample -> "TRACK_SAMPLE"
        is EngineEvent.WifiProposal -> "WIFI_PROPOSAL"
        is EngineEvent.Health -> "HEALTH"
    }

    fun timeMs(e: EngineEvent): Long = when (e) {
        is EngineEvent.Transition -> e.tMs
        is EngineEvent.VisitClosed -> e.summary.lotDepartMs
        is EngineEvent.TrackSample -> e.fix.tMs
        is EngineEvent.WifiProposal -> e.tMs
        is EngineEvent.Health -> e.tMs
    }
}

object TimeUtil {
    /** Offset of the tablet's zone at [tMs], in minutes (e.g. -420 for Arizona). */
    fun tzOffsetMin(tMs: Long, tz: TimeZone = TimeZone.getDefault()): Int = tz.getOffset(tMs) / 60_000

    fun startOfDayMs(nowMs: Long, zone: java.time.ZoneId): Long =
        java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
}
