package com.ec.visits.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Contract v2: geometry weight scaled by informativeness; LOT_ONLY needs evidence of being outside. */
class F2ContractV2Test {
    private fun feeder(vararg sites: Site) = Feeder(VisitEngine(EngineConfig(), sites.toList(), idSeq()))

    // ---------------------------------------------------------------- change 1: geometry weight

    /** Full GNSS evidence (drop 8 dB) and a fix exactly on the inside-radius edge (geo = 0.5). */
    private fun scoreAtEdge(insideRadiusM: Double, acc: Float, withGnss: Boolean = true): Double {
        val f = feeder(testSite("s1", insideRadiusM = insideRadiusM))
        if (withGnss) {
            f.act(0, Activity.IN_VEHICLE)
            driveWithBaseline(f, 1, 5, stepS = 1)
            f.act(6, Activity.ON_FOOT) // out of the car (an F3 vehicle latch would gate a STILL rep)
            f.gnss(7, 32f)
        }
        f.fix(8, off(0.0, insideRadiusM), acc = acc)
        return f.score()!!
    }

    private fun expected(info: Double): Double {
        val w = 0.45 * info
        return (w * 0.5 + 0.20 * 1.0) / (w + 0.20)
    }

    @Test
    fun geometryWeightScalesWithInradiusOverSigma() {
        assertEquals(expected(1.0), scoreAtEdge(25.0, 4f), 1e-3) // 25 / 3 -> clamp 1
        assertEquals(expected(1.0), scoreAtEdge(50.0, 20f), 1e-3) // 50 / 14 -> clamp 1
        assertEquals(expected(0.5), scoreAtEdge(7.0, 20f), 1e-3) // 7 / 14
        assertEquals(expected(0.75), scoreAtEdge(10.5, 20f), 1e-3) // 10.5 / 14
        assertEquals(expected(0.2), scoreAtEdge(2.0, 30f), 1e-3) // 2 / 21 -> clamp 0.2
        assertEquals(expected(1.0), scoreAtEdge(3.0, 2f), 1e-3) // sigma floor 3 -> 3 / 3
    }

    @Test
    fun geometryAloneIsStillThePlainGeoValue() {
        assertEquals(0.5, scoreAtEdge(2.0, 30f, withGnss = false), 1e-3)
        assertEquals(0.5, scoreAtEdge(25.0, 4f, withGnss = false), 1e-3)
    }

    @Test
    fun geoInfoClamps() {
        assertEquals(1.0, VisitEngine.geoInfo(30.0, 10.0), 1e-12)
        assertEquals(0.4, VisitEngine.geoInfo(4.0, 10.0), 1e-12)
        assertEquals(0.2, VisitEngine.geoInfo(1.0, 10.0), 1e-12)
        assertEquals(0.2, VisitEngine.geoInfo(0.0, 10.0), 1e-12)
    }

    @Test
    fun inradiusFromFootprintOrInsideRadius() {
        val small = listOf(off(-4.0, -7.5), off(4.0, -7.5), off(4.0, 7.5), off(-4.0, 7.5))
        assertEquals(4.0, SiteGeom(testSite("small", footprint = small)).inradiusM, 0.01)
        val closed = small + small.first()
        assertEquals(4.0, SiteGeom(testSite("closed", footprint = closed)).inradiusM, 0.01)
        val big = listOf(off(-30.0, 0.0), off(30.0, 0.0), off(30.0, 40.0), off(-30.0, 40.0))
        assertEquals(20.0, SiteGeom(testSite("big", footprint = big, entrance = off(0.0, 0.0))).inradiusM, 0.01)
        assertEquals(25.0, SiteGeom(testSite("none")).inradiusM, 0.0)
    }

    // ---------------------------------------------------------------- change 2: possible-inside time

    /** Stationary on the inside-radius edge (geo-only score 0.5: possibly inside, never INSIDE) for [untilS]. */
    private fun edgeDwell(f: Feeder, untilS: Int) {
        f.act(0, Activity.STILL)
        for (t in 0..untilS step 10) f.fix(t, off(0.0, 25.0))
    }

    private fun driveOff(f: Feeder, fromS: Int) {
        f.act(fromS, Activity.IN_VEHICLE)
        for (t in fromS..fromS + 200 step 5) f.fix(t, off(0.0, 25.0 + (t - fromS) * 10.0), speed = 10f)
    }

    @Test
    fun possibleInsideBelowMinimumStaysLotOnly() {
        val f = feeder(testSite("s1"))
        edgeDwell(f, 300) // visit opens at 30 s; fixes 30..300 credit 28 x 10 s = 280 s
        assertEquals(280_000L, f.engine.snapshot().visit!!.possibleInsideMs)
        driveOff(f, 305)
        val v = f.closed().single()
        assertEquals(VisitStatus.LOT_ONLY, v.status)
        assertEquals(0L, v.insideSeconds)
    }

    @Test
    fun possibleInsideAtMinimumMakesUnverifiedWithZeroInside() {
        val f = feeder(testSite("s1"))
        edgeDwell(f, 330) // 31 x 10 s = 310 s
        assertEquals(310_000L, f.engine.snapshot().visit!!.possibleInsideMs)
        driveOff(f, 335) // gated fixes add nothing
        val v = f.closed().single()
        assertEquals(VisitStatus.UNVERIFIED, v.status)
        assertEquals(0L, v.insideSeconds)
        assertTrue(v.insideIntervals.isEmpty())
        assertFalse(v.ambiguous)
        assertTrue(f.transitions(TransitionKind.INSIDE_ENTER).isEmpty())
    }

    @Test
    fun stepCreditIsCappedAt30s() {
        val f = feeder(testSite("s1"))
        edgeDwell(f, 100) // 30..100: 8 x 10 s
        assertEquals(80_000L, f.engine.snapshot().visit!!.possibleInsideMs)
        f.fix(220, off(0.0, 25.0)) // 120 s without a fix (below the 300 s gap timeout): only 30 s credited
        assertEquals(110_000L, f.engine.snapshot().visit!!.possibleInsideMs)
        f.fix(230, off(0.0, 25.0))
        assertEquals(120_000L, f.engine.snapshot().visit!!.possibleInsideMs)
    }

    @Test
    fun gateForcedScoreIsNotCredited() {
        val f = feeder(testSite("s1"))
        f.act(0, Activity.STILL)
        // raw 1.0 from 0 s; visit opens at 30 s; run reaches 60 s at 60 s (F3 M1) -> 30..70 credited
        for (t in 0..70 step 10) f.fix(t, BASE)
        val before = f.engine.snapshot().visit!!.possibleInsideMs
        assertEquals(50_000L, before)
        f.act(75, Activity.IN_VEHICLE)
        // not credited as possible-inside: before F6 the IN_VEHICLE gated the score; since F6 (N2) an IN_VEHICLE while
        // inside only arms the latch (score kept so the interval is not cut); since F8 (R4 H2) the armed time goes to
        // the status-only accumulator (possibleStatusOnlyMs), never to possibleInsideMs
        f.fix(80, BASE)
        assertEquals(before, f.engine.snapshot().visit!!.possibleInsideMs)
    }

    @Test
    fun possibleInsideSurvivesSnapshotAndOldSnapshotsDecode() {
        val f = feeder(testSite("s1"))
        edgeDwell(f, 200)
        val snap = f.engine.snapshot()
        assertEquals(180_000L, snap.visit!!.possibleInsideMs)
        val json = EngineStateJson.encode(snap)
        assertEquals(snap, EngineStateJson.decode(json))
        val legacy = json.replace(",\"possible_inside_ms\":180000", "")
        assertFalse(legacy.contains("possible_inside_ms"))
        assertEquals(0L, EngineStateJson.decode(legacy).visit!!.possibleInsideMs)
        // a restored engine keeps accumulating from the saved value
        val g = feeder(testSite("s1"))
        g.engine.restore(EngineStateJson.decode(json))
        g.fix(210, off(0.0, 25.0))
        assertEquals(190_000L, g.engine.snapshot().visit!!.possibleInsideMs)
    }
}
