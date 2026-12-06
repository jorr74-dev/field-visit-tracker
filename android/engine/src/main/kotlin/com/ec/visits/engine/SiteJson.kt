package com.ec.visits.engine

/** Reads contract section 1 Site JSON: either a bare array or `{"version": n, "sites": [...]}`. */
object SiteJson {
    const val LOT_RADIUS_MIN_M = 20.0
    const val LOT_RADIUS_MAX_M = 400.0
    const val INSIDE_RADIUS_MIN_M = 3.0
    const val INSIDE_RADIUS_MAX_M = 300.0
    const val MAX_FOOTPRINT_OFFSET_M = 300.0

    private fun clampOr(v: Double?, default: Double, lo: Double, hi: Double): Double {
        if (v == null || !v.isFinite()) return default
        return if (v < lo) lo else if (v > hi) hi else v
    }

    fun parseSites(text: String): List<Site> {
        val arr: List<*> = when (val root = Json.parse(text)) {
            is List<*> -> root
            is Map<*, *> -> root["sites"] as? List<*> ?: emptyList<Any?>()
            else -> emptyList<Any?>()
        }
        return arr.mapNotNull { (it as? Map<*, *>)?.let { m -> siteFromMap(m) } }
    }

    fun siteFromMap(m: Map<*, *>): Site? {
        val id = m["site_id"] as? String ?: return null
        val lat = (m["lat"] as? JsonNumber)?.toDouble() ?: return null
        val lon = (m["lon"] as? JsonNumber)?.toDouble() ?: return null
        val entrance = (m["entrance"] as? Map<*, *>)?.let { e ->
            val la = (e["lat"] as? JsonNumber)?.toDouble()
            val lo = (e["lon"] as? JsonNumber)?.toDouble()
            if (la != null && lo != null) LatLon(la, lo) else null
        }
        val footprint = (m["footprint"] as? List<*>)?.mapNotNull { p ->
            val l = p as? List<*>
            val la = (l?.getOrNull(0) as? JsonNumber)?.toDouble()
            val lo = (l?.getOrNull(1) as? JsonNumber)?.toDouble()
            if (la != null && lo != null) LatLon(la, lo) else null
        }?.takeIf { Geo.normalizeRing(it).size >= 3 }
            // L2: a footprint whose centroid is far from the site's lat/lon (e.g. lat/lon swapped) is dropped
            ?.takeIf { Geo.haversineM(Geo.centroid(it), LatLon(lat, lon)) <= MAX_FOOTPRINT_OFFSET_M }
        val quality = (m["footprint_quality"] as? String)?.let { q ->
            FootprintQuality.values().firstOrNull { it.name == q }
        } ?: FootprintQuality.NONE
        return Site(
            siteId = id,
            name = m["name"] as? String ?: "",
            lat = lat,
            lon = lon,
            entrance = entrance,
            footprint = footprint,
            footprintQuality = quality,
            // L2: clamp radii so a typo cannot turn every red light within a kilometre into a visit
            lotRadiusM = clampOr((m["lot_radius_m"] as? JsonNumber)?.toDouble(), 120.0, LOT_RADIUS_MIN_M, LOT_RADIUS_MAX_M),
            insideRadiusM = clampOr((m["inside_radius_m"] as? JsonNumber)?.toDouble(), 25.0, INSIDE_RADIUS_MIN_M, INSIDE_RADIUS_MAX_M),
            wifi = (m["wifi"] as? List<*>)?.mapNotNull { (it as? String)?.trim()?.lowercase() } ?: emptyList(),
            active = m["active"] as? Boolean ?: true,
        )
    }

    /** Writes sites back to contract JSON (used by the simulator for fixtures). */
    fun toMap(s: Site): Map<String, Any?> = linkedMapOf(
        "site_id" to s.siteId,
        "name" to s.name,
        "lat" to s.lat,
        "lon" to s.lon,
        "entrance" to s.entrance?.let { linkedMapOf("lat" to it.lat, "lon" to it.lon) },
        "footprint" to s.footprint?.map { listOf(it.lat, it.lon) },
        "footprint_quality" to s.footprintQuality.name,
        "lot_radius_m" to s.lotRadiusM,
        "inside_radius_m" to s.insideRadiusM,
        "wifi" to s.wifi,
        "active" to s.active,
    )
}
