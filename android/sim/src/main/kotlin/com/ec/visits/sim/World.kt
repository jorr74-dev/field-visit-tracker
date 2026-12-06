package com.ec.visits.sim

import com.ec.visits.engine.FootprintQuality
import com.ec.visits.engine.Geo
import com.ec.visits.engine.LatLon
import com.ec.visits.engine.Site
import java.util.UUID
import kotlin.math.hypot

/** 2-D vector in local metres (x east, y north). */
data class Vec(val x: Double, val y: Double) {
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y)
    operator fun times(k: Double) = Vec(x * k, y * k)
    fun len(): Double = hypot(x, y)
    fun dist(o: Vec): Double = hypot(x - o.x, y - o.y)
    fun norm(): Vec {
        val l = len()
        return if (l < 1e-9) Vec(0.0, -1.0) else Vec(x / l, y / l)
    }
}

/** Local equirectangular frame around an origin. */
class Frame(val lat0: Double, val lon0: Double) {
    private val proj = Geo.LocalProjection(lat0, lon0)
    fun toLatLon(p: Vec): LatLon = proj.toLatLon(p.x, p.y)
    fun toVec(ll: LatLon): Vec = Vec(proj.x(ll.lat, ll.lon), proj.y(ll.lat, ll.lon))
}

/**
 * An access point; [building] is the building key it sits in (walls attenuate when observed from elsewhere).
 * If [storefrontY] is set, an observer outside the building with y < storefrontY sees it through the
 * storefront glass ([glassLossDb]) instead of a solid wall ([wallLossDb]).
 */
data class AccessPoint(
    val bssid: String,
    val pos: Vec,
    val building: String?,
    val txDbm: Double = -35.0,
    val wallLossDb: Double = 12.0,
    val glassLossDb: Double = 3.0,
    val storefrontY: Double? = null,
)

/** Covered area (parking canopy, walkway): GNSS C/N0 drops by [dropDb] under it (REALISTIC only). */
data class Canopy(val poly: List<Vec>, val dropDb: Double = 9.0)

const val REP_PHONE_HOTSPOT = "da:a1:19:6b:2c:01" // locally administered (0xda has bit 0x02 set)

class World(
    val frame: Frame,
    val sites: List<Site>,
    val aps: List<AccessPoint>,
    val phoneHotspot: String? = REP_PHONE_HOTSPOT,
    /** Physical building outlines by building key (ground truth; used by the REALISTIC C/N0 model). */
    val buildings: Map<String, List<Vec>> = emptyMap(),
    val canopies: List<Canopy> = emptyList(),
    /** Outward unit normal of each building's storefront (direction of the indoor position bias). */
    val frontNormals: Map<String, Vec> = emptyMap(),
)

/** Physical description of a store used by the trace builder (all local metres). */
data class Store(
    val siteId: String,
    val buildingKey: String,
    val door: Vec,
    val inner: Vec,
    val halfX: Double,
    val halfY: Double,
    val park: Vec,
)

fun rect(x0: Double, y0: Double, x1: Double, y1: Double): List<Vec> =
    listOf(Vec(x0, y0), Vec(x1, y0), Vec(x1, y1), Vec(x0, y1))

fun makeSite(
    frame: Frame,
    id: String,
    name: String,
    geocode: Vec,
    entrance: Vec?,
    footprint: List<Vec>?,
    quality: FootprintQuality,
    wifi: List<String> = emptyList(),
    closeRing: Boolean = false,
    lotRadiusM: Double = 120.0,
    insideRadiusM: Double = 25.0,
): Site {
    val g = frame.toLatLon(geocode)
    val ring = footprint?.map { frame.toLatLon(it) }?.let { if (closeRing) it + it.first() else it }
    return Site(
        siteId = id,
        name = name,
        lat = g.lat,
        lon = g.lon,
        entrance = entrance?.let { frame.toLatLon(it) },
        footprint = ring,
        footprintQuality = quality,
        lotRadiusM = lotRadiusM,
        insideRadiusM = insideRadiusM,
        wifi = wifi,
        active = true,
    )
}

fun uuid(name: String): String = UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8)).toString()

/** Deterministic UUID generator: uuid("$prefix-0"), uuid("$prefix-1"), ... */
fun uuidSequence(prefix: String): () -> String {
    var n = 0
    return { uuid("$prefix-${n++}") }
}
