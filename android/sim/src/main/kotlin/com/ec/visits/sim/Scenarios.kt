package com.ec.visits.sim

import com.ec.visits.engine.EngineConfig
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.FootprintQuality
import com.ec.visits.engine.VisitEngine
import com.ec.visits.engine.VisitStatus
import com.ec.visits.engine.VisitSummary
import java.util.Random

class Scenario(
    val key: String,
    val title: String,
    val expected: String,
    val world: World,
    val trace: TraceBuilder,
    val opts: RunOptions,
    val sensorSeed: Long,
    /** F8: named truth instants for scenario-specific checks (e.g. "repark"). */
    val markMs: Map<String, Long> = emptyMap(),
)

class ScenarioResult(val scenario: Scenario, val events: List<EngineEvent>) {
    val truth: List<TruthVisit> = truthVisits(scenario.trace.marks)
    val visits: List<VisitSummary> = events.filterIsInstance<EngineEvent.VisitClosed>().map { it.summary }
    val transitions: List<EngineEvent.Transition> = events.filterIsInstance<EngineEvent.Transition>()
    val proposals: List<EngineEvent.WifiProposal> = events.filterIsInstance<EngineEvent.WifiProposal>()
    val tabletProposals: List<EngineEvent.WifiProposal> =
        proposals.filter { it.source == com.ec.visits.engine.WifiProposalSource.TABLET_IN_USE }
    val health: List<EngineEvent.Health> = events.filterIsInstance<EngineEvent.Health>()

    fun actualLabel(): String {
        val parts = ArrayList<String>()
        if (visits.isEmpty()) parts.add("none")
        for (v in visits) parts.add(v.status.name + (if (v.ambiguous) "(amb)" else "") + "/" + v.insideIntervals.size + "i")
        if (proposals.isNotEmpty()) parts.add("wifi_prop=" + proposals.size)
        if (health.isNotEmpty()) parts.add("health=" + health.size)
        return parts.joinToString(" ")
    }

    /** Engine inside seconds summed over all closed visits. */
    val engineInsideS: Long get() = visits.sumOf { it.insideSeconds }

    /** Ground-truth inside seconds summed over all truth visits. */
    val truthInsideS: Long get() = truth.sumOf { v -> v.intervals.sumOf { (it.second - it.first) / 1000L } }

    /** Truth: never entered; engine: an UNVERIFIED visit with zero inside seconds (possible-inside only). */
    fun isFalsePossible(): Boolean =
        truthInsideS == 0L && visits.any { it.status == VisitStatus.UNVERIFIED && it.insideSeconds == 0L }

    /** Truth: went in; engine: every visit LOT_ONLY, or no visit at all (the accusation). */
    fun isLotOnlyWhenInside(): Boolean =
        truthInsideS > 0 && visits.all { it.status == VisitStatus.LOT_ONLY }

    /** First engine inside start minus first truth door-in, seconds. */
    fun insideStartErrS(): Double? {
        val e = visits.flatMap { it.insideIntervals }.firstOrNull() ?: return null
        val tr = truth.flatMap { it.intervals }.firstOrNull() ?: return null
        return (e.first - tr.first) / 1000.0
    }

    /** Last engine inside end minus last truth door-out, seconds. */
    fun insideEndErrS(): Double? {
        val e = visits.flatMap { it.insideIntervals }.lastOrNull() ?: return null
        val tr = truth.flatMap { it.intervals }.lastOrNull() ?: return null
        return (e.second - tr.second) / 1000.0
    }
}

/**
 * Scenario catalogue: (a)-(l) under the FAVOURABLE noise profile, (m)-(r) under REALISTIC.
 * Geometry in local metres around a Scottsdale-ish origin.
 */
object Scenarios {
    const val ORIGIN_LAT = 33.5812
    const val ORIGIN_LON = -111.8788
    const val T0 = 1_795_000_000_000L
    const val TZ_OFFSET_MIN = -420
    const val STORE_AP = "3c:52:82:11:22:33"
    const val NEIGHBOUR_AP = "f4:f2:6d:aa:bb:cc"
    const val PLAZA_AP_A = "0c:8d:db:a1:00:01"
    const val PLAZA_AP_B = "0c:8d:db:b2:00:01"

    val frame = Frame(ORIGIN_LAT, ORIGIN_LON)

    private val START = Vec(-2200.0, -110.0)
    private val AWAY = Vec(2400.0, -110.0)
    private val ROAD_IN = Vec(-48.0, -110.0)
    private val ROAD_OUT = Vec(60.0, -110.0)

    // single store: 50 x 36 m building, door mid south wall at the origin
    val storeA = Store("site_a", "S", Vec(0.0, 0.0), Vec(0.0, 18.0), 12.0, 7.0, Vec(12.0, -38.0))
    // no-footprint store: entrance pin only
    val storeG = Store("site_g", "G", Vec(0.0, 0.0), Vec(0.0, 12.0), 8.0, 5.0, Vec(12.0, -38.0))
    // plaza: one 80 x 30 m OSM building shared by two units
    val storeP1 = Store("site_p1", "A", Vec(-20.0, 0.0), Vec(-20.0, 15.0), 10.0, 6.0, Vec(-14.0, -36.0))

    fun singleStoreWorld(closeRing: Boolean = false): World {
        val site = makeSite(
            frame, "site_a", "Desert Smoke Shop", Vec(0.0, 18.0), Vec(0.0, 0.0),
            rect(-25.0, 0.0, 25.0, 36.0), FootprintQuality.UNIT, closeRing = closeRing,
        )
        val aps = listOf(
            AccessPoint(STORE_AP, Vec(0.0, 18.0), "S"),
            AccessPoint(NEIGHBOUR_AP, Vec(70.0, 10.0), "N"),
        )
        return World(frame, listOf(site), aps)
    }

    fun noFootprintWorld(): World {
        val site = makeSite(frame, "site_g", "Mesa Market", Vec(0.0, 12.0), Vec(0.0, 0.0), null, FootprintQuality.NONE)
        return World(frame, listOf(site), listOf(AccessPoint("3c:52:82:44:55:66", Vec(0.0, 12.0), "G")))
    }

    fun plazaWorld(withWifi: Boolean): World {
        val building = rect(-40.0, 0.0, 40.0, 30.0)
        val p1 = makeSite(
            frame, "site_p1", "Plaza Vape A", Vec(-20.0, 15.0), Vec(-20.0, 0.0), building, FootprintQuality.BUILDING,
            wifi = if (withWifi) listOf(PLAZA_AP_A) else emptyList(),
        )
        val p2 = makeSite(
            frame, "site_p2", "Plaza Smoke B", Vec(20.0, 15.0), Vec(20.0, 0.0), building, FootprintQuality.BUILDING,
            wifi = if (withWifi) listOf(PLAZA_AP_B) else emptyList(),
        )
        // demising wall + shelving between units: 15 dB
        val aps = listOf(
            AccessPoint(PLAZA_AP_A, Vec(-20.0, 15.0), "A", wallLossDb = 15.0),
            AccessPoint(PLAZA_AP_B, Vec(20.0, 15.0), "B", wallLossDb = 15.0),
        )
        return World(frame, listOf(p1, p2), aps)
    }

    private fun builder(seed: Long, start: Vec = START) = TraceBuilder(T0, start, Random(seed))

    private fun firstDoorIn(tb: TraceBuilder): Long = tb.marks.first { it.kind == MarkKind.DOOR_IN }.tMs

    fun a(): Scenario {
        val tb = builder(101)
        tb.arrive(storeA, ROAD_IN)
        tb.insideFor(storeA, 35 * 60)
        tb.leave(storeA, ROAD_OUT, AWAY)
        return Scenario("a", "normal 35-min visit, footprint", "CONFIRMED", singleStoreWorld(closeRing = true), tb, RunOptions(), 1001)
    }

    fun b(): Scenario {
        val tb = builder(102)
        tb.arrive(storeA, ROAD_IN)
        tb.sitInCar(12 * 60)
        tb.wander(120, storeA.park + Vec(0.0, -3.0), 5.0, 3.0, outdoor = true)
        tb.walk(storeA.park)
        tb.sitInCar(6 * 60)
        tb.leave(storeA, ROAD_OUT, AWAY)
        return Scenario("b", "lot loiter 20 min, never enters", "LOT_ONLY, 0 inside", singleStoreWorld(), tb, RunOptions(), 1002)
    }

    fun c(): Scenario {
        val tb = builder(103)
        tb.drive(AWAY, 12.0)
        tb.drive(Vec(4200.0, -110.0), 12.0)
        return Scenario("c", "drive-by at 12 m/s", "no visit", singleStoreWorld(), tb, RunOptions(), 1003)
    }

    fun d(): Scenario {
        val tb = builder(104)
        tb.arrive(storeP1, Vec(-70.0, -110.0))
        tb.insideFor(storeP1, 25 * 60)
        tb.leave(storeP1, Vec(40.0, -110.0), AWAY)
        return Scenario("d", "plaza, 2 stores, no Wi-Fi", "UNVERIFIED (ambiguous)", plazaWorld(false), tb, RunOptions(), 1004)
    }

    fun e(): Scenario {
        val tb = builder(105)
        tb.arrive(storeP1, Vec(-70.0, -110.0))
        tb.insideFor(storeP1, 25 * 60)
        tb.leave(storeP1, Vec(40.0, -110.0), AWAY)
        return Scenario("e", "plaza with learned Wi-Fi", "CONFIRMED site_p1", plazaWorld(true), tb, RunOptions(), 1005)
    }

    fun f(): Scenario {
        val tb = builder(106)
        tb.arrive(storeA, ROAD_IN)
        tb.insideFor(storeA, 12 * 60)
        tb.walk(storeA.park)
        tb.sitInCar(170)
        tb.insideFor(storeA, 15 * 60)
        tb.leave(storeA, ROAD_OUT, AWAY)
        return Scenario("f", "step out to car 4 min, back in", "CONFIRMED, 2 intervals", singleStoreWorld(), tb, RunOptions(), 1006)
    }

    fun g(): Scenario {
        val tb = builder(107)
        tb.arrive(storeG, ROAD_IN)
        tb.insideFor(storeG, 30 * 60)
        tb.leave(storeG, ROAD_OUT, AWAY)
        return Scenario("g", "no footprint, entrance radius", "CONFIRMED", noFootprintWorld(), tb, RunOptions(), 1007)
    }

    fun h(): Scenario {
        val tb = builder(108)
        tb.arrive(storeA, ROAD_IN)
        tb.insideFor(storeA, 66 * 60)
        tb.leave(storeA, ROAD_OUT, AWAY)
        val doorIn = firstDoorIn(tb)
        val opts = RunOptions(dark = listOf((doorIn + 10 * 60_000L)..(doorIn + 60 * 60_000L)))
        return Scenario("h", "tablet dark 50 min mid-visit", "TRACKING_GAP", singleStoreWorld(), tb, opts, 1008)
    }

    fun i(): Scenario {
        val tb = builder(109)
        tb.arrive(storeA, ROAD_IN)
        tb.insideFor(storeA, 30 * 60)
        tb.leave(storeA, ROAD_OUT, AWAY)
        val doorIn = firstDoorIn(tb)
        val exc = Excursion(doorIn + 10 * 60_000L, doorIn + 16 * 60_000L, Vec(0.0, 45.0), 12.0)
        return Scenario("i", "heavy indoor drift outside footprint", "1 visit, 1 interval", singleStoreWorld(), tb, RunOptions(excursions = listOf(exc)), 1009)
    }

    fun j(): Scenario {
        val tb = builder(110)
        tb.arrive(storeA, ROAD_IN)
        tb.insideFor(storeA, 20 * 60)
        tb.leave(storeA, ROAD_OUT, AWAY)
        return Scenario("j", "mock-location fixes", "no visit + HEALTH", singleStoreWorld(), tb, RunOptions(mock = true), 1010)
    }

    fun k(): Scenario {
        val tb = builder(111, Vec(-2200.0, -40.0))
        tb.drive(Vec(-5.0, -40.0), 12.0)
        tb.trafficStop(50)
        tb.drive(Vec(2400.0, -40.0), 12.0)
        tb.drive(Vec(4200.0, -40.0), 12.0)
        return Scenario("k", "red light 40 m from building, 50 s", "<= short LOT_ONLY", singleStoreWorld(), tb, RunOptions(), 1011)
    }

    fun l(): Scenario {
        val tb = builder(112)
        for (n in 0 until 3) {
            tb.arrive(storeA, ROAD_IN)
            tb.insideFor(storeA, 15 * 60)
            tb.leave(storeA, ROAD_OUT, AWAY)
            if (n < 2) {
                tb.drive(Vec(4200.0, -110.0), 12.0)
                tb.sitInCar(20 * 60)
                tb.drive(Vec(4200.0, -1500.0), 12.0)
                tb.drive(Vec(-2200.0, -1500.0), 12.0)
                tb.drive(START, 12.0)
            }
        }
        return Scenario("l", "Wi-Fi learning, 3 clean visits", "3x CONFIRMED + WIFI_PROPOSAL", singleStoreWorld(), tb, RunOptions(), 1012)
    }

    // REALISTIC profile scenarios m-x live in RealisticScenarios (seedable).

    fun favourable(): List<Scenario> = listOf(a(), b(), c(), d(), e(), f(), g(), h(), i(), j(), k(), l())

    fun realistic(seed: Long = 0L): List<Scenario> = RealisticScenarios.all(seed)

    fun all(): List<Scenario> = favourable() + realistic()

    fun byKey(key: String, seed: Long = 0L): Scenario = when (key) {
        in RealisticScenarios.KEYS -> RealisticScenarios.byKey(key, seed)
        "a" -> a()
        "b" -> b()
        "c" -> c()
        "d" -> d()
        "e" -> e()
        "f" -> f()
        "g" -> g()
        "h" -> h()
        "i" -> i()
        "j" -> j()
        "k" -> k()
        "l" -> l()
        else -> throw IllegalArgumentException("unknown scenario '$key'")
    }

    fun run(s: Scenario, config: EngineConfig = EngineConfig()): ScenarioResult {
        val engine = VisitEngine(config, s.world.sites, uuidSequence("${s.key}-visit"))
        val events = SensorSimulator(s.world, s.trace.samples, s.opts, s.sensorSeed).run(engine)
        return ScenarioResult(s, events)
    }
}
