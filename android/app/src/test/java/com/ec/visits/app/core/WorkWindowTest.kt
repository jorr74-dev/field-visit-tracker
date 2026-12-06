package com.ec.visits.app.core

import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkWindowTest {
    private val az: ZoneId = ZoneId.of("America/Phoenix") // no DST
    private val win = WorkWindow(setOf(1, 2, 3, 4, 5, 6), 7 * 60, 19 * 60)

    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int, zone: ZoneId = az): Long =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    // 2026-11-23 is a Monday; 2026-11-28 Saturday; 2026-11-29 Sunday.

    @Test
    fun insideAndOutsideOnAWeekday() {
        assertTrue(win.isInWindow(ms(2026, 11, 23, 7, 0), az))
        assertTrue(win.isInWindow(ms(2026, 11, 23, 18, 59), az))
        assertFalse(win.isInWindow(ms(2026, 11, 23, 19, 0), az))
        assertFalse(win.isInWindow(ms(2026, 11, 23, 6, 59), az))
    }

    @Test
    fun sundayIsNotAWorkDay() {
        assertFalse(win.isInWindow(ms(2026, 11, 29, 12, 0), az))
    }

    @Test
    fun nextStartFromSaturdayEveningIsMonday() {
        assertEquals(ms(2026, 11, 30, 7, 0), win.nextStartMs(ms(2026, 11, 28, 20, 0), az))
    }

    @Test
    fun nextStartSameDayBeforeOpening() {
        assertEquals(ms(2026, 11, 23, 7, 0), win.nextStartMs(ms(2026, 11, 23, 5, 0), az))
    }

    @Test
    fun previousEnd() {
        assertEquals(ms(2026, 11, 23, 19, 0), win.previousEndMs(ms(2026, 11, 23, 20, 30), az))
        assertEquals(ms(2026, 11, 28, 19, 0), win.previousEndMs(ms(2026, 11, 29, 10, 0), az))
    }

    @Test
    fun overnightWindowBelongsToItsStartDay() {
        val night = WorkWindow(setOf(5), 22 * 60, 6 * 60) // Friday 22:00 -> Saturday 06:00
        assertTrue(night.isInWindow(ms(2026, 11, 28, 2, 0), az))
        assertFalse(night.isInWindow(ms(2026, 11, 29, 2, 0), az))
    }

    @Test
    fun noWorkDaysMeansNoNextStart() {
        assertNull(WorkWindow(emptySet(), 420, 1140).nextStartMs(ms(2026, 11, 23, 12, 0), az))
    }

    @Test
    fun dstDayStillOpensAtLocalSeven() {
        val denver = ZoneId.of("America/Denver")
        val w = WorkWindow(setOf(7), 7 * 60, 19 * 60)
        // 2026-03-08 is a Sunday with the spring-forward change at 02:00.
        assertEquals(ms(2026, 3, 8, 7, 0, denver), w.nextStartMs(ms(2026, 3, 8, 0, 30, denver), denver))
    }

    @Test
    fun describe() {
        assertEquals("Mon-Sat 07:00-19:00", win.describe())
        assertEquals("Mon, Wed 08:30-17:05", WorkWindow(setOf(3, 1), 510, 1025).describe())
    }

    @Test
    fun policyTracksInsideWindow() {
        assertEquals(TrackDecision.TRACK, TrackingPolicy.decide(win, ms(2026, 11, 23, 12, 0), az, false))
    }

    // Replaces policyExtendsOpenVisitForAtMostTwoHours: product-owner decision F4-2 removes the
    // 2-hour cutoff. An open visit keeps tracking alive past the window end for as long as it stays open.
    @Test
    fun policyExtendsAnOpenVisitWithNoCutoff() {
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, ms(2026, 11, 23, 19, 30), az, true))
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, ms(2026, 11, 23, 21, 0), az, true))
        // A 5-hour evening event.
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, ms(2026, 11, 24, 0, 0), az, true))
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, ms(2026, 11, 24, 6, 59), az, true))
        // The next window start takes over.
        assertEquals(TrackDecision.TRACK, TrackingPolicy.decide(win, ms(2026, 11, 24, 7, 0), az, true))
    }

    // ---- N4 (F6): after the window end, only a visit that still looks real keeps tracking

    private val min = 60_000L

    private fun keeps(insideOpen: Boolean, evidenceMs: Long?, nowMs: Long) =
        TrackingPolicy.visitKeepsTracking(visitOpen = true, insideOpen = insideOpen, lastInsideEvidenceMs = evidenceMs, engineNowMs = nowMs)

    @Test
    fun realEveningEventKeepsTrackingAtAnyHour() {
        // Rep inside at 23:40, long after the 19:00 window end: inside interval open.
        val late = ms(2026, 11, 23, 23, 40)
        assertTrue(keeps(insideOpen = true, evidenceMs = null, nowMs = late))
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, late, az, keeps(true, null, late)))
        // Rep using the tablet at the event: evidence 10 minutes old at 02:00.
        val night = ms(2026, 11, 24, 2, 0)
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, night, az, keeps(false, night - 10 * min, night)))
        // Exactly 30 minutes old still counts; one millisecond more does not.
        assertTrue(keeps(false, night - 30 * min, night))
        assertFalse(keeps(false, night - 30 * min - 1, night))
    }

    /** As the service calls it after the window end: the extension starts at the window end (F8 H3). */
    private fun keepsExt(insideOpen: Boolean, evidenceMs: Long?, nowMs: Long, extensionStartMs: Long) =
        TrackingPolicy.visitKeepsTracking(
            visitOpen = true, insideOpen = insideOpen, lastInsideEvidenceMs = evidenceMs,
            engineNowMs = nowMs, extensionStartMs = extensionStartMs,
        )

    // Changed deliberately in F8 (H3): the 30 minutes now run from max(evidence, window end), so a
    // tablet parked at home with no evidence (or older evidence) stops at 19:30 instead of 19:00 /
    // 19:20. The "stops within 30 minutes of the window end" property is unchanged.
    @Test
    fun tabletParkedAtHomeNearAnAccountStopsWithin30MinutesOfWindowEnd() {
        val end = ms(2026, 11, 23, 19, 0)
        // Visit open but no inside evidence ever: extended from the window end for 30 minutes only.
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, end, az, keepsExt(false, null, end, end)))
        val at1931 = ms(2026, 11, 23, 19, 31)
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, at1931, az, keepsExt(false, null, at1931, end)))
        // Last evidence at 18:50 (in the store before work ended), then parked near an account at home.
        val evidence = ms(2026, 11, 23, 18, 50)
        val at1915 = ms(2026, 11, 23, 19, 15)
        val at1921 = ms(2026, 11, 23, 19, 21)
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, at1915, az, keepsExt(false, evidence, at1915, end)))
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, at1921, az, keepsExt(false, evidence, at1921, end)))
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, at1931, az, keepsExt(false, evidence, at1931, end)))
        // Evidence right at the window end -> stops by 19:30 too.
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, at1931, az, keepsExt(false, end, at1931, end)))
        // Without an extension start (evidence-only form) the old rule still applies.
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, end, az, keeps(false, null, end)))
        // Inside the window the visit rule does not matter.
        val noon = ms(2026, 11, 23, 12, 0)
        assertEquals(TrackDecision.TRACK, TrackingPolicy.decide(win, noon, az, keeps(false, null, noon)))
    }

    @Test
    fun visitOpeningJustBeforeTheWindowEndGetsUntil1930() {
        val end = ms(2026, 11, 23, 19, 0)
        // LOT_ARRIVE at 18:58, no evidence yet at 19:00 (INSIDE_ENTER needs 45 s): keep tracking.
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, end, az, keepsExt(false, null, end, end)))
        // Entry at 19:01: inside interval open -> keeps tracking, however late it runs.
        val at1901 = ms(2026, 11, 23, 19, 1)
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, at1901, az, keepsExt(true, at1901, at1901, end)))
        val at2245 = ms(2026, 11, 23, 22, 45)
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, at2245, az, keepsExt(true, at2245, at2245, end)))
    }

    @Test
    fun visitOpeningJustBeforeTheWindowEndWithNoEvidenceBy1930Stops() {
        val end = ms(2026, 11, 23, 19, 0)
        val at1930 = ms(2026, 11, 23, 19, 30)
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, at1930, az, keepsExt(false, null, at1930, end)))
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, at1930 + 1, az, keepsExt(false, null, at1930 + 1, end)))
        // Evidence before the arrival (18:58) does not extend the 19:30 limit.
        assertEquals(
            TrackDecision.STOP,
            TrackingPolicy.decide(win, at1930 + 1, az, keepsExt(false, ms(2026, 11, 23, 18, 58), at1930 + 1, end)),
        )
        // Evidence at 19:20 (e.g. tablet use) moves the limit to 19:50.
        val ev = ms(2026, 11, 23, 19, 20)
        val at1945 = ms(2026, 11, 23, 19, 45)
        assertEquals(TrackDecision.EXTEND, TrackingPolicy.decide(win, at1945, az, keepsExt(false, ev, at1945, end)))
    }

    @Test
    fun extensionStartIsTheWindowEndOnTheEngineTimebase() {
        // Engine clock 5 s ahead of the wall clock; service first evaluates 20 s after the window end.
        val wallEnd = ms(2026, 11, 23, 19, 0)
        val wallNow = wallEnd + 20_000L
        val engineNow = wallNow + 5_000L
        assertEquals(wallEnd + 5_000L, TrackingPolicy.extensionStartMs(engineNow, wallNow, wallEnd))
        assertEquals(engineNow, TrackingPolicy.extensionStartMs(engineNow, wallNow, null))
        assertEquals(engineNow, TrackingPolicy.extensionStartMs(engineNow, wallNow, wallNow + 60_000L))
    }

    @Test
    fun noOpenVisitNeverKeepsTracking() {
        assertFalse(TrackingPolicy.visitKeepsTracking(false, insideOpen = true, lastInsideEvidenceMs = 5L, engineNowMs = 5L))
    }

    @Test
    fun policyStopsAsSoonAsTheExtendedVisitCloses() {
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, ms(2026, 11, 23, 23, 30), az, false))
    }

    @Test
    fun policyStopsWhenTrackingIsSwitchedOff() {
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, ms(2026, 11, 23, 12, 0), az, false, trackingEnabled = false))
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, ms(2026, 11, 23, 12, 0), az, true, trackingEnabled = false))
        assertEquals(TrackDecision.TRACK, TrackingPolicy.decide(win, ms(2026, 11, 23, 12, 0), az, false, trackingEnabled = true))
    }

    // ---- server windows ending at or after 23:00, or crossing midnight (F4-4)

    private val lateWin = WorkWindow(setOf(1, 2, 3, 4, 5, 6), 7 * 60, 1 * 60) // 07:00 -> 01:00 next day

    @Test
    fun windowCrossingMidnightCoversTheEarlyMorningOfTheNextDay() {
        assertTrue(lateWin.isInWindow(ms(2026, 11, 23, 23, 30), az)) // Monday night
        assertTrue(lateWin.isInWindow(ms(2026, 11, 24, 0, 30), az)) // Monday's window, Tuesday 00:30
        assertFalse(lateWin.isInWindow(ms(2026, 11, 24, 1, 0), az))
        assertFalse(lateWin.isInWindow(ms(2026, 11, 24, 6, 59), az))
        assertTrue(lateWin.isInWindow(ms(2026, 11, 24, 7, 0), az))
        // Saturday's window runs into Sunday morning even though Sunday is not a work day.
        assertTrue(lateWin.isInWindow(ms(2026, 11, 29, 0, 59), az))
        assertFalse(lateWin.isInWindow(ms(2026, 11, 29, 1, 0), az))
        // Monday 00:30 belongs to Sunday, which has no window.
        assertFalse(lateWin.isInWindow(ms(2026, 11, 30, 0, 30), az))
    }

    @Test
    fun alarmsForAWindowCrossingMidnight() {
        // After the Tuesday-morning end, the next start (window-start alarm) is Tuesday 07:00.
        assertEquals(ms(2026, 11, 24, 7, 0), lateWin.nextStartMs(ms(2026, 11, 24, 1, 30), az))
        // From Sunday 02:00 the next start is Monday 07:00.
        assertEquals(ms(2026, 11, 30, 7, 0), lateWin.nextStartMs(ms(2026, 11, 29, 2, 0), az))
        assertEquals(ms(2026, 11, 24, 1, 0), lateWin.previousEndMs(ms(2026, 11, 24, 3, 0), az))
        assertEquals("Mon-Sat 07:00-01:00 (next day)", lateWin.describe())
    }

    @Test
    fun windowEndingAtMidnightOrLateEvening() {
        val toMidnight = WorkWindow(setOf(1), 7 * 60, 0) // Monday 07:00 -> Tuesday 00:00
        assertTrue(toMidnight.isInWindow(ms(2026, 11, 23, 23, 59), az))
        assertFalse(toMidnight.isInWindow(ms(2026, 11, 24, 0, 0), az))
        val late = WorkWindow(setOf(1), 7 * 60, 23 * 60 + 30) // 07:00 -> 23:30 same day
        assertTrue(late.isInWindow(ms(2026, 11, 23, 23, 29), az))
        assertFalse(late.isInWindow(ms(2026, 11, 23, 23, 30), az))
        assertEquals("Mon 07:00-23:30", late.describe())
    }

    @Test
    fun crossingMidnightAcrossDst() {
        val denver = ZoneId.of("America/Denver")
        // Saturday 2026-03-07 07:00 -> Sunday 01:00, the night before the 02:00 spring-forward.
        val w = WorkWindow(setOf(6), 7 * 60, 60)
        assertTrue(w.isInWindow(ms(2026, 3, 8, 0, 30, denver), denver))
        assertFalse(w.isInWindow(ms(2026, 3, 8, 1, 0, denver), denver))
    }

    // ---- tablet in use (F4-1)

    @Test
    fun deviceUseReportsOnlyScreenOnAndUnlockedChanges() {
        val t = DeviceUseTracker()
        assertEquals(false, t.onStart(interactive = true, keyguardLocked = true)) // screen on but locked
        assertEquals(null, t.onScreenOn(keyguardLocked = true))
        assertEquals(true, t.onUserPresent())
        assertEquals(null, t.onUserPresent())
        assertEquals(false, t.onScreenOff())
        assertEquals(null, t.onScreenOff())
        assertEquals(true, t.onScreenOn(keyguardLocked = false)) // no lock screen configured
        assertEquals(false, t.onStop())
        assertEquals(null, t.last)
    }

    @Test
    fun deviceUseAlwaysReportsTheStateAtStartAndNothingAtStopWhenIdle() {
        val t = DeviceUseTracker()
        assertEquals(true, t.onStart(interactive = true, keyguardLocked = false))
        assertEquals(true, t.onStart(interactive = true, keyguardLocked = false)) // restart reports again
        assertEquals(false, t.onStart(interactive = false, keyguardLocked = false))
        assertEquals(null, t.onStop())
    }

    @Test
    fun policyStopsOutsideWindowWithoutVisit() {
        assertEquals(TrackDecision.STOP, TrackingPolicy.decide(win, ms(2026, 11, 23, 19, 1), az, false))
    }
}
