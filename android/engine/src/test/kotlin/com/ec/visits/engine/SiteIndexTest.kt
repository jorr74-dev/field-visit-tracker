package com.ec.visits.engine

import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SiteIndexTest {
    private fun randomSites(rnd: Random, n: Int): List<Site> = (0 until n).map { i ->
        val at = LatLon(33.3 + rnd.nextDouble() * 0.5, -112.2 + rnd.nextDouble() * 0.5)
        val entrance = if (i % 7 == 0) off(rnd.nextDouble() * 40.0 - 20.0, rnd.nextDouble() * 40.0 - 20.0, at) else null
        testSite("s$i", at = at, entrance = entrance, lotRadiusM = 60.0 + rnd.nextDouble() * 240.0)
    }

    @Test
    fun matchesBruteForce() {
        val rnd = Random(42)
        val geoms = randomSites(rnd, 1500).map { SiteGeom(it) }
        val idx = SiteIndex(geoms)
        repeat(400) {
            val lat = 33.28 + rnd.nextDouble() * 0.54
            val lon = -112.22 + rnd.nextDouble() * 0.54
            val r = 20.0 + rnd.nextDouble() * 3000.0
            val got = idx.within(lat, lon, r)
            val expected = geoms
                .filter { Geo.haversineM(lat, lon, it.anchor.lat, it.anchor.lon) <= r }
                .map { it.site.siteId }
                .toSet()
            assertEquals(expected, got.map { it.first.site.siteId }.toSet())
            for (k in 1 until got.size) assertTrue(got[k - 1].second <= got[k].second)
        }
        assertEquals(geoms.maxOf { it.site.lotRadiusM }, idx.maxLotRadiusM)
    }

    @Test
    fun queriesAroundEachSiteFindIt() {
        val rnd = Random(7)
        val geoms = randomSites(rnd, 300).map { SiteGeom(it) }
        val idx = SiteIndex(geoms, cellDeg = 0.001) // small cells: many boundary crossings
        for (g in geoms) {
            val p = off(rnd.nextDouble() * 100.0 - 50.0, rnd.nextDouble() * 100.0 - 50.0, g.anchor)
            val d = Geo.haversineM(p, g.anchor)
            assertTrue(idx.within(p.lat, p.lon, d + 0.01).any { it.first === g })
        }
    }

    @Test
    fun engineWithManySitesUsesIndexCorrectly() {
        val rnd = Random(3)
        val sites = randomSites(rnd, 5000) + testSite("target", at = BASE)
        val f = Feeder(VisitEngine(EngineConfig(), sites, idSeq()))
        f.act(0, Activity.STILL)
        for (t in 0..100 step 5) f.fix(t, PARK)
        val arrive = f.transitions(TransitionKind.LOT_ARRIVE).single()
        assertTrue(arrive.candidates.any { it.siteId == "target" })
        val bruteNearest = sites.minOf { Geo.haversineM(PARK, it.anchor()) }
        assertEquals(bruteNearest, f.engine.snapshot().nearestSiteDistM!!, 1e-6)
    }
}
