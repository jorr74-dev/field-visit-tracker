package com.ec.visits.sim

import com.ec.visits.engine.VisitStatus
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Scenarios m-ac over 30 seeds. Prints the per-scenario tally, then asserts only safety properties and the
 * F4 requirements:
 * - zero inside seconds on the no-entry scenarios p, r, s, t, u, v, aa on every seed;
 * - n, w, y never LOT_ONLY (or with no visit) on any seed;
 * - y emits a TABLET_IN_USE proposal containing the store AP on every seed;
 * - z CONFIRMED with inside time within 90 s of truth on at least 27/30 seeds;
 * - aa never emits a TABLET_IN_USE proposal;
 * - ab never CONFIRMED with more than 5 inside minutes;
 * - ac exactly one visit with inside time within 3 min of truth on every seed;
 * - (F5) ad one visit, inside time > 0, never LOT_ONLY; ae zero inside seconds and no proposal;
 * - (F6) af never LOT_ONLY; ah exactly one visit with one inside interval, not LOT_ONLY;
 *   ag (no tablet) and ab sidewalk seeding are printed, not asserted (residual worst case / accepted weakness);
 * - (F7) ai (handling the tablet in the car: spurious steps) zero inside seconds and no proposal; ag is also
 *   printed with the step detector disabled;
 * - (F8) aj zero inside seconds at store B and no proposal; ak inside time at most 180 s over truth (max printed);
 *   al and an never LOT_ONLY (an's shortfall printed); am zero inside seconds (statuses/proposals printed).
 * - (F9) the table prints max_overrun_s per scenario (largest engine-inside minus truth-inside across seeds).
 * - (F11, R5) ao never LOT_ONLY; ap shortfall <= 120 s; aq CONFIRMED with shortfall <= 120 s; ar as ah.
 * If a property fails on some seed, the scenario is not adjusted: the failure is the finding.
 */
class MultiSeedTest {
    private val seeds = 30

    @Test
    fun safetyPropertiesHoldOnEverySeed() {
        val violations = ArrayList<String>()
        var zGood = 0
        val zBad = ArrayList<String>()
        var abProposals = 0
        val agStatuses = ArrayList<String>()
        val akOverruns = ArrayList<Long>()
        val anShortfalls = ArrayList<Long>()
        val amProposals = ArrayList<Long>()
        val aoStatuses = ArrayList<String>()
        val apShortfalls = ArrayList<Long>()
        val aqShortfalls = ArrayList<Long>()
        val rows = MultiSeed.run(RealisticScenarios.KEYS, seeds) { key, seed, r ->
            when (key) {
                "y" -> {
                    val p = r.tabletProposals
                    if (p.none { RealisticScenarios.SMALL_AP in it.bssids }) {
                        violations.add("y seed $seed: no TABLET_IN_USE proposal with the store AP (${r.actualLabel()})")
                    }
                }
                "z" -> {
                    val ok = r.visits.size == 1 && r.visits[0].status == VisitStatus.CONFIRMED &&
                        abs(r.engineInsideS - r.truthInsideS) <= 90
                    if (ok) zGood++ else zBad.add("seed $seed: ${r.actualLabel()} inside ${r.engineInsideS} vs ${r.truthInsideS}")
                }
                "aa" -> if (r.tabletProposals.isNotEmpty()) {
                    violations.add("aa seed $seed: TABLET_IN_USE proposal from the car ${r.tabletProposals}")
                }
                "ab" -> if (r.visits.any { it.status == VisitStatus.CONFIRMED && it.insideSeconds > 300 }) {
                    violations.add("ab seed $seed: CONFIRMED with ${r.engineInsideS} s inside from the sidewalk")
                }
                "ac" -> if (r.visits.size != 1 || abs(r.engineInsideS - r.truthInsideS) > 180) {
                    violations.add("ac seed $seed: ${r.actualLabel()} inside ${r.engineInsideS} vs ${r.truthInsideS}")
                }
                "ad" -> if (r.visits.size != 1 || r.visits[0].status == VisitStatus.LOT_ONLY || r.engineInsideS <= 0L) {
                    violations.add("ad seed $seed: fetching samples split or lost the visit: ${r.actualLabel()} inside ${r.engineInsideS}")
                }
                "ae" -> if (r.tabletProposals.isNotEmpty()) {
                    violations.add("ae seed $seed: TABLET_IN_USE proposal from the car ${r.tabletProposals}")
                }
                "ag" -> agStatuses.add(r.visits.joinToString("+") { it.status.name }.ifEmpty { "none" })
                "ai" -> if (r.tabletProposals.isNotEmpty()) {
                    violations.add("ai seed $seed: TABLET_IN_USE proposal from the car (spurious steps) ${r.tabletProposals}")
                }
                "ah" -> {
                    val intervals = r.visits.sumOf { it.insideIntervals.size }
                    if (r.visits.size != 1 || intervals != 1 || r.visits[0].status == VisitStatus.LOT_ONLY) {
                        violations.add("ah seed $seed: late IN_VEHICLE cut or lost the visit: ${r.actualLabel()} inside ${r.engineInsideS}")
                    }
                }
                "aj" -> {
                    // F8: inside time overlapping the stay at store B (after the re-park) must be zero
                    val repark = r.scenario.markMs.getValue("repark")
                    val atB = r.visits.flatMap { it.insideIntervals }.sumOf { (s, e) -> maxOf(0L, e - maxOf(s, repark)) } / 1000L
                    if (atB > 0L || r.tabletProposals.isNotEmpty()) {
                        violations.add("aj seed $seed: $atB s inside at B / proposals ${r.tabletProposals} (${r.actualLabel()})")
                    }
                }
                "ak" -> {
                    val overrun = r.engineInsideS - r.truthInsideS
                    akOverruns.add(overrun)
                    if (overrun > 180L) violations.add("ak seed $seed: inside time exceeds truth by $overrun s (${r.actualLabel()})")
                }
                "am" -> amProposals.add(r.tabletProposals.size.toLong())
                "an" -> anShortfalls.add(r.truthInsideS - r.engineInsideS)
                // F11 (R5): ao never LOT_ONLY (checked below with n/w/y); ap not cut; aq CONFIRMED, small shortfall;
                // ar (ah with the app's event time) one visit, one interval, not LOT_ONLY
                "ao" -> aoStatuses.add(r.visits.joinToString("+") { it.status.name }.ifEmpty { "none" })
                "ap" -> {
                    val shortfall = r.truthInsideS - r.engineInsideS
                    apShortfalls.add(shortfall)
                    if (shortfall > 120L) violations.add("ap seed $seed: inside cut short by $shortfall s (${r.actualLabel()})")
                }
                "aq" -> {
                    val shortfall = r.truthInsideS - r.engineInsideS
                    aqShortfalls.add(shortfall)
                    if (r.visits.size != 1 || r.visits[0].status != VisitStatus.CONFIRMED || shortfall > 120L) {
                        violations.add("aq seed $seed: ${r.actualLabel()} shortfall $shortfall s")
                    }
                }
                "ar" -> {
                    val intervals = r.visits.sumOf { it.insideIntervals.size }
                    if (r.visits.size != 1 || intervals != 1 || r.visits[0].status == VisitStatus.LOT_ONLY) {
                        violations.add("ar seed $seed: late IN_VEHICLE (event time) cut or lost the visit: ${r.actualLabel()} inside ${r.engineInsideS}")
                    }
                }
                else -> Unit
            }
            if (key == "ab" && r.tabletProposals.isNotEmpty()) abProposals++
            Unit // keeps the when above a statement
        }
        println(MultiSeed.format(rows, seeds))
        println("z: CONFIRMED with inside within 90 s of truth on $zGood/$seeds seeds; misses: $zBad")
        // F6 (N3): not asserted on purpose; the server must not promote a TABLET_IN_USE proposal on its own
        println("ab: TABLET_IN_USE proposals from the sidewalk under the canopy on $abProposals/$seeds seeds: " +
            "KNOWN, ACCEPTED weakness, handled server-side (no assertion)")
        val agLotOnly = agStatuses.count { it == "LOT_ONLY" || it == "none" }
        println("ag (residual worst case, car 3 m from door, missed walk, no tablet), WITH step detector: " +
            "LOT_ONLY/none on $agLotOnly/$seeds seeds (statuses: $agStatuses)")
        // F7: the same 30 seeds without step-detector events, so the detector's effect is visible (print only)
        val agNoSteps = (0 until seeds).map { seed ->
            val r = Scenarios.run(RealisticScenarios.withoutSteps(RealisticScenarios.ag(seed.toLong())))
            r.visits.joinToString("+") { it.status.name }.ifEmpty { "none" }
        }
        println("ag WITHOUT step detector (--no-steps): LOT_ONLY/none on " +
            "${agNoSteps.count { it == "LOT_ONLY" || it == "none" }}/$seeds seeds (statuses: $agNoSteps)")
        println("aa/ae (tablet in the car): status counts in the table above; F6 N1 makes them UNVERIFIED by design")
        println("ak (sat in the car at the glass, 30 m accuracy): max inside overrun ${akOverruns.maxOrNull()} s " +
            "(per seed: $akOverruns)")
        println("am (step bursts in the car at the glass): TABLET proposals per seed $amProposals; statuses in the table")
        println("an (false IN_VEHICLE at the counter, the cost of F8 item 2): inside shortfall vs truth max " +
            "${anShortfalls.maxOrNull()} s, mean ${if (anShortfalls.isEmpty()) 0 else anShortfalls.sum() / anShortfalls.size} s " +
            "(per seed: $anShortfalls)")
        println("ao (R5 H-A, IN_VEHICLE at the counter after a step release): statuses $aoStatuses")
        println("ap (glass-front counter at the parked level): shortfall max ${apShortfalls.maxOrNull()} s (per seed: $apShortfalls)")
        println("aq (browsing steps every 20 s, drive at once): shortfall max ${aqShortfalls.maxOrNull()} s (per seed: $aqShortfalls)")
        val byKey = rows.associateBy { it.key }
        for (k in listOf("p", "r", "s", "t", "u", "v", "aa", "ae", "ai", "am")) {
            val r = byKey.getValue(k)
            if (r.falseInside > 0) {
                violations.add("$k: engine inside time on ${r.falseInside}/$seeds seeds (max ${r.maxFalseInsideS} s; seeds ${r.falseInsideSeeds})")
            }
        }
        for (k in listOf("n", "w", "y", "ad", "af", "al", "an", "ao")) {
            val r = byKey.getValue(k)
            if (r.lotOnlyWhenInside > 0) {
                violations.add("$k: real visit LOT_ONLY/none on ${r.lotOnlyWhenInside}/$seeds seeds (seeds ${r.lotOnlyWhenInsideSeeds})")
            }
        }
        if (zGood < 27) violations.add("z: only $zGood/$seeds seeds CONFIRMED within 90 s (need 27)")
        assertTrue(violations.isEmpty(), "violations:\n" + violations.joinToString("\n"))
    }
}
