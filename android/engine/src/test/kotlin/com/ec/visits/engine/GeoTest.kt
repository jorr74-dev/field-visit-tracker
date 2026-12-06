package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeoTest {
    private val sqX = doubleArrayOf(0.0, 10.0, 10.0, 0.0)
    private val sqY = doubleArrayOf(0.0, 0.0, 10.0, 10.0)

    @Test
    fun haversineOneDegreeOfLatitude() {
        assertEquals(Geo.M_PER_DEG_LAT, Geo.haversineM(0.0, 0.0, 1.0, 0.0), 1e-3)
        assertEquals(0.0, Geo.haversineM(33.5, -111.9, 33.5, -111.9), 1e-9)
        // 100 m east at 33.58 N via the local projection
        val p = off(100.0, 0.0)
        assertEquals(100.0, Geo.haversineM(BASE, p), 0.01)
    }

    @Test
    fun squareSignedDistances() {
        assertEquals(-5.0, Geo.signedDistance(5.0, 5.0, sqX, sqY), 1e-9)
        assertEquals(-2.0, Geo.signedDistance(2.0, 5.0, sqX, sqY), 1e-9)
        assertEquals(5.0, Geo.signedDistance(15.0, 5.0, sqX, sqY), 1e-9)
        assertEquals(3.0, Geo.signedDistance(5.0, -3.0, sqX, sqY), 1e-9)
        assertEquals(5.0, Geo.signedDistance(13.0, 14.0, sqX, sqY), 1e-9) // corner: 3-4-5
        assertEquals(0.0, Geo.signedDistance(10.0, 5.0, sqX, sqY), 1e-9) // on the boundary
    }

    @Test
    fun concavePolygon() {
        // L shape: the notch (10..20, 10..20) is outside
        val xs = doubleArrayOf(0.0, 20.0, 20.0, 10.0, 10.0, 0.0)
        val ys = doubleArrayOf(0.0, 0.0, 10.0, 10.0, 20.0, 20.0)
        assertFalse(Geo.pointInPolygon(15.0, 15.0, xs, ys))
        assertEquals(5.0, Geo.signedDistance(15.0, 15.0, xs, ys), 1e-9)
        assertTrue(Geo.pointInPolygon(5.0, 15.0, xs, ys))
        assertEquals(-5.0, Geo.signedDistance(5.0, 15.0, xs, ys), 1e-9)
        assertTrue(Geo.pointInPolygon(15.0, 5.0, xs, ys))
    }

    @Test
    fun openAndClosedLatLonRingsAgree() {
        val ring = listOf(off(-10.0, -10.0), off(10.0, -10.0), off(10.0, 10.0), off(-10.0, 10.0))
        val closed = ring + ring.first()
        assertEquals(4, Geo.normalizeRing(closed).size)
        assertEquals(-10.0, Geo.signedDistanceM(BASE.lat, BASE.lon, ring), 0.01)
        assertEquals(-10.0, Geo.signedDistanceM(BASE.lat, BASE.lon, closed), 0.01)
        val p = off(20.0, 0.0)
        assertEquals(10.0, Geo.signedDistanceM(p.lat, p.lon, ring), 0.01)
        assertEquals(10.0, Geo.signedDistanceM(p.lat, p.lon, closed), 0.01)
        assertTrue(Geo.pointInPolygon(BASE.lat, BASE.lon, closed))
        assertFalse(Geo.pointInPolygon(p.lat, p.lon, ring))
    }

    @Test
    fun centroidOfRectangle() {
        val ring = listOf(off(0.0, 0.0), off(40.0, 0.0), off(40.0, 20.0), off(0.0, 20.0))
        val expected = off(20.0, 10.0)
        assertTrue(Geo.haversineM(expected, Geo.centroid(ring)) < 0.01)
        assertTrue(Geo.haversineM(expected, Geo.centroid(ring + ring.first())) < 0.01)
        // degenerate (collinear) ring falls back to the vertex mean
        val line = listOf(off(0.0, 0.0), off(10.0, 0.0), off(20.0, 0.0))
        assertTrue(Geo.haversineM(off(10.0, 0.0), Geo.centroid(line)) < 0.01)
    }

    @Test
    fun siteAnchorRules() {
        val fp = listOf(off(0.0, 0.0), off(40.0, 0.0), off(40.0, 20.0), off(0.0, 20.0))
        val door = off(20.0, 0.0)
        assertEquals(door, testSite("e", footprint = fp, entrance = door).anchor())
        assertTrue(Geo.haversineM(off(20.0, 10.0), testSite("f", at = off(500.0, 500.0), footprint = fp).anchor()) < 0.01)
        assertEquals(LatLon(BASE.lat, BASE.lon), testSite("n").anchor())
    }

    @Test
    fun normalCdfValues() {
        assertEquals(0.5, Geo.normalCdf(0.0), 1e-7)
        assertEquals(0.9750021, Geo.normalCdf(1.96), 1e-6)
        assertEquals(0.1586553, Geo.normalCdf(-1.0), 1e-6)
        assertEquals(1.0, Geo.normalCdf(50.0), 0.0)
        assertEquals(0.0, Geo.normalCdf(-50.0), 0.0)
    }
}
