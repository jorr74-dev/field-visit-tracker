package com.ec.visits.engine

// Public engine types. Mirrors docs/CONTRACT.md sections 1 and 2 (camelCase).

data class LatLon(val lat: Double, val lon: Double)

enum class FootprintQuality { UNIT, BUILDING, NONE }

/** Contract section 1 fields the engine needs. Wi-Fi BSSIDs are compared lowercase. */
data class Site(
    val siteId: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val entrance: LatLon? = null,
    val footprint: List<LatLon>? = null,
    val footprintQuality: FootprintQuality = FootprintQuality.NONE,
    val lotRadiusM: Double = 120.0,
    val insideRadiusM: Double = 25.0,
    val wifi: List<String> = emptyList(),
    val active: Boolean = true,
) {
    /** Anchor = entrance if set, else footprint centroid if footprint set, else lat/lon. */
    fun anchor(): LatLon {
        entrance?.let { return it }
        val ring = Geo.usableRing(footprint) // footprints under 10 m2 count as no footprint
        if (ring != null) return Geo.centroid(ring)
        return LatLon(lat, lon)
    }
}

// ---- inputs (contract section 2) ----

data class LocationFix(
    val tMs: Long, val lat: Double, val lon: Double, val accuracyM: Float,
    val speedMps: Float?, val isMock: Boolean = false,
)

/** WALKING/RUNNING map to ON_FOOT, ON_BICYCLE to UNKNOWN. */
enum class Activity { IN_VEHICLE, ON_FOOT, STILL, UNKNOWN }

data class ActivityUpdate(
    val tMs: Long,
    val activity: Activity,
    /**
     * F8 (additive): the true time of the activity transition when it is delivered late; [tMs] stays the
     * (clamped) delivery stamp. An IN_VEHICLE whose event time precedes the latest latch release or a later-timed
     * ON_FOOT is stale and ignored. Null: behave as before F8.
     */
    val eventTMs: Long? = null,
)
data class WifiObservation(val bssid: String, val rssiDbm: Int)
data class WifiScan(val tMs: Long, val aps: List<WifiObservation>)
data class GnssSnapshot(val tMs: Long, val usedSatellites: Int, val avgCn0DbHzTop4: Float)

/** Defaults per contract section 2. Seconds are whole seconds. */
data class EngineConfig(
    val nearRadiusM: Double = 400.0,
    val stopSpeedMps: Double = 1.5,
    val lotArriveDwellS: Int = 30,
    val insideEnterScore: Double = 0.70,
    val insideExitScore: Double = 0.30,
    val insideEnterDwellS: Int = 45,
    val insideExitDwellS: Int = 60,
    val scoreEmaAlpha: Double = 0.35,
    val lotDepartGraceS: Int = 90,
    val gapTimeoutS: Int = 300,
    val gapCloseVisitS: Int = 2700,
    val ambiguousMarginScore: Double = 0.15,
    val cn0DropDb: Double = 8.0,
    val wifiStrongDbm: Int = -70,
    val wifiLearnMinDbm: Int = -65,
    val wifiLearnMinScans: Int = 3,
    val wifiLearnMinInsideS: Int = 300,
    val trackSampleMinIntervalS: Int = 15,
    /** Contract v2: smoothed score at/above this (not gate-forced) counts as possibly inside. */
    val possibleInsideScore: Double = 0.45,
    /** Contract v2: possibly-inside time at/above this makes a no-inside stop UNVERIFIED instead of LOT_ONLY. */
    val possibleInsideMinS: Int = 300,
    /** F3 (M1): possible-inside credit only after a continuous run of at least this long. */
    val possibleInsideRunS: Int = 60,
    /** F3 (H1): consecutive fixes away from the park anchor that release the vehicle latch. */
    val latchReleaseFixes: Int = 3,
    /** F3 (H1): minimum release distance from the park anchor (also >= 1.5 x the fix's accuracy). */
    val latchReleaseMinM: Double = 15.0,
    /** F4: the qualifying far fixes must span at least this long before a displacement release. */
    val latchReleaseHoldS: Int = 30,
    /** F4: consecutive conclusive fixes back within latchReleaseMinM of the anchor that re-latch. */
    val latchRelatchFixes: Int = 3,
    /** F4: tablet in use out of the vehicle for at least this long: never LOT_ONLY; Wi-Fi seeding. */
    val tabletUseMinS: Int = 120,
    /** F5: a GNSS snapshot enters the driving baseline only when the last fix's speed is above this. */
    val gnssBaselineMinSpeedMps: Double = 3.0,
    /** F5/F6: tablet-use seeding always needs mean geo >= this over the in-use fixes (plus roof evidence). */
    val seedMinGeo: Double = 0.2,
    /** F5: after an ON_FOOT release, a return to the car must last this long before re-latching. */
    val relatchStayS: Int = 60,
    /** F7: at least this many detected steps within latchReleaseStepsWindowS count as an ON_FOOT release. */
    val latchReleaseSteps: Int = 10,
    val latchReleaseStepsWindowS: Int = 30,
    /** F8 (R4 H1): an armed IN_VEHICLE becomes a full latch after this long without ON_FOOT or a step release. */
    val armedLatchAfterS: Int = 120,
    /**
     * F9: after a step release, indoor GNSS evidence = top-4 C/N0 at least this far below the level measured while
     * latched and stopped at the current park anchor (or a zero-satellite snapshot).
     */
    val parkedDropDb: Double = 3.0,
    /**
     * F10: "back at the parked GNSS level" after a walk during an open inside interval: the median top-4 C/N0 over
     * this many seconds after the walk ends is at least (parked level - parkedReturnDb). Together with an indoor drop
     * (>= parkedDropDb below the parked level) seen before the walk, the interval ends at the walk's start.
     */
    val parkedReturnWindowS: Int = 90,
    val parkedReturnDb: Double = 1.5,
)

/** F7: hardware step detector; [steps] counted since the previous update. */
data class StepUpdate(val tMs: Long, val steps: Int)

/** F4: the tablet's screen is on and unlocked ([inUse] = true) or turned off / locked (false). */
data class DeviceUse(val tMs: Long, val inUse: Boolean)

/** F4: why a Wi-Fi proposal was made. */
enum class WifiProposalSource { CONFIRMED_VISIT, TABLET_IN_USE }

enum class SamplingMode { FAR, NEAR, INSIDE }

/** Per-stop state machine states (architecture doc). */
enum class TrackerState { IDLE, NEAR, ON_LOT, INSIDE }

/** For the rep UI. [visitId] is an addition to the contract's field list. */
data class EngineStatus(
    val state: TrackerState,
    val siteId: String?,
    val insideSinceMs: Long?,
    val score: Float?,
    val visitId: String?,
    /**
     * F6 (additive): latest instant of inside evidence for the open visit: end of the most recent inside interval
     * (or now while one is open), the last possible-inside credit, the last tablet-use credit. Null when the open
     * visit has none (or no visit is open). The app uses it to decide whether to keep tracking past the window.
     */
    val lastInsideEvidenceMs: Long? = null,
)

// ---- outputs ----

enum class TransitionKind { LOT_ARRIVE, INSIDE_ENTER, INSIDE_EXIT, LOT_DEPART, GAP_START, GAP_END }
enum class HealthKind { MOCK_LOCATION }
enum class VisitStatus { CONFIRMED, LOT_ONLY, UNVERIFIED, TRACKING_GAP }

data class Candidate(val siteId: String, val score: Float, val distanceM: Float)

data class VisitSummary(
    val visitId: String,
    val siteId: String,
    val lotArriveMs: Long,
    val lotDepartMs: Long,
    val insideIntervals: List<Pair<Long, Long>>,
    val insideSeconds: Long,
    val lotSeconds: Long,
    val status: VisitStatus,
    val confidence: Float,
    val signalsUsed: List<String>,
    val ambiguous: Boolean,
    val candidates: List<Candidate>,
    val gapSeconds: Long,
)

sealed class EngineEvent {
    data class Transition(
        val kind: TransitionKind, val visitId: String, val siteId: String,
        val tMs: Long,          // effective (backdated) time
        val detectedAtMs: Long, // when the engine decided
        val score: Float?, val candidates: List<Candidate>,
    ) : EngineEvent()

    data class VisitClosed(val summary: VisitSummary) : EngineEvent()

    data class TrackSample(
        val visitId: String, val siteId: String, val fix: LocationFix,
        val score: Float, val state: String,
    ) : EngineEvent()

    /** [tMs] is an addition to the contract: the wire format needs a t_ms for every event. */
    data class WifiProposal(
        val siteId: String, val visitId: String, val bssids: List<String>, val tMs: Long,
        /** F4: additive; CONFIRMED_VISIT for the original learning path. */
        val source: WifiProposalSource = WifiProposalSource.CONFIRMED_VISIT,
    ) : EngineEvent()

    data class Health(val kind: HealthKind, val tMs: Long, val detail: String?) : EngineEvent()
}
