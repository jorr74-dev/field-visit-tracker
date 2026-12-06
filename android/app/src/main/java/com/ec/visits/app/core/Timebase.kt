package com.ec.visits.app.core

/**
 * One timebase for every engine input: boot-relative time (SystemClock.elapsedRealtime*, which
 * never jumps) plus a single boot-to-wall-clock offset. Fixes, GNSS snapshots, Wi-Fi scans,
 * activity updates and ticks then agree with each other even when the wall clock and the
 * GNSS/network time in Location.time disagree. See [TimebasePolicy] for when the offset is
 * reused or re-captured.
 */
class Timebase(val wallMinusElapsedMs: Long) {

    fun fromElapsedMs(elapsedMs: Long): Long = elapsedMs + wallMinusElapsedMs

    fun fromElapsedNanos(elapsedNanos: Long): Long = Math.floorDiv(elapsedNanos, 1_000_000L) + wallMinusElapsedMs

    /** ScanResult.timestamp is microseconds since boot. */
    fun fromElapsedMicros(elapsedMicros: Long): Long = Math.floorDiv(elapsedMicros, 1_000L) + wallMinusElapsedMs

    /**
     * Location time (GNSS/network) minus this timebase for the same instant. Positive = the
     * tablet's clock (as captured) is behind location time. Diagnostics only.
     */
    fun skewMs(locationTimeMs: Long, elapsedNanos: Long): Long = locationTimeMs - fromElapsedNanos(elapsedNanos)

    /** Wall clock now minus this timebase now: how far the wall clock moved since capture. */
    fun wallDriftMs(wallNowMs: Long, elapsedNowMs: Long): Long = wallNowMs - fromElapsedMs(elapsedNowMs)

    companion object {
        fun capture(wallNowMs: Long, elapsedNowMs: Long): Timebase = Timebase(wallNowMs - elapsedNowMs)
    }
}

/** A persisted offset and the boot it belongs to (Settings.Global.BOOT_COUNT). */
data class SavedTimebase(val wallMinusElapsedMs: Long, val bootCount: Int)

object TimebasePolicy {
    /** Wall clock moved this far from the timebase -> re-capture (only with no visit open). */
    const val RECAPTURE_DRIFT_MS = 60_000L

    /**
     * At service start: reuse the offset saved earlier in the same boot (so a clock change between
     * two service starts cannot make new inputs look stale against the restored engine state);
     * capture a new one after a reboot or when the boot count is unknown.
     */
    fun atServiceStart(saved: SavedTimebase?, bootCount: Int?, wallNowMs: Long, elapsedNowMs: Long): Timebase {
        if (saved != null && bootCount != null && bootCount >= 0 && saved.bootCount == bootCount) {
            return Timebase(saved.wallMinusElapsedMs)
        }
        return Timebase.capture(wallNowMs, elapsedNowMs)
    }

    /**
     * Re-capture when the wall clock has moved more than [RECAPTURE_DRIFT_MS] away from the
     * timebase (e.g. the clock was wrong at boot and NTP fixed it) and no visit is open. While a
     * visit is open the old offset is kept until it closes, so the visit's times stay consistent.
     */
    fun shouldRecapture(current: Timebase, wallNowMs: Long, elapsedNowMs: Long, visitOpen: Boolean): Boolean {
        if (visitOpen) return false
        val drift = current.wallDriftMs(wallNowMs, elapsedNowMs)
        return drift > RECAPTURE_DRIFT_MS || drift < -RECAPTURE_DRIFT_MS
    }
}

/**
 * Activity transitions arrive late (often tens of seconds). The engine ignores inputs more than
 * 5 s older than its newest fix, so each transition is stamped max(eventTime, now - 4 s), never
 * later than now. The mapping is monotonic, so delivery order by event time is preserved.
 */
object ActivityStamping {
    const val MAX_LAG_NANOS = 4_000_000_000L

    fun stampNanos(eventNanos: Long, nowNanos: Long): Long {
        val floor = nowNanos - MAX_LAG_NANOS
        val t = if (eventNanos > floor) eventNanos else floor
        return if (t > nowNanos) nowNanos else t
    }

    /** Sorts by event time, then stamps; the result is non-decreasing. */
    fun <T> stampAll(events: List<Pair<Long, T>>, nowNanos: Long): List<Pair<Long, T>> =
        events.sortedBy { it.first }.map { Pair(stampNanos(it.first, nowNanos), it.second) }

    /** [stampNanos] is the clamped engine stamp; [eventNanos] the transition's own, unclamped time. */
    data class Stamped<T>(val stampNanos: Long, val eventNanos: Long, val value: T)

    /**
     * F8: like [stampAll], but also keeps each transition's true event time so the engine can
     * reason about when it really happened (ActivityUpdate.eventTMs), while tMs stays the clamped
     * stamp that passes the staleness rule.
     */
    fun <T> stampAllWithEventTime(events: List<Pair<Long, T>>, nowNanos: Long): List<Stamped<T>> =
        events.sortedBy { it.first }.map { Stamped(stampNanos(it.first, nowNanos), it.first, it.second) }
}
