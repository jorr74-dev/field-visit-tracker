package com.ec.visits.app.core

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TimebaseTest {

    // Service started when the wall clock read 1_795_000_000_000 and the tablet had been up 3_600_000 ms.
    private val tb = Timebase.capture(1_795_000_000_000L, 3_600_000L)

    @Test
    fun allUnitsMapToTheSameWallInstant() {
        val elapsedMs = 3_610_000L
        val expected = 1_795_000_010_000L
        assertEquals(expected, tb.fromElapsedMs(elapsedMs))
        assertEquals(expected, tb.fromElapsedNanos(elapsedMs * 1_000_000L))
        assertEquals(expected, tb.fromElapsedMicros(elapsedMs * 1_000L))
    }

    @Test
    fun subMillisecondPartsTruncate() {
        assertEquals(1_795_000_010_000L, tb.fromElapsedNanos(3_610_000L * 1_000_000L + 999_999L))
        assertEquals(1_795_000_010_000L, tb.fromElapsedMicros(3_610_000L * 1_000L + 999L))
    }

    @Test
    fun inputsStayOrderedWhenLocationTimeDisagreesWithTheWallClock() {
        // A fix stamped from its elapsed time and a Wi-Fi scan 3 s later stay 3 s apart,
        // whatever the GNSS time inside Location.time says (the engine drops inputs > 5 s older than the newest fix).
        val fixT = tb.fromElapsedNanos(3_700_000L * 1_000_000L)
        val scanT = tb.fromElapsedMicros(3_703_000L * 1_000L)
        assertEquals(3_000L, scanT - fixT)
    }

    @Test
    fun skewIsLocationTimeMinusTimebase() {
        val elapsedNs = 3_700_000L * 1_000_000L
        val ours = tb.fromElapsedNanos(elapsedNs)
        assertEquals(42_000L, tb.skewMs(ours + 42_000L, elapsedNs))
        assertEquals(-5_000L, tb.skewMs(ours - 5_000L, elapsedNs))
    }

    @Test
    fun offsetIsCapturedOnce() {
        assertEquals(1_795_000_000_000L - 3_600_000L, tb.wallMinusElapsedMs)
        assertTrue(tb.fromElapsedMs(0L) < 1_795_000_000_000L)
    }

    // ---- TimebasePolicy (M4)

    @Test
    fun sameBootReusesTheSavedOffsetEvenIfTheWallClockMoved() {
        val saved = SavedTimebase(1_795_000_000_000L - 3_600_000L, bootCount = 12)
        // Second service start on the same boot, wall clock set back 20 minutes meanwhile.
        val again = TimebasePolicy.atServiceStart(saved, 12, wallNowMs = 1_795_000_000_000L + 600_000L - 1_200_000L, elapsedNowMs = 4_200_000L)
        assertEquals(saved.wallMinusElapsedMs, again.wallMinusElapsedMs)
        // So an input 10 minutes after the first start keeps its real place in time.
        assertEquals(1_795_000_600_000L, again.fromElapsedMs(4_200_000L))
    }

    @Test
    fun newBootOrUnknownBootCountCapturesAFreshOffset() {
        val saved = SavedTimebase(123L, bootCount = 12)
        assertEquals(1_000L - 10L, TimebasePolicy.atServiceStart(saved, 13, 1_000L, 10L).wallMinusElapsedMs)
        assertEquals(1_000L - 10L, TimebasePolicy.atServiceStart(saved, null, 1_000L, 10L).wallMinusElapsedMs)
        assertEquals(1_000L - 10L, TimebasePolicy.atServiceStart(null, 12, 1_000L, 10L).wallMinusElapsedMs)
    }

    @Test
    fun recaptureOnlyBeyond60sDriftAndOnlyWithNoVisitOpen() {
        val elapsed = 3_700_000L
        val onTime = tb.fromElapsedMs(elapsed)
        assertFalse(TimebasePolicy.shouldRecapture(tb, onTime + 59_000L, elapsed, visitOpen = false))
        assertFalse(TimebasePolicy.shouldRecapture(tb, onTime - 60_000L, elapsed, visitOpen = false))
        assertTrue(TimebasePolicy.shouldRecapture(tb, onTime + 61_000L, elapsed, visitOpen = false))
        assertTrue(TimebasePolicy.shouldRecapture(tb, onTime - 3_600_000L, elapsed, visitOpen = false))
        // A visit is open: keep the old offset until it closes.
        assertFalse(TimebasePolicy.shouldRecapture(tb, onTime - 3_600_000L, elapsed, visitOpen = true))
        assertEquals(61_000L, tb.wallDriftMs(onTime + 61_000L, elapsed))
    }

    // ---- ActivityStamping (H1)

    @Test
    fun lateTransitionsAreStampedWithinTheEngineStalenessWindow() {
        val now = 10_000_000_000_000L
        // Event happened 30 s ago (delivered late): stamped now - 4 s, inside the engine's 5 s tolerance.
        assertEquals(now - 4_000_000_000L, ActivityStamping.stampNanos(now - 30_000_000_000L, now))
        // Fresh event keeps its own time.
        assertEquals(now - 1_000_000_000L, ActivityStamping.stampNanos(now - 1_000_000_000L, now))
        // Never in the future.
        assertEquals(now, ActivityStamping.stampNanos(now + 5_000_000_000L, now))
    }

    @Test
    fun stampingPreservesOrderByEventTime() {
        val now = 10_000_000_000_000L
        val stamped = ActivityStamping.stampAll(
            listOf(
                Pair(now - 2_000_000_000L, "STILL"),
                Pair(now - 40_000_000_000L, "IN_VEHICLE"),
                Pair(now - 500_000_000L, "ON_FOOT"),
            ),
            now,
        )
        assertEquals(listOf("IN_VEHICLE", "STILL", "ON_FOOT"), stamped.map { it.second })
        val times = stamped.map { it.first }
        assertEquals(times.sorted(), times)
        assertTrue(times.all { it >= now - ActivityStamping.MAX_LAG_NANOS && it <= now })
        // On the single timebase, with a fix at "now", every stamp is less than 5 s older than it.
        val fixMs = tb.fromElapsedNanos(now)
        assertTrue(times.all { fixMs - tb.fromElapsedNanos(it) < 5_000L })
    }

    @Test
    fun trueEventTimeTravelsUnclampedNextToTheClampedStamp() {
        val now = 10_000_000_000_000L
        val stamped = ActivityStamping.stampAllWithEventTime(
            listOf(
                Pair(now - 2_000_000_000L, "STILL"),
                Pair(now - 40_000_000_000L, "IN_VEHICLE"),
                Pair(now + 3_000_000_000L, "ON_FOOT"), // event clock ahead of ours
            ),
            now,
        )
        assertEquals(listOf("IN_VEHICLE", "STILL", "ON_FOOT"), stamped.map { it.value })
        // Clamped stamps (what tMs gets) ...
        assertEquals(listOf(now - 4_000_000_000L, now - 2_000_000_000L, now), stamped.map { it.stampNanos })
        // ... and the transitions' own times, not clamped (what eventTMs gets).
        assertEquals(listOf(now - 40_000_000_000L, now - 2_000_000_000L, now + 3_000_000_000L), stamped.map { it.eventNanos })
        // Same stamps as the original stamping, so tMs behaviour is unchanged.
        assertEquals(
            ActivityStamping.stampAll(stamped.map { Pair(it.eventNanos, it.value) }, now).map { it.first },
            stamped.map { it.stampNanos },
        )
        // On the single timebase the event time converts like every other input.
        assertEquals(tb.fromElapsedNanos(now) - 40_000L, tb.fromElapsedNanos(stamped[0].eventNanos))
    }

    @Test
    fun stampsAcrossLaterDeliveriesNeverGoBackwards() {
        val now1 = 10_000_000_000_000L
        val now2 = now1 + 1_000_000_000L
        val first = ActivityStamping.stampNanos(now1 - 1_000_000_000L, now1)
        val second = ActivityStamping.stampNanos(now1 - 500_000_000L, now2) // later event, delivered a bit later
        assertTrue(second >= first)
    }
}
