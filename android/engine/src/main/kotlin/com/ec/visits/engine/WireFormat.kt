package com.ec.visits.engine

/**
 * Serializes engine events into the `events[]` objects of contract section 3, so the app and the
 * simulator produce identical wire JSON.
 */
object WireFormat {

    fun eventToMap(e: EngineEvent, eventId: String, tzOffsetMin: Int): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["event_id"] = eventId
        when (e) {
            is EngineEvent.Transition -> {
                m["type"] = "TRANSITION"
                m["t_ms"] = e.tMs
                m["tz_offset_min"] = tzOffsetMin
                m["visit_id"] = e.visitId
                m["site_id"] = e.siteId
                m["payload"] = linkedMapOf<String, Any?>(
                    "kind" to e.kind.name,
                    "detected_at_ms" to e.detectedAtMs,
                    "score" to e.score?.let { round(it.toDouble(), 3) },
                    "candidates" to candidates(e.candidates),
                )
            }
            is EngineEvent.VisitClosed -> {
                val s = e.summary
                m["type"] = "VISIT_CLOSED"
                m["t_ms"] = s.lotDepartMs
                m["tz_offset_min"] = tzOffsetMin
                m["visit_id"] = s.visitId
                m["site_id"] = s.siteId
                m["payload"] = linkedMapOf<String, Any?>(
                    "lot_arrive_ms" to s.lotArriveMs,
                    "lot_depart_ms" to s.lotDepartMs,
                    "inside_intervals" to s.insideIntervals.map { listOf(it.first, it.second) },
                    "inside_seconds" to s.insideSeconds,
                    "lot_seconds" to s.lotSeconds,
                    "status" to s.status.name,
                    "confidence" to round(s.confidence.toDouble(), 3),
                    "signals_used" to s.signalsUsed,
                    "ambiguous" to s.ambiguous,
                    "candidates" to candidates(s.candidates),
                    "gap_seconds" to s.gapSeconds,
                )
            }
            is EngineEvent.TrackSample -> {
                m["type"] = "TRACK_SAMPLE"
                m["t_ms"] = e.fix.tMs
                m["tz_offset_min"] = tzOffsetMin
                m["visit_id"] = e.visitId
                m["site_id"] = e.siteId
                m["payload"] = linkedMapOf<String, Any?>(
                    "lat" to e.fix.lat,
                    "lon" to e.fix.lon,
                    "accuracy_m" to round(e.fix.accuracyM.toDouble(), 1),
                    "speed_mps" to e.fix.speedMps?.let { round(it.toDouble(), 2) },
                    "score" to round(e.score.toDouble(), 3),
                    "state" to e.state,
                )
            }
            is EngineEvent.WifiProposal -> {
                m["type"] = "WIFI_PROPOSAL"
                m["t_ms"] = e.tMs
                m["tz_offset_min"] = tzOffsetMin
                m["visit_id"] = e.visitId
                m["site_id"] = e.siteId
                m["payload"] = linkedMapOf<String, Any?>("bssids" to e.bssids, "source" to e.source.name)
            }
            is EngineEvent.Health -> {
                m["type"] = "HEALTH"
                m["t_ms"] = e.tMs
                m["tz_offset_min"] = tzOffsetMin
                m["visit_id"] = null
                m["site_id"] = null
                m["payload"] = linkedMapOf<String, Any?>("kind" to e.kind.name, "detail" to e.detail)
            }
        }
        return m
    }

    fun eventToJson(e: EngineEvent, eventId: String, tzOffsetMin: Int): String = Json.write(eventToMap(e, eventId, tzOffsetMin))

    /** JSON array of wire events; one id from [eventIdGenerator] per event, in order. */
    fun eventsToJson(events: List<EngineEvent>, eventIdGenerator: () -> String, tzOffsetMin: Int): String =
        Json.write(events.map { eventToMap(it, eventIdGenerator(), tzOffsetMin) })

    /** Full `POST /api/v1/events/batch` body. */
    fun batchToJson(
        batchId: String,
        sentAtMs: Long,
        events: List<EngineEvent>,
        eventIdGenerator: () -> String,
        tzOffsetMin: Int,
    ): String {
        val m = LinkedHashMap<String, Any?>()
        m["batch_id"] = batchId
        m["sent_at_ms"] = sentAtMs
        m["events"] = events.map { eventToMap(it, eventIdGenerator(), tzOffsetMin) }
        return Json.write(m)
    }

    private fun candidates(list: List<Candidate>): List<Map<String, Any?>> = list.map {
        linkedMapOf<String, Any?>(
            "site_id" to it.siteId,
            "score" to round(it.score.toDouble(), 3),
            "distance_m" to (if (it.distanceM < 0f) null else round(it.distanceM.toDouble(), 1)),
        )
    }

    private fun round(x: Double, decimals: Int): Double? {
        if (x.isNaN() || x.isInfinite()) return null
        var f = 1.0
        repeat(decimals) { f *= 10.0 }
        return Math.round(x * f) / f
    }
}
