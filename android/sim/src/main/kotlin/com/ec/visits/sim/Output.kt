package com.ec.visits.sim

import com.ec.visits.engine.EngineEvent
import com.ec.visits.engine.Json
import com.ec.visits.engine.VisitStatus
import com.ec.visits.engine.WireFormat
import java.io.File
import java.util.Locale

object Output {
    fun truthTree(truth: List<TruthVisit>): List<Map<String, Any?>> = truth.map { v ->
        linkedMapOf<String, Any?>(
            "site_id" to v.siteId,
            "lot_arrive_ms" to v.parkMs,
            "lot_depart_ms" to v.leaveMs,
            "inside_intervals" to v.intervals.map { listOf(it.first, it.second) },
            "inside_seconds" to v.intervals.sumOf { (it.second - it.first) / 1000L },
        )
    }

    fun batchJson(key: String, events: List<EngineEvent>, sentAtMs: Long, tzOffsetMin: Int): String =
        WireFormat.batchToJson(uuid("$key-batch"), sentAtMs, events, uuidSequence("$key-event"), tzOffsetMin)

    fun writeScenario(r: ScenarioResult, dir: File) {
        dir.mkdirs()
        val s = r.scenario
        val end = s.trace.samples.lastOrNull()?.tMs ?: Scenarios.T0
        File(dir, "events.json").writeText(batchJson(s.key, r.events, end, Scenarios.TZ_OFFSET_MIN))
        val truth = linkedMapOf<String, Any?>(
            "scenario" to s.key,
            "title" to s.title,
            "expected" to s.expected,
            "tz_offset_min" to Scenarios.TZ_OFFSET_MIN,
            "visits" to truthTree(r.truth),
        )
        File(dir, "truth.json").writeText(Json.write(truth))
    }

    private fun err(x: Double?): String = if (x == null) "-" else String.format(Locale.ROOT, "%+.0f", x)

    fun formatTable(results: List<ScenarioResult>): String {
        val sb = StringBuilder()
        val fmt = "%-2s %-11s %-39s %-31s %-38s %8s %8s %9s %9s%n"
        sb.append(
            String.format(
                Locale.ROOT, fmt, "id", "profile", "scenario", "expected", "actual status",
                "inside_s", "truth_s", "start_err", "end_err",
            ),
        )
        for (r in results) {
            sb.append(
                String.format(
                    Locale.ROOT, fmt, r.scenario.key, r.scenario.opts.profile.name, r.scenario.title,
                    r.scenario.expected, r.actualLabel(), r.engineInsideS.toString(), r.truthInsideS.toString(),
                    err(r.insideStartErrS()), err(r.insideEndErrS()),
                ),
            )
        }
        sb.append("errors in seconds: engine inside start/end minus ground-truth door-in/door-out (first start, last end)")
        sb.append(System.lineSeparator())
        return sb.toString()
    }

    /**
     * One-line summary: engine visit statuses, plus per scenario "missed" (truth inside > 0 but engine
     * inside 0) and "false inside" (engine inside > 0 but truth inside 0).
     */
    fun summaryLine(results: List<ScenarioResult>): String {
        val visits = results.flatMap { it.visits }
        fun count(s: VisitStatus) = visits.count { it.status == s }
        val missed = results.count { it.truthInsideS > 0 && it.engineInsideS == 0L }
        // the worst error: the rep went in but every engine visit says LOT_ONLY (or there is none)
        val accused = results.count { r -> r.truthInsideS > 0 && r.visits.all { it.status == VisitStatus.LOT_ONLY } }
        val falseInside = results.count { it.truthInsideS == 0L && it.engineInsideS > 0 }
        val falsePossible = results.count { it.isFalsePossible() }
        return "summary: CONFIRMED=${count(VisitStatus.CONFIRMED)} UNVERIFIED=${count(VisitStatus.UNVERIFIED)} " +
            "LOT_ONLY=${count(VisitStatus.LOT_ONLY)} TRACKING_GAP=${count(VisitStatus.TRACKING_GAP)} " +
            "missed=$missed lot_only_when_inside=$accused false_inside=$falseInside " +
            "false_possible=$falsePossible (scenarios=${results.size})"
    }
}
