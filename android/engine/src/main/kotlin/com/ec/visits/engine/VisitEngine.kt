package com.ec.visits.engine

import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Visit detection engine (contract section 2). Single-threaded, deterministic, no clocks and no I/O:
 * time comes only from input timestamps. Only one visit can be open at a time.
 */
class VisitEngine(
    private val config: EngineConfig,
    sites: List<Site>,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    companion object {
        /** Inputs older than the newest processed fix by more than this are ignored. */
        const val STALE_TOLERANCE_MS = 5_000L
        const val GNSS_BASELINE_WINDOW_MS = 600_000L
        const val GNSS_BASELINE_MAX_SAMPLES = 2_000
        const val RECENT_SIGNAL_MS = 60_000L
        const val FUTURE_SLACK_MS = 5_000L
        const val SCAN_RETENTION_MS = 120_000L
        const val MOCK_HEALTH_INTERVAL_MS = 600_000L
        const val DERIVED_SPEED_MAX_DT_MS = 60_000L
        const val SPEED_FRESH_MS = 30_000L
        /** Window of recent fixes used to derive speed when a fix has none. */
        const val SPEED_WINDOW_MS = 65_000L
        const val SPEED_WINDOW_MAX_FIXES = 6
        const val MIN_ACCURACY_M = 3.0
        const val UNKNOWN_ACCURACY_M = 20.0
        /** A driving C/N0 baseline older than this (vs the current input) is treated as unknown. */
        const val GNSS_BASELINE_MAX_AGE_MS = 7_200_000L
        /** Lower clamp of the geometry-informativeness factor. */
        const val GEO_INFO_MIN = 0.2
        /** Max time credited to possible-inside per fix step (gaps do not count). */
        const val POSSIBLE_INSIDE_MAX_STEP_MS = 30_000L
        /** F4: roof-overhead evidence needed during tablet use before a TABLET_IN_USE Wi-Fi proposal. */
        const val TABLET_ROOF_MIN_MS = 60_000L
        /** F4: a single speed spike cannot latch once released this long (or while inside). */
        const val RELEASED_PROTECT_MS = 60_000L
        /** F4: consecutive consistent fast fixes needed to latch on speed when protected. */
        const val FAST_FIXES_TO_LATCH = 3
        /** F6 (N5): worst accuracy a fix may have and still count as "back at the car" for a re-latch. */
        const val RELATCH_MAX_ACCURACY_M = 25.0
        /** F8: an armed IN_VEHICLE latches at once when the device moves this far at more than stopSpeedMps. */
        const val ARMED_MOVE_M = 15.0
        /** F8: "released long ago" marker used when carrying a latch across an engine rebuild. */
        const val LONG_AGO_MS = Long.MIN_VALUE / 4
        /** F9: parked C/N0 samples kept (the level is their median). */
        const val PARKED_CN0_MAX = 12
        /** F10: windows for "at the parked level now", "indoor drop seen", "drop back (unblock)"; sample floor. */
        const val AT_LEVEL_WINDOW_MS = 20_000L
        const val DROP_SEEN_WINDOW_MS = 30_000L
        const val UNBLOCK_WINDOW_MS = 15_000L
        const val PARKED_RETURN_MIN_SAMPLES = 3
        /** F10: recent GNSS kept for parkedReturnWindowS + this, at most RECENT_GNSS_MAX snapshots. */
        const val RECENT_GNSS_EXTRA_MS = 120_000L
        const val RECENT_GNSS_MAX = 600
        /** F11 (H-B): an episode's start is clamped to its last step minus this; list bound; geometry evidence. */
        const val WALK_START_CLAMP_MS = 90_000L
        const val INTERVAL_WALKS_MAX = 64
        const val INDOOR_GEO_MIN = 0.5
        const val INDOOR_GEO_INFO_MIN = 0.5
        const val INDOOR_PAIR_MAX_GAP_MS = 30_000L
        const val CONFIRM_MIN_CONFIDENCE = 0.70
        const val CONFIRM_MIN_INSIDE_S = 60L
        const val W_GEO = 0.45
        const val W_WIFI = 0.35
        const val W_GNSS = 0.20
        const val SIG_GEO = 1
        const val SIG_WIFI = 2
        const val SIG_GNSS = 4

        /** Second-least-significant bit of the first octet set (or unparsable) -> locally administered. */
        fun isLocallyAdministered(bssid: String): Boolean {
            val first = bssid.trim().substringBefore(':').substringBefore('-')
            val octet = first.toIntOrNull(16) ?: return true
            return (octet and 0x02) != 0
        }

        fun signalNames(mask: Int): List<String> {
            val out = ArrayList<String>(3)
            if ((mask and SIG_GEO) != 0) out.add("geo")
            if ((mask and SIG_WIFI) != 0) out.add("wifi")
            if ((mask and SIG_GNSS) != 0) out.add("gnss")
            return out
        }

        /** clamp(inradiusM / sigma, 0.2, 1.0), sigma = max(3, 0.7 * accuracyM). */
        fun geoInfo(inradiusM: Double, sigmaM: Double): Double {
            if (inradiusM.isNaN() || sigmaM.isNaN() || sigmaM <= 0.0) return GEO_INFO_MIN
            return min(1.0, max(GEO_INFO_MIN, inradiusM / sigmaM))
        }

        private fun earliestOf(vararg values: Long?): Long? {
            var best: Long? = null
            for (v in values) if (v != null && (best == null || v < best)) best = v
            return best
        }
    }

    private class Eval(
        val geom: SiteGeom,
        val dist: Double,
        val raw: Double,
        val mask: Int,
        val inLot: Boolean,
        /** true when a gate (lot radius, IN_VEHICLE, speed) forced the score to 0 */
        val gated: Boolean = false,
        /** F5: the unweighted geometry term (NaN when gated). */
        val geo: Double = Double.NaN,
        /**
         * F5: the same score with Wi-Fi taken from the latest scan only. Used only to backdate INSIDE_EXIT: the
         * contract's 60 s Wi-Fi memory keeps a strong in-store reading alive up to 60 s after walking out.
         */
        val rawExit: Double = raw,
        /** F11: geoInfo of this fix (how informative the geometry term is; 0 when gated). */
        val geoInfo: Double = 0.0,
    ) {
        var sm: Double = 0.0
        val siteId: String get() = geom.site.siteId
    }

    private class RankedSite(val siteId: String, val mean: Double, val meanDist: Double, val signals: Int)

    private var geoms: Map<String, SiteGeom> = emptyMap()
    private var index: SiteIndex = SiteIndex(emptyList())
    private var st: EngineState = EngineState()
    private var baselineCache: Double? = null
    private var baselineNewestMs: Long? = null
    private var baselineDirty: Boolean = true

    /** Geometry of the open visit's sites that vanished/deactivated in a sites refresh (L1); cleared at close. */
    private val retainedGeoms = HashMap<String, SiteGeom>()

    init {
        updateSites(sites)
    }

    fun updateSites(sites: List<Site>) {
        val m = LinkedHashMap<String, SiteGeom>()
        for (s in sites) if (s.active) m[s.siteId] = SiteGeom(s)
        val v = st.visit
        if (v != null) {
            for (a in v.siteAccs) {
                if (m.containsKey(a.siteId)) continue
                val old = geoms[a.siteId] ?: retainedGeoms[a.siteId]
                if (old != null) retainedGeoms[a.siteId] = old
            }
        }
        geoms = m
        index = SiteIndex(m.values.toList())
    }

    private fun geomOf(siteId: String): SiteGeom? = geoms[siteId] ?: retainedGeoms[siteId]

    // ------------------------------------------------------------------ inputs

    fun onLocation(fix: LocationFix): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        val t = fix.tMs
        if (isStale(t)) return out
        // L3: non-finite inputs are ignored, never stored (they would also break the saved state)
        if (!fix.lat.isFinite() || !fix.lon.isFinite() || !fix.accuracyM.isFinite()) return out
        if (fix.lat < -90.0 || fix.lat > 90.0 || fix.lon < -180.0 || fix.lon > 180.0) return out
        if (fix.isMock) {
            val last = st.lastMockHealthMs
            if (last == null || t - last >= MOCK_HEALTH_INTERVAL_MS) {
                st.lastMockHealthMs = t
                out.add(EngineEvent.Health(HealthKind.MOCK_LOCATION, t, "mock location fix ignored"))
            }
            return out
        }
        val prev = st.lastFix
        if (prev != null && t == prev.tMs) return out // duplicate timestamp

        checkGap(t, out)
        val gapped = prev != null && t - prev.tMs >= config.gapTimeoutS * 1000L
        if (gapped) resetRuns(includeStop = true)
        val vg = st.visit
        if (vg != null && vg.inGap) {
            val gs = vg.gapStartMs ?: prev?.tMs ?: t
            vg.gapMs += max(0L, t - gs)
            vg.inGap = false
            vg.gapStartMs = null
            out.add(EngineEvent.Transition(TransitionKind.GAP_END, vg.visitId, vg.siteId, t, t, null, emptyList()))
            resetRuns(includeStop = false)
        }
        accrueDeviceUse(t) // credit the interval since the last input with the state that held during it

        val speed = effectiveSpeed(fix)
        val inOrder = prev == null || t > prev.tMs
        // H1: vehicle latch (set by IN_VEHICLE or vehicle speed; released by ON_FOOT or displacement)
        if (inOrder) updateVehicleLatch(fix, speed, out) // F6: release time is the INSIDE_ENTER floor (insideFloorMs)
        // F11 (M-1): a good fix back at the car (park anchor, or the anchor remembered at the release)
        val carAt = st.parkAnchor ?: st.releasedAnchor
        if (inOrder && carAt != null) {
            val accCar = max(0.0, fix.accuracyM.toDouble())
            val dCar = Geo.haversineM(carAt.lat, carAt.lon, fix.lat, fix.lon)
            if (accCar <= RELATCH_MAX_ACCURACY_M && dCar <= max(config.latchReleaseMinM, accCar)) st.lastNearCarFixMs = t
        }
        // F12 (ap): fixes in the parked-return window; "conclusively at the car" = at the car as above AND the fix's
        // whole accuracy circle outside every visit site (a drifting indoor fix near a car 30 m away is not)
        val pws = st.returnWalkStartMs
        if (inOrder && pws != null) {
            val we = max(pws, st.returnWalkEndMs ?: pws)
            if (t >= we && t <= we + config.parkedReturnWindowS * 1000L) {
                st.returnWinFixes += 1
                if (conclusivelyAtCar(fix)) st.returnWinCarFixes += 1
            }
        }
        if (inOrder) {
            st.lastFix = fix
            st.lastSpeedMps = speed.toFloat()
            st.recentFixes.add(fix)
            val cutoff = t - SPEED_WINDOW_MS
            st.recentFixes.removeAll { it.tMs < cutoff }
            while (st.recentFixes.size > SPEED_WINDOW_MAX_FIXES) st.recentFixes.removeAt(0)
        }
        st.newestFixMs = max(st.newestFixMs ?: t, t)
        val accM = max(0.0, fix.accuracyM.toDouble())

        // ---- candidates and scores
        val near = index.within(fix.lat, fix.lon, max(config.nearRadiusM, index.maxLotRadiusM))
        st.nearestSiteDistM = near.firstOrNull()?.second
        val inLot = near.filter { it.second <= it.first.site.lotRadiusM }

        val evals = LinkedHashMap<String, Eval>()
        for ((g, d) in inLot) evals[g.site.siteId] = evaluate(g, d, fix, speed, true)
        val v0 = st.visit
        if (v0 != null) {
            for (a in v0.siteAccs) {
                if (evals.containsKey(a.siteId)) continue
                val g = geomOf(a.siteId) ?: continue
                evals[a.siteId] = evaluate(g, g.distanceToAnchorM(fix.lat, fix.lon), fix, speed, false)
            }
        }
        val alpha = config.scoreEmaAlpha
        for (e in evals.values) {
            val p = st.ema[e.siteId]
            e.sm = if (p == null) e.raw else alpha * e.raw + (1.0 - alpha) * p
        }
        st.ema.clear()
        for (e in evals.values) st.ema[e.siteId] = e.sm

        val ranked = evals.values.sortedWith(
            compareByDescending<Eval> { Math.round(it.sm * 1e6) }.thenBy { it.dist }.thenBy { it.siteId },
        )
        val lotRanked = ranked.filter { it.inLot }
        val top = ranked.firstOrNull()
        val topSm = top?.sm ?: 0.0
        var maxRaw = 0.0
        var maxRawExit = 0.0
        for (e in evals.values) {
            if (e.raw > maxRaw) maxRaw = e.raw
            if (e.rawExit > maxRawExit) maxRawExit = e.rawExit
        }
        st.lastScore = if (top != null) topSm else null
        st.lastTopSiteId = top?.siteId
        updateRuns(t, topSm, maxRaw, maxRawExit)
        // F9 (item 4): geometry since a step release (corroboration for new inside evidence)
        if (st.stepReleased && !st.vehicleLatched && !st.vehicleArmed && top != null && !top.gated && !top.geo.isNaN()) {
            st.stepGeoSum += top.geo
            st.stepGeoN += 1
        }
        val corroboratedNow = corroborated(t)
        // F6 (N6): after a displacement release, INSIDE_ENTER is never backdated before the release itself
        // (insideFloorMs = release time); the walk across the lot no longer counts as inside time.
        // M1: possible-inside run (smoothed >= possibleInsideScore, not gate-forced)
        // F8 (R4 H2): while an IN_VEHICLE only armed the latch, possible-inside time is still credited, but to a
        // status-only accumulator (UNVERIFIED floor, never inside time, never tracking evidence)
        val possibleOk = top != null && !top.gated && topSm >= config.possibleInsideScore
        if (possibleOk) {
            if (st.possibleRunStartMs == null) {
                st.possibleRunStartMs = t
                st.possiblePendingMs = 0L
            }
        } else {
            st.possibleRunStartMs = null
            st.possiblePendingMs = 0L
        }

        // ---- pre-visit: stopped inside a lot radius long enough -> LOT_ARRIVE
        val stopped = speed < config.stopSpeedMps
        if (st.visit == null) {
            if (inLot.isNotEmpty() && stopped) {
                val start = st.stopRunStartMs ?: t
                st.stopRunStartMs = start
                if (t - start >= config.lotArriveDwellS * 1000L) openVisit(start, t, lotRanked, out)
            } else {
                st.stopRunStartMs = null
            }
        }

        // ---- visit in progress
        val v = st.visit
        var inVisitLot = false
        if (v != null) {
            // per visit site (direct geometry, so a site dropped by a refresh still counts: L1)
            var anyGeom = false
            var allClearlyOut = true
            var anyClearlyIn = false
            for (a in v.siteAccs) {
                val g = geomOf(a.siteId) ?: continue
                anyGeom = true
                val d = g.distanceToAnchorM(fix.lat, fix.lon)
                val r = g.site.lotRadiusM
                if (d <= r) inVisitLot = true
                if (d - accM <= r) allClearlyOut = false
                if (d + accM <= r) anyClearlyIn = true
            }
            // M2: outside only when dist - accuracy > lotRadius; a fix spanning the boundary is neutral
            val outsideLot = !anyGeom || allClearlyOut
            val spansBoundary = !outsideLot && !anyClearlyIn
            val vehicleMoving = st.activity == Activity.IN_VEHICLE && speed > config.stopSpeedMps * 2.0
            val departEvidence = outsideLot || vehicleMoving
            v.departRunStartMs = when {
                departEvidence -> v.departRunStartMs ?: t
                spansBoundary -> v.departRunStartMs
                else -> null
            }

            if (v.insideStartMs == null) {
                val hs = st.smHighStartMs
                // F8 (R4 H1): no new INSIDE_ENTER while an IN_VEHICLE has armed the latch
                // F9 (item 4): after a step release, not without a corroborating signal besides Wi-Fi
                // F10 (item 1): not after a parked-level cut until the indoor drop is back
                if (hs != null && !departEvidence && !st.vehicleArmed && corroboratedNow && !st.parkedReturnBlocked &&
                    t - hs >= config.insideEnterDwellS * 1000L
                ) {
                    var start = earliestOf(hs, st.rawHighStartMs) ?: hs
                    start = max(start, v.lotArriveMs)
                    val floor = st.insideFloorMs
                    if (floor != null) start = max(start, floor)
                    val lastEnd = v.insideIntervals.lastOrNull()?.second
                    if (lastEnd != null) start = max(start, lastEnd)
                    if (start > t) start = t
                    v.insideStartMs = start
                    st.intervalWalks.clear() // F11 (H-B): episodes and indoor evidence are per interval
                    st.lastIndoorEvidenceMs = null
                    if (top != null) v.siteId = top.siteId
                    out.add(
                        EngineEvent.Transition(
                            TransitionKind.INSIDE_ENTER, v.visitId, v.siteId, start, t,
                            topSm.toFloat(), candidatesOf(lotRanked),
                        ),
                    )
                }
            } else {
                val ls = st.smLowStartMs
                if ((ls != null && t - ls >= config.insideExitDwellS * 1000L) || vehicleMoving) {
                    // F9 (item 2): ended by vehicle evidence (moving IN_VEHICLE, or the latch that gated the score):
                    // no later than the start of the last walking episode (the walk to the car)
                    val byVehicle = vehicleMoving || st.vehicleLatched
                    val walkCap = if (byVehicle) walkCapFor(v.insideStartMs!!) else null
                    val end = earliestOf(ls, st.rawLowStartMs, if (vehicleMoving) v.departRunStartMs else null, walkCap) ?: t
                    closeInterval(v, end, t, topSm, candidatesOf(lotRanked), out)
                }
            }
            val ds = v.departRunStartMs
            if (ds != null && t - ds >= config.lotDepartGraceS * 1000L) departVisit(ds, t, out)
        }

        // ---- accumulate per-visit statistics, track samples, Wi-Fi learning
        val v2 = st.visit
        if (v2 != null) {
            if (stopped && v2.departRunStartMs == null) {
                for ((g, _) in inLot) {
                    val id = g.site.siteId
                    if (v2.siteAccs.none { it.siteId == id }) v2.siteAccs.add(SiteAcc(id))
                }
            }
            val inside = v2.insideStartMs != null
            // contract v2 change 2 + F3 M1: time with a possibly-inside score (not gate-forced), step capped at
            // 30 s, credited only once the run has lasted possibleInsideRunS (then counted from the run start)
            val runStart = st.possibleRunStartMs
            if (possibleOk && runStart != null && prev != null) {
                val dt = t - prev.tMs
                val step = if (dt > 0L) min(dt, POSSIBLE_INSIDE_MAX_STEP_MS) else 0L
                if (t - runStart >= config.possibleInsideRunS * 1000L) {
                    if (st.vehicleArmed || !corroboratedNow || st.parkedReturnBlocked) {
                        // F8 (R4 H2) armed; F9 (item 4) uncorroborated after a step release; F10 back in the car
                        // after a parked-level cut: status floor only
                        v2.possibleStatusOnlyMs += st.possiblePendingMs + step
                    } else {
                        v2.possibleInsideMs += st.possiblePendingMs + step
                        v2.lastPossibleCreditMs = t // F6: inside-evidence clock for the app
                    }
                    st.possiblePendingMs = 0L
                } else {
                    st.possiblePendingMs += step
                }
            }
            // F12 (ao): status-only credit (UNVERIFIED floor, never inside time, never tracking evidence) for time
            // stopped at the site (a) while an IN_VEHICLE only armed the latch after a proven release with no real
            // drive since, whatever the score; (b) while latched (never released: walk missed, too few steps, too
            // short to displace) when two consecutive GNSS snapshots read the indoor drop below the parked level.
            if (!possibleOk && prev != null && stopped && t > prev.tMs) {
                val step = min(t - prev.tMs, POSSIBLE_INSIDE_MAX_STEP_MS)
                val armedLeftCar = st.vehicleArmed && st.leftCarNoDrive
                val latchedIndoor = st.vehicleLatched && st.latchByDrive && parkedLevel() != null && indoorPairNow(t)
                if (armedLeftCar || latchedIndoor) v2.possibleStatusOnlyMs += step
            }
            v2.lotFixCount++
            if (inside) v2.insideFixCount++
            // F11 (H-B): inside-level score with informative geometry is indoor evidence for the exit cap
            if (inside && top != null && !top.gated && topSm >= config.insideEnterScore &&
                !top.geo.isNaN() && top.geo >= INDOOR_GEO_MIN && top.geoInfo >= INDOOR_GEO_INFO_MIN
            ) {
                noteIndoorEvidence(t)
            }
            for (a in v2.siteAccs) {
                val e = evals[a.siteId]
                val sm = e?.sm ?: 0.0
                a.lotSum += sm
                if (e != null) {
                    a.lotN++
                    a.lotDistSum += e.dist
                    a.lotSignals = a.lotSignals or e.mask
                }
                if (inside) {
                    a.insideSum += sm
                    if (e != null) {
                        a.insideN++
                        a.insideDistSum += e.dist
                        a.insideSignals = a.insideSignals or e.mask
                    }
                }
            }
            val best = rank(v2, v2.insideFixCount > 0).firstOrNull()
            if (best != null) v2.siteId = best.siteId
            // F4: which site led while the tablet was in use out of the vehicle
            if (st.deviceInUse && !st.vehicleLatched && !st.vehicleArmed && top != null) { // F8: not while armed
                val tt = v2.tabletTopSiteId
                if (tt == null) v2.tabletTopSiteId = top.siteId else if (tt != top.siteId) v2.tabletTopChanged = true
                if (!top.gated && !top.geo.isNaN()) { // F5: geometry floor for tablet seeding
                    v2.tabletGeoSum += top.geo
                    v2.tabletGeoN += 1
                }
            }
            maybeProposeTablet(t, out)
            if (inVisitLot) { // raw samples only near accounts (privacy default)
                val lts = v2.lastTrackSampleMs
                if (lts == null || t - lts >= config.trackSampleMinIntervalS * 1000L) {
                    v2.lastTrackSampleMs = t
                    out.add(EngineEvent.TrackSample(v2.visitId, v2.siteId, fix, topSm.toFloat(), if (inside) "INSIDE" else "ON_LOT"))
                }
            }
            if (inside) maybeProposeWifi(t, out)
        }
        return out
    }

    fun onActivity(u: ActivityUpdate): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (isStale(u.tMs)) return out
        checkGap(u.tMs, out)
        accrueDeviceUse(u.tMs)
        if (u.activity == Activity.ON_FOOT) { // remember the newest ON_FOOT event time even if delivered late
            val ev = u.eventTMs ?: u.tMs
            val lf = st.lastOnFootEventMs
            if (lf == null || ev > lf) st.lastOnFootEventMs = ev
        }
        // F8 item 1: a late IN_VEHICLE whose true event time precedes the latest release (ON_FOOT, steps or
        // displacement) or a later-timed ON_FOOT describes the drive that ended: ignore it completely
        if (u.activity == Activity.IN_VEHICLE && isStaleInVehicle(u)) return out
        // F9: symmetric rule for a late ON_FOOT. One whose event time precedes the event that set the current latch
        // (e.g. the walk back to the car, delivered after the car re-parked) must not release it: ignore completely.
        if (u.activity == Activity.ON_FOOT && isStaleOnFoot(u)) return out
        val am = st.activityMs
        if (am == null || u.tMs >= am) {
            st.activity = u.activity
            st.activityMs = u.tMs
            when (u.activity) {
                // F6 (N2): a late or stray IN_VEHICLE while inside, or long after a release, only arms the
                // latch; the next fix above the vehicle speed gate latches it (and clears the anchor).
                // F7 (item 3): also when the rep has been released and the latest fix is below stopSpeedMps.
                // F8 (R4 H1): an armed state becomes a full latch after armedLatchAfterS or on displacement.
                // F12 (ao): after a release that proved the rep left the car, with no latch by a real drive since,
                // an IN_VEHICLE only arms. An IN_VEHICLE while already latched and stopped changes nothing (it used
                // to re-latch, dropping the parked C/N0 level and re-anchoring wherever the rep stood).
                Activity.IN_VEHICLE -> when {
                    isProtected(u.tMs) || releasedAndStopped() -> arm(u.tMs)
                    st.leftCarNoDrive && !st.vehicleLatched -> arm(u.tMs)
                    st.vehicleLatched && (st.lastSpeedMps ?: 0f).toDouble() < config.stopSpeedMps -> Unit
                    else -> setVehicleLatch(u.eventTMs ?: u.tMs, byDrive = false)
                }
                Activity.ON_FOOT -> {
                    val rs = st.returnStartMs
                    val ev = u.eventTMs
                    val rel = st.latchReleasedAtMs
                    // F9: an ON_FOOT that happened before the current return to the car began (a late report of
                    // the walk back) neither restarts the return nor counts as walking now
                    val beforeReturn = !st.vehicleLatched && rs != null && ev != null && ev < rs
                    // F10 (ae): while a step release is in force, an ON_FOOT timed at or before that release is the
                    // walk that caused it (already acted on): it neither clears the step-release corroboration
                    // requirement nor resets a return run that had not started when it was delivered
                    val causedRelease = !st.vehicleLatched && st.stepReleased && ev != null && rel != null && ev <= rel
                    if (!beforeReturn && !causedRelease) {
                        st.stepReleased = false // activity recognition confirms walking: no step corroboration
                        onFootRelease(u.tMs)
                    }
                    // F10 (item 1): without a step detector the ON_FOOT is the walk for the parked-level return test
                    if (!st.stepsSeen) {
                        noteWalk(ev ?: u.tMs, ev ?: u.tMs)
                        recordWalk(ev ?: u.tMs, ev ?: u.tMs) // F11 (H-B)
                    }
                }
                Activity.STILL, Activity.UNKNOWN -> Unit
            }
        }
        return out
    }

    private fun isStaleOnFoot(u: ActivityUpdate): Boolean {
        val ev = u.eventTMs ?: return false
        val set = st.latchSetAtMs ?: return false
        return st.vehicleLatched && ev < set
    }

    private fun isStaleInVehicle(u: ActivityUpdate): Boolean {
        val ev = u.eventTMs ?: return false
        val rel = st.latchReleasedAtMs
        val foot = st.lastOnFootEventMs
        return (rel != null && ev < rel) || (foot != null && ev < foot)
    }

    private fun arm(t: Long) {
        if (st.vehicleArmed) return // keep the original arm time
        st.vehicleArmed = true
        st.armedAtMs = t
        st.armedPos = st.lastFix?.let { LatLon(it.lat, it.lon) }
    }

    /**
     * F8 (R4 H1): the armed state becomes a full latch. An inside interval still open ends at the arm time.
     * [anchor] = the park anchor to use (current position after the time-out), or null to re-anchor at the next
     * stopped fix (the car is moving).
     */
    private fun latchFromArmed(now: Long, anchor: LatLon?, out: MutableList<EngineEvent>, byDrive: Boolean) {
        val armedAt = st.armedAtMs ?: now
        // F9 (f_stepOut): never later than the arm time, but no later than the normal exit backdate (the low-score
        // run) or the start of the walk to the car either; F8 used the arm time alone, up to ~90 s late
        endIntervalForVehicle(now, armedAt, out)
        setVehicleLatch(armedAt, byDrive)
        if (anchor != null) st.parkAnchor = anchor
    }

    /**
     * F11 (H-A): the armed timer ran out. An open interval still ends at the arm time (as before). But when the rep
     * looks inside (a possible-inside run is active, or GNSS shows the indoor drop / zero satellites) the engine
     * stays armed instead of latching with an anchor inside the store: the gate stays (no INSIDE_ENTER) and
     * possible-inside time keeps going to the status-only accumulator. Re-checked on every later fix / tick.
     */
    private fun armedTimedOut(now: Long, anchor: LatLon?, out: MutableList<EngineEvent>) {
        endIntervalForVehicle(now, st.armedAtMs ?: now, out)
        // F12 (ao): after a proven release with no real drive since, the time-out never latches
        if (st.leftCarNoDrive || st.possibleRunStartMs != null || gnssIndoorNow(now)) return
        latchFromArmed(now, anchor, out, byDrive = false)
    }

    /** Indoor GNSS now: zero satellites, a drop vs the parked level, or (no parked level) roof vs the drive. */
    private fun gnssIndoorNow(t: Long): Boolean {
        if (gnssDropNow(t)) return true
        return parkedLevel() == null && roofSignal(t) >= 0.5
    }

    /**
     * F9 (item 2): an open inside interval ended by vehicle evidence (a fix above the vehicle gate, an IN_VEHICLE
     * that latches, the lot departure that follows) ends no later than the start of the last walking episode
     * (step run of latchReleaseSteps, or the last ON_FOOT when no step input was ever received), nor later than
     * the low-score run or [cap]. A walk that began before the interval itself is ignored (today's behaviour).
     */
    private fun endIntervalForVehicle(now: Long, cap: Long?, out: MutableList<EngineEvent>) {
        val v = st.visit ?: return
        val s = v.insideStartMs ?: return
        val end = earliestOf(st.smLowStartMs, st.rawLowStartMs, cap, walkCapFor(s)) ?: now
        closeInterval(v, end, now, st.lastScore ?: 0.0, candidatesFromRanked(rank(v, v.insideFixCount > 0)), out)
    }

    /**
     * F11 (H-B): the walk to the car = the EARLIEST walking episode of the open interval after which no indoor
     * evidence was seen (no GNSS drop, no zero-satellite snapshot, no inside-level score with informative
     * geometry). An episode's start is clamped to its last step minus WALK_START_CLAMP_MS, so browsing with steps
     * less than 30 s apart cannot pull the exit back to the start of browsing. With no indoor evidence recorded at
     * all, the latest episode (F9 rule). With indoor evidence after every episode: no cap (fail toward keeping the
     * visit). Episodes come from the step detector, or ON_FOOT event times when no step input was ever received.
     */
    private fun walkCapFor(insideStartMs: Long): Long? {
        val eps = st.intervalWalks.filter { it.second >= insideStartMs }
        if (eps.isEmpty()) return null
        val ev = st.lastIndoorEvidenceMs
        val chosen = if (ev == null) eps.last() else eps.firstOrNull { it.second >= ev } ?: return null
        return max(insideStartMs, max(chosen.first, chosen.second - WALK_START_CLAMP_MS))
    }

    /** F11 (H-B): a walking episode [start, end] while an inside interval is open (same start = same episode). */
    private fun recordWalk(start: Long, end: Long) {
        val v = st.visit ?: return
        val s = v.insideStartMs ?: return
        if (end < s) return
        val n = st.intervalWalks.size
        val last = st.intervalWalks.lastOrNull()
        if (last != null && last.first == start) {
            st.intervalWalks[n - 1] = Pair(start, max(end, last.second))
        } else {
            st.intervalWalks.add(Pair(start, end))
            while (st.intervalWalks.size > INTERVAL_WALKS_MAX) st.intervalWalks.removeAt(0)
        }
    }

    /** F12: the latest snapshot (<= RECENT_SIGNAL_MS old) and the one before it (<= 30 s earlier) both look indoor. */
    private fun indoorPairNow(t: Long): Boolean {
        val g = st.lastGnss ?: return false
        if (t - g.tMs > RECENT_SIGNAL_MS || !indoorSnap(g)) return false
        val before = st.recentGnss.lastOrNull { it.tMs < g.tMs && it.tMs >= g.tMs - INDOOR_PAIR_MAX_GAP_MS } ?: return false
        return indoorSnap(before)
    }

    /** F11 (H-B): one GNSS snapshot looks indoor (see onGnss). */
    private fun indoorSnap(g: GnssSnapshot): Boolean {
        if (g.usedSatellites == 0 && g.avgCn0DbHzTop4 <= 0f) return true
        val cn0 = g.avgCn0DbHzTop4.toDouble()
        val level = parkedLevel()
        if (level != null) return level - cn0 >= config.parkedDropDb
        val base = baseline() ?: return false
        return config.cn0DropDb > 0.0 && (base - cn0) / config.cn0DropDb >= 0.5
    }

    private fun noteIndoorEvidence(t: Long) {
        val e = st.lastIndoorEvidenceMs
        if (e == null || t > e) st.lastIndoorEvidenceMs = t
    }

    /**
     * F8 item 7: carry the vehicle latch (latch, anchors, armed state, release kind) from a previous engine's state
     * after the app rebuilds the engine (clock re-capture). Time-valued fields are not carried (other timebase):
     * the armed timer restarts at the next input and an earlier release counts as "long ago".
     */
    fun carryVehicleLatchFrom(previous: EngineState) {
        st.vehicleLatched = previous.vehicleLatched
        st.parkAnchor = previous.parkAnchor
        st.vehicleArmed = previous.vehicleArmed
        st.armedPos = previous.armedPos
        st.armedAtMs = null
        st.releasedAnchor = previous.releasedAnchor
        st.releasedByFoot = previous.releasedByFoot
        st.latchReleasedAtMs = if (previous.latchReleasedAtMs != null) LONG_AGO_MS else null
        st.lastOnFootEventMs = null
        st.latchFarCount = 0
        st.latchFirstFarMs = null
        st.relatchCount = 0
        st.returnStartMs = null
        st.fastFixCount = 0
        st.insideFloorMs = null
        st.activity = previous.activity
        st.activityMs = null
        // F9: the step-release kind and the parked C/N0 level are not time-valued: carried; the latch event time
        // and walk episodes are (other timebase): not carried
        st.stepReleased = previous.stepReleased
        st.stepGeoSum = previous.stepGeoSum
        st.stepGeoN = previous.stepGeoN
        st.stepDropMs = previous.stepDropMs // F10; recent GNSS and the return test are time-valued: not carried
        st.parkedCn0.clear()
        st.parkedCn0.addAll(previous.parkedCn0)
        st.stepsSeen = previous.stepsSeen
        st.latchSetAtMs = null
        st.lastStepMs = null
        st.stepEpisodeStartMs = null
        st.stepEpisodeSteps = 0
        st.lastWalkStartMs = null
        st.latchByDrive = previous.latchByDrive // F11: not time-valued; episodes/evidence/near-car times are
        st.intervalWalks.clear()
        st.lastIndoorEvidenceMs = null
        st.lastNearCarFixMs = null
        st.leftCarNoDrive = previous.leftCarNoDrive // F12: not time-valued
        resetReturnWindow()
    }

    /**
     * F7: hardware step detector ([StepUpdate.steps] since the previous update). latchReleaseSteps steps within
     * latchReleaseStepsWindowS, with the latest fix not above the vehicle speed gate, count exactly as an ON_FOOT
     * release (same downstream rules). Steps while moving above the gate are ignored (road vibration). Steps are
     * a gate input only: never inside evidence, never in signalsUsed.
     */
    fun onSteps(u: StepUpdate): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (isStale(u.tMs)) return out
        checkGap(u.tMs, out)
        accrueDeviceUse(u.tMs)
        if (u.steps <= 0) return out
        st.stepsSeen = true // F9: this tablet has a step detector (walk episodes come from steps, not ON_FOOT)
        // F8 (R4 M5): any vehicle motion above stopSpeedMps (crawling over speed bumps included) is vibration, and a
        // latch with no park anchor yet (the car never stopped) is never released by steps
        if ((st.lastSpeedMps ?: 0f).toDouble() > config.stopSpeedMps || (st.vehicleLatched && st.parkAnchor == null)) {
            st.stepWindow.clear()
            return out
        }
        // F9: walking episodes (steps no more than latchReleaseStepsWindowS apart) for exit backdating
        val windowMs = config.latchReleaseStepsWindowS * 1000L
        val lastStep = st.lastStepMs
        if (lastStep == null || u.tMs - lastStep > windowMs) {
            st.stepEpisodeStartMs = u.tMs
            st.stepEpisodeSteps = 0
        }
        st.lastStepMs = u.tMs
        st.stepEpisodeSteps += u.steps
        if (st.stepEpisodeSteps >= config.latchReleaseSteps) {
            val ws = st.stepEpisodeStartMs ?: u.tMs
            st.lastWalkStartMs = ws
            st.lastWalkEndMs = u.tMs
            noteWalk(ws, u.tMs) // F10: candidate for the parked-level return test
            recordWalk(ws, u.tMs) // F11 (H-B): episode list for the drive-off exit cap
        }
        st.stepWindow.add(u)
        val cutoff = u.tMs - windowMs
        st.stepWindow.removeAll { it.tMs <= cutoff || it.tMs > u.tMs + FUTURE_SLACK_MS }
        if (st.stepWindow.sumOf { it.steps } >= config.latchReleaseSteps) {
            st.stepWindow.clear()
            val am = st.activityMs
            if (am == null || u.tMs >= am) { // as an ON_FOOT activity update at u.tMs
                st.activity = Activity.ON_FOOT
                st.activityMs = u.tMs
            }
            val held = st.vehicleLatched || st.vehicleArmed
            onFootRelease(u.tMs)
            if (held) { // F9 (item 4): a step release; new inside evidence needs corroboration until ON_FOOT
                val v = st.visit
                st.stepReleased = true
                st.stepGeoSum = 0.0
                st.stepGeoN = 0
                st.stepDropMs = 0L
                st.tabletAtStepReleaseMs = v?.inUseOutOfVehicleMs ?: 0L
                st.roofAtStepReleaseMs = v?.inUseRoofMs ?: 0L
                st.zeroSatAtStepReleaseMs = v?.inUseZeroSatMs ?: 0L
            }
        }
        return out
    }

    /**
     * F9 (item 4): after a step release, inside evidence needs a signal besides Wi-Fi: mean geometry term since the
     * release >= seedMinGeo, or a GNSS drop of parkedDropDb below the level measured while parked at this anchor
     * (or a zero-satellite snapshot). Always true when the current release was not a step release.
     */
    private fun corroborated(t: Long): Boolean {
        if (!st.stepReleased) return true
        if (gnssDropNow(t)) return true
        // F10 (aj seed 7): geometry does not corroborate while C/N0 sits at the parked level (still in the car)
        return st.stepGeoN > 0 && st.stepGeoSum / st.stepGeoN >= config.seedMinGeo && !atParkedLevel(t)
    }

    /** Latest snapshot (<= RECENT_SIGNAL_MS old) is zero-satellite or >= parkedDropDb below the parked level. */
    private fun gnssDropNow(t: Long): Boolean {
        val g = st.lastGnss ?: return false
        if (t - g.tMs > RECENT_SIGNAL_MS) return false
        if (g.usedSatellites == 0 && g.avgCn0DbHzTop4 <= 0f) return true
        val level = parkedLevel() ?: return false
        return level - g.avgCn0DbHzTop4 >= config.parkedDropDb
    }

    /** F10: median C/N0 of the last AT_LEVEL_WINDOW_MS is at or above (parked level - parkedReturnDb). */
    private fun atParkedLevel(t: Long): Boolean {
        val level = parkedLevel() ?: return false
        val m = medianCn0(t - AT_LEVEL_WINDOW_MS, t + FUTURE_SLACK_MS) ?: return false
        return m.first >= level - config.parkedReturnDb
    }

    /** Median of the parked C/N0 samples for the current anchor, or null. */
    private fun parkedLevel(): Double? = medianOf(st.parkedCn0.map { it.toDouble() })

    /** (median, count) of recent snapshots' top-4 C/N0 in [from, to] (zero-satellite = 0), or null when none. */
    private fun medianCn0(from: Long, to: Long): Pair<Double, Int>? {
        val xs = st.recentGnss.filter { it.tMs in from..to }
            .map { if (it.usedSatellites == 0 || it.avgCn0DbHzTop4 <= 0f) 0.0 else it.avgCn0DbHzTop4.toDouble() }
        val m = medianOf(xs) ?: return null
        return m to xs.size
    }

    private fun medianOf(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val xs = values.sorted()
        val n = xs.size
        return if (n % 2 == 1) xs[n / 2] else (xs[n / 2 - 1] + xs[n / 2]) / 2.0
    }

    /**
     * F10 (item 1): a walking episode [start, end] during an open inside interval becomes the pending candidate for
     * the parked-level return test (the earliest unresolved one is kept; its end extends while the episode lasts).
     */
    private fun noteWalk(start: Long, end: Long) {
        val v = st.visit ?: return
        val s = v.insideStartMs ?: return
        if (start < s) return
        val ps = st.returnWalkStartMs
        if (ps != null) {
            if (ps == start) {
                val oldEnd = st.returnWalkEndMs
                st.returnWalkEndMs = max(end, oldEnd ?: end)
                if (st.returnWalkEndMs != oldEnd) resetReturnWindow() // F12: the window restarts at the new end
            }
            return
        }
        st.returnWalkStartMs = start
        st.returnWalkEndMs = end
        resetReturnWindow()
    }

    private fun clearPendingWalk() {
        st.returnWalkStartMs = null
        st.returnWalkEndMs = null
        resetReturnWindow()
    }

    private fun resetReturnWindow() {
        st.returnWinFixes = 0
        st.returnWinCarFixes = 0
    }

    /**
     * F12 (ap): accuracy <= 25 m, within max(latchReleaseMinM, accuracy) of the park anchor (or the anchor
     * remembered at the release), and clearly outside every visit site: signed distance to its footprint (or to
     * its inside radius) minus the accuracy > 0.
     */
    private fun conclusivelyAtCar(fix: LocationFix): Boolean {
        val carAt = st.parkAnchor ?: st.releasedAnchor ?: return false
        val acc = max(0.0, fix.accuracyM.toDouble())
        if (acc > RELATCH_MAX_ACCURACY_M) return false
        if (Geo.haversineM(carAt.lat, carAt.lon, fix.lat, fix.lon) > max(config.latchReleaseMinM, acc)) return false
        val v = st.visit ?: return false
        for (a in v.siteAccs) {
            val g = geomOf(a.siteId) ?: continue
            val d = g.signedDistanceM(fix.lat, fix.lon) ?: (g.distanceToAnchorM(fix.lat, fix.lon) - g.site.insideRadiusM)
            if (d - acc <= 0.0) return false
        }
        return true
    }

    /**
     * F10 (item 1), on each GNSS snapshot: (a) remember when this visit first showed the indoor drop while inside;
     * (b) lift the re-entry block once the drop is back; (c) resolve the pending walk: when the median C/N0 over
     * parkedReturnWindowS after the walk ended is at or above (parked level - parkedReturnDb) and the drop had been
     * seen before the walk, end the open interval at the walk's start. No parked level or no drop: nothing happens.
     */
    private fun updateParkedReturn(t: Long, out: MutableList<EngineEvent>) {
        val v = st.visit ?: return
        val level = parkedLevel() ?: return
        val inside = v.insideStartMs
        if (inside != null && st.indoorDropSeenMs == null) {
            val m = medianCn0(t - DROP_SEEN_WINDOW_MS, t)
            if (m != null && m.second >= PARKED_RETURN_MIN_SAMPLES && level - m.first >= config.parkedDropDb) {
                st.indoorDropSeenMs = t
            }
        }
        if (st.parkedReturnBlocked) {
            val m = medianCn0(t - UNBLOCK_WINDOW_MS, t)
            if (m != null && m.second >= 2 && level - m.first >= config.parkedDropDb) {
                st.parkedReturnBlocked = false
                // the sustained-score run restarts now: a new INSIDE_ENTER is never backdated over the car time
                st.smHighStartMs = null
                st.rawHighStartMs = null
            }
        }
        val ws = st.returnWalkStartMs ?: return
        if (inside == null || ws < inside) {
            clearPendingWalk()
            return
        }
        val we = max(ws, st.returnWalkEndMs ?: ws)
        val windowMs = config.parkedReturnWindowS * 1000L
        if (t < we + windowMs) return
        val m = medianCn0(we, we + windowMs)
        val drop = st.indoorDropSeenMs
        // F11 (M-1): also a vehicle-side signal in the return window: a good fix (<= 25 m) back at the park anchor.
        // A tablet at a glass-front counter can read the in-car level; without the fix, do nothing.
        // F12 (ap): one good fix near the car is not enough (an indoor fix at a glass-front counter drifts there); the
        // window needs >= latchRelatchFixes fixes conclusively at the car, and they must be the majority
        val carFixes = st.returnWinCarFixes
        val winFixes = st.returnWinFixes
        val atCar = carFixes >= config.latchRelatchFixes && carFixes * 2 > winFixes
        clearPendingWalk()
        if (m != null && m.second >= PARKED_RETURN_MIN_SAMPLES && m.first >= level - config.parkedReturnDb &&
            drop != null && drop <= ws && atCar
        ) {
            closeInterval(v, ws, t, st.lastScore ?: 0.0, candidatesFromRanked(rank(v, v.insideFixCount > 0)), out)
            st.parkedReturnBlocked = true
            return
        }
        // not back at the parked level after this walk: a later walk (already seen) gets its own test
        val lw = st.lastWalkStartMs
        if (st.stepsSeen && lw != null && lw > ws) noteWalk(lw, st.lastWalkEndMs ?: lw)
    }

    private fun onFootRelease(atMs: Long) {
        disarm()
        releaseVehicleLatch(byDisplacement = false, atMs = atMs)
    }

    private fun disarm() {
        st.vehicleArmed = false
        st.armedAtMs = null
        st.armedPos = null
    }

    /** F7 item 3: released (at some point) and not latched now, with the latest fix below stopSpeedMps. */
    private fun releasedAndStopped(): Boolean =
        !st.vehicleLatched && st.latchReleasedAtMs != null && (st.lastSpeedMps ?: 0f).toDouble() < config.stopSpeedMps

    /**
     * F7/F8: closes the open visit now (the app's work-window end, tracking switched off, ...). Lot depart = last
     * fix time; an open inside interval ends at its last inside evidence (the last fix while inside); an open gap
     * is accrued first. [status] null (default, F8) lets the normal status rule decide; a non-null status is
     * forced. Emits the normal INSIDE_EXIT / LOT_DEPART / VISIT_CLOSED. No-op when no visit is open.
     */
    fun closeOpenVisitNow(tMs: Long, status: VisitStatus? = null): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        val v = st.visit ?: return out
        val lastFixMs = st.lastFix?.tMs ?: tMs
        val departMs = min(lastFixMs, tMs)
        val gapOpen = v.inGap
        if (v.inGap) { // F8 (R4 M1): accrue the open gap
            val gs = v.gapStartMs ?: lastFixMs
            v.gapMs += max(0L, max(tMs, departMs) - gs)
            v.inGap = false
            v.gapStartMs = null
        }
        if (v.insideStartMs != null) {
            closeInterval(v, departMs, max(tMs, departMs), st.lastScore ?: 0.0,
                candidatesFromRanked(rank(v, v.insideFixCount > 0)), out)
        }
        // F11 (R5 LOW): closing with a tracking gap still open is TRACKING_GAP unless confirmed inside time exists
        closeVisit(departMs, max(tMs, departMs), false, out, forcedStatus = status, gapOpenAtClose = gapOpen)
        return out
    }

    /**
     * F4: tablet use. [DeviceUse.inUse] = true when the screen is on and unlocked, false when it turns off or
     * locks. While a visit is open and the vehicle latch is released the in-use time is accumulated.
     */
    fun onDeviceUse(u: DeviceUse): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (isStale(u.tMs)) return out
        checkGap(u.tMs, out)
        accrueDeviceUse(u.tMs)
        st.deviceInUse = u.inUse
        maybeProposeTablet(u.tMs, out)
        return out
    }

    fun onWifi(scan: WifiScan): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (isStale(scan.tMs)) return out
        checkGap(scan.tMs, out)
        accrueDeviceUse(scan.tMs)
        val norm = WifiScan(scan.tMs, scan.aps.map { WifiObservation(it.bssid.trim().lowercase(), it.rssiDbm) })
        val tv = st.visit
        if (tv != null && st.deviceInUse && !st.vehicleLatched && !st.vehicleArmed) { // F8: no seeding while armed
            // F4: candidates for tablet-use seeding: heard at >= wifiStrongDbm during the in-use period
            val seen = HashSet<String>()
            for (ap in norm.aps) {
                if (ap.bssid.isEmpty() || ap.rssiDbm < config.wifiStrongDbm) continue
                if (seen.add(ap.bssid)) tv.tabletWifiCounts[ap.bssid] = (tv.tabletWifiCounts[ap.bssid] ?: 0) + 1
            }
            maybeProposeTablet(scan.tMs, out)
        }
        st.recentScans.add(norm)
        var newest = Long.MIN_VALUE
        for (s in st.recentScans) if (s.tMs > newest) newest = s.tMs
        val cutoff = newest - SCAN_RETENTION_MS
        st.recentScans.removeAll { it.tMs < cutoff }
        val v = st.visit
        if (v != null && v.insideStartMs != null) {
            val seen = HashSet<String>()
            for (ap in norm.aps) {
                if (ap.bssid.isEmpty() || ap.rssiDbm < config.wifiLearnMinDbm) continue
                if (seen.add(ap.bssid)) v.wifiCounts[ap.bssid] = (v.wifiCounts[ap.bssid] ?: 0) + 1
            }
            maybeProposeWifi(scan.tMs, out)
        }
        return out
    }

    fun onGnss(s: GnssSnapshot): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (isStale(s.tMs)) return out
        if (!s.avgCn0DbHzTop4.isFinite()) return out // L3: never store a non-finite snapshot
        checkGap(s.tMs, out)
        accrueDeviceUse(s.tMs)
        val lg = st.lastGnss
        if (lg == null || s.tMs >= lg.tMs) st.lastGnss = s
        val lf = st.lastFix
        // F5: only samples taken while actually moving fast (reported or derived speed of the last fix); IN_VEHICLE
        // alone is not enough: activity lags 20-60 s after parking and parked samples drag the baseline down
        val qualifies = lf != null && abs(s.tMs - lf.tMs) <= SPEED_FRESH_MS &&
            (st.lastSpeedMps ?: 0f).toDouble() > config.gnssBaselineMinSpeedMps
        val cn0 = s.avgCn0DbHzTop4
        if (qualifies && s.usedSatellites >= 4 && !cn0.isNaN() && !cn0.isInfinite() && cn0 > 0f) {
            st.gnssBaseline.add(s)
            // window = the last 10 minutes of qualifying (driving) data; kept while parked
            val cutoff = s.tMs - GNSS_BASELINE_WINDOW_MS
            st.gnssBaseline.removeAll { it.tMs < cutoff }
            while (st.gnssBaseline.size > GNSS_BASELINE_MAX_SAMPLES) st.gnssBaseline.removeAt(0)
            baselineDirty = true
        }
        // F9 (item 4): the "parked level" = recent top-4 C/N0 while latched and stopped at this park anchor
        val stoppedNow = lf != null && abs(s.tMs - lf.tMs) <= SPEED_FRESH_MS &&
            (st.lastSpeedMps ?: 0f).toDouble() < config.stopSpeedMps
        // F11 (H-A): only after a latch set by a real drive (never an armed-timeout or IN_VEHICLE-only latch).
        // F12 (ao): fill-once: the first PARKED_CN0_MAX samples after the car stopped, then frozen until the next
        // drive. A rep who walked to a counter without releasing the latch must not turn indoor readings into the level.
        if (st.vehicleLatched && st.latchByDrive && !st.vehicleArmed && st.parkAnchor != null && stoppedNow &&
            st.parkedCn0.size < PARKED_CN0_MAX &&
            s.usedSatellites >= 4 && cn0 > 0f && (lg == null || s.tMs >= lg.tMs)
        ) {
            st.parkedCn0.add(cn0)
            while (st.parkedCn0.size > PARKED_CN0_MAX) st.parkedCn0.removeAt(0)
        }
        // F10 (item 1): recent snapshots for the parked-level return test, then the test itself
        st.recentGnss.add(s)
        val newest = st.recentGnss.maxOf { it.tMs }
        val keepFrom = newest - (config.parkedReturnWindowS * 1000L + RECENT_GNSS_EXTRA_MS)
        st.recentGnss.removeAll { it.tMs < keepFrom }
        while (st.recentGnss.size > RECENT_GNSS_MAX) st.recentGnss.removeAt(0)
        // F11 (H-B): indoor GNSS evidence during an open interval: this snapshot and the previous one (<= 30 s
        // before) are both indoor-like (zero satellites; else >= parkedDropDb below the parked level; with no parked
        // level, >= half of cn0DropDb below the driving baseline). Two in a row: one noisy dip in the car is not enough.
        if (st.visit?.insideStartMs != null && indoorSnap(s)) {
            val prevSnap = st.recentGnss.lastOrNull { it.tMs < s.tMs && it.tMs >= s.tMs - INDOOR_PAIR_MAX_GAP_MS }
            if (prevSnap == null || indoorSnap(prevSnap)) noteIndoorEvidence(s.tMs)
        }
        updateParkedReturn(s.tMs, out)
        return out
    }

    /** Called at least every 30 s; drives gap and departure timeouts. */
    fun onTick(tMs: Long): List<EngineEvent> {
        val out = ArrayList<EngineEvent>()
        if (isStale(tMs)) return out
        checkGap(tMs, out)
        accrueDeviceUse(tMs)
        val armedAt = st.armedAtMs
        if (st.vehicleArmed && armedAt != null && tMs - armedAt >= config.armedLatchAfterS * 1000L) {
            // F8 (R4 H1): the armed time-out also fires without new fixes; anchor = the last known position
            // F11 (H-A): unless the rep looks inside (then it stays armed)
            armedTimedOut(tMs, st.lastFix?.let { LatLon(it.lat, it.lon) }, out)
        }
        val v = st.visit
        if (v != null) {
            maybeProposeTablet(tMs, out)
            val ds = v.departRunStartMs
            if (ds != null && tMs - ds >= config.lotDepartGraceS * 1000L) departVisit(ds, tMs, out)
        }
        return out
    }

    // ------------------------------------------------------------------ queries / persistence

    fun samplingMode(): SamplingMode {
        val v = st.visit
        if (v != null && v.insideStartMs != null) return SamplingMode.INSIDE
        if (v != null) return SamplingMode.NEAR
        val d = st.nearestSiteDistM
        return if (d != null && d <= config.nearRadiusM) SamplingMode.NEAR else SamplingMode.FAR
    }

    fun currentStatus(): EngineStatus {
        val v = st.visit
        val d = st.nearestSiteDistM
        val near = d != null && d <= config.nearRadiusM
        val state = when {
            v != null && v.insideStartMs != null -> TrackerState.INSIDE
            v != null -> TrackerState.ON_LOT
            near -> TrackerState.NEAR
            else -> TrackerState.IDLE
        }
        val siteId = v?.siteId ?: if (near) st.lastTopSiteId else null
        return EngineStatus(state, siteId, v?.insideStartMs, st.lastScore?.toFloat(), v?.visitId, lastInsideEvidence(v))
    }

    /**
     * F6: latest of: end of the most recent inside interval (or "now" while one is open), the last possible-inside
     * credit, the last tablet-use credit (either accumulator). Null without an open visit or with none of these.
     */
    private fun lastInsideEvidence(v: VisitData?): Long? {
        if (v == null) return null
        val openNow = if (v.insideStartMs != null) max(st.newestFixMs ?: 0L, st.deviceUseClockMs ?: 0L) else null
        return listOfNotNull(
            openNow,
            v.insideIntervals.lastOrNull()?.second,
            v.lastPossibleCreditMs,
            v.lastTabletCreditMs,
        ).maxOrNull()
    }

    fun snapshot(): EngineState = st.deepCopy()

    /** F11: live state for [debugSnapshot] (no copy; read-only use inside this module). */
    internal fun stateForDebug(): EngineState = st

    /** F11: parked C/N0 level for [debugSnapshot]. */
    internal fun parkedLevelForDebug(): Double? = parkedLevel()

    fun restore(state: EngineState) {
        st = state.deepCopy()
        baselineDirty = true
        baselineCache = null
        baselineNewestMs = null
    }

    // ------------------------------------------------------------------ internals

    private fun isStale(t: Long): Boolean {
        val n = st.newestFixMs ?: return false
        return t < n - STALE_TOLERANCE_MS
    }

    /** Reported speed is used as-is; otherwise a jitter-robust estimate from the recent-fix window. */
    private fun effectiveSpeed(fix: LocationFix): Double {
        val s = fix.speedMps
        if (s != null && !s.isNaN() && !s.isInfinite() && s >= 0f) return s.toDouble()
        return derivedSpeed(fix)
    }

    /**
     * For each earlier fix in the window (1 s .. SPEED_WINDOW_MS old) only the displacement beyond the two
     * fixes' combined reported accuracy counts as movement; the estimate is the lower median over those
     * pairs, so a single jumpy fix cannot make the device "moving". 0 when there is no usable pair.
     */
    private fun derivedSpeed(fix: LocationFix): Double {
        val accC = accuracyOrDefault(fix.accuracyM)
        val ests = ArrayList<Double>()
        for (p in st.recentFixes) {
            val dt = fix.tMs - p.tMs
            if (dt < 1000L || dt > SPEED_WINDOW_MS) continue
            val disp = Geo.haversineM(p.lat, p.lon, fix.lat, fix.lon)
            val excess = disp - hypot(accuracyOrDefault(p.accuracyM), accC) // L4: combined, not summed
            ests.add(if (excess > 0.0) excess * 1000.0 / dt else 0.0)
        }
        if (ests.isEmpty()) return 0.0
        ests.sort()
        val n = ests.size
        return if (n % 2 == 1) ests[n / 2] else (ests[n / 2 - 1] + ests[n / 2]) / 2.0 // L4: true median
    }

    /**
     * Sets the vehicle latch (H1); the park anchor is re-taken at the next stopped fix. F9: [atMs] = event time of
     * the latching input (an ON_FOOT timed before it is stale); the parked C/N0 level restarts with the new anchor.
     */
    private fun setVehicleLatch(atMs: Long, byDrive: Boolean) {
        st.latchSetAtMs = atMs
        st.latchByDrive = byDrive // F11 (H-A): only a real drive's latch learns the parked C/N0 level
        if (byDrive) st.leftCarNoDrive = false // F12: a fix above the vehicle gate ends the "left the car" state
        st.stepReleased = false
        st.stepGeoSum = 0.0
        st.stepGeoN = 0
        st.parkedCn0.clear()
        st.vehicleLatched = true
        st.parkAnchor = null
        st.latchFarCount = 0
        st.latchFirstFarMs = null
        st.insideFloorMs = null
        st.releasedAnchor = null
        st.relatchCount = 0
        st.fastFixCount = 0
        st.returnStartMs = null
        st.releasedByFoot = false
        disarm()
    }

    /**
     * F4 1c / F6: a released rep who is inside, or has been released for over RELEASED_PROTECT_MS, is protected
     * from a single speed spike or a stray IN_VEHICLE. F6 (N11): "never released" (fresh engine) is NOT protected.
     */
    private fun isProtected(t: Long): Boolean {
        if (st.vehicleLatched) return false
        if (st.visit?.insideStartMs != null) return true
        val releasedAt = st.latchReleasedAtMs ?: return false
        return t - releasedAt > RELEASED_PROTECT_MS
    }

    /**
     * F7 (af seed 11): a re-latch rolls tablet time accrued since the release out of inUseOutOfVehicleMs (it must
     * not seed Wi-Fi), but the tablet really was in use and the device was not driving, so the rolled-back time
     * moves to inUseLatchedStoppedMs: it still counts for the status rule only. Before F7 it was lost entirely.
     */
    private fun moveTabletUseToStatusOnly(v: VisitData, keepOutOfVehicleMs: Long) {
        val rolled = v.inUseOutOfVehicleMs - keepOutOfVehicleMs
        if (rolled > 0L) v.inUseLatchedStoppedMs += rolled
    }

    /** F6 (N7): seeding evidence gathered during a false release must not survive a re-latch. */
    private fun clearTabletSeedingEvidence(v: VisitData?) {
        if (v == null) return
        v.tabletWifiCounts.clear()
        v.tabletGeoSum = 0.0
        v.tabletGeoN = 0
    }

    /**
     * Releases the latch. A displacement release remembers the anchor (and the visit's credits at that moment)
     * so that a return to the car re-latches (F4); an ON_FOOT release forgets it.
     */
    private fun releaseVehicleLatch(byDisplacement: Boolean, atMs: Long) {
        if (!st.vehicleLatched) {
            // already released: an ON_FOOT turns a displacement release into a foot release (F5 rule) and
            // restarts any return-to-car run ("no further ON_FOOT"); the remembered anchor is kept
            if (!byDisplacement) {
                st.releasedByFoot = true
                st.relatchCount = 0
                st.returnStartMs = null
            }
            return
        }
        val anchor = st.parkAnchor
        st.vehicleLatched = false
        st.parkAnchor = null
        st.latchFarCount = 0
        st.latchFirstFarMs = null
        st.relatchCount = 0
        st.returnStartMs = null
        st.latchReleasedAtMs = atMs
        st.releasedAnchor = anchor // F5: kept after any release (null if the car never stopped)
        st.releasedByFoot = !byDisplacement
        st.leftCarNoDrive = true // F12: this release proves the rep left the car (steps, ON_FOOT or displacement)
        val v = st.visit
        if (byDisplacement && anchor != null) {
            st.releaseVisitId = v?.visitId
            st.possibleAtReleaseMs = v?.possibleInsideMs ?: 0L
            st.tabletAtReleaseMs = v?.inUseOutOfVehicleMs ?: 0L
            st.roofAtReleaseMs = v?.inUseRoofMs ?: 0L
            st.zeroSatAtReleaseMs = v?.inUseZeroSatMs ?: 0L
        } else {
            st.releaseVisitId = null
        }
    }

    /**
     * F5: re-latch after an ON_FOOT release once the rep has been back at the car (good fixes) for
     * relatchStayS with no further ON_FOOT. Tablet-use, roof and zero-satellite credit since the return began
     * is discarded; inside time already recorded is kept.
     */
    private fun relatchAfterReturn(anchor: LatLon, atMs: Long) {
        val v = st.visit
        if (v != null) {
            // F9 (ae): after a STEP release (no ON_FOOT since) the "walk" may have been handling in the car, so
            // roll back to the step-release credits, not only to the start of this return run
            val sr = st.stepReleased
            val tabletKeep = if (sr) min(st.tabletAtReturnMs, st.tabletAtStepReleaseMs) else st.tabletAtReturnMs
            val roofKeep = if (sr) min(st.roofAtReturnMs, st.roofAtStepReleaseMs) else st.roofAtReturnMs
            val zeroKeep = if (sr) min(st.zeroSatAtReturnMs, st.zeroSatAtStepReleaseMs) else st.zeroSatAtReturnMs
            // F7: rolled-back tablet time still counts for the status rule (see moveTabletUseToStatusOnly)
            moveTabletUseToStatusOnly(v, min(v.inUseOutOfVehicleMs, tabletKeep))
            v.inUseOutOfVehicleMs = min(v.inUseOutOfVehicleMs, tabletKeep)
            v.inUseRoofMs = min(v.inUseRoofMs, roofKeep)
            v.inUseZeroSatMs = min(v.inUseZeroSatMs, zeroKeep)
        }
        clearTabletSeedingEvidence(v)
        disarm()
        st.latchSetAtMs = atMs
        st.stepReleased = false
        st.stepGeoSum = 0.0
        st.stepGeoN = 0
        st.vehicleLatched = true
        st.parkAnchor = anchor
        st.releasedAnchor = null
        st.releasedByFoot = false
        st.relatchCount = 0
        st.returnStartMs = null
        st.latchFarCount = 0
        st.latchFirstFarMs = null
        st.insideFloorMs = null
        st.releaseVisitId = null
    }

    /** F4 re-latch: back at the car after a displacement release; credit accrued since the release is discarded. */
    private fun relatch(anchor: LatLon, atMs: Long) {
        st.latchSetAtMs = atMs
        st.stepReleased = false
        st.stepGeoSum = 0.0
        st.stepGeoN = 0
        st.vehicleLatched = true
        st.parkAnchor = anchor
        st.releasedAnchor = null
        st.relatchCount = 0
        st.latchFarCount = 0
        st.latchFirstFarMs = null
        st.insideFloorMs = null
        st.possibleRunStartMs = null
        st.possiblePendingMs = 0L
        val v = st.visit
        if (v != null) {
            val same = v.visitId == st.releaseVisitId
            v.possibleInsideMs = if (same) min(v.possibleInsideMs, st.possibleAtReleaseMs) else 0L
            val keep = if (same) min(v.inUseOutOfVehicleMs, st.tabletAtReleaseMs) else 0L
            moveTabletUseToStatusOnly(v, keep) // F7 (af seed 11)
            v.inUseOutOfVehicleMs = keep
            v.inUseRoofMs = if (same) min(v.inUseRoofMs, st.roofAtReleaseMs) else 0L
            v.inUseZeroSatMs = if (same) min(v.inUseZeroSatMs, st.zeroSatAtReleaseMs) else 0L
        }
        clearTabletSeedingEvidence(v)
        disarm()
        st.releaseVisitId = null
        st.returnStartMs = null
        st.releasedByFoot = false
    }

    /**
     * Per in-order fix (called before lastFix is updated).
     * - Speed above the vehicle gate latches (and drops the anchor), except that a released rep who is inside or
     *   has been released for over RELEASED_PROTECT_MS needs FAST_FIXES_TO_LATCH consecutive fast fixes whose
     *   displacement matches the speed (F4: one multipath spike must not latch a rep in a store).
     * - While latched, the park anchor is the first fix at or below stopSpeedMps. Release needs
     *   latchReleaseFixes conclusive fixes farther than max(latchReleaseMinM, 1.5 x accuracy) spanning at least
     *   latchReleaseHoldS (F4). A fix within latchReleaseMinM resets; a fix between latchReleaseMinM and
     *   1.5 x accuracy is inconclusive and skipped.
     * - After a release, latchRelatchFixes consecutive good fixes back at the anchor re-latch: immediately after a
     *   displacement release (F4), after relatchStayS after an ON_FOOT release (F5). A fix is "at the car" when
     *   its accuracy is <= RELATCH_MAX_ACCURACY_M and its distance <= max(latchReleaseMinM, accuracy) (F6, N5).
     * - F6 (N2): an IN_VEHICLE that arrived while protected only armed the latch; the next fix above the vehicle
     *   gate latches. F6 (N11): never released counts as not protected.
     * - F8 (R4 H1): an armed state also latches on > ARMED_MOVE_M displacement from the arm position at more than
     *   stopSpeedMps (anchor re-taken at the next stopped fix), or after armedLatchAfterS (anchor = here). An
     *   inside interval still open then ends at the arm time.
     * Returns the release time when released by displacement on this fix, else null.
     */
    private fun updateVehicleLatch(fix: LocationFix, speed: Double, out: MutableList<EngineEvent>): Long? {
        val gate = config.stopSpeedMps * 2.0
        val prevFix = st.lastFix
        val dtMs = if (prevFix != null) fix.tMs - prevFix.tMs else 0L
        val consistent = prevFix != null && dtMs in 1000L..30_000L &&
            Geo.haversineM(prevFix.lat, prevFix.lon, fix.lat, fix.lon) >= 0.5 * speed * dtMs / 1000.0
        st.fastFixCount = if (speed > gate && consistent) st.fastFixCount + 1 else 0
        if (speed > gate) {
            if (st.vehicleArmed) {
                latchFromArmed(fix.tMs, null, out, byDrive = true)
            } else if (!isProtected(fix.tMs) || st.fastFixCount >= FAST_FIXES_TO_LATCH) {
                // F9 (item 2): a fix above the vehicle gate ends an open inside interval at the walk to the car
                // (when there is one; otherwise as before: the low-score run or the departure decides)
                if (st.visit?.insideStartMs != null && walkCapFor(st.visit!!.insideStartMs!!) != null) {
                    endIntervalForVehicle(fix.tMs, null, out)
                }
                setVehicleLatch(fix.tMs, byDrive = true)
            }
            return null
        }
        if (st.vehicleArmed) {
            val armedAt = st.armedAtMs ?: fix.tMs.also { st.armedAtMs = it } // carried across a rebuild: restart
            val ap = st.armedPos
            if (ap == null) {
                st.armedPos = LatLon(fix.lat, fix.lon)
            } else if (speed > config.stopSpeedMps && Geo.haversineM(ap.lat, ap.lon, fix.lat, fix.lon) > ARMED_MOVE_M) {
                // the car is moving: anchor at the next stopped fix. F11: below the vehicle gate this is not "a real
                // drive" (a brisk walker can do it), so no parked level is learned from this latch
                latchFromArmed(fix.tMs, null, out, byDrive = false)
                return null
            }
            if (fix.tMs - armedAt >= config.armedLatchAfterS * 1000L) {
                armedTimedOut(fix.tMs, LatLon(fix.lat, fix.lon), out) // F11 (H-A): may stay armed
                if (st.vehicleLatched) return null // latched here; still armed: continue as before the time-out
            }
        }
        if (!st.vehicleLatched) {
            val ra = st.releasedAnchor ?: return null
            val d = Geo.haversineM(ra.lat, ra.lon, fix.lat, fix.lon)
            val acc = max(0.0, fix.accuracyM.toDouble())
            val atCar = acc <= RELATCH_MAX_ACCURACY_M && d <= max(config.latchReleaseMinM, acc)
            if (!atCar) {
                st.relatchCount = 0
                st.returnStartMs = null
                return null
            }
            if (st.relatchCount == 0) { // the return begins: remember the credits to roll back to
                val v = st.visit
                st.returnStartMs = fix.tMs
                st.tabletAtReturnMs = v?.inUseOutOfVehicleMs ?: 0L
                st.roofAtReturnMs = v?.inUseRoofMs ?: 0L
                st.zeroSatAtReturnMs = v?.inUseZeroSatMs ?: 0L
            }
            st.relatchCount += 1
            if (st.relatchCount < config.latchRelatchFixes) return null
            if (!st.releasedByFoot) {
                relatch(ra, fix.tMs) // F4: displacement release, no ON_FOOT since
            } else {
                val rs = st.returnStartMs ?: fix.tMs
                if (fix.tMs - rs >= config.relatchStayS * 1000L) relatchAfterReturn(ra, fix.tMs) // F5
            }
            return null
        }
        val anchor = st.parkAnchor
        if (anchor == null) {
            if (speed <= config.stopSpeedMps) {
                st.parkAnchor = LatLon(fix.lat, fix.lon)
                st.latchFarCount = 0
                st.latchFirstFarMs = null
            }
            return null
        }
        val d = Geo.haversineM(anchor.lat, anchor.lon, fix.lat, fix.lon)
        val threshold = max(config.latchReleaseMinM, 1.5 * max(0.0, fix.accuracyM.toDouble()))
        when {
            d > threshold -> {
                val first = st.latchFirstFarMs ?: fix.tMs
                st.latchFirstFarMs = first
                st.latchFarCount += 1
                if (st.latchFarCount >= config.latchReleaseFixes && fix.tMs - first >= config.latchReleaseHoldS * 1000L) {
                    releaseVehicleLatch(byDisplacement = true, atMs = fix.tMs)
                    st.stepReleased = false // F9: a displacement release needs no step corroboration
                    st.insideFloorMs = fix.tMs // F6 (N6): never before the release itself
                    return fix.tMs
                }
            }
            d <= config.latchReleaseMinM -> {
                st.latchFarCount = 0
                st.latchFirstFarMs = null
            }
            else -> Unit // inconclusive
        }
        return null
    }

    /**
     * F4: credit the interval since the previous input (capped at 30 s) as tablet use out of the vehicle when
     * the tablet was in use, a visit is open and the vehicle latch is released; also its roof-evidence part.
     */
    private fun accrueDeviceUse(now: Long) {
        val last = st.deviceUseClockMs
        st.deviceUseClockMs = if (last == null) now else max(last, now)
        if (last == null || now <= last || !st.deviceInUse) return
        val v = st.visit ?: return
        val step = min(now - last, POSSIBLE_INSIDE_MAX_STEP_MS)
        if (st.vehicleLatched || st.vehicleArmed) {
            // F6 (N1): latched (F8: or armed) but stopped counts for the status rule only (never inside time,
            // seeding or roof). F8 item 6: it never advances lastTabletCreditMs (no tracking past the window for a
            // tablet used in a parked car).
            if ((st.lastSpeedMps ?: 0f).toDouble() < config.stopSpeedMps) v.inUseLatchedStoppedMs += step
            return
        }
        v.inUseOutOfVehicleMs += step
        v.lastTabletCreditMs = now
        if (roofSignal(now) >= 0.5) v.inUseRoofMs += step
        if (zeroSatellitesRecent(now)) v.inUseZeroSatMs += step
        if (st.stepReleased && gnssDropNow(now)) st.stepDropMs += step // F10 (ae): seeding after a step release
    }

    private fun zeroSatellitesRecent(t: Long): Boolean {
        val g = st.lastGnss ?: return false
        return t - g.tMs <= RECENT_SIGNAL_MS && g.usedSatellites == 0 && g.avgCn0DbHzTop4 <= 0f
    }

    /** GNSS roof-overhead evidence in [0,1]; a recent zero-satellite snapshot counts as 1.0, unknown as 0. */
    private fun roofSignal(t: Long): Double {
        val g = st.lastGnss ?: return 0.0
        if (t - g.tMs > RECENT_SIGNAL_MS) return 0.0
        if (g.usedSatellites == 0 && g.avgCn0DbHzTop4 <= 0f) return 1.0
        return gnssSignal(t) ?: 0.0
    }

    /**
     * F4: Wi-Fi seeding from tablet use (one TABLET_IN_USE proposal per visit). Requires: latch released;
     * tablet in use out of the vehicle >= tabletUseMinS; roof evidence for >= 60 s of that; top site
     * unambiguous or unchanged during the in-use period; BSSIDs heard at >= wifiStrongDbm in >= wifiLearnMinScans
     * scans during use, not locally administered, not already in the fingerprint.
     */
    private fun maybeProposeTablet(now: Long, out: MutableList<EngineEvent>) {
        val v = st.visit ?: return
        if (v.tabletProposed || st.vehicleLatched || st.vehicleArmed) return // F8: never while armed
        if (v.inUseOutOfVehicleMs < config.tabletUseMinS * 1000L || v.inUseRoofMs < TABLET_ROOF_MIN_MS) return
        // F5 geometry floor, F6 (N3): always required (zero satellites no longer bypass it; it is roof evidence only)
        val meanGeo = if (v.tabletGeoN > 0) v.tabletGeoSum / v.tabletGeoN else 0.0
        if (meanGeo < config.seedMinGeo) return
        // F9 (item 5) / F10 (ae): after a step release (no ON_FOOT since) the geometry term is not enough for seeding:
        // a car parked a few metres from the glass passes it. At least TABLET_ROOF_MIN_MS of in-use time since the
        // release must show C/N0 >= parkedDropDb below the parked level (or zero satellites).
        if (st.stepReleased && st.stepDropMs < TABLET_ROOF_MIN_MS) return
        val ranked = rank(v, v.insideFixCount > 0)
        val top = ranked.firstOrNull() ?: return
        val unambiguous = ranked.size == 1 || ranked[0].mean - ranked[1].mean >= config.ambiguousMarginScore
        val stableTop = v.tabletTopSiteId == top.siteId && !v.tabletTopChanged
        if (!unambiguous && !stableTop) return
        val known = geomOf(top.siteId)?.wifiSet ?: emptySet()
        val bssids = v.tabletWifiCounts.entries
            .filter { it.value >= config.wifiLearnMinScans && !isLocallyAdministered(it.key) && !known.contains(it.key) }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
        if (bssids.isEmpty()) return
        v.tabletProposed = true
        out.add(EngineEvent.WifiProposal(top.siteId, v.visitId, bssids, now, WifiProposalSource.TABLET_IN_USE))
    }

    private fun accuracyOrDefault(a: Float): Double {
        val d = a.toDouble()
        if (d.isNaN() || d.isInfinite() || d <= 0.0) return UNKNOWN_ACCURACY_M
        return max(MIN_ACCURACY_M, d)
    }

    private fun evaluate(g: SiteGeom, dist: Double, fix: LocationFix, speed: Double, inLot: Boolean): Eval {
        var acc = fix.accuracyM.toDouble()
        if (acc.isNaN() || acc < 0.0) acc = 0.0
        // lot gate only when the fix is clearly outside (M2 spirit: a wide fix spanning the boundary is not
        // evidence of having left; it is scored with a geometry weight its accuracy already makes small)
        if (dist - acc > g.site.lotRadiusM) return Eval(g, dist, 0.0, 0, inLot, gated = true)
        // F6 (N2): an IN_VEHICLE that only armed the latch does not gate the score
        val inVehicle = st.activity == Activity.IN_VEHICLE && !st.vehicleArmed
        if (st.vehicleLatched || inVehicle || speed > config.stopSpeedMps * 2.0) {
            return Eval(g, dist, 0.0, 0, inLot, gated = true)
        }
        val sigma = max(3.0, 0.7 * acc)
        val d = g.signedDistanceM(fix.lat, fix.lon) ?: (dist - g.site.insideRadiusM)
        val geo = Geo.normalCdf(-d / sigma)
        // contract v2: geometry only carries full weight when the building is at least as deep as the
        // position uncertainty; a noisy geo reading must not veto Wi-Fi/GNSS evidence in a small unit
        val info = geoInfo(g.inradiusM, sigma)
        val wGeo = W_GEO * info
        var wSum = wGeo
        var sum = wGeo * geo
        var mask = SIG_GEO
        val wifi = wifiSignal(g, fix.tMs)
        val wifiNow = wifiSignalLatest(g, fix.tMs)
        var sumExit = sum
        if (wifi != null) {
            wSum += W_WIFI
            sum += W_WIFI * wifi
            sumExit += W_WIFI * (wifiNow ?: wifi)
            mask = mask or SIG_WIFI
        }
        val gnss = gnssSignal(fix.tMs)
        if (gnss != null) {
            wSum += W_GNSS
            sum += W_GNSS * gnss
            sumExit += W_GNSS * gnss
            mask = mask or SIG_GNSS
        }
        var raw = sum / wSum
        if (raw.isNaN()) raw = 0.0
        var rawExit = sumExit / wSum
        if (rawExit.isNaN()) rawExit = 0.0
        return Eval(g, dist, min(1.0, max(0.0, raw)), mask, inLot, geo = geo, rawExit = min(1.0, max(0.0, rawExit)), geoInfo = info)
    }

    /** Wi-Fi signal from the most recent scan in the 60 s window only (null when wifiSignal would be null). */
    private fun wifiSignalLatest(g: SiteGeom, t: Long): Double? {
        if (g.wifiSet.isEmpty()) return null
        var latest: WifiScan? = null
        for (scan in st.recentScans) {
            if (scan.tMs < t - RECENT_SIGNAL_MS || scan.tMs > t + FUTURE_SLACK_MS) continue
            val l = latest
            if (l == null || scan.tMs > l.tMs) latest = scan
        }
        val s = latest ?: return null
        var best: Int? = null
        for (ap in s.aps) {
            if (g.wifiSet.contains(ap.bssid)) {
                val b = best
                if (b == null || ap.rssiDbm > b) best = ap.rssiDbm
            }
        }
        val b = best ?: return 0.0
        return if (b >= config.wifiStrongDbm) 1.0 else 0.5
    }

    private fun wifiSignal(g: SiteGeom, t: Long): Double? {
        if (g.wifiSet.isEmpty()) return null
        var anyScan = false
        var best: Int? = null
        for (scan in st.recentScans) {
            if (scan.tMs < t - RECENT_SIGNAL_MS || scan.tMs > t + FUTURE_SLACK_MS) continue
            anyScan = true
            for (ap in scan.aps) {
                if (g.wifiSet.contains(ap.bssid)) {
                    val b = best
                    if (b == null || ap.rssiDbm > b) best = ap.rssiDbm
                }
            }
        }
        if (!anyScan) return null
        val b = best ?: return 0.0
        return if (b >= config.wifiStrongDbm) 1.0 else 0.5
    }

    private fun gnssSignal(t: Long): Double? {
        val g = st.lastGnss ?: return null
        if (t - g.tMs > RECENT_SIGNAL_MS) return null
        if (config.cn0DropDb <= 0.0) return null
        val base = baseline() ?: return null
        val newest = baselineNewestMs ?: return null
        if (t - newest > GNSS_BASELINE_MAX_AGE_MS) return null // e.g. yesterday's drive restored from a snapshot
        val cn0 = g.avgCn0DbHzTop4.toDouble()
        if (cn0.isNaN() || cn0.isInfinite()) return null
        return min(1.0, max(0.0, (base - cn0) / config.cn0DropDb))
    }

    private fun baseline(): Double? {
        if (baselineDirty) {
            val xs = st.gnssBaseline.map { it.avgCn0DbHzTop4.toDouble() }.sorted()
            baselineCache = when {
                xs.isEmpty() -> null
                xs.size % 2 == 1 -> xs[xs.size / 2]
                else -> (xs[xs.size / 2 - 1] + xs[xs.size / 2]) / 2.0
            }
            baselineNewestMs = st.gnssBaseline.maxOfOrNull { it.tMs }
            baselineDirty = false
        }
        return baselineCache
    }

    private fun updateRuns(t: Long, sm: Double, raw: Double, rawExit: Double) {
        st.smHighStartMs = if (sm >= config.insideEnterScore) (st.smHighStartMs ?: t) else null
        st.rawHighStartMs = if (raw >= config.insideEnterScore) (st.rawHighStartMs ?: t) else null
        st.smLowStartMs = if (sm <= config.insideExitScore) (st.smLowStartMs ?: t) else null
        // F5: the exit backdate run uses latest-scan Wi-Fi (see Eval.rawExit); identical when no fingerprint
        st.rawLowStartMs = if (rawExit <= config.insideExitScore) (st.rawLowStartMs ?: t) else null
    }

    private fun resetRuns(includeStop: Boolean) {
        st.smHighStartMs = null
        st.rawHighStartMs = null
        st.smLowStartMs = null
        st.rawLowStartMs = null
        st.possibleRunStartMs = null
        st.possiblePendingMs = 0L
        if (includeStop) st.stopRunStartMs = null
    }

    private fun candidatesOf(list: List<Eval>): List<Candidate> =
        list.map { Candidate(it.siteId, it.sm.toFloat(), it.dist.toFloat()) }

    private fun candidatesFromRanked(list: List<RankedSite>): List<Candidate> =
        list.map { Candidate(it.siteId, it.mean.toFloat(), if (it.meanDist == Double.MAX_VALUE) -1f else it.meanDist.toFloat()) }

    private fun rank(v: VisitData, useInside: Boolean): List<RankedSite> {
        val n = if (useInside) v.insideFixCount else v.lotFixCount
        val list = v.siteAccs.map { a ->
            val sum = if (useInside) a.insideSum else a.lotSum
            val dn = if (useInside) a.insideN else a.lotN
            val ds = if (useInside) a.insideDistSum else a.lotDistSum
            val md = when {
                dn > 0 -> ds / dn
                a.lotN > 0 -> a.lotDistSum / a.lotN
                else -> Double.MAX_VALUE
            }
            RankedSite(a.siteId, if (n > 0) sum / n else 0.0, md, if (useInside) a.insideSignals else a.lotSignals)
        }
        return list.sortedWith(
            compareByDescending<RankedSite> { Math.round(it.mean * 1e6) }.thenBy { it.meanDist }.thenBy { it.siteId },
        )
    }

    private fun openVisit(startMs: Long, now: Long, lotRanked: List<Eval>, out: MutableList<EngineEvent>) {
        if (lotRanked.isEmpty()) return
        val first = lotRanked[0]
        val v = VisitData(visitId = idGenerator(), siteId = first.siteId, lotArriveMs = startMs)
        for (e in lotRanked) v.siteAccs.add(SiteAcc(e.siteId))
        st.visit = v
        st.stopRunStartMs = null
        // F10: the parked-level return state belongs to one visit
        st.indoorDropSeenMs = null
        st.parkedReturnBlocked = false
        clearPendingWalk()
        out.add(
            EngineEvent.Transition(
                TransitionKind.LOT_ARRIVE, v.visitId, v.siteId, startMs, now,
                first.sm.toFloat(), candidatesOf(lotRanked),
            ),
        )
    }

    private fun closeInterval(v: VisitData, end: Long, now: Long, score: Double, cands: List<Candidate>, out: MutableList<EngineEvent>) {
        val s = v.insideStartMs ?: return
        var e = min(end, now)
        if (e < s) e = s
        v.insideIntervals.add(Pair(s, e))
        v.insideStartMs = null
        st.smHighStartMs = null
        st.rawHighStartMs = null
        clearPendingWalk() // F10: the parked-level return test only applies to an open interval
        out.add(EngineEvent.Transition(TransitionKind.INSIDE_EXIT, v.visitId, v.siteId, e, now, score.toFloat(), cands))
    }

    private fun departVisit(departMs: Long, now: Long, out: MutableList<EngineEvent>) {
        val v = st.visit ?: return
        val s = v.insideStartMs
        if (s != null) {
            // F9 (item 2): the departure ends an open interval no later than the walk to the car
            val end = earliestOf(st.smLowStartMs, st.rawLowStartMs, departMs, walkCapFor(s)) ?: departMs
            closeInterval(v, end, now, st.lastScore ?: 0.0, candidatesFromRanked(rank(v, v.insideFixCount > 0)), out)
        }
        closeVisit(departMs, now, false, out)
    }

    private fun checkGap(now: Long, out: MutableList<EngineEvent>) {
        val v = st.visit ?: return
        val lf = st.lastFix ?: return
        val since = now - lf.tMs
        if (since >= config.gapTimeoutS * 1000L && !v.inGap) {
            // unobserved time is never inside time: close the open interval at the last good fix;
            // after GAP_END a new interval opens only through the normal sustained-score rule
            if (v.insideStartMs != null) {
                closeInterval(v, lf.tMs, now, st.lastScore ?: 0.0, candidatesFromRanked(rank(v, v.insideFixCount > 0)), out)
            }
            v.inGap = true
            v.gapStartMs = lf.tMs
            out.add(EngineEvent.Transition(TransitionKind.GAP_START, v.visitId, v.siteId, lf.tMs, now, null, emptyList()))
        }
        if (since >= config.gapCloseVisitS * 1000L) {
            val gs = v.gapStartMs ?: lf.tMs
            v.gapMs += max(0L, now - gs)
            v.inGap = false
            v.gapStartMs = null
            if (v.insideStartMs != null) {
                closeInterval(v, lf.tMs, now, st.lastScore ?: 0.0, candidatesFromRanked(rank(v, v.insideFixCount > 0)), out)
            }
            closeVisit(lf.tMs, now, true, out)
        }
    }

    private fun closeVisit(
        departMs: Long,
        now: Long,
        gapClosed: Boolean,
        out: MutableList<EngineEvent>,
        forcedStatus: VisitStatus? = null,
        gapOpenAtClose: Boolean = false,
    ) {
        val v = st.visit ?: return
        maybeProposeWifi(now, out)
        maybeProposeTablet(now, out)
        val useInside = v.insideFixCount > 0
        val ranked = rank(v, useInside)
        val chosen = ranked.firstOrNull()
        if (chosen != null) v.siteId = chosen.siteId
        var depart = max(departMs, v.lotArriveMs)
        val lastEnd = v.insideIntervals.lastOrNull()?.second
        if (lastEnd != null) depart = max(depart, lastEnd)
        val cands = if (ranked.size >= 2) candidatesFromRanked(ranked) else emptyList()
        out.add(
            EngineEvent.Transition(
                TransitionKind.LOT_DEPART, v.visitId, v.siteId, depart, now,
                st.lastScore?.toFloat(), cands,
            ),
        )
        var insideMs = 0L
        for (iv in v.insideIntervals) insideMs += iv.second - iv.first
        val insideS = insideMs / 1000L
        val lotS = (depart - v.lotArriveMs) / 1000L
        val confidence = chosen?.mean ?: 0.0
        // a stop with no inside time is never ambiguous (both lot scores sit near 0 by construction)
        val ambiguous = insideS > 0 && ranked.size >= 2 && (ranked[0].mean - ranked[1].mean) < config.ambiguousMarginScore
        // F6 (N1): tablet use while latched-and-stopped also counts toward the UNVERIFIED floor (status only)
        val tabletUsed = v.inUseOutOfVehicleMs + v.inUseLatchedStoppedMs >= config.tabletUseMinS * 1000L
        val status = forcedStatus ?: when {
            gapClosed -> VisitStatus.TRACKING_GAP
            insideS >= CONFIRM_MIN_INSIDE_S && confidence >= CONFIRM_MIN_CONFIDENCE && !ambiguous -> VisitStatus.CONFIRMED
            gapOpenAtClose -> VisitStatus.TRACKING_GAP // F11: the data really was lost
            // LOT_ONLY requires evidence of being outside: a long possibly-inside stop is UNVERIFIED
            // (insideSeconds/insideIntervals stay honest at zero)
            // F4: tablet in use out of the vehicle for >= tabletUseMinS is never LOT_ONLY (no inside time though)
            // F8 (R4 H2): possible-inside time credited while armed counts toward the same floor (status only)
            insideS > 0 || (v.possibleInsideMs + v.possibleStatusOnlyMs) / 1000L >= config.possibleInsideMinS ||
                tabletUsed -> VisitStatus.UNVERIFIED
            else -> VisitStatus.LOT_ONLY
        }
        val signals = signalNames(chosen?.signals ?: 0).let { if (tabletUsed) it + "tablet_use" else it }
        val summary = VisitSummary(
            visitId = v.visitId,
            siteId = v.siteId,
            lotArriveMs = v.lotArriveMs,
            lotDepartMs = depart,
            insideIntervals = v.insideIntervals.toList(),
            insideSeconds = insideS,
            lotSeconds = lotS,
            status = status,
            confidence = confidence.toFloat(),
            signalsUsed = signals,
            ambiguous = ambiguous,
            candidates = cands,
            gapSeconds = v.gapMs / 1000L,
        )
        out.add(EngineEvent.VisitClosed(summary))
        st.visit = null
        st.insideFloorMs = null
        retainedGeoms.clear()
        resetRuns(includeStop = true)
    }

    /** Emits at most one WifiProposal per visit once the learning conditions hold. */
    private fun maybeProposeWifi(now: Long, out: MutableList<EngineEvent>) {
        val v = st.visit ?: return
        if (v.wifiProposed || v.insideFixCount == 0 || v.wifiCounts.isEmpty()) return
        var insideMs = 0L
        for (iv in v.insideIntervals) insideMs += iv.second - iv.first
        val open = v.insideStartMs
        if (open != null) insideMs += max(0L, now - open)
        val minS = max(config.wifiLearnMinInsideS.toLong(), CONFIRM_MIN_INSIDE_S)
        if (insideMs < minS * 1000L) return
        val ranked = rank(v, true)
        val top = ranked.firstOrNull() ?: return
        if (ranked.size >= 2 && ranked[0].mean - ranked[1].mean < config.ambiguousMarginScore) return
        if (top.mean < CONFIRM_MIN_CONFIDENCE) return
        val known = geomOf(top.siteId)?.wifiSet ?: emptySet()
        val bssids = v.wifiCounts.entries
            .filter { it.value >= config.wifiLearnMinScans && !isLocallyAdministered(it.key) && !known.contains(it.key) }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
        if (bssids.isEmpty()) return
        v.wifiProposed = true
        out.add(EngineEvent.WifiProposal(top.siteId, v.visitId, bssids, now))
    }
}
