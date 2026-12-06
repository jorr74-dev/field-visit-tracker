package com.ec.visits.engine

/**
 * Full engine state as a plain data-class tree. VisitEngine.snapshot() returns a deep copy, and
 * EngineStateJson encodes/decodes it exactly so the app can persist it across process death.
 */
data class SiteAcc(
    val siteId: String,
    var lotSum: Double = 0.0,
    var lotN: Int = 0,
    var lotDistSum: Double = 0.0,
    var lotSignals: Int = 0,
    var insideSum: Double = 0.0,
    var insideN: Int = 0,
    var insideDistSum: Double = 0.0,
    var insideSignals: Int = 0,
)

data class VisitData(
    val visitId: String,
    var siteId: String,
    val lotArriveMs: Long,
    val insideIntervals: MutableList<Pair<Long, Long>> = mutableListOf(),
    var insideStartMs: Long? = null,
    var departRunStartMs: Long? = null,
    var inGap: Boolean = false,
    var gapStartMs: Long? = null,
    var gapMs: Long = 0L,
    var lotFixCount: Int = 0,
    var insideFixCount: Int = 0,
    val siteAccs: MutableList<SiteAcc> = mutableListOf(),
    val wifiCounts: LinkedHashMap<String, Int> = LinkedHashMap(),
    var wifiProposed: Boolean = false,
    var lastTrackSampleMs: Long? = null,
    /** Contract v2: time with a possibly-inside score during this visit. Added in F2; optional in JSON. */
    var possibleInsideMs: Long = 0L,
    // ---- F4 additions (all optional in JSON) ----
    /** Tablet in use while the vehicle latch was released (30 s cap per step). */
    var inUseOutOfVehicleMs: Long = 0L,
    /** Part of that time with roof-overhead GNSS evidence (signal >= 0.5; zero-satellite snapshot = 1.0). */
    var inUseRoofMs: Long = 0L,
    /** BSSID -> scans at >= wifiStrongDbm heard while the tablet was in use out of the vehicle. */
    val tabletWifiCounts: LinkedHashMap<String, Int> = LinkedHashMap(),
    /** Top site when tablet use (out of vehicle) was first seen during this visit. */
    var tabletTopSiteId: String? = null,
    /** The top site changed at some point while the tablet was in use. */
    var tabletTopChanged: Boolean = false,
    var tabletProposed: Boolean = false,
    // ---- F5 additions (all optional in JSON) ----
    /** Sum and count of the unweighted geo term of the top site over in-use (out-of-vehicle) fixes. */
    var tabletGeoSum: Double = 0.0,
    var tabletGeoN: Int = 0,
    /** In-use time with a recent zero-satellite snapshot (deep-indoor evidence). */
    var inUseZeroSatMs: Long = 0L,
    // ---- F6 additions (all optional in JSON) ----
    /** Tablet in use while the vehicle latch held and the device was stopped: status rule only. */
    var inUseLatchedStoppedMs: Long = 0L,
    /** Last instants possible-inside / tablet-use credit accrued (EngineStatus.lastInsideEvidenceMs). */
    var lastPossibleCreditMs: Long? = null,
    var lastTabletCreditMs: Long? = null,
    // ---- F8 addition (optional in JSON) ----
    /** Possible-inside time credited while an IN_VEHICLE only armed the latch: status floor only (R4 H2). */
    var possibleStatusOnlyMs: Long = 0L,
) {
    fun deepCopy(): VisitData = copy(
        insideIntervals = insideIntervals.toMutableList(),
        siteAccs = siteAccs.map { it.copy() }.toMutableList(),
        wifiCounts = LinkedHashMap(wifiCounts),
        tabletWifiCounts = LinkedHashMap(tabletWifiCounts),
    )
}

data class EngineState(
    var newestFixMs: Long? = null,
    var lastFix: LocationFix? = null,
    var lastSpeedMps: Float? = null,
    var nearestSiteDistM: Double? = null,
    var activity: Activity = Activity.UNKNOWN,
    var activityMs: Long? = null,
    var lastMockHealthMs: Long? = null,
    var lastGnss: GnssSnapshot? = null,
    val gnssBaseline: MutableList<GnssSnapshot> = mutableListOf(),
    val recentScans: MutableList<WifiScan> = mutableListOf(),
    /** siteId -> EMA-smoothed inside score. */
    val ema: LinkedHashMap<String, Double> = LinkedHashMap(),
    var smHighStartMs: Long? = null,
    var rawHighStartMs: Long? = null,
    var smLowStartMs: Long? = null,
    var rawLowStartMs: Long? = null,
    var stopRunStartMs: Long? = null,
    var lastScore: Double? = null,
    var lastTopSiteId: String? = null,
    var visit: VisitData? = null,
    /** Recent accepted fixes (<= 65 s, <= 6) for jitter-robust derived speed. Added in F1; optional in JSON. */
    val recentFixes: MutableList<LocationFix> = mutableListOf(),
    // ---- F3 additions (all optional in JSON) ----
    /** Vehicle latch (H1): score gated until ON_FOOT or a sustained displacement from the park anchor. */
    var vehicleLatched: Boolean = false,
    /** First fix at/below stopSpeedMps after the latch was set; null until the vehicle stops. */
    var parkAnchor: LatLon? = null,
    /** Consecutive conclusive fixes farther than the release distance from the park anchor. */
    var latchFarCount: Int = 0,
    /** Time of the first of those fixes. */
    var latchFirstFarMs: Long? = null,
    /** After a displacement release, INSIDE_ENTER is never backdated before this. */
    var insideFloorMs: Long? = null,
    /** Start of the current run with smoothed score >= possibleInsideScore (M1). */
    var possibleRunStartMs: Long? = null,
    /** Possible-inside credit of the current run not yet confirmed by possibleInsideRunS. */
    var possiblePendingMs: Long = 0L,
    // ---- F4 additions (all optional in JSON) ----
    /** Tablet screen on and unlocked (last DeviceUse). */
    var deviceInUse: Boolean = false,
    /** Accounting clock for tablet-use credit (time of the last processed input). */
    var deviceUseClockMs: Long? = null,
    /** When the latch was last released (ON_FOOT or displacement). */
    var latchReleasedAtMs: Long? = null,
    /** Anchor of a displacement release; while set (no ON_FOOT since) a return to it re-latches. */
    var releasedAnchor: LatLon? = null,
    var relatchCount: Int = 0,
    /** Consecutive fixes above the vehicle gate whose displacement matches the speed. */
    var fastFixCount: Int = 0,
    /** Visit open at the displacement release, and its credits then (restored on re-latch). */
    var releaseVisitId: String? = null,
    var possibleAtReleaseMs: Long = 0L,
    var tabletAtReleaseMs: Long = 0L,
    var roofAtReleaseMs: Long = 0L,
    // ---- F5 additions (all optional in JSON) ----
    /** The current release came from ON_FOOT (return-to-car re-latch needs relatchStayS). */
    var releasedByFoot: Boolean = false,
    /** First fix of the current run of good fixes back at the park anchor. */
    var returnStartMs: Long? = null,
    var tabletAtReturnMs: Long = 0L,
    var roofAtReturnMs: Long = 0L,
    var zeroSatAtReturnMs: Long = 0L,
    var zeroSatAtReleaseMs: Long = 0L,
    // ---- F6 additions (all optional in JSON) ----
    /** An IN_VEHICLE arrived while protected: the next fix above the vehicle gate latches (N2). */
    var vehicleArmed: Boolean = false,
    // ---- F7 additions (optional in JSON) ----
    /** Recent step-detector updates within latchReleaseStepsWindowS (a gate input, never inside evidence). */
    val stepWindow: MutableList<StepUpdate> = mutableListOf(),
    // ---- F8 additions (optional in JSON) ----
    /** When the current armed state began, and the position then (displacement test). */
    var armedAtMs: Long? = null,
    var armedPos: LatLon? = null,
    /** Latest ON_FOOT event time seen (eventTMs, else tMs): an IN_VEHICLE timed before it is stale. */
    var lastOnFootEventMs: Long? = null,
    // ---- F9 additions (optional in JSON) ----
    /** Event time of the input that set the current latch (an ON_FOOT timed before it is stale). */
    var latchSetAtMs: Long? = null,
    /** Walking episodes from the step detector (exit backdating to the walk to the car). */
    var stepsSeen: Boolean = false,
    var lastStepMs: Long? = null,
    var stepEpisodeStartMs: Long? = null,
    var stepEpisodeSteps: Int = 0,
    /** Start of the last step episode with at least latchReleaseSteps steps. */
    var lastWalkStartMs: Long? = null,
    /** The current release came from steps (no ON_FOOT activity since): new inside evidence needs corroboration. */
    var stepReleased: Boolean = false,
    var stepGeoSum: Double = 0.0,
    var stepGeoN: Int = 0,
    /** Top-4 C/N0 samples taken while latched and stopped at the current park anchor. */
    val parkedCn0: MutableList<Float> = mutableListOf(),
    /** Visit credits at the step release (a return to the car rolls back to them). */
    var tabletAtStepReleaseMs: Long = 0L,
    var roofAtStepReleaseMs: Long = 0L,
    var zeroSatAtStepReleaseMs: Long = 0L,
    // ---- F10 additions (optional in JSON) ----
    /** End (last step) of the episode that set lastWalkStartMs. */
    var lastWalkEndMs: Long? = null,
    /** Recent GNSS snapshots (about parkedReturnWindowS + 2 min) for the parked-level return test. */
    val recentGnss: MutableList<GnssSnapshot> = mutableListOf(),
    /** Walk during the open inside interval awaiting the parked-level return test (start, end = last step). */
    var returnWalkStartMs: Long? = null,
    var returnWalkEndMs: Long? = null,
    /** First time this visit showed the indoor drop (>= parkedDropDb below the parked level) while inside. */
    var indoorDropSeenMs: Long? = null,
    /** An interval was cut by the parked-level return: no INSIDE_ENTER until the indoor drop is back. */
    var parkedReturnBlocked: Boolean = false,
    /** Tablet in-use time since the last step release with C/N0 >= parkedDropDb below the parked level. */
    var stepDropMs: Long = 0L,
    // ---- F11 additions (optional in JSON) ----
    /** The current latch was set by a real drive (a fix above the vehicle gate): only then is parkedCn0 learned. */
    var latchByDrive: Boolean = false,
    /** Walking episodes (raw start, last step) during the open inside interval (H-B exit cap). */
    val intervalWalks: MutableList<Pair<Long, Long>> = mutableListOf(),
    /** Latest indoor evidence during the open interval: GNSS drop, zero satellites, or inside score with geometry. */
    var lastIndoorEvidenceMs: Long? = null,
    /** Latest good fix (accuracy <= 25 m) within max(15 m, accuracy) of the park anchor (M-1 vehicle-side signal). */
    var lastNearCarFixMs: Long? = null,
    // ---- F12 additions (optional in JSON) ----
    /**
     * A release proved the rep left the car (steps, ON_FOOT or displacement) and no latch by a fix above the vehicle
     * gate has happened since: an IN_VEHICLE from activity recognition alone only arms (never latches, also not at
     * the armed time-out), and stopped time at the site keeps crediting the status-only accumulator.
     */
    var leftCarNoDrive: Boolean = false,
    /** Fixes in the current parked-return window, and those conclusively at the car (outside every visit site). */
    var returnWinFixes: Int = 0,
    var returnWinCarFixes: Int = 0,
) {
    fun deepCopy(): EngineState = copy(
        intervalWalks = intervalWalks.toMutableList(),
        recentGnss = recentGnss.toMutableList(),
        parkedCn0 = parkedCn0.toMutableList(),
        stepWindow = stepWindow.toMutableList(),
        gnssBaseline = gnssBaseline.toMutableList(),
        recentScans = recentScans.toMutableList(),
        ema = LinkedHashMap(ema),
        visit = visit?.deepCopy(),
        recentFixes = recentFixes.toMutableList(),
    )
}
