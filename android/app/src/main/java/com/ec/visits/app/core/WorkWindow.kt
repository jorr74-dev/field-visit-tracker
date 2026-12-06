package com.ec.visits.app.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The tracking work window in tablet-local time. [workDays] are ISO day numbers (Monday = 1).
 * A window belongs to the day it starts on. If [endMin] <= [startMin] the window ends on the next
 * day (equal values = a 24 h window). Pure Kotlin, no Android imports.
 */
data class WorkWindow(val workDays: Set<Int>, val startMin: Int, val endMin: Int) {

    data class Span(val startMs: Long, val endMs: Long)

    fun spanFor(date: LocalDate, zone: ZoneId): Span? {
        if (!workDays.contains(date.dayOfWeek.value)) return null
        if (startMin !in 0 until 1440 || endMin !in 0 until 1440) return null
        val s = ZonedDateTime.of(date, LocalTime.of(startMin / 60, startMin % 60), zone)
        val endDate = if (endMin > startMin) date else date.plusDays(1)
        val e = ZonedDateTime.of(endDate, LocalTime.of(endMin / 60, endMin % 60), zone)
        val sMs = s.toInstant().toEpochMilli()
        val eMs = e.toInstant().toEpochMilli()
        return if (eMs > sMs) Span(sMs, eMs) else null
    }

    /** Windows starting from two days before to eight days after the local date of [nowMs]. */
    fun spansAround(nowMs: Long, zone: ZoneId): List<Span> {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val out = ArrayList<Span>()
        for (off in -2L..8L) {
            val s = spanFor(today.plusDays(off), zone)
            if (s != null) out.add(s)
        }
        return out
    }

    fun currentSpan(nowMs: Long, zone: ZoneId): Span? =
        spansAround(nowMs, zone).firstOrNull { nowMs >= it.startMs && nowMs < it.endMs }

    fun isInWindow(nowMs: Long, zone: ZoneId): Boolean = currentSpan(nowMs, zone) != null

    /** Start of the next window strictly after [nowMs], or null when there are no work days. */
    fun nextStartMs(nowMs: Long, zone: ZoneId): Long? =
        spansAround(nowMs, zone).filter { it.startMs > nowMs }.minOfOrNull { it.startMs }

    /** End of the most recent window that ended at or before [nowMs]. */
    fun previousEndMs(nowMs: Long, zone: ZoneId): Long? =
        spansAround(nowMs, zone).filter { it.endMs <= nowMs }.maxOfOrNull { it.endMs }

    /** For example "Mon-Sat 07:00-19:00". */
    fun describe(): String {
        val names = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val days = workDays.filter { it in 1..7 }.sorted()
        val dayText = when {
            days.isEmpty() -> "No work days"
            days.size == 1 -> names[days[0] - 1]
            days.last() - days.first() == days.size - 1 -> names[days.first() - 1] + "-" + names[days.last() - 1]
            else -> days.joinToString(", ") { names[it - 1] }
        }
        val nextDay = if (endMin <= startMin) " (next day)" else ""
        return "$dayText ${hhmm(startMin)}-${hhmm(endMin)}$nextDay"
    }

    companion object {
        fun hhmm(min: Int): String {
            val h = min / 60
            val m = min % 60
            return (if (h < 10) "0$h" else "$h") + ":" + (if (m < 10) "0$m" else "$m")
        }
    }
}

enum class TrackDecision { TRACK, EXTEND, STOP }

object TrackingPolicy {
    /** After the window end, inside evidence older than this no longer keeps tracking alive. */
    const val EVIDENCE_WINDOW_MS = 30L * 60_000L

    /**
     * N4: outside the work window an open visit keeps tracking alive only while it looks like a
     * real visit: an inside interval is open, or the engine's latest inside / possible-inside /
     * tablet-use evidence is at most 30 minutes old. A tablet parked at home near an account (no
     * such evidence) therefore stops within 30 minutes of the window end. All times are on the
     * engine timebase.
     */
    fun visitKeepsTracking(
        visitOpen: Boolean,
        insideOpen: Boolean,
        lastInsideEvidenceMs: Long?,
        engineNowMs: Long,
        extensionStartMs: Long? = null,
    ): Boolean {
        if (!visitOpen) return false
        if (insideOpen) return true
        // F8 (H3): the 30 minutes run from max(evidence, extension start); no evidence counts as the
        // extension start, so a visit that opens at 18:58 has until 19:30 to show inside evidence.
        val reference: Long = when {
            extensionStartMs == null -> lastInsideEvidenceMs ?: return false
            lastInsideEvidenceMs == null -> extensionStartMs
            else -> maxOf(lastInsideEvidenceMs, extensionStartMs)
        }
        return engineNowMs - reference <= EVIDENCE_WINDOW_MS
    }

    /**
     * Engine-time instant the extension began: the end of the window that just closed, converted
     * from wall time to the engine timebase; never later than now.
     */
    fun extensionStartMs(engineNowMs: Long, wallNowMs: Long, windowEndWallMs: Long?): Long {
        if (windowEndWallMs == null) return engineNowMs
        val ago = wallNowMs - windowEndWallMs
        return if (ago > 0L) engineNowMs - ago else engineNowMs
    }

    /**
     * STOP when the manager switched tracking off for this account. Otherwise TRACK inside the
     * window. Outside it, EXTEND while [visitOpen] (the caller passes [visitKeepsTracking] for the
     * visit that was open at window end); there is no fixed time cutoff on a real visit. When that
     * stops holding, the next evaluation (every 30 s) returns STOP; the next window start returns TRACK.
     */
    fun decide(
        window: WorkWindow,
        nowMs: Long,
        zone: ZoneId,
        visitOpen: Boolean,
        trackingEnabled: Boolean = true,
    ): TrackDecision {
        if (!trackingEnabled) return TrackDecision.STOP
        if (window.isInWindow(nowMs, zone)) return TrackDecision.TRACK
        if (visitOpen) return TrackDecision.EXTEND
        return TrackDecision.STOP
    }
}

/**
 * Screen/lock state -> "tablet in use" (screen on AND unlocked). Only state changes are reported.
 * Nothing about what is on the screen, which app is open, or touches is ever read.
 */
class DeviceUseTracker {
    var last: Boolean? = null
        private set

    /** Screen turned on: in use only if the keyguard is not locked (else wait for USER_PRESENT). */
    fun onScreenOn(keyguardLocked: Boolean): Boolean? = emit(!keyguardLocked)

    /** ACTION_USER_PRESENT: unlocked. */
    fun onUserPresent(): Boolean? = emit(true)

    /** Screen off (which also locks): not in use. */
    fun onScreenOff(): Boolean? = emit(false)

    /** Sensors start: always report the current state once. */
    fun onStart(interactive: Boolean, keyguardLocked: Boolean): Boolean {
        last = null
        return emit(interactive && !keyguardLocked) ?: (interactive && !keyguardLocked)
    }

    /** Sensors stop: report "not in use" if the last report was "in use"; then forget. */
    fun onStop(): Boolean? {
        val change = if (last == true) emit(false) else null
        last = null
        return change
    }

    private fun emit(v: Boolean): Boolean? {
        if (last == v) return null
        last = v
        return v
    }
}
