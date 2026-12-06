package com.ec.visits.sim

import com.ec.visits.engine.Activity
import java.util.Random
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

enum class Env { VEHICLE, OUTDOOR, INDOOR }

/** Ground truth at one second. [building] is the building key while indoors. */
data class TruthSample(
    val tMs: Long,
    val pos: Vec,
    val speed: Double,
    val activity: Activity,
    val env: Env,
    val building: String?,
    /** F4: tablet screen on and unlocked. */
    val tabletInUse: Boolean = false,
)

enum class MarkKind { PARK, DOOR_IN, DOOR_OUT, LEAVE }

data class TruthMark(val kind: MarkKind, val tMs: Long, val siteId: String)

data class TruthVisit(
    val siteId: String,
    val parkMs: Long,
    val leaveMs: Long,
    val intervals: List<Pair<Long, Long>>,
)

/** Builds a 1 Hz ground-truth trace: drive, park, walk, wander inside, leave. */
class TraceBuilder(startMs: Long, start: Vec, private val rng: Random) {
    val samples = ArrayList<TruthSample>()
    val marks = ArrayList<TruthMark>()
    var tMs: Long = startMs
        private set
    var pos: Vec = start
        private set
    private var building: String? = null

    /** F4: whether the rep is using the tablet (screen on, unlocked) from now on. */
    var tabletInUse: Boolean = false

    private fun step(p: Vec, speed: Double, act: Activity, env: Env) {
        samples.add(TruthSample(tMs, p, speed, act, env, building, tabletInUse))
        pos = p
        tMs += 1000L
    }

    private fun move(to: Vec, speed: Double, act: Activity, env: Env) {
        val from = pos
        val d = from.dist(to)
        if (d < 1e-6) return
        val n = max(1, ceil(d / speed).toInt())
        for (i in 1..n) step(from + (to - from) * (i.toDouble() / n), d / n, act, env)
    }

    fun drive(to: Vec, speedMps: Double = 12.0) = move(to, speedMps, Activity.IN_VEHICLE, Env.VEHICLE)

    /** Move with an explicit truth activity/environment (e.g. a queue creep that reads STILL). */
    fun moveAs(to: Vec, speedMps: Double, act: Activity, env: Env) = move(to, speedMps, act, env)

    /** Default walking pace for [walk] (REALISTIC scenarios use a brisker 1.5 m/s). */
    var walkSpeed: Double = 1.2

    fun walk(to: Vec, speedMps: Double = walkSpeed) =
        move(to, speedMps, Activity.ON_FOOT, if (building != null) Env.INDOOR else Env.OUTDOOR)

    fun hold(seconds: Int, act: Activity, env: Env) {
        repeat(seconds) { step(pos, 0.0, act, env) }
    }

    /** Parked, engine off, rep sitting in the car. */
    fun sitInCar(seconds: Int) = hold(seconds, Activity.STILL, Env.VEHICLE)

    /** Stopped in traffic (red light): still IN_VEHICLE. */
    fun trafficStop(seconds: Int) = hold(seconds, Activity.IN_VEHICLE, Env.VEHICLE)

    fun mark(kind: MarkKind, siteId: String) {
        marks.add(TruthMark(kind, tMs, siteId))
    }

    fun enter(buildingKey: String, siteId: String) {
        mark(MarkKind.DOOR_IN, siteId)
        building = buildingKey
    }

    fun exit(siteId: String) {
        mark(MarkKind.DOOR_OUT, siteId)
        building = null
    }

    /** Random-waypoint wander inside a rectangle at browsing pace with pauses. */
    fun wander(seconds: Int, center: Vec, halfX: Double, halfY: Double, outdoor: Boolean = false) {
        val env = if (outdoor) Env.OUTDOOR else Env.INDOOR
        val end = tMs + seconds * 1000L
        while (tMs < end) {
            val target = Vec(
                center.x + (rng.nextDouble() * 2.0 - 1.0) * halfX,
                center.y + (rng.nextDouble() * 2.0 - 1.0) * halfY,
            )
            val from = pos
            val d = from.dist(target)
            val n = max(1, ceil(d / 0.6).toInt())
            var i = 1
            while (i <= n && tMs < end) {
                step(from + (target - from) * (i.toDouble() / n), d / n, Activity.ON_FOOT, env)
                i++
            }
            val pause = 20 + rng.nextInt(90)
            var k = 0
            while (k < pause && tMs < end) {
                step(pos, 0.0, Activity.STILL, env)
                k++
            }
        }
    }

    // ---- composite legs used by scenarios and day mode

    /** Drive from the current position to the store's parking spot via a road point, park, sit. */
    fun arrive(store: Store, roadPoint: Vec, roadSpeed: Double = 12.0, sitS: Int = 70) {
        drive(roadPoint, roadSpeed)
        val approach = store.park + (roadPoint - store.park).norm() * 25.0
        drive(approach, 4.0)
        drive(store.park, 2.5)
        mark(MarkKind.PARK, store.siteId)
        sitInCar(sitS)
    }

    /** Walk from wherever (car) to the door, go in, wander, walk back out through the door. */
    fun insideFor(store: Store, seconds: Int, tabletS: Int = 0, tabletAfterS: Int = 120) {
        walk(store.door)
        enter(store.buildingKey, store.siteId)
        val dirIn = (store.inner - store.door).norm()
        val startIn = tMs
        walk(store.door + dirIn * 10.0)
        val used = ((tMs - startIn) / 1000L).toInt()
        val total = max(30, seconds - used - 15)
        if (tabletS <= 0) {
            wander(total, store.inner, store.halfX, store.halfY)
        } else { // F4: catalogue on the tablet for tabletS seconds, starting tabletAfterS into the wander
            val before = min(tabletAfterS, total)
            val during = min(tabletS, total - before)
            wander(before, store.inner, store.halfX, store.halfY)
            tabletInUse = true
            wander(during, store.inner, store.halfX, store.halfY)
            tabletInUse = false
            if (total - before - during > 0) wander(total - before - during, store.inner, store.halfX, store.halfY)
        }
        walk(store.door + dirIn * 1.0)
        walk(store.door)
        exit(store.siteId)
    }

    /** Walk to the car, sit briefly, drive off via the road point and away. */
    fun leave(store: Store, roadPoint: Vec, away: Vec, sitS: Int = 25) {
        walk(store.park)
        sitInCar(sitS)
        mark(MarkKind.LEAVE, store.siteId)
        val exitPt = store.park + (roadPoint - store.park).norm() * 25.0
        drive(exitPt, 4.0)
        drive(roadPoint, 8.0)
        drive(away, 12.0)
    }
}

/** Groups PARK .. LEAVE marks (with DOOR_IN/DOOR_OUT pairs) into truth visits. */
fun truthVisits(marks: List<TruthMark>): List<TruthVisit> {
    val out = ArrayList<TruthVisit>()
    var site: String? = null
    var park = 0L
    var doorIn: Long? = null
    var intervals = ArrayList<Pair<Long, Long>>()
    for (m in marks) {
        when (m.kind) {
            MarkKind.PARK -> {
                site = m.siteId
                park = m.tMs
                doorIn = null
                intervals = ArrayList()
            }
            MarkKind.DOOR_IN -> doorIn = m.tMs
            MarkKind.DOOR_OUT -> {
                val di = doorIn
                if (di != null) intervals.add(Pair(di, m.tMs))
                doorIn = null
            }
            MarkKind.LEAVE -> {
                val s = site
                if (s != null) out.add(TruthVisit(s, park, m.tMs, intervals))
                site = null
            }
        }
    }
    return out
}
