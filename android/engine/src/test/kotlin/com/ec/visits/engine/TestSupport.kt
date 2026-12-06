package com.ec.visits.engine

val BASE = LatLon(33.58, -111.88)

/** Point [east] / [north] metres from [base]. */
fun off(east: Double, north: Double, base: LatLon = BASE): LatLon =
    Geo.LocalProjection(base.lat, base.lon).toLatLon(east, north)

fun testSite(
    id: String,
    at: LatLon = BASE,
    footprint: List<LatLon>? = null,
    wifi: List<String> = emptyList(),
    entrance: LatLon? = null,
    lotRadiusM: Double = 120.0,
    insideRadiusM: Double = 25.0,
): Site = Site(
    siteId = id, name = id, lat = at.lat, lon = at.lon, entrance = entrance, footprint = footprint,
    footprintQuality = if (footprint == null) FootprintQuality.NONE else FootprintQuality.UNIT,
    lotRadiusM = lotRadiusM, insideRadiusM = insideRadiusM, wifi = wifi, active = true,
)

fun idSeq(prefix: String = "visit"): () -> String {
    var n = 0
    return { "$prefix-${n++}" }
}

/** Feeds inputs with times in whole seconds and records every emitted event. */
class Feeder(val engine: VisitEngine) {
    val events = ArrayList<EngineEvent>()

    fun fix(tS: Int, p: LatLon, acc: Float = 4f, speed: Float? = 0f, mock: Boolean = false): List<EngineEvent> =
        engine.onLocation(LocationFix(tS * 1000L, p.lat, p.lon, acc, speed, mock)).also { events.addAll(it) }

    fun act(tS: Int, a: Activity): List<EngineEvent> =
        engine.onActivity(ActivityUpdate(tS * 1000L, a)).also { events.addAll(it) }

    fun gnss(tS: Int, cn0: Float, sats: Int = 10): List<EngineEvent> =
        engine.onGnss(GnssSnapshot(tS * 1000L, sats, cn0)).also { events.addAll(it) }

    fun wifi(tS: Int, vararg aps: Pair<String, Int>): List<EngineEvent> =
        engine.onWifi(WifiScan(tS * 1000L, aps.map { WifiObservation(it.first, it.second) })).also { events.addAll(it) }

    fun tick(tS: Int): List<EngineEvent> = engine.onTick(tS * 1000L).also { events.addAll(it) }

    fun use(tS: Int, inUse: Boolean): List<EngineEvent> =
        engine.onDeviceUse(DeviceUse(tS * 1000L, inUse)).also { events.addAll(it) }

    fun transitions(kind: TransitionKind): List<EngineEvent.Transition> =
        events.filterIsInstance<EngineEvent.Transition>().filter { it.kind == kind }

    fun closed(): List<VisitSummary> = events.filterIsInstance<EngineEvent.VisitClosed>().map { it.summary }

    fun score(): Double? = engine.currentStatus().score?.toDouble()
}

val PARK: LatLon get() = off(0.0, -60.0)

/**
 * Driving at 12 m/s 500+ m south of the test sites with a GNSS snapshot at each fix. Since F5 a snapshot only
 * enters the C/N0 baseline when the last fix is faster than gnssBaselineMinSpeedMps (default 3 m/s), so
 * IN_VEHICLE alone no longer builds one.
 */
fun driveWithBaseline(f: Feeder, fromS: Int, toS: Int, stepS: Int = 5, cn0: Float = 40f) {
    for (t in fromS..toS step stepS) {
        f.fix(t, off(0.0, -1100.0 + 12.0 * t), acc = 5f, speed = 12f)
        f.gnss(t, cn0)
    }
}

/** Drive baseline, park 60 m out (LOT_ARRIVE detected 90 s), then inside at the anchor 125..[untilS] s. */
fun driveParkAndGoInside(f: Feeder, untilS: Int) {
    f.act(0, Activity.IN_VEHICLE)
    driveWithBaseline(f, 0, 50)
    f.act(55, Activity.STILL)
    for (t in 60..120 step 5) {
        f.gnss(t, 40f)
        f.fix(t, PARK)
    }
    f.act(122, Activity.ON_FOOT) // rep gets out and walks in (releases the F3 vehicle latch)
    for (t in 125..untilS step 5) {
        f.gnss(t, 25f)
        f.fix(t, BASE)
    }
}

/**
 * Scripted visit to a no-footprint site at BASE (inside radius 25 m):
 * drive baseline, park 60 m out (LOT_ARRIVE at 90 s, backdated to 60 s), inside at the anchor from 125 s
 * (INSIDE_ENTER detected at 180 s, backdated to 125 s), 45 m out with indoor C/N0 (score 0.3077, between
 * thresholds) 305..480 s, outdoor from 485 s (INSIDE_EXIT detected at 545 s, backdated to 485 s), drive off at 605 s.
 */
fun standardVisitScript(): List<(Feeder) -> Unit> {
    val steps = ArrayList<(Feeder) -> Unit>()
    steps.add { it.act(0, Activity.IN_VEHICLE) }
    for (t in 0..50 step 5) {
        steps.add { f -> f.fix(t, off(0.0, -1100.0 + 12.0 * t), acc = 5f, speed = 12f) } // F5: baseline needs speed
        steps.add { f -> f.gnss(t, 40f) }
    }
    steps.add { it.act(55, Activity.STILL) }
    for (t in 60..120 step 5) {
        steps.add { f -> f.gnss(t, 40f) }
        steps.add { f -> f.fix(t, PARK) }
    }
    steps.add { it.act(122, Activity.ON_FOOT) } // rep gets out and walks in (releases the F3 vehicle latch)
    for (t in 125..300 step 5) {
        steps.add { f -> f.gnss(t, 25f) }
        steps.add { f -> f.fix(t, BASE) }
    }
    for (t in 305..480 step 5) {
        steps.add { f -> f.gnss(t, 25f) }
        steps.add { f -> f.fix(t, off(0.0, 45.0)) }
    }
    for (t in 485..600 step 5) {
        steps.add { f -> f.gnss(t, 40f) }
        steps.add { f -> f.fix(t, off(0.0, 45.0)) }
    }
    steps.add { it.act(605, Activity.IN_VEHICLE) }
    for (t in 605..800 step 5) {
        steps.add { f -> f.gnss(t, 40f) }
        steps.add { f -> f.fix(t, off(0.0, 45.0 + (t - 605) * 10.0), speed = 10f) }
    }
    return steps
}
