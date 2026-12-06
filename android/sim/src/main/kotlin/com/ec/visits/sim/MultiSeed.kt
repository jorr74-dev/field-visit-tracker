package com.ec.visits.sim

import com.ec.visits.engine.VisitStatus
import java.util.Locale

/** Runs REALISTIC scenarios over many seeds and tallies outcomes per scenario. */
object MultiSeed {
    class Row(val key: String, val title: String) {
        var runs = 0
        val statusCounts = LinkedHashMap<String, Int>()
        var noVisit = 0
        var missed = 0 // truth inside > 0, engine inside 0
        var lotOnlyWhenInside = 0 // truth inside > 0, every engine visit LOT_ONLY (or none)
        var falseInside = 0 // truth inside 0, engine inside > 0
        var maxFalseInsideS = 0L
        var falsePossible = 0 // truth inside 0, engine UNVERIFIED with 0 inside seconds
        var multiVisit = 0
        var tabletProposalRuns = 0 // runs emitting a TABLET_IN_USE Wi-Fi proposal
        /** F9: largest (engine inside - truth inside) seconds across seeds; null until the first run. */
        var maxOverrunS: Long? = null
        val falseInsideSeeds = ArrayList<Long>()
        val lotOnlyWhenInsideSeeds = ArrayList<Long>()

        fun add(seed: Long, r: ScenarioResult) {
            runs++
            if (r.tabletProposals.isNotEmpty()) tabletProposalRuns++
            if (r.visits.isEmpty()) noVisit++
            if (r.visits.size > 1) multiVisit++
            for (v in r.visits) statusCounts[v.status.name] = (statusCounts[v.status.name] ?: 0) + 1
            if (r.truthInsideS > 0 && r.engineInsideS == 0L) missed++
            if (r.isLotOnlyWhenInside()) {
                lotOnlyWhenInside++
                lotOnlyWhenInsideSeeds.add(seed)
            }
            if (r.truthInsideS == 0L && r.engineInsideS > 0) {
                falseInside++
                falseInsideSeeds.add(seed)
                if (r.engineInsideS > maxFalseInsideS) maxFalseInsideS = r.engineInsideS
            }
            if (r.isFalsePossible()) falsePossible++
            val overrun = r.engineInsideS - r.truthInsideS
            val m = maxOverrunS
            if (m == null || overrun > m) maxOverrunS = overrun
        }

        fun count(s: VisitStatus): Int = statusCounts[s.name] ?: 0
    }

    /** Runs [keys] over seeds 0 until [seeds]; [onRun] sees every individual result (for custom checks). */
    fun run(
        keys: List<String>,
        seeds: Int,
        transform: (Scenario) -> Scenario = { it },
        onRun: (key: String, seed: Long, r: ScenarioResult) -> Unit = { _, _, _ -> },
    ): List<Row> = keys.map { key ->
        val row = Row(key, RealisticScenarios.byKey(key, 0L).title)
        for (seed in 0 until seeds) {
            val r = Scenarios.run(transform(RealisticScenarios.byKey(key, seed.toLong())))
            row.add(seed.toLong(), r)
            onRun(key, seed.toLong(), r)
        }
        row
    }

    fun format(rows: List<Row>, seeds: Int): String {
        val sb = StringBuilder()
        val fmt = "%-3s %-40s %5s %5s %5s %4s %5s %6s %8s %11s %9s %8s %9s %13s%n"
        sb.append("multi-seed: $seeds seed(s) per scenario (REALISTIC profile)\n")
        sb.append(
            String.format(
                Locale.ROOT, fmt, "id", "scenario", "CONF", "UNVER", "LOT", "GAP", "none",
                "missed", "lot_when", "false_insd", "max_fi_s", "false_ps", "proposals", "max_overrun_s",
            ),
        )
        for (r in rows) {
            sb.append(
                String.format(
                    Locale.ROOT, fmt, r.key, r.title.take(40), r.count(VisitStatus.CONFIRMED).toString(),
                    r.count(VisitStatus.UNVERIFIED).toString(), r.count(VisitStatus.LOT_ONLY).toString(),
                    r.count(VisitStatus.TRACKING_GAP).toString(), r.noVisit.toString(), r.missed.toString(),
                    r.lotOnlyWhenInside.toString(), r.falseInside.toString(), r.maxFalseInsideS.toString(),
                    r.falsePossible.toString(), r.tabletProposalRuns.toString(),
                    (r.maxOverrunS ?: 0L).toString(),
                ),
            )
        }
        sb.append("proposals = runs emitting a TABLET_IN_USE Wi-Fi proposal; ")
        sb.append("lot_when = truth went inside but every engine visit was LOT_ONLY (or none); ")
        sb.append("false_insd = runs with engine inside time on a no-entry truth; false_ps = UNVERIFIED with 0 inside on a no-entry truth; ")
        sb.append("max_overrun_s = largest engine-inside minus truth-inside (s) across seeds (negative = always short)\n")
        return sb.toString()
    }
}
