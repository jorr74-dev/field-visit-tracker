package com.ec.visits.engine

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Geometry helpers. All distances in metres. Polygons are single outer rings, open or closed. */
object Geo {
    const val EARTH_RADIUS_M = 6371008.8
    val M_PER_DEG_LAT: Double = Math.PI * EARTH_RADIUS_M / 180.0

    fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val s1 = sin(dp / 2)
        val s2 = sin(dl / 2)
        val a = s1 * s1 + cos(p1) * cos(p2) * s2 * s2
        return 2.0 * EARTH_RADIUS_M * asin(min(1.0, sqrt(a)))
    }

    fun haversineM(a: LatLon, b: LatLon): Double = haversineM(a.lat, a.lon, b.lat, b.lon)

    /** Local equirectangular projection to metres around (lat0, lon0): x east, y north. */
    class LocalProjection(val lat0: Double, val lon0: Double) {
        private val kx = M_PER_DEG_LAT * cos(Math.toRadians(lat0))
        private val ky = M_PER_DEG_LAT

        fun x(lat: Double, lon: Double): Double {
            var dl = lon - lon0
            if (dl > 180.0) dl -= 360.0
            if (dl < -180.0) dl += 360.0
            return dl * kx
        }

        @Suppress("UNUSED_PARAMETER")
        fun y(lat: Double, lon: Double): Double = (lat - lat0) * ky

        fun toLatLon(x: Double, y: Double): LatLon = LatLon(lat0 + y / ky, lon0 + x / kx)
    }

    /** Drops the closing vertex if the ring is closed (first == last). */
    fun normalizeRing(points: List<LatLon>): List<LatLon> {
        if (points.size >= 2 && points.first() == points.last()) return points.subList(0, points.size - 1)
        return points
    }

    /** Even-odd ray casting. */
    fun pointInPolygon(x: Double, y: Double, xs: DoubleArray, ys: DoubleArray): Boolean {
        val n = xs.size
        if (n < 3) return false
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = xs[i]
            val yi = ys[i]
            val xj = xs[j]
            val yj = ys[j]
            if ((yi > y) != (yj > y)) {
                val xCross = (xj - xi) * (y - yi) / (yj - yi) + xi
                if (x < xCross) inside = !inside
            }
            j = i
        }
        return inside
    }

    fun distToSegment(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        var t = if (len2 <= 0.0) 0.0 else ((px - ax) * dx + (py - ay) * dy) / len2
        if (t < 0.0) t = 0.0
        if (t > 1.0) t = 1.0
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /** Signed distance to the polygon boundary: negative inside, positive outside. */
    fun signedDistance(x: Double, y: Double, xs: DoubleArray, ys: DoubleArray): Double {
        val n = xs.size
        if (n == 0) return Double.POSITIVE_INFINITY
        if (n == 1) return hypot(x - xs[0], y - ys[0])
        var m = Double.POSITIVE_INFINITY
        for (i in 0 until n) {
            val j = (i + 1) % n
            val d = distToSegment(x, y, xs[i], ys[i], xs[j], ys[j])
            if (d < m) m = d
        }
        return if (n >= 3 && pointInPolygon(x, y, xs, ys)) -m else m
    }

    /** Signed distance in metres from (lat, lon) to a lat/lon ring (projected around the ring's first vertex). */
    fun signedDistanceM(lat: Double, lon: Double, ring: List<LatLon>): Double {
        val r = normalizeRing(ring)
        require(r.isNotEmpty()) { "empty ring" }
        val proj = LocalProjection(r[0].lat, r[0].lon)
        val xs = DoubleArray(r.size) { proj.x(r[it].lat, r[it].lon) }
        val ys = DoubleArray(r.size) { proj.y(r[it].lat, r[it].lon) }
        return signedDistance(proj.x(lat, lon), proj.y(lat, lon), xs, ys)
    }

    fun pointInPolygon(lat: Double, lon: Double, ring: List<LatLon>): Boolean = signedDistanceM(lat, lon, ring) < 0.0

    /** Footprints smaller than this are treated as "no footprint" (F3, M3). */
    const val MIN_FOOTPRINT_AREA_M2 = 10.0

    /** Unsigned area of a projected ring (shoelace). */
    fun ringAreaM2(xs: DoubleArray, ys: DoubleArray): Double {
        val n = xs.size
        if (n < 3) return 0.0
        var a = 0.0
        for (i in 0 until n) {
            val j = (i + 1) % n
            a += xs[i] * ys[j] - xs[j] * ys[i]
        }
        return abs(a) * 0.5
    }

    /** Unsigned area in m2 of a lat/lon ring (open or closed). */
    fun ringAreaM2(ring: List<LatLon>): Double {
        val r = normalizeRing(ring)
        if (r.size < 3) return 0.0
        val proj = LocalProjection(r[0].lat, r[0].lon)
        return ringAreaM2(DoubleArray(r.size) { proj.x(r[it].lat, r[it].lon) }, DoubleArray(r.size) { proj.y(r[it].lat, r[it].lon) })
    }

    /** A usable footprint ring (normalized, >= 3 vertices, area >= MIN_FOOTPRINT_AREA_M2), else null. */
    fun usableRing(footprint: List<LatLon>?): List<LatLon>? {
        val r = footprint?.let { normalizeRing(it) } ?: return null
        if (r.size < 3 || ringAreaM2(r) < MIN_FOOTPRINT_AREA_M2) return null
        return r
    }

    /** Area centroid of a ring (falls back to the vertex mean for degenerate rings). */
    fun centroid(points: List<LatLon>): LatLon {
        val r = normalizeRing(points)
        require(r.isNotEmpty()) { "empty ring" }
        val proj = LocalProjection(r[0].lat, r[0].lon)
        val n = r.size
        val xs = DoubleArray(n) { proj.x(r[it].lat, r[it].lon) }
        val ys = DoubleArray(n) { proj.y(r[it].lat, r[it].lon) }
        var a = 0.0
        var cx = 0.0
        var cy = 0.0
        for (i in 0 until n) {
            val j = (i + 1) % n
            val cross = xs[i] * ys[j] - xs[j] * ys[i]
            a += cross
            cx += (xs[i] + xs[j]) * cross
            cy += (ys[i] + ys[j]) * cross
        }
        a *= 0.5
        if (abs(a) < 1e-9) {
            return proj.toLatLon(xs.average(), ys.average())
        }
        return proj.toLatLon(cx / (6.0 * a), cy / (6.0 * a))
    }

    /** Standard normal CDF (Abramowitz & Stegun 26.2.17, |error| < 7.5e-8). */
    fun normalCdf(z: Double): Double {
        if (z.isNaN()) return 0.5
        if (z > 40.0) return 1.0
        if (z < -40.0) return 0.0
        val t = 1.0 / (1.0 + 0.2316419 * abs(z))
        val d = 0.3989422804014327 * exp(-z * z / 2.0)
        val p = d * t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))))
        return if (z >= 0.0) 1.0 - p else p
    }
}
