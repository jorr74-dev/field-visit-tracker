package com.ec.visits.app

// Wildcard on purpose: `onDeviceUse` is specified as `fun VisitEngine.onDeviceUse(u: DeviceUse)`.
// A wildcard import resolves it whether the engine ships it as a member or as a top-level
// extension in com.ec.visits.engine; an explicit import of a member would not compile.
import com.ec.visits.engine.*

/**
 * Engine calls added as `fun VisitEngine.x(...)` in the spec; the wildcard import above resolves
 * them whether they ship as members or as top-level extensions. Times are on the tracking timebase.
 */
internal object EngineCompat {
    /** "Tablet in use" (screen on and unlocked). */
    fun deviceUse(engine: VisitEngine, tMs: Long, inUse: Boolean): List<EngineEvent> =
        engine.onDeviceUse(DeviceUse(tMs, inUse))

    /** Steps counted by the step detector since the previous update. */
    fun steps(engine: VisitEngine, tMs: Long, steps: Int): List<EngineEvent> =
        engine.onSteps(StepUpdate(tMs, steps))

    /**
     * Closes the open visit now. [status] null = the engine's normal status rule (window end,
     * tracking switched off: the data up to the last fix is complete); TRACKING_GAP only where data
     * really was lost (permission gone). Empty when no visit is open.
     */
    fun closeOpenVisitNow(engine: VisitEngine, tMs: Long, status: VisitStatus?): List<EngineEvent> {
        if (engine.currentStatus().visitId == null) return emptyList()
        return engine.closeOpenVisitNow(tMs, status)
    }

    /** Activity transition: [tMs] the clamped stamp, [eventTMs] the transition's own (unclamped) time. */
    fun activity(engine: VisitEngine, tMs: Long, activity: Activity, eventTMs: Long): List<EngineEvent> =
        engine.onActivity(ActivityUpdate(tMs = tMs, activity = activity, eventTMs = eventTMs))

    /** F8: a rebuilt engine keeps the vehicle latch of the one it replaces. */
    fun carryVehicleLatch(engine: VisitEngine, previous: EngineState) {
        engine.carryVehicleLatchFrom(previous)
    }
}
