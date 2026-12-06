package com.ec.visits.app.calib

// Wildcard on purpose (debug builds only): `debugSnapshot` is specified as
// `fun VisitEngine.debugSnapshot()`; this resolves it as a member or a top-level extension.
import com.ec.visits.engine.*

/** F11: latch / armed / parked-level state for the calibration recorder. */
internal object EngineDebug {
    fun snapshot(engine: VisitEngine): Map<String, String> = try {
        engine.debugSnapshot()
    } catch (e: RuntimeException) {
        mapOf("debug_snapshot_error" to e.javaClass.simpleName)
    }
}
