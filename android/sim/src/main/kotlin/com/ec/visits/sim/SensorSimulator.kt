package com.ec.visits.sim

import com.ec.visits.engine.Activity
import com.ec.visits.engine.ActivityUpdate
import com.ec.visits.engine.DeviceUse
import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.Geo
import com.ec.visits.engine.GnssSnapshot
import com.ec.visits.engine.LocationFix
import com.ec.visits.engine.SamplingMode
import com.ec.visits.engine.StepUpdate
import com.ec.visits.engine.VisitEngine
import com.ec.visits.engine.WifiObservation
import com.ec.visits.engine.WifiScan
import java.util.Random
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Reported positions are pulled by [offset] (ramped in/out over 60 s) between [fromMs] and [toMs]. */
data class Excursion(val fromMs: Long, val toMs: Long, val offset: Vec, val driftSigmaM: Double = 12.0)

/** Every fix between [fromMs] and [toMs] is reported at [at] with [accuracyM] (fused-provider fallback). */
data class BadFix(val fromMs: Long, val toMs: Long, val at: Vec, val accuracyM: Double)

data class RunOptions(
    val mock: Boolean = false,
    /** Windows (inclusive ms) where the tablet is dark: no fixes, scans, snapshots, ticks or activity. */
    val dark: List<LongRange> = emptyList(),
    val excursions: List<Excursion> = emptyList(),
    val profile: NoiseProfile = NoiseProfile.FAVOURABLE,
    val badFixes: List<BadFix> = emptyList(),
    /** F6: extra activity updates delivered at their tMs (e.g. a late IN_VEHICLE transition). */
    val extraActivities: List<ActivityUpdate> = emptyList(),
    /**
     * F11: indoor zones whose C/N0 drop replaces the depth model (e.g. a glass-front counter reading close to the
     * in-car parked level). [Canopy.dropDb] = total drop below open sky while indoors inside the polygon.
     */
    val indoorCn0Zones: List<Canopy> = emptyList(),
)

/**
 * Closed-loop sensor model: samples the truth at 1 Hz, emits noisy inputs at the cadence the engine's
 * samplingMode() asks for (FAR 60 s, NEAR 5 s, INSIDE 10 s), Wi-Fi scans every 30 s when not FAR,
 * GNSS snapshots every 5 s (REALISTIC: only when not FAR), lagged activity updates, ticks every 30 s.
 * Noise details per profile: see [NoiseProfile]. The FAVOURABLE path is unchanged from the original
 * model (same RNG call sequence), so scenarios a-l reproduce exactly.
 */
class SensorSimulator(
    private val world: World,
    private val samples: List<TruthSample>,
    private val opts: RunOptions,
    seed: Long,
) {
    private val rng = Random(seed)
    /** F7: separate stream so enabling steps does not shift the position/C/N0/Wi-Fi noise of any scenario. */
    private val stepRng = Random(seed * 31L + 977L)
    private val profile = opts.profile
    private var lastHandlingMs = Long.MIN_VALUE / 2
    private var burstLeftSteps = 0
    private var burstLeftSec = 0

    private var acc = 6.0
    private var accTarget = 6.0
    private var accResampleAt = Long.MIN_VALUE
    private var prevEnv: Env? = null
    private var driftX = 0.0
    private var driftY = 0.0
    private var cn0 = 40.0
    private var cn0Noise = 0.0

    private class Poly(val xs: DoubleArray, val ys: DoubleArray)

    private val polys: Map<String, Poly> = world.buildings.mapValues { (_, p) ->
        Poly(DoubleArray(p.size) { p[it].x }, DoubleArray(p.size) { p[it].y })
    }

    private val canopyPolys: List<Poly> = world.canopies.map { c ->
        Poly(DoubleArray(c.poly.size) { c.poly[it].x }, DoubleArray(c.poly.size) { c.poly[it].y })
    }

    private fun g(): Double = rng.nextGaussian()

    private fun excursionAt(t: Long): Excursion? = opts.excursions.firstOrNull { t >= it.fromMs && t <= it.toMs }

    private fun isDark(t: Long): Boolean = opts.dark.any { t in it }

    private fun intervalMs(mode: SamplingMode): Long = when (mode) {
        SamplingMode.FAR -> 60_000L
        SamplingMode.NEAR -> 5_000L
        SamplingMode.INSIDE -> 10_000L
    }

    fun run(engine: VisitEngine): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (samples.isEmpty()) return out
        val t0 = samples[0].tMs

        // activity reports: each truth change is reported after the profile's lag, in order
        val lagMinMs = profile.activityLagMinS * 1000L
        val lagSpanMs = (profile.activityLagMaxS - profile.activityLagMinS) * 1000
        val reports = ArrayList<ActivityUpdate>()
        // F9: REALISTIC reports carry the true transition time as eventTMs (the platform's event timestamp); the
        // FAVOURABLE profile is unchanged (no eventTMs) so scenarios a-l stay deterministic and identical
        val withEventTime = profile.realistic
        reports.add(ActivityUpdate(t0, reportedActivity(samples[0]), if (withEventTime) t0 else null))
        var lastRt = t0
        for (i in 1 until samples.size) {
            val a = reportedActivity(samples[i])
            if (a != reportedActivity(samples[i - 1])) {
                val lag = lagMinMs + rng.nextInt(lagSpanMs + 1)
                val rt = max(lastRt + 1000L, samples[i].tMs + lag)
                reports.add(ActivityUpdate(rt, a, if (withEventTime) samples[i].tMs else null))
                lastRt = rt
            }
        }
        if (opts.extraActivities.isNotEmpty()) {
            reports.addAll(opts.extraActivities)
            reports.sortBy { it.tMs } // stable: truth reports keep their order
        }

        var ri = 0
        var nextFix = t0
        var nextGnss = t0
        var nextWifi = t0 + 3_000L
        var nextTick = t0 + 30_000L
        var lastFixT: Long? = null
        var wasDark = false
        var tabletReported = false
        var pendingSteps = 0
        var nextSteps = t0 + 5_000L

        for (s in samples) {
            val t = s.tMs
            updateNoise(s)
            if (isDark(t)) {
                wasDark = true
                pendingSteps = 0
                while (ri < reports.size && reports[ri].tMs <= t) ri++
                continue
            }
            if (wasDark) {
                wasDark = false
                out.addAll(engine.onActivity(ActivityUpdate(t, reportedActivity(s))))
                nextFix = t
                nextGnss = t
                nextWifi = t
                nextTick = t + 30_000L
            }
            while (ri < reports.size && reports[ri].tMs <= t) {
                out.addAll(engine.onActivity(reports[ri]))
                ri++
            }
            if (s.tabletInUse != tabletReported) { // F4: screen on/unlocked events are immediate
                out.addAll(engine.onDeviceUse(DeviceUse(t, s.tabletInUse)))
                tabletReported = s.tabletInUse
            }
            if (profile.stepsEnabled) { // F7: step detector, delivered in 5 s batches
                pendingSteps += stepsAt(s)
                if (t >= nextSteps) {
                    if (pendingSteps > 0) out.addAll(engine.onSteps(StepUpdate(t, pendingSteps)))
                    pendingSteps = 0
                    nextSteps = t + 5_000L
                }
            }
            if (t >= nextGnss) {
                if (!profile.gnssNearOnly || engine.samplingMode() != SamplingMode.FAR) out.addAll(engine.onGnss(gnss(s)))
                nextGnss = t + 5_000L
            }
            if (t >= nextWifi) {
                if (engine.samplingMode() != SamplingMode.FAR) out.addAll(engine.onWifi(scan(s)))
                nextWifi = t + 30_000L
            }
            val lf = lastFixT
            if (lf != null) nextFix = min(nextFix, lf + intervalMs(engine.samplingMode()))
            if (t >= nextFix) {
                out.addAll(engine.onLocation(fix(s)))
                lastFixT = t
                nextFix = t + intervalMs(engine.samplingMode())
            }
            if (t >= nextTick) {
                out.addAll(engine.onTick(t))
                nextTick = t + 30_000L
            }
        }
        return out
    }

    // ------------------------------------------------------------------ noise processes

    private fun updateNoise(s: TruthSample) {
        if (profile.realistic) updateNoiseRealistic(s) else updateNoiseFavourable(s)
    }

    private fun updateNoiseFavourable(s: TruthSample) {
        val t = s.tMs
        val exc = if (s.env == Env.INDOOR) excursionAt(t) else null
        if (t >= accResampleAt || s.env != prevEnv) {
            accTarget = when {
                s.env == Env.INDOOR && exc != null -> 28.0 + 7.0 * rng.nextDouble()
                s.env == Env.INDOOR -> min(35.0, max(15.0, 22.0 + 5.0 * g()))
                else -> 4.0 + 4.0 * rng.nextDouble()
            }
            accResampleAt = t + 20_000L
            prevEnv = s.env
        }
        acc += (accTarget - acc) * 0.2
        val sigmaD = when {
            exc != null -> exc.driftSigmaM
            s.env == Env.INDOOR -> 5.0
            else -> 2.0
        }
        val rho = if (s.env == Env.INDOOR) 0.97 else 0.9
        val k = sqrt(1.0 - rho * rho) * sigmaD
        driftX = rho * driftX + k * g()
        driftY = rho * driftY + k * g()
        val cn0Target = if (s.env == Env.INDOOR) 22.0 else 40.0
        cn0 += (cn0Target - cn0) * 0.5
    }

    private fun updateNoiseRealistic(s: TruthSample) {
        val t = s.tMs
        val exc = if (s.env == Env.INDOOR) excursionAt(t) else null
        if (t >= accResampleAt || s.env != prevEnv) {
            accTarget = if (s.env == Env.INDOOR) {
                min(35.0, max(15.0, 22.0 + 5.0 * g()))
            } else { // same single draw as before F8; default range 5-10 m reproduces 5 + 5u exactly
                profile.outdoorAccLowM + (profile.outdoorAccHighM - profile.outdoorAccLowM) * rng.nextDouble()
            }
            accResampleAt = t + 20_000L
            prevEnv = s.env
        }
        acc += (accTarget - acc) * 0.2
        // correlated drift whose stationary per-axis sd is accuracy/1.5 (68 % radius ~= reported accuracy)
        val sigmaD = exc?.driftSigmaM ?: (acc / 1.5)
        val rho = if (s.env == Env.INDOOR) 0.97 else 0.95
        val k = sqrt(1.0 - rho * rho) * sigmaD
        driftX = rho * driftX + k * g()
        driftY = rho * driftY + k * g()
        cn0 += (realisticCn0Target(s) - cn0) * 0.5
        cn0Noise = 0.95 * cn0Noise + sqrt(1.0 - 0.95 * 0.95) * 1.0 * g()
    }

    /** Depth (m) of the truth position inside its building; 10 m if the outline is unknown. */
    private fun depthInside(s: TruthSample): Double {
        val p = s.building?.let { polys[it] } ?: return 10.0
        return max(0.0, -Geo.signedDistance(s.pos.x, s.pos.y, p.xs, p.ys))
    }

    /** Distance (m) from an outdoor position to the nearest building wall; large if none known. */
    private fun wallDistance(pos: Vec): Double {
        var best = 1e9
        for (p in polys.values) best = min(best, max(0.0, Geo.signedDistance(pos.x, pos.y, p.xs, p.ys)))
        return best
    }

    private val indoorZonePolys: List<Poly> = opts.indoorCn0Zones.map { c ->
        Poly(DoubleArray(c.poly.size) { c.poly[it].x }, DoubleArray(c.poly.size) { c.poly[it].y })
    }

    private fun realisticCn0Target(s: TruthSample): Double {
        if (s.env == Env.INDOOR) {
            for ((i, z) in opts.indoorCn0Zones.withIndex()) { // F11: e.g. glass-front counter
                val p = indoorZonePolys[i]
                if (Geo.pointInPolygon(s.pos.x, s.pos.y, p.xs, p.ys)) return 40.0 - z.dropDb
            }
            return 40.0 - (4.0 + 0.9 * min(depthInside(s), 12.0))
        }
        var drop = canopyDrop(s.pos)
        if (s.env == Env.VEHICLE && s.speed > 0.5) return 40.0 - drop
        drop += max(0.0, 3.0 - 0.4 * wallDistance(s.pos)) // facade blocks part of the sky
        if (s.env == Env.VEHICLE) drop += profile.parkedCarCn0OffsetDb // parked: engine off, tablet low
        return 40.0 - drop
    }

    private fun canopyDrop(pos: Vec): Double {
        var best = 0.0
        for ((i, c) in world.canopies.withIndex()) {
            val p = canopyPolys[i]
            if (Geo.pointInPolygon(pos.x, pos.y, p.xs, p.ys)) best = max(best, c.dropDb)
        }
        return best
    }

    /**
     * F7: detected steps during this truth second. Walking (moving on foot): ~1.8 steps/s, 15 % missed. Driving:
     * none. Parked in the car: an occasional handling burst of 1-3 spurious steps, at most once a minute.
     */
    private fun stepsAt(s: TruthSample): Int {
        if (burstLeftSec > 0) { // F8: an ongoing burst spreads its steps over its remaining seconds
            val n = (burstLeftSteps + burstLeftSec - 1) / burstLeftSec
            burstLeftSteps -= n
            burstLeftSec -= 1
            return n
        }
        if (s.env == Env.VEHICLE) {
            val parked = s.speed <= 0.5
            val crawling = s.speed >= 1.5 && s.speed <= 3.0
            if ((parked || crawling) && stepRng.nextDouble() < profile.carBurstPerMin / 60.0) {
                burstLeftSteps = 10 + stepRng.nextInt(11) // 10-20 detected steps
                burstLeftSec = 10 + stepRng.nextInt(16) // within 10-25 s
                return stepsAt(s)
            }
            if (s.speed > 0.5) return 0
            if (s.tMs - lastHandlingMs >= 60_000L && stepRng.nextDouble() < profile.carHandlingPerMin / 60.0) {
                lastHandlingMs = s.tMs
                return 1 + stepRng.nextInt(3)
            }
            return 0
        }
        if (s.speed <= 0.2) return 0
        val taken = if (stepRng.nextDouble() < 0.8) 2 else 1
        var detected = 0
        repeat(taken) { if (stepRng.nextDouble() >= 0.15) detected++ }
        return detected
    }

    /** Missed-walk option: activity recognition reports a walk as STILL. */
    private fun reportedActivity(s: TruthSample): Activity =
        if (profile.missedWalk && s.activity == Activity.ON_FOOT) Activity.STILL else s.activity

    private fun ramp(e: Excursion, t: Long): Double {
        val a = (t - e.fromMs) / 60_000.0
        val b = (e.toMs - t) / 60_000.0
        return max(0.0, min(1.0, min(a, b)))
    }

    // ------------------------------------------------------------------ sensor outputs

    private fun fix(s: TruthSample): LocationFix = if (profile.realistic) fixRealistic(s) else fixFavourable(s)

    private fun fixFavourable(s: TruthSample): LocationFix {
        val t = s.tMs
        val white = acc / (if (s.env == Env.INDOOR) 5.0 else 3.0)
        var p = s.pos + Vec(driftX + g() * white, driftY + g() * white)
        val exc = excursionAt(t)
        if (exc != null) p = p + exc.offset * ramp(exc, t)
        val ll = world.frame.toLatLon(p)
        val speed = when {
            s.env == Env.VEHICLE && s.speed > 0.5 -> max(0.0, s.speed + 0.3 * g())
            s.speed < 0.05 -> min(0.6, abs(0.15 * g()))
            else -> min(1.45, max(0.0, s.speed + 0.15 * g()))
        }
        return LocationFix(t, ll.lat, ll.lon, acc.toFloat(), speed.toFloat(), opts.mock)
    }

    private fun withProbability(share: Double): Boolean = when {
        share >= 1.0 -> true
        share <= 0.0 -> false
        else -> rng.nextDouble() < share
    }

    private fun fixRealistic(s: TruthSample): LocationFix {
        val t = s.tMs
        val white = acc / 10.0
        var p = s.pos + Vec(driftX + g() * white, driftY + g() * white)
        val exc = excursionAt(t)
        if (exc != null) p = p + exc.offset * ramp(exc, t)
        if (s.env == Env.INDOOR && profile.indoorBiasM > 0.0) {
            val normal = s.building?.let { world.frontNormals[it] } ?: Vec(0.0, -1.0)
            p = p + normal * profile.indoorBiasM // lasting outward bias (e.g. Wi-Fi positioning pulls to the street)
        }
        var reportedAcc = acc
        val bad = opts.badFixes.firstOrNull { t >= it.fromMs && t <= it.toMs }
        if (bad != null) {
            p = bad.at
            reportedAcc = bad.accuracyM
        }
        val ll = world.frame.toLatLon(p)
        val share = if (s.env == Env.INDOOR) profile.indoorNullSpeedShare else profile.outdoorNullSpeedShare
        val speed: Float? = if (withProbability(share)) {
            null
        } else {
            when {
                s.env == Env.VEHICLE && s.speed > 0.5 -> max(0.0, s.speed + 0.3 * g())
                s.speed < 0.05 -> min(0.6, abs(0.15 * g()))
                else -> min(profile.walkSpeedMaxMps, max(0.0, s.speed + 0.25 * g()))
            }.toFloat()
        }
        return LocationFix(t, ll.lat, ll.lon, reportedAcc.toFloat(), speed, opts.mock)
    }

    private fun gnss(s: TruthSample): GnssSnapshot {
        val indoor = s.env == Env.INDOOR
        if (profile.realistic && indoor && profile.noSatellitesIndoors) {
            return GnssSnapshot(s.tMs, 0, 0f) // nothing tracked (steel roof): the app's H2 snapshot
        }
        if (profile.realistic) {
            val v = min(46.0, max(12.0, cn0 + cn0Noise + 0.7 * g()))
            val sats = if (indoor) 4 + rng.nextInt(5) else 12 + rng.nextInt(8)
            return GnssSnapshot(s.tMs, sats, v.toFloat())
        }
        var v = cn0 + 0.7 * g()
        if (indoor && cn0 < 27.0) v = min(26.0, max(18.0, v))
        if (!indoor && cn0 > 37.0) v = min(42.0, max(38.0, v))
        val sats = if (indoor) 4 + rng.nextInt(5) else 12 + rng.nextInt(8)
        return GnssSnapshot(s.tMs, sats, v.toFloat())
    }

    private fun scan(s: TruthSample): WifiScan {
        val aps = ArrayList<WifiObservation>()
        for (ap in world.aps) {
            val d = max(1.0, s.pos.dist(ap.pos))
            val front = ap.storefrontY
            val wall = when {
                ap.building == null || ap.building == s.building -> 0.0
                front != null && s.pos.y < front -> ap.glassLossDb // seen through the storefront glass
                else -> ap.wallLossDb
            }
            val rssi = ap.txDbm - 22.0 * log10(d) - wall + 3.0 * g()
            if (rssi >= -88.0) aps.add(WifiObservation(ap.bssid, rssi.roundToInt()))
        }
        val hs = world.phoneHotspot
        if (hs != null) aps.add(WifiObservation(hs, (-42.0 + 3.0 * g()).roundToInt()))
        return WifiScan(s.tMs, aps)
    }
}
