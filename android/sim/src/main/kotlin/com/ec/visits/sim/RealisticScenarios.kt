package com.ec.visits.sim

import com.ec.visits.engine.Activity
import com.ec.visits.engine.FootprintQuality
import java.util.Random
import kotlin.math.max

/**
 * REALISTIC-profile scenarios m-x. Every builder takes a [seed]; seed 0 reproduces the single-seed run
 * (trace seed = base + 1000 * seed, sensor seed = base + 7919 * seed).
 */
object RealisticScenarios {
    const val SMALL_AP = "3c:52:82:55:00:01"
    val KEYS = listOf(
        "m", "n", "o", "p", "q", "r", "s", "t", "u", "v", "w", "x", "y", "z", "aa", "ab", "ac", "ad", "ae",
        "af", "ag", "ah", "ai", "aj", "ak", "al", "am", "an", "ao", "ap", "aq", "ar",
    )

    /** F7 `--no-steps`: the same scenario on a tablet without a step detector. */
    fun withoutSteps(s: Scenario): Scenario = Scenario(
        s.key, s.title, s.expected, s.world, s.trace,
        s.opts.copy(profile = s.opts.profile.copy(stepsEnabled = false)), s.sensorSeed, s.markMs,
    )

    /**
     * F10 `--car-bursts <perMin>`: the same scenario with the parked/crawling-car step-burst rate overridden (0 = no
     * bursts). Applies to REALISTIC profiles only (am's own 1/3 per min included); FAVOURABLE is returned unchanged.
     * The burst draw still consumes the step RNG, so every other step/noise stream is identical across rates.
     */
    fun withCarBursts(s: Scenario, perMin: Double): Scenario {
        if (!s.opts.profile.realistic) return s
        return Scenario(
            s.key, s.title, s.expected, s.world, s.trace,
            s.opts.copy(profile = s.opts.profile.copy(carBurstPerMin = max(0.0, perMin))), s.sensorSeed, s.markMs,
        )
    }

    private val frame = Scenarios.frame
    private val START = Vec(-2200.0, -110.0)
    private val AWAY = Vec(2400.0, -110.0)
    private val ROAD_IN = Vec(-48.0, -110.0)
    private val ROAD_OUT = Vec(60.0, -110.0)

    // large store: 60 x 40 m, door mid south wall at the origin
    val storeM = Store("site_m", "M", Vec(0.0, 0.0), Vec(0.0, 20.0), 16.0, 9.0, Vec(12.0, -38.0))

    // small strip-mall unit: 8 m frontage x 15 m deep, neighbours W and E share its side walls
    fun smallStore(park: Vec = Vec(8.0, -30.0)) = Store("site_n", "N", Vec(0.0, 0.0), Vec(0.0, 8.0), 2.0, 4.0, park)

    fun largeStoreWorld(): World {
        val outline = rect(-30.0, 0.0, 30.0, 40.0)
        val site = makeSite(frame, "site_m", "Valley Grocery", Vec(0.0, 20.0), Vec(0.0, 0.0), outline, FootprintQuality.UNIT)
        val aps = listOf(AccessPoint("3c:52:82:77:00:01", Vec(0.0, 20.0), "M"))
        return World(frame, listOf(site), aps, buildings = mapOf("M" to outline), frontNormals = mapOf("M" to Vec(0.0, -1.0)))
    }

    /** Small unit; the store AP is seen through 3 dB storefront glass from the lot (12 dB through solid walls). */
    fun smallStoreWorld(withWifi: Boolean, canopy: Canopy? = null): World {
        val outline = rect(-4.0, 0.0, 4.0, 15.0)
        val site = makeSite(
            frame, "site_n", "Corner Smoke", Vec(0.0, 7.5), Vec(0.0, 0.0), outline, FootprintQuality.UNIT,
            wifi = if (withWifi) listOf(SMALL_AP) else emptyList(),
        )
        val buildings = mapOf("N" to outline, "W" to rect(-20.0, 0.0, -4.0, 15.0), "E" to rect(4.0, 0.0, 20.0, 15.0))
        val aps = listOf(
            AccessPoint(SMALL_AP, Vec(0.0, 10.0), "N", storefrontY = 0.0),
            AccessPoint("f4:f2:6d:00:00:0e", Vec(12.0, 8.0), "E", storefrontY = 0.0),
        )
        return World(
            frame, listOf(site), aps, buildings = buildings,
            canopies = listOfNotNull(canopy), frontNormals = mapOf("N" to Vec(0.0, -1.0)),
        )
    }

    private val REAL = RunOptions(profile = NoiseProfile.REALISTIC)

    private fun tseed(base: Long, seed: Long) = base + 1000L * seed
    private fun sseed(base: Long, seed: Long) = base + 7919L * seed

    private fun rbuilder(base: Long, seed: Long, start: Vec = START, startMs: Long = Scenarios.T0) =
        TraceBuilder(startMs, start, Random(tseed(base, seed))).also { it.walkSpeed = 1.5 }

    private fun visit(key: String, title: String, expected: String, world: World, store: Store, insideS: Int,
                      seed: Long, base: Long, opts: RunOptions = REAL, tabletS: Int = 0,
                      startMs: Long = Scenarios.T0): Scenario {
        val tb = rbuilder(base, seed, startMs = startMs)
        tb.arrive(store, ROAD_IN)
        tb.insideFor(store, insideS, tabletS = tabletS)
        tb.leave(store, ROAD_OUT, AWAY)
        return Scenario(key, title, expected, world, tb, opts, sseed(base + 900L, seed))
    }

    private fun parkedFor(key: String, title: String, expected: String, world: World, park: Vec,
                          seed: Long, base: Long): Scenario {
        val st = smallStore(park = park)
        val tb = rbuilder(base, seed)
        tb.arrive(st, ROAD_IN)
        tb.sitInCar(20 * 60 - 70) // engine off, tablet stays in the car
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario(key, title, expected, world, tb, REAL, sseed(base + 900L, seed))
    }

    fun m(seed: Long = 0L) = visit("m", "REAL large store 60x40, 35 min", "inside>0, CONFIRMED|UNVERIFIED",
        largeStoreWorld(), storeM, 35 * 60, seed, 113)

    fun n(seed: Long = 0L) = visit("n", "REAL small store 8x15, no Wi-Fi, 25 min", "not LOT_ONLY",
        smallStoreWorld(false), smallStore(), 25 * 60, seed, 114)

    fun o(seed: Long = 0L) = visit("o", "REAL small store 8x15, learned Wi-Fi", "inside>0",
        smallStoreWorld(true), smallStore(), 25 * 60, seed, 115)

    fun p(seed: Long = 0L) = parkedFor("p", "REAL loiter in car 15 m from front", "LOT_ONLY, 0 inside",
        smallStoreWorld(false), Vec(2.0, -15.0), seed, 116)

    fun q(seed: Long = 0L): Scenario {
        val st = smallStore()
        val tb = rbuilder(117, seed)
        tb.arrive(st, ROAD_IN)
        tb.walk(Vec(1.0, -4.0))
        tb.wander(20 * 60, Vec(1.0, -4.0), 1.5, 1.0, outdoor = true) // smoke break 3-5 m from the wall
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario("q", "REAL on foot 4 m outside door 20 min", "report; not CONFIRMED>5min",
            smallStoreWorld(false), tb, REAL, sseed(1017, seed))
    }

    fun r(seed: Long = 0L): Scenario {
        val tb = rbuilder(118, seed, Vec(-2200.0, -30.0))
        tb.drive(Vec(-5.0, -30.0), 12.0)
        tb.trafficStop(50) // red light 30 m from the storefront
        tb.drive(Vec(2400.0, -30.0), 12.0)
        tb.drive(Vec(-2200.0, -30.0), 12.0) // drive-by on the way back
        val opts = RunOptions(profile = NoiseProfile.REALISTIC.copy(outdoorNullSpeedShare = 1.0))
        return Scenario("r", "REAL drive-by + red light, null speed", "no inside", smallStoreWorld(false), tb, opts, sseed(1018, seed))
    }

    fun s(seed: Long = 0L) = parkedFor("s", "REAL car 6 m from glass, Wi-Fi learned", "LOT_ONLY, 0 inside",
        smallStoreWorld(true), Vec(0.0, -6.0), seed, 119)

    /** Curbside / drive-through queue 4 m in front of the storefront: stop-and-go 8 min, activity reads STILL. */
    fun t(seed: Long = 0L): Scenario {
        val tb = rbuilder(120, seed)
        tb.drive(Vec(30.0, -110.0), 12.0)
        tb.drive(Vec(30.0, -4.0), 4.0)
        var x = 30.0
        while (x > -18.0) { // 8 stops of 54 s, creeping one car length (6 m) at 2.5 m/s in between
            tb.hold(54, Activity.STILL, Env.VEHICLE)
            x -= 6.0
            tb.moveAs(Vec(x, -4.0), 2.5, Activity.STILL, Env.VEHICLE)
        }
        tb.hold(30, Activity.STILL, Env.VEHICLE)
        tb.drive(Vec(-30.0, -40.0), 6.0)
        tb.drive(Vec(-60.0, -110.0), 8.0)
        tb.drive(Vec(-2400.0, -110.0), 12.0)
        return Scenario("t", "REAL curbside queue 4 m from glass, 8 min", "0 inside, not CONFIRMED",
            smallStoreWorld(true), tb, REAL, sseed(1020, seed))
    }

    fun u(seed: Long = 0L) = parkedFor("u", "REAL car nose-in 2 m from glass, Wi-Fi", "0 inside; status reported",
        smallStoreWorld(true), Vec(0.0, -2.0), seed, 121)

    fun v(seed: Long = 0L) = parkedFor("v", "REAL car under canopy 10 m from door", "0 inside; status reported",
        smallStoreWorld(false, Canopy(rect(-12.0, -14.0, 12.0, -6.0), 9.0)), Vec(0.0, -10.0), seed, 122)

    /** Steel roof (no satellites indoors), indoor fixes biased 10 m outward, no Wi-Fi, walk missed by AR. */
    fun w(seed: Long = 0L): Scenario {
        val profile = NoiseProfile.REALISTIC.copy(noSatellitesIndoors = true, indoorBiasM = 10.0, missedWalk = true)
        return visit("w", "REAL steel roof, bias 10 m, missed walk", "not LOT_ONLY",
            smallStoreWorld(false), smallStore(), 25 * 60, seed, 123, RunOptions(profile = profile))
    }

    /** Real 30-min visit; 12 min in, the fused provider reports 150 m away with 600 m accuracy for 90 s. */
    fun x(seed: Long = 0L): Scenario {
        val base = visit("x", "REAL 30 min + 90 s bad fix 150 m/600 m", "1 visit, not LOT_ONLY",
            largeStoreWorld(), storeM, 30 * 60, seed, 124)
        val doorIn = base.trace.marks.first { it.kind == MarkKind.DOOR_IN }.tMs
        val bad = BadFix(doorIn + 12 * 60_000L, doorIn + 12 * 60_000L + 90_000L, Vec(110.0, -100.0), 600.0)
        return Scenario(base.key, base.title, base.expected, base.world, base.trace,
            base.opts.copy(badFixes = listOf(bad)), base.sensorSeed)
    }

    // ------------------------------------------------------------------ F4: tablet use, no cutoff

    /** First visit to the small store (no Wi-Fi learned): catalogue on the tablet inside for 10 min. */
    fun y(seed: Long = 0L) = visit("y", "REAL small store, 1st visit, tablet 10 min", "not LOT_ONLY + TABLET proposal",
        smallStoreWorld(false), smallStore(), 20 * 60, seed, 125, tabletS = 10 * 60)

    /** Second visit to the same store with the AP from y learned (no tablet use needed). */
    fun z(seed: Long = 0L) = visit("z", "REAL small store, 2nd visit, AP learned", "CONFIRMED, inside +-90 s",
        smallStoreWorld(true), smallStore(), 20 * 60, seed, 126)

    /** Rep stays in the car 6 m from the glass and uses the tablet 15 min; store AP learned and heard. */
    fun aa(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -6.0))
        val tb = rbuilder(127, seed)
        tb.arrive(st, ROAD_IN)
        tb.tabletInUse = true
        tb.sitInCar(15 * 60)
        tb.tabletInUse = false
        tb.sitInCar(3 * 60)
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario("aa", "REAL tablet in car 6 m from glass 15 min", "0 inside, no TABLET proposal",
            smallStoreWorld(true), tb, REAL, sseed(1027, seed))
    }

    /** Rep stands under the storefront walkway canopy (partial roof, 5 dB) outside the door with the tablet. */
    fun ab(seed: Long = 0L): Scenario {
        val st = smallStore()
        val tb = rbuilder(128, seed)
        tb.arrive(st, ROAD_IN)
        tb.walk(Vec(1.0, -2.0))
        tb.tabletInUse = true
        tb.wander(10 * 60, Vec(1.0, -2.0), 1.0, 0.8, outdoor = true)
        tb.tabletInUse = false
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario("ab", "REAL tablet under canopy outside door 10min", "report; no CONFIRMED>5min",
            smallStoreWorld(false, Canopy(rect(-12.0, -4.0, 12.0, 0.0), 5.0)), tb, REAL, sseed(1028, seed))
    }

    // 5-hour evening event: 100 x 80 m venue, door mid south wall
    val venue = Store("site_ac", "V", Vec(0.0, 0.0), Vec(0.0, 40.0), 30.0, 20.0, Vec(12.0, -38.0))

    fun venueWorld(): World {
        val outline = rect(-50.0, 0.0, 50.0, 80.0)
        val site = makeSite(frame, "site_ac", "Event Hall", Vec(0.0, 40.0), Vec(0.0, 0.0), outline, FootprintQuality.UNIT)
        return World(frame, listOf(site), listOf(AccessPoint("3c:52:82:99:00:01", Vec(0.0, 40.0), "V")),
            buildings = mapOf("V" to outline), frontNormals = mapOf("V" to Vec(0.0, -1.0)))
    }

    /** Arrive 18:25 local (door ~18:30), inside 5 h (to ~23:30), Phoenix time. */
    fun ac(seed: Long = 0L): Scenario {
        val startMs = java.time.ZonedDateTime.of(2026, 11, 20, 18, 25, 0, 0, java.time.ZoneId.of("America/Phoenix"))
            .toInstant().toEpochMilli()
        return visit("ac", "REAL 5 h evening event 18:30-23:30", "1 visit, inside +-3 min",
            venueWorld(), venue, 5 * 3600, seed, 129, startMs = startMs)
    }

    // ------------------------------------------------------------------ F5: return to the car

    /** Real visit: inside 10 min, back to the car ~2 min for the sample case, inside again 15 min. */
    fun ad(seed: Long = 0L): Scenario {
        val st = smallStore()
        val tb = rbuilder(130, seed)
        tb.arrive(st, ROAD_IN)
        tb.insideFor(st, 10 * 60)
        tb.walk(st.park)
        tb.hold(78, Activity.STILL, Env.OUTDOOR) // at the boot, getting the sample case
        tb.insideFor(st, 15 * 60)
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario("ad", "REAL fetch samples from car mid-visit", "1 visit, inside>0, not LOT_ONLY",
            smallStoreWorld(true), tb, REAL, sseed(1030, seed))
    }

    /** Steps out, walks round the car, sits back in with the tablet on 15 min, 6 m from the glass (AP learned). */
    fun ae(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -6.0))
        val tb = rbuilder(131, seed)
        tb.arrive(st, ROAD_IN)
        for (p in listOf(Vec(3.0, -6.0), Vec(3.0, -10.0), Vec(-3.0, -10.0), Vec(-3.0, -6.0), Vec(0.0, -6.0))) tb.walk(p)
        tb.tabletInUse = true
        tb.sitInCar(15 * 60)
        tb.tabletInUse = false
        tb.sitInCar(60)
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario("ae", "REAL step out, back in car, tablet 15 min", "0 inside, no TABLET proposal",
            smallStoreWorld(true), tb, REAL, sseed(1031, seed))
    }

    // ------------------------------------------------------------------ F6: parked at the door, late IN_VEHICLE

    private val MISSED_WALK = RunOptions(profile = NoiseProfile.REALISTIC.copy(missedWalk = true))

    /** Small store, car nose-in 3 m from the door, walk missed by AR, counter 8-12 m from the car; [tabletS] of use. */
    private fun nearDoorVisit(key: String, title: String, expected: String, tabletS: Int, seed: Long, base: Long): Scenario {
        val st = smallStore(park = Vec(0.0, -3.0))
        val tb = rbuilder(base, seed)
        tb.arrive(st, ROAD_IN)
        tb.insideFor(st, 25 * 60, tabletS = tabletS)
        tb.leave(st, ROAD_OUT, AWAY)
        return Scenario(key, title, expected, smallStoreWorld(false), tb, MISSED_WALK, sseed(base + 900L, seed))
    }

    fun af(seed: Long = 0L) = nearDoorVisit("af", "REAL car 3 m from door, missed walk, tablet",
        "never LOT_ONLY", 10 * 60, seed, 132)

    /** The residual worst case: same as af but the tablet is never opened. */
    fun ag(seed: Long = 0L) = nearDoorVisit("ag", "REAL car 3 m from door, missed walk, no tablet",
        "report LOT_ONLY count", 0, seed, 133)

    /** Real visit (store AP learned) with a late IN_VEHICLE transition delivered 40 s after walking in. */
    fun ah(seed: Long = 0L): Scenario {
        val base = visit("ah", "REAL late IN_VEHICLE 40 s after entering", "1 interval, not LOT_ONLY",
            smallStoreWorld(true), smallStore(), 20 * 60, seed, 134)
        val doorIn = base.trace.marks.first { it.kind == MarkKind.DOOR_IN }.tMs
        val late = com.ec.visits.engine.ActivityUpdate(doorIn + 40_000L, Activity.IN_VEHICLE)
        return Scenario(base.key, base.title, base.expected, base.world, base.trace,
            base.opts.copy(extraActivities = listOf(late)), base.sensorSeed)
    }

    /**
     * F7: rep sits in the car 6 m from the glass for 15 min handling the tablet repeatedly (a spurious 1-3 step
     * burst about once a minute); store AP learned and heard through the glass.
     */
    fun ai(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -6.0))
        val tb = rbuilder(135, seed)
        tb.arrive(st, ROAD_IN)
        tb.tabletInUse = true
        tb.sitInCar(15 * 60)
        tb.tabletInUse = false
        tb.sitInCar(60)
        tb.leave(st, ROAD_OUT, AWAY)
        val opts = RunOptions(profile = NoiseProfile.REALISTIC.copy(carHandlingPerMin = 1.0))
        return Scenario("ai", "REAL car 6 m from glass, handling tablet", "0 inside, no TABLET proposal",
            smallStoreWorld(true), tb, opts, sseed(1035, seed))
    }

    // ------------------------------------------------------------------ F8 (R4): armed-latch and step-burst paths

    const val STRIP_B_AP = "3c:52:82:66:00:01"

    /** Store B, 50 m east of store A (site_n) along the same strip, its own AP learned. */
    val storeB = Store("site_b", "B", Vec(50.0, 0.0), Vec(50.0, 8.0), 2.0, 4.0, Vec(50.0, -8.0))

    fun stripWorld(): World {
        val a = rect(-4.0, 0.0, 4.0, 15.0)
        val b = rect(46.0, 0.0, 54.0, 15.0)
        val siteA = makeSite(frame, "site_n", "Corner Smoke", Vec(0.0, 7.5), Vec(0.0, 0.0), a, FootprintQuality.UNIT)
        val siteB = makeSite(frame, "site_b", "Strip Vape B", Vec(50.0, 7.5), Vec(50.0, 0.0), b, FootprintQuality.UNIT,
            wifi = listOf(STRIP_B_AP))
        val buildings = mapOf(
            "N" to a, "B" to b, "M" to rect(4.0, 0.0, 46.0, 15.0),
            "W" to rect(-20.0, 0.0, -4.0, 15.0), "E" to rect(54.0, 0.0, 70.0, 15.0),
        )
        val aps = listOf(
            AccessPoint(SMALL_AP, Vec(0.0, 10.0), "N", storefrontY = 0.0),
            AccessPoint(STRIP_B_AP, Vec(50.0, 10.0), "B", storefrontY = 0.0),
        )
        return World(frame, listOf(siteA, siteB), aps, buildings = buildings,
            frontNormals = mapOf("N" to Vec(0.0, -1.0), "B" to Vec(0.0, -1.0)))
    }

    /**
     * aj: real visit to store A, back in the car; IN_VEHICLE arrives while still stopped (arms); re-parks 50 m along
     * the strip at 2.5 m/s (below the 3 m/s gate); sits at store B 15 min with the tablet on (B's AP learned).
     */
    fun aj(seed: Long = 0L): Scenario {
        val stA = smallStore(park = Vec(0.0, -8.0))
        val tb = rbuilder(136, seed)
        tb.arrive(stA, ROAD_IN)
        tb.insideFor(stA, 10 * 60)
        tb.walk(stA.park)
        tb.sitInCar(20)
        val armAt = tb.tMs // AR reports IN_VEHICLE while the car is still stopped
        tb.sitInCar(10)
        tb.mark(MarkKind.LEAVE, stA.siteId)
        val repark = tb.tMs
        tb.moveAs(storeB.park, 2.5, Activity.STILL, Env.VEHICLE)
        tb.tabletInUse = true
        tb.sitInCar(15 * 60)
        tb.tabletInUse = false
        tb.leave(storeB, ROAD_OUT, AWAY)
        val late = com.ec.visits.engine.ActivityUpdate(armAt, Activity.IN_VEHICLE, eventTMs = armAt)
        return Scenario("aj", "REAL re-park 50 m at <3 m/s, tablet at B", "0 inside at B, no proposal",
            stripWorld(), tb, REAL.copy(extraActivities = listOf(late)), sseed(1036, seed), mapOf("repark" to repark))
    }

    /** ak: walks out of a small store (AP learned) and sits in the car 6 m from the glass 15 min, 28-32 m accuracy. */
    fun ak(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -6.0))
        val tb = rbuilder(137, seed)
        tb.arrive(st, ROAD_IN)
        tb.insideFor(st, 15 * 60)
        tb.walk(st.park)
        tb.sitInCar(15 * 60)
        tb.leave(st, ROAD_OUT, AWAY)
        val opts = RunOptions(profile = NoiseProfile.REALISTIC.copy(outdoorAccLowM = 28.0, outdoorAccHighM = 32.0))
        return Scenario("ak", "REAL out of store, car at glass, 30 m acc", "inside overrun <= 180 s",
            smallStoreWorld(true), tb, opts, sseed(1037, seed))
    }

    /** al: ag plus the drive's IN_VEHICLE delivered ~30 s after the step release, carrying its true event time. */
    fun al(seed: Long = 0L): Scenario {
        val base = nearDoorVisit("al", "REAL ag + late IN_VEHICLE (event time)", "never LOT_ONLY", 0, seed, 138)
        val park = base.trace.marks.first { it.kind == MarkKind.PARK }.tMs
        val doorIn = base.trace.marks.first { it.kind == MarkKind.DOOR_IN }.tMs
        val late = com.ec.visits.engine.ActivityUpdate(doorIn + 35_000L, Activity.IN_VEHICLE, eventTMs = park - 10_000L)
        return Scenario(base.key, base.title, base.expected, base.world, base.trace,
            base.opts.copy(extraActivities = listOf(late)), base.sensorSeed)
    }

    /** am: parked 6 m from the glass 20 min, AP learned, a 10-20 step burst every ~3 minutes. */
    fun am(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -6.0))
        val tb = rbuilder(139, seed)
        tb.arrive(st, ROAD_IN)
        tb.sitInCar(20 * 60 - 70)
        tb.leave(st, ROAD_OUT, AWAY)
        val opts = RunOptions(profile = NoiseProfile.REALISTIC.copy(carBurstPerMin = 1.0 / 3.0))
        return Scenario("am", "REAL car at glass, step bursts every ~3 min", "0 inside; status printed",
            smallStoreWorld(true), tb, opts, sseed(1039, seed))
    }

    /**
     * an: real visit (AP learned); a false IN_VEHICLE (event time = now) while the rep stands at the counter,
     * no steps for 3 min, then the visit continues 15 min. Prints the inside-time shortfall (the cost of F8 item 2).
     */
    fun an(seed: Long = 0L): Scenario {
        val st = smallStore()
        val tb = rbuilder(140, seed)
        tb.arrive(st, ROAD_IN)
        tb.walk(st.door)
        tb.enter(st.buildingKey, st.siteId)
        tb.walk(st.door + (st.inner - st.door).norm() * 10.0)
        tb.wander(8 * 60, st.inner, st.halfX, st.halfY)
        val falseAt = tb.tMs
        tb.hold(180, Activity.STILL, Env.INDOOR) // at the counter, no steps
        tb.wander(15 * 60, st.inner, st.halfX, st.halfY)
        tb.walk(st.door)
        tb.exit(st.siteId)
        tb.leave(st, ROAD_OUT, AWAY)
        val stray = com.ec.visits.engine.ActivityUpdate(falseAt, Activity.IN_VEHICLE, eventTMs = falseAt)
        return Scenario("an", "REAL false IN_VEHICLE at the counter", "not LOT_ONLY; shortfall printed",
            smallStoreWorld(true), tb, REAL.copy(extraActivities = listOf(stray)), sseed(1040, seed))
    }

    // ------------------------------------------------------------------ F11 (R5): ao, ap, aq, ar

    /**
     * ao (R5 H-A): ag-type visit (small store, no learned AP, no tablet, walk missed by AR, released by steps); an
     * IN_VEHICLE whose event time is ~2 min after the step release arrives while the rep stands at the counter;
     * the rep then shuffles (fewer than 10 steps per 30 s) for 15 min, walks out and leaves. Never LOT_ONLY.
     */
    fun ao(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -3.0))
        val tb = rbuilder(141, seed)
        tb.arrive(st, ROAD_IN)
        val walkStart = tb.tMs // the step release follows within ~5-10 s
        tb.walk(st.door)
        tb.enter(st.buildingKey, st.siteId)
        tb.walk(st.door + (st.inner - st.door).norm() * 6.0)
        val counter = tb.pos
        tb.hold(100, Activity.STILL, Env.INDOOR)
        val shuffleEnd = tb.tMs + 15 * 60_000L
        var k = 0
        while (tb.tMs < shuffleEnd) { // ~2 s of shuffling (3-4 detected steps) every 30 s
            tb.moveAs(counter + Vec(if (k % 2 == 0) 1.0 else 0.0, 0.0), 0.5, Activity.ON_FOOT, Env.INDOOR)
            tb.hold(28, Activity.STILL, Env.INDOOR)
            k++
        }
        tb.walk(st.door)
        tb.exit(st.siteId)
        tb.leave(st, ROAD_OUT, AWAY)
        val ev = walkStart + 10_000L + 120_000L
        val inVehicle = com.ec.visits.engine.ActivityUpdate(ev + 5_000L, Activity.IN_VEHICLE, eventTMs = ev)
        return Scenario("ao", "REAL ag + IN_VEHICLE 2 min after release", "never LOT_ONLY",
            smallStoreWorld(false), tb, MISSED_WALK.copy(extraActivities = listOf(inVehicle)), sseed(1041, seed))
    }

    /**
     * ap (R5 M-1): real visit (AP learned); the indoor drop is seen at the back of the store; the rep then stands
     * 3 min at a glass-front counter whose C/N0 reads the in-car parked level (zone drop 2 dB: 38 dB-Hz, parked 38),
     * then continues 10 min. The inside time must not be cut (shortfall <= 120 s).
     */
    fun ap(seed: Long = 0L): Scenario {
        val st = smallStore()
        val tb = rbuilder(142, seed)
        tb.arrive(st, ROAD_IN)
        tb.walk(st.door)
        tb.enter(st.buildingKey, st.siteId)
        tb.walk(Vec(0.0, 12.0))
        tb.wander(5 * 60, Vec(0.0, 11.5), 2.0, 1.5) // back of the store: the indoor drop
        tb.walk(Vec(0.0, 1.0)) // glass-front counter
        tb.hold(180, Activity.STILL, Env.INDOOR)
        tb.wander(10 * 60, st.inner, st.halfX, st.halfY)
        tb.walk(st.door + (st.inner - st.door).norm() * 1.0)
        tb.walk(st.door)
        tb.exit(st.siteId)
        tb.leave(st, ROAD_OUT, AWAY)
        val glassFront = Canopy(rect(-4.0, 0.0, 4.0, 2.0), dropDb = 2.0)
        return Scenario("ap", "REAL glass-front counter at parked C/N0", "not cut; shortfall <= 120 s",
            smallStoreWorld(true), tb, REAL.copy(indoorCn0Zones = listOf(glassFront)), sseed(1042, seed))
    }

    /**
     * aq (R5 H-B): rep browses with a few steps every 20 s for 20 min (one merged step episode), walks out to the
     * car 6 m from the glass and drives off at once. CONFIRMED, shortfall <= 120 s.
     */
    fun aq(seed: Long = 0L): Scenario {
        val st = smallStore(park = Vec(0.0, -6.0))
        val tb = rbuilder(143, seed)
        tb.arrive(st, ROAD_IN)
        tb.walk(st.door)
        tb.enter(st.buildingKey, st.siteId)
        tb.walk(st.inner)
        val end = tb.tMs + 20 * 60_000L
        var k = 0
        while (tb.tMs < end) { // ~2.5 s at 0.6 m/s (about 4 detected steps), then 17-18 s still: every 20 s
            val target = st.inner + Vec(if (k % 2 == 0) 1.5 else -1.5, if (k % 4 < 2) 1.0 else -1.0)
            tb.moveAs(target, 0.6, Activity.ON_FOOT, Env.INDOOR)
            tb.hold(17, Activity.STILL, Env.INDOOR)
            k++
        }
        tb.walk(st.door + (st.inner - st.door).norm() * 1.0)
        tb.walk(st.door)
        tb.exit(st.siteId)
        tb.leave(st, ROAD_OUT, AWAY, sitS = 0)
        return Scenario("aq", "REAL browsing steps every 20 s, drive at once", "CONFIRMED; shortfall <= 120 s",
            smallStoreWorld(true), tb, REAL, sseed(1043, seed))
    }

    /** ar (R5 LOW): ah with the late IN_VEHICLE carrying an event time after the step release (the app's input). */
    fun ar(seed: Long = 0L): Scenario {
        val base = visit("ar", "REAL ah + IN_VEHICLE event time after release", "1 interval, not LOT_ONLY",
            smallStoreWorld(true), smallStore(), 20 * 60, seed, 144)
        val doorIn = base.trace.marks.first { it.kind == MarkKind.DOOR_IN }.tMs
        val late = com.ec.visits.engine.ActivityUpdate(doorIn + 40_000L, Activity.IN_VEHICLE, eventTMs = doorIn + 35_000L)
        return Scenario(base.key, base.title, base.expected, base.world, base.trace,
            base.opts.copy(extraActivities = listOf(late)), base.sensorSeed)
    }

    fun byKey(key: String, seed: Long = 0L): Scenario = when (key) {
        "ao" -> ao(seed)
        "ap" -> ap(seed)
        "aq" -> aq(seed)
        "ar" -> ar(seed)
        "aj" -> aj(seed)
        "ak" -> ak(seed)
        "al" -> al(seed)
        "am" -> am(seed)
        "an" -> an(seed)
        "ai" -> ai(seed)
        "af" -> af(seed)
        "ag" -> ag(seed)
        "ah" -> ah(seed)
        "ad" -> ad(seed)
        "ae" -> ae(seed)
        "y" -> y(seed)
        "z" -> z(seed)
        "aa" -> aa(seed)
        "ab" -> ab(seed)
        "ac" -> ac(seed)
        "m" -> m(seed)
        "n" -> n(seed)
        "o" -> o(seed)
        "p" -> p(seed)
        "q" -> q(seed)
        "r" -> r(seed)
        "s" -> s(seed)
        "t" -> t(seed)
        "u" -> u(seed)
        "v" -> v(seed)
        "w" -> w(seed)
        "x" -> x(seed)
        else -> throw IllegalArgumentException("unknown realistic scenario '$key'")
    }

    fun all(seed: Long = 0L): List<Scenario> = KEYS.map { byKey(it, seed) }
}
