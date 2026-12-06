package com.ec.visits.engine

import java.util.Locale

/**
 * F11 (additive): a flat, string-valued view of the gate state for the app's calibration recorder (logged after each
 * input). Not part of the contract; keys may grow. Missing values are "null". Reads the live state without copying.
 */
fun VisitEngine.debugSnapshot(): Map<String, String> {
    val st = stateForDebug()
    val v = st.visit
    fun d(x: Double?): String = if (x == null || x.isNaN()) "null" else String.format(Locale.ROOT, "%.2f", x)
    val g = st.lastGnss
    val top4 = when {
        g == null -> "null"
        g.usedSatellites == 0 && g.avgCn0DbHzTop4 <= 0f -> "0.00"
        else -> d(g.avgCn0DbHzTop4.toDouble())
    }
    return linkedMapOf(
        "latched" to st.vehicleLatched.toString(),
        "armed" to st.vehicleArmed.toString(),
        "step_released" to st.stepReleased.toString(),
        "park_anchor" to (st.parkAnchor != null).toString(),
        "latch_by_drive" to st.latchByDrive.toString(),
        "parked_cn0_level" to d(parkedLevelForDebug()),
        "parked_cn0_n" to st.parkedCn0.size.toString(),
        "top4_cn0" to top4,
        "gnss_sats" to (g?.usedSatellites?.toString() ?: "null"),
        "score" to d(st.lastScore),
        "inside_open" to (v?.insideStartMs != null).toString(),
        "possible_inside_ms" to (v?.possibleInsideMs?.toString() ?: "null"),
        "possible_status_only_ms" to (v?.possibleStatusOnlyMs?.toString() ?: "null"),
        "walk_episodes" to st.intervalWalks.size.toString(),
        "parked_return_blocked" to st.parkedReturnBlocked.toString(),
        "left_car_no_drive" to st.leftCarNoDrive.toString(),
        "visit_id" to (v?.visitId ?: "null"),
    )
}
