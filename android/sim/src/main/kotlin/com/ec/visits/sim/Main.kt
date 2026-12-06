package com.ec.visits.sim

import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """usage:
  sim --out <dir> [--profile favourable|realistic] [--scenario <a..r>]
      (default: both profiles; favourable = scenarios a-l, realistic = m-x)
  sim --seeds <n> [--scenario <m..ai>]  realistic scenarios over n seeds: status counts, missed, false inside
  add --no-steps to any of the above to disable step-detector events (tablets without the sensor)
  add --car-bursts <perMin> to override the parked-car step-burst rate of every realistic scenario (0 = none)
  sim --day --sites <sites.json> [--start-ms <epoch ms>] [--seed <n>] [--stops <n>] --out <dir>"""

fun parseArgs(args: Array<String>): Map<String, String> {
    val m = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--")) {
            val key = a.substring(2)
            if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                m[key] = args[i + 1]
                i += 2
            } else {
                m[key] = "true"
                i += 1
            }
        } else {
            i += 1
        }
    }
    return m
}

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    if (opts.containsKey("help")) {
        println(USAGE)
        return
    }
    val out = File(opts["out"] ?: "build/sim")
    if (opts.containsKey("day")) {
        val sites = opts["sites"]
        if (sites == null) {
            System.err.println("--day needs --sites <sites.json>\n$USAGE")
            exitProcess(2)
        }
        val startMs = opts["start-ms"]?.toLongOrNull() ?: Scenarios.T0
        val seed = opts["seed"]?.toLongOrNull() ?: 7L
        val stops = opts["stops"]?.toIntOrNull() ?: 6
        DayMode.runCli(File(sites), startMs, seed, stops, File(out, "day"))
        return
    }
    val only = opts["scenario"]
    // F7: --no-steps simulates a tablet without a hardware step detector
    val noSteps = opts.containsKey("no-steps")
    // F10: --car-bursts <perMin> overrides the parked-car step-burst rate of every REALISTIC scenario (0 = none)
    val carBursts = opts["car-bursts"]?.let { raw ->
        val v = raw.toDoubleOrNull()
        if (v == null || v.isNaN() || v < 0.0) {
            System.err.println("--car-bursts needs a number >= 0 (bursts per parked minute)\n$USAGE")
            exitProcess(2)
        }
        v
    }
    val transform: (Scenario) -> Scenario = { s ->
        val a = if (noSteps) RealisticScenarios.withoutSteps(s) else s
        if (carBursts != null) RealisticScenarios.withCarBursts(a, carBursts) else a
    }
    if (carBursts != null) println("car bursts: $carBursts per parked minute (REALISTIC scenarios)")
    val seeds = opts["seeds"]?.toIntOrNull()
    if (seeds != null && seeds > 0) {
        val keys = if (only != null) listOf(only) else RealisticScenarios.KEYS
        print(MultiSeed.format(MultiSeed.run(keys, seeds, transform), seeds))
        return
    }
    val profile = opts["profile"]
    val scenarios = when {
        only != null -> listOf(Scenarios.byKey(only))
        profile == null -> Scenarios.all()
        NoiseProfile.byName(profile).realistic -> Scenarios.realistic()
        else -> Scenarios.favourable()
    }.map(transform)
    val results = scenarios.map { Scenarios.run(it) }
    for (r in results) Output.writeScenario(r, File(out, r.scenario.key))
    print(Output.formatTable(results))
    println(Output.summaryLine(results))
    println("wrote ${results.size} scenario(s) to ${out.absoluteFile.normalize().path}")
}
