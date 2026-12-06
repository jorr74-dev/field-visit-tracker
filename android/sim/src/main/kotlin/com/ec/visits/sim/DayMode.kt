package com.ec.visits.sim

import com.ec.visits.engine.EngineConfig
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.Geo
import com.ec.visits.engine.Json
import com.ec.visits.engine.LatLon
import com.ec.visits.engine.Site
import com.ec.visits.engine.SiteJson
import com.ec.visits.engine.VisitEngine
import com.ec.visits.engine.VisitSummary
import java.io.File
import java.util.Locale
import java.util.Random
import kotlin.math.max
import kotlin.math.min

/** One rep-day stitched from several scenario patterns across real sites (demo data). */
object DayMode {
    class Stop(val site: Site, val store: Store, val road: Vec, val pattern: String)

    class DayResult(val events: List<EngineEvent>, val truth: List<TruthVisit>, val stops: List<Stop>, val endMs: Long) {
        val visits: List<VisitSummary> get() = events.filterIsInstance<EngineEvent.VisitClosed>().map { it.summary }
    }

    private val PATTERNS = listOf("normal-30", "normal-20", "lot-only-8", "step-out", "normal-45")

    fun run(allSites: List<Site>, startMs: Long, seed: Long = 7L, maxStops: Int = 6): DayResult {
        val active = allSites.filter { it.active }
        require(active.isNotEmpty()) { "no active sites" }
        val route = pickRoute(active, max(1, maxStops))
        val origin = route[0].anchor()
        val frame = Frame(origin.lat, origin.lon)
        val stops = route.mapIndexed { i, s -> planStop(frame, s, PATTERNS[i % PATTERNS.size]) }
        val aps = stops.mapNotNull { st ->
            st.site.wifi.firstOrNull()?.let { AccessPoint(it, st.store.inner, st.store.buildingKey) }
        }
        val world = World(frame, active, aps)
        val tb = TraceBuilder(startMs, stops[0].road + Vec(-2000.0, 0.0), Random(seed))
        for (st in stops) {
            val away = st.road + (st.road - st.store.park).norm() * 300.0
            tb.arrive(st.store, st.road, 13.0)
            when (st.pattern) {
                "normal-30" -> tb.insideFor(st.store, 30 * 60)
                "normal-20" -> tb.insideFor(st.store, 20 * 60)
                "lot-only-8" -> tb.sitInCar(8 * 60)
                "step-out" -> {
                    tb.insideFor(st.store, 10 * 60)
                    tb.walk(st.store.park)
                    tb.sitInCar(170)
                    tb.insideFor(st.store, 12 * 60)
                }
                else -> tb.insideFor(st.store, 45 * 60)
            }
            tb.leave(st.store, st.road, away)
        }
        tb.drive(tb.pos + Vec(2000.0, 0.0), 13.0)
        val engine = VisitEngine(EngineConfig(), active, uuidSequence("day-$seed-visit"))
        val events = SensorSimulator(world, tb.samples, RunOptions(), seed * 31L + 7L).run(engine)
        return DayResult(events, truthVisits(tb.marks), stops, tb.tMs)
    }

    /** Greedy nearest-neighbour route from the first active site; stops at least 250 m apart, hops <= 30 km. */
    private fun pickRoute(active: List<Site>, maxStops: Int): List<Site> {
        val anchors = active.associate { it.siteId to it.anchor() }
        val chosen = ArrayList<Site>()
        var cur = active[0]
        chosen.add(cur)
        while (chosen.size < maxStops) {
            val curA = anchors.getValue(cur.siteId)
            val next = active
                .filter { c -> chosen.none { Geo.haversineM(anchors.getValue(it.siteId), anchors.getValue(c.siteId)) < 250.0 } }
                .minByOrNull { Geo.haversineM(curA, anchors.getValue(it.siteId)) } ?: break
            if (Geo.haversineM(curA, anchors.getValue(next.siteId)) > 30_000.0) break
            chosen.add(next)
            cur = next
        }
        return chosen
    }

    private fun planStop(frame: Frame, site: Site, pattern: String): Stop {
        val geocode = frame.toVec(LatLon(site.lat, site.lon))
        val fp = site.footprint?.let { Geo.normalizeRing(it) }?.takeIf { it.size >= 3 }
        val door: Vec
        val inner: Vec
        val half: Double
        if (fp != null) {
            val ring = fp.map { frame.toVec(it) }
            val xs = DoubleArray(ring.size) { ring[it].x }
            val ys = DoubleArray(ring.size) { ring[it].y }
            val c = frame.toVec(Geo.centroid(fp))
            val depth = -Geo.signedDistance(c.x, c.y, xs, ys)
            inner = c
            half = min(12.0, max(1.5, depth * 0.4))
            door = site.entrance?.let { frame.toVec(it) } ?: nearestOnRing(geocode, ring)
        } else {
            door = site.entrance?.let { frame.toVec(it) } ?: (geocode + Vec(0.0, -8.0))
            inner = if (geocode.dist(door) > 3.0) geocode else door + Vec(0.0, 10.0)
            half = 5.0
        }
        val outward = (door - inner).norm()
        val park = door + outward * 35.0
        val road = door + outward * 90.0
        return Stop(site, Store(site.siteId, site.siteId, door, inner, half, half, park), road, pattern)
    }

    private fun nearestOnRing(p: Vec, ring: List<Vec>): Vec {
        var best = ring[0]
        var bestD = Double.MAX_VALUE
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[(i + 1) % ring.size]
            val ab = b - a
            val len2 = ab.x * ab.x + ab.y * ab.y
            var t = if (len2 <= 0.0) 0.0 else ((p.x - a.x) * ab.x + (p.y - a.y) * ab.y) / len2
            t = min(1.0, max(0.0, t))
            val q = a + ab * t
            val d = q.dist(p)
            if (d < bestD) {
                bestD = d
                best = q
            }
        }
        return best
    }

    fun runCli(sitesFile: File, startMs: Long, seed: Long, maxStops: Int, outDir: File) {
        val sites = SiteJson.parseSites(sitesFile.readText())
        val r = run(sites, startMs, seed, maxStops)
        outDir.mkdirs()
        File(outDir, "events.json").writeText(Output.batchJson("day-$seed", r.events, r.endMs, Scenarios.TZ_OFFSET_MIN))
        val truth = linkedMapOf<String, Any?>(
            "scenario" to "day",
            "start_ms" to startMs,
            "tz_offset_min" to Scenarios.TZ_OFFSET_MIN,
            "stops" to r.stops.map { linkedMapOf<String, Any?>("site_id" to it.site.siteId, "pattern" to it.pattern) },
            "visits" to Output.truthTree(r.truth),
        )
        File(outDir, "truth.json").writeText(Json.write(truth))
        println("day: ${sites.size} sites loaded, ${r.stops.size} stops, ${r.events.size} events -> ${outDir.path}")
        val fmt = "%-28s %-12s %-24s %10s %10s%n"
        print(String.format(Locale.ROOT, fmt, "site", "pattern", "engine status", "inside_min", "truth_min"))
        for (st in r.stops) {
            val v = r.visits.firstOrNull { it.siteId == st.site.siteId }
            val tv = r.truth.firstOrNull { it.siteId == st.site.siteId }
            val truthMin = tv?.intervals?.sumOf { it.second - it.first }?.let { it / 60_000.0 }
            print(
                String.format(
                    Locale.ROOT, fmt, st.site.siteId.take(28), st.pattern,
                    (v?.status?.name ?: "none") + (if (v?.ambiguous == true) "(amb)" else ""),
                    v?.let { String.format(Locale.ROOT, "%.1f", it.insideSeconds / 60.0) } ?: "-",
                    truthMin?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "-",
                ),
            )
        }
    }
}
