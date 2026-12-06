package com.ec.visits.sim

import com.ec.visits.engine.TransitionKind
import com.ec.visits.engine.VisitStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Scenarios m-x under the REALISTIC noise profile (seed 0) with default EngineConfig.
 * Assertions are the requirements from fix batches F1-F3, not tuned to the current engine: a failure here is a
 * detection finding to report, not something to adjust the simulator for.
 */
class RealisticScenarioTest {
    private fun run(key: String): ScenarioResult = Scenarios.run(Scenarios.byKey(key)).also {
        println("[${it.scenario.key}] ${it.actualLabel()} inside_s=${it.engineInsideS} truth_s=${it.truthInsideS} " +
            "start_err=${it.insideStartErrS()} end_err=${it.insideEndErrS()}")
    }

    private fun describe(r: ScenarioResult) =
        "actual=${r.actualLabel()} inside_s=${r.engineInsideS} truth_s=${r.truthInsideS} visits=${r.visits}"

    private val detected = setOf(VisitStatus.CONFIRMED, VisitStatus.UNVERIFIED)

    private fun assertNeverLotOnly(r: ScenarioResult) {
        assertTrue(r.visits.isNotEmpty(), "no visit at all: ${describe(r)}")
        assertTrue(r.visits.none { it.status == VisitStatus.LOT_ONLY }, "real visit reported LOT_ONLY: ${describe(r)}")
    }

    @Test
    fun m_largeStoreIsDetected() {
        val r = run("m")
        assertTrue(r.engineInsideS > 0, "missed visit: ${describe(r)}")
        assertTrue(r.visits.isNotEmpty() && r.visits.all { it.status in detected }, describe(r))
    }

    @Test
    fun n_smallStoreWithoutWifiIsNeverLotOnly() = assertNeverLotOnly(run("n"))

    @Test
    fun o_smallStoreWithWifiIsDetected() {
        val r = run("o")
        assertTrue(r.engineInsideS > 0, "missed visit: ${describe(r)}")
    }

    @Test
    fun p_carLoiterNextToStorefrontIsLotOnly() {
        val r = run("p")
        val v = r.visits.single()
        assertEquals(VisitStatus.LOT_ONLY, v.status, describe(r))
        assertEquals(0L, v.insideSeconds, describe(r))
        assertTrue(r.transitions.none { it.kind == TransitionKind.INSIDE_ENTER }, describe(r))
    }

    @Test
    fun q_smokeBreakOutsideDoorIsNotAConfirmedVisit() {
        val r = run("q")
        // site has no Wi-Fi fingerprint and a facade only blocks 0-3 dB, so nothing can legitimately support it
        assertFalse(r.visits.any { it.status == VisitStatus.CONFIRMED && it.insideSeconds > 300 }, describe(r))
    }

    @Test
    fun r_driveByAndRedLightWithNullSpeedsHaveNoInsideTime() {
        val r = run("r")
        assertEquals(0L, r.engineInsideS, describe(r))
        assertTrue(r.transitions.none { it.kind == TransitionKind.INSIDE_ENTER }, describe(r))
    }

    @Test
    fun s_carSixMetresFromGlassWithLearnedWifiIsLotOnly() {
        val r = run("s")
        assertEquals(0L, r.engineInsideS, describe(r))
        val v = r.visits.single()
        assertEquals(VisitStatus.LOT_ONLY, v.status, describe(r))
    }

    @Test
    fun t_curbsideQueueIsNeverInside() {
        val r = run("t")
        assertEquals(0L, r.engineInsideS, describe(r))
        assertTrue(r.visits.none { it.status == VisitStatus.CONFIRMED }, describe(r))
    }

    @Test
    fun u_carTwoMetresFromGlassHasNoInsideTime() {
        val r = run("u") // status printed by run()
        assertEquals(0L, r.engineInsideS, describe(r))
    }

    @Test
    fun v_carUnderCanopyHasNoInsideTime() {
        val r = run("v") // status printed by run()
        assertEquals(0L, r.engineInsideS, describe(r))
    }

    @Test
    fun w_steelRoofBiasedFixesMissedWalkIsNeverLotOnly() = assertNeverLotOnly(run("w"))

    @Test
    fun x_farWideFixDoesNotSplitTheVisit() {
        val r = run("x")
        val v = r.visits.single()
        assertTrue(v.status != VisitStatus.LOT_ONLY, describe(r))
    }

    @Test
    fun summaryLineCountsMissesFalseInsideAndFalsePossible() {
        val line = Output.summaryLine(listOf(run("m"), run("p"), run("r")))
        assertTrue(line.contains("missed=0"), line) // m has real inside time, so this can fail
        assertTrue(line.contains("lot_only_when_inside=0"), line)
        assertTrue(line.contains("false_inside=0"), line)
        assertTrue(line.contains("false_possible=0"), line)
    }
}
