package com.ec.visits.sim

/**
 * Sensor noise model selector.
 *
 * FAVOURABLE (scenarios a-l): speed always supplied, walking reported below the stop speed, indoor C/N0
 * ~22 dB-Hz (drop always > 8 dB), indoor error = 5 m drift + accuracy/5 white, GNSS snapshots in every mode,
 * activity lag 20-40 s. Kept bit-for-bit as before so a-l do not move.
 *
 * REALISTIC (scenarios m-x): indoor/outdoor error is a correlated drift whose per-axis sd is accuracy/1.5
 * (68 % radius ~= reported accuracy) plus accuracy/10 white; speedMps null on [indoorNullSpeedShare] of
 * indoor fixes (default all) and [outdoorNullSpeedShare] outdoors; indoor C/N0 drop = 4 dB + 0.9 dB per metre
 * of depth inside the building, 0-3 dB outdoors within 7.5 m of a wall, [parkedCarCn0OffsetDb] extra while
 * sitting in a parked car, canopy drops from the world; GNSS snapshots only while the engine is in
 * NEAR/INSIDE; walking reported up to 1.9 m/s; activity lag 20-60 s.
 *
 * F3 options (REALISTIC only):
 * - [indoorBiasM]: lasting position bias indoors, along the building's outward front normal (not zero-mean).
 * - [noSatellitesIndoors]: indoors the app tracks nothing and sends GnssSnapshot(used = 0, cn0 = 0).
 * - [parkedCarCn0OffsetDb]: C/N0 lower in a parked car (engine off, tablet low in the cabin) than the baseline.
 * - [missedWalk]: activity recognition never reports ON_FOOT (walks read as STILL).
 */
data class NoiseProfile(
    val name: String,
    val realistic: Boolean,
    val indoorNullSpeedShare: Double,
    val outdoorNullSpeedShare: Double,
    val activityLagMinS: Int,
    val activityLagMaxS: Int,
    val walkSpeedMaxMps: Double,
    val gnssNearOnly: Boolean,
    val indoorBiasM: Double = 0.0,
    val noSatellitesIndoors: Boolean = false,
    val parkedCarCn0OffsetDb: Double = 0.0,
    val missedWalk: Boolean = false,
    /**
     * F7: hardware step detector events (REALISTIC only): walking ~1.8 steps/s with 15 % missed; none while
     * driving; while parked in the car, occasional 1-3 spurious steps when the tablet is handled, at most once
     * a minute, at [carHandlingPerMin] events per minute on average.
     */
    val stepsEnabled: Boolean = false,
    val carHandlingPerMin: Double = 0.3,
    /**
     * F8 (R4 M3): bursts of 10-20 detected steps within 10-25 s in the car, while parked (handling, a passenger)
     * or crawling at 1.5-3 m/s (speed bumps), at this many bursts per minute (default one per 5 minutes).
     */
    val carBurstPerMin: Double = 0.2,
    /** F8: outdoor/in-car reported accuracy range (default 5-10 m; 25-40 m beside a wall or under a canopy). */
    val outdoorAccLowM: Double = 5.0,
    val outdoorAccHighM: Double = 10.0,
) {
    companion object {
        val FAVOURABLE = NoiseProfile("favourable", false, 0.0, 0.0, 20, 40, 1.45, false)
        val REALISTIC = NoiseProfile(
            "realistic", true, 1.0, 0.0, 20, 60, 1.9, true, parkedCarCn0OffsetDb = 2.0, stepsEnabled = true,
        )

        fun byName(name: String): NoiseProfile = when (name.lowercase()) {
            "favourable", "favorable" -> FAVOURABLE
            "realistic" -> REALISTIC
            else -> throw IllegalArgumentException("unknown profile '$name' (favourable|realistic)")
        }
    }
}
