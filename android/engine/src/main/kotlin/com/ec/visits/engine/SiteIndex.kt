package com.ec.visits.engine

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Precomputed per-site geometry: anchor, footprint projected to metres around the anchor, Wi-Fi set. */
class SiteGeom(val site: Site) {
    val anchor: LatLon = site.anchor()
    val proj: Geo.LocalProjection = Geo.LocalProjection(anchor.lat, anchor.lon)
    private val xs: DoubleArray?
    private val ys: DoubleArray?
    val wifiSet: Set<String> = site.wifi.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    /**
     * How deep "inside" can be, in metres: the maximum interior depth over a 13 x 13 grid spanning the
     * footprint's bounding box (F3, M3; correct for L/U shapes), or insideRadiusM without a usable
     * footprint (none, < 3 vertices, or area < 10 m2). Scales the geometry weight (contract v2, change 1).
     */
    val inradiusM: Double

    init {
        val ring = Geo.usableRing(site.footprint)
        if (ring != null) {
            val px = DoubleArray(ring.size) { proj.x(ring[it].lat, ring[it].lon) }
            val py = DoubleArray(ring.size) { proj.y(ring[it].lat, ring[it].lon) }
            xs = px
            ys = py
            inradiusM = maxInteriorDepth(px, py)
        } else {
            xs = null
            ys = null
            inradiusM = site.insideRadiusM
        }
    }

    val hasFootprint: Boolean get() = xs != null

    private fun maxInteriorDepth(px: DoubleArray, py: DoubleArray): Double {
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (i in px.indices) {
            minX = min(minX, px[i])
            maxX = max(maxX, px[i])
            minY = min(minY, py[i])
            maxY = max(maxY, py[i])
        }
        var best = 0.0
        for (i in 0..GRID_STEPS) {
            val x = minX + (maxX - minX) * i / GRID_STEPS
            for (j in 0..GRID_STEPS) {
                val y = minY + (maxY - minY) * j / GRID_STEPS
                val depth = -Geo.signedDistance(x, y, px, py)
                if (depth > best) best = depth
            }
        }
        return best
    }

    private companion object {
        const val GRID_STEPS = 12 // 13 x 13 points including edges and the box centre
    }

    fun distanceToAnchorM(lat: Double, lon: Double): Double = Geo.haversineM(lat, lon, anchor.lat, anchor.lon)

    /** Signed distance to the footprint (negative inside); null without a footprint. */
    fun signedDistanceM(lat: Double, lon: Double): Double? {
        val px = xs ?: return null
        val py = ys ?: return null
        return Geo.signedDistance(proj.x(lat, lon), proj.y(lat, lon), px, py)
    }
}

/** Uniform lat/lon grid hash over site anchors. Query cost ~ number of cells touched + sites in them. */
class SiteIndex(sites: List<SiteGeom>, private val cellDeg: Double = 0.005) {
    private val cells = HashMap<Long, MutableList<SiteGeom>>()
    val maxLotRadiusM: Double = sites.maxOfOrNull { it.site.lotRadiusM } ?: 0.0
    val size: Int = sites.size

    init {
        for (g in sites) {
            cells.getOrPut(key(cellIdx(g.anchor.lat), cellIdx(g.anchor.lon))) { ArrayList() }.add(g)
        }
    }

    private fun cellIdx(deg: Double): Int = floor(deg / cellDeg).toInt()

    private fun key(a: Int, b: Int): Long = (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)

    /** Sites whose anchor is within [radiusM] of (lat, lon), sorted by distance then siteId. */
    fun within(lat: Double, lon: Double, radiusM: Double): List<Pair<SiteGeom, Double>> {
        val out = ArrayList<Pair<SiteGeom, Double>>()
        if (size == 0 || radiusM < 0.0 || lat.isNaN() || lon.isNaN()) return out
        val dLat = radiusM / Geo.M_PER_DEG_LAT
        // widest longitude extent of the circle happens at the most poleward latitude of the box
        val maxAbsLat = min(89.9, kotlin.math.abs(lat) + dLat)
        var c = cos(Math.toRadians(maxAbsLat))
        if (c < 0.01) c = 0.01
        val dLon = radiusM / (Geo.M_PER_DEG_LAT * c)
        val la0 = cellIdx(lat - dLat)
        val la1 = cellIdx(lat + dLat)
        val lo0 = cellIdx(lon - dLon)
        val lo1 = cellIdx(lon + dLon)
        for (a in la0..la1) {
            for (b in lo0..lo1) {
                val list = cells[key(a, b)] ?: continue
                for (g in list) {
                    val d = Geo.haversineM(lat, lon, g.anchor.lat, g.anchor.lon)
                    if (d <= radiusM) out.add(g to d)
                }
            }
        }
        out.sortWith(compareBy<Pair<SiteGeom, Double>> { it.second }.thenBy { it.first.site.siteId })
        return out
    }
}
