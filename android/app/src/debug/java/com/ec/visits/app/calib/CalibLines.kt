package com.ec.visits.app.calib

import com.ec.visits.app.core.GnssMath
import com.ec.visits.engine.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Debug builds only. Ground-truth labels the tester taps while recording. */
enum class CalibLabel(val text: String) {
    IN_CAR_DRIVING("IN CAR DRIVING"),
    IN_CAR_PARKED("IN CAR PARKED"),
    WALKING_TO_DOOR("WALKING TO DOOR"),
    AT_DOOR_OUTSIDE("AT DOOR OUTSIDE"),
    INSIDE_STORE("INSIDE STORE"),
    WALKING_TO_CAR("WALKING TO CAR"),
}

/**
 * F11: running line counts per kind, so the tester can see every sensor producing data before
 * driving off. Written on the recorder thread, read by the screen.
 */
class CalibCounts {
    enum class Kind(val label: String) { FIX("Fixes"), GNSS("GNSS"), STEP("Steps"), ACTIVITY("Activity"), WIFI("Wi-Fi"), LABEL("Labels") }

    private val counts = Array(Kind.values().size) { java.util.concurrent.atomic.AtomicInteger(0) }

    fun add(kind: Kind) {
        counts[kind.ordinal].incrementAndGet()
    }

    fun get(kind: Kind): Int = counts[kind.ordinal].get()

    fun reset() {
        for (c in counts) c.set(0)
    }

    /** One line per kind, e.g. "Fixes: 12"; steps read "NO STEP SENSOR" when the device has none. */
    fun summary(hasStepSensor: Boolean): List<String> = Kind.values().map { k ->
        if (k == Kind.STEP && !hasStepSensor) "${k.label}: NO STEP SENSOR" else "${k.label}: ${get(k)}"
    }
}

/** One Wi-Fi scan result as recorded: BSSID, RSSI, frequency. Never an SSID. */
data class WifiRow(val bssid: String, val rssiDbm: Int, val frequencyMhz: Int)

/**
 * Field-calibration line serialisers (debug builds only). Each function returns one JSON object
 * without a trailing newline; the recorder writes one per line (JSON Lines). Every line has
 * "type", "t_ms" (the tracking single timebase) and "wall_ms" (System.currentTimeMillis()).
 */
object CalibLines {
    const val FORMAT_VERSION = 1

    /** Recording stops by itself after this long. */
    const val MAX_DURATION_MS = 3L * 3_600_000L

    private val NAME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    /** calib-<yyyyMMdd-HHmmss>.jsonl in the tablet's time zone. */
    fun fileName(wallMs: Long, zone: ZoneId): String =
        "calib-" + NAME_FORMAT.withZone(zone).format(Instant.ofEpochMilli(wallMs)) + ".jsonl"

    fun shouldAutoStop(startElapsedMs: Long, nowElapsedMs: Long): Boolean = nowElapsedMs - startElapsedMs >= MAX_DURATION_MS

    private fun base(type: String, tMs: Long, wallMs: Long): LinkedHashMap<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["type"] = type
        m["t_ms"] = tMs
        m["wall_ms"] = wallMs
        return m
    }

    private fun write(m: Map<String, Any?>): String = Json.write(m)

    /** Finite floats only; anything else is written as null. */
    private fun f(v: Float?): Float? = if (v == null || v.isNaN() || v.isInfinite()) null else v

    fun header(
        tMs: Long, wallMs: Long, appVersion: String, deviceModel: String, androidSdk: Int,
        wallMinusElapsedMs: Long, stepSensor: Boolean,
    ): String {
        val m = base("header", tMs, wallMs)
        m["format"] = FORMAT_VERSION
        m["app_version"] = appVersion
        m["device_model"] = deviceModel
        m["android_sdk"] = androidSdk
        m["wall_minus_elapsed_ms"] = wallMinusElapsedMs
        m["step_sensor"] = stepSensor
        return write(m)
    }

    fun fix(
        tMs: Long, wallMs: Long, locationTimeMs: Long, lat: Double, lon: Double,
        accuracyM: Float?, speedMps: Float?, hasSpeed: Boolean, provider: String?, isMock: Boolean,
    ): String {
        val m = base("fix", tMs, wallMs)
        m["location_time_ms"] = locationTimeMs
        m["lat"] = lat
        m["lon"] = lon
        m["accuracy_m"] = f(accuracyM)
        m["speed_mps"] = if (hasSpeed) f(speedMps) else null
        m["has_speed"] = hasSpeed
        m["provider"] = provider
        m["mock"] = isMock
        return write(m)
    }

    /** One GNSS status callback: counts, top-4 mean and the full per-satellite C/N0 list. */
    fun gnss(tMs: Long, wallMs: Long, cn0DbHz: FloatArray, usedInFix: BooleanArray): String {
        val n = minOf(cn0DbHz.size, usedInFix.size)
        var withSignal = 0
        var used = 0
        val all = ArrayList<Float?>(n)
        for (i in 0 until n) {
            val c = cn0DbHz[i]
            if (!c.isNaN() && !c.isInfinite() && c > 0f) withSignal++
            if (usedInFix[i]) used++
            all.add(f(c))
        }
        val summary = GnssMath.summarize(usedInFix, cn0DbHz)
        val m = base("gnss", tMs, wallMs)
        m["satellites"] = n
        m["sats_with_signal"] = withSignal
        m["used"] = used
        m["top4_mean_cn0"] = summary?.avgCn0DbHzTop4
        m["cn0"] = all
        return write(m)
    }

    /** [sensorTimestampNs] raw SensorEvent.timestamp; [sensorTMs] it on the timebase; t_ms = arrival. */
    fun step(tMs: Long, wallMs: Long, sensorTimestampNs: Long, sensorTMs: Long): String {
        val m = base("step", tMs, wallMs)
        m["sensor_timestamp_ns"] = sensorTimestampNs
        m["sensor_t_ms"] = sensorTMs
        return write(m)
    }

    /** t_ms = arrival; [eventTMs] the transition's own time on the timebase (unclamped). */
    fun activity(tMs: Long, wallMs: Long, activity: String, transition: String, eventTMs: Long): String {
        val m = base("activity", tMs, wallMs)
        m["activity"] = activity
        m["transition"] = transition
        m["event_t_ms"] = eventTMs
        return write(m)
    }

    fun wifi(tMs: Long, wallMs: Long, results: List<WifiRow>): String {
        val m = base("wifi", tMs, wallMs)
        m["count"] = results.size
        m["results"] = results.map {
            linkedMapOf<String, Any?>(
                "bssid" to it.bssid.trim().lowercase(Locale.ROOT),
                "rssi_dbm" to it.rssiDbm,
                "frequency_mhz" to it.frequencyMhz,
            )
        }
        return write(m)
    }

    /** [event] SCREEN_ON / SCREEN_OFF / USER_PRESENT / START; [inUseChange] the resulting in-use change, if any. */
    fun screen(tMs: Long, wallMs: Long, event: String, inUseChange: Boolean?): String {
        val m = base("screen", tMs, wallMs)
        m["event"] = event
        m["in_use"] = inUseChange
        return write(m)
    }

    /**
     * Engine state right after one input ([input]), the events it emitted (type names), and the
     * engine's [debug] snapshot (latch / armed / parked-level state; F11).
     */
    fun engine(
        tMs: Long, wallMs: Long, input: String, state: String, siteId: String?, visitId: String?, score: Float?,
        samplingMode: String, insideSinceMs: Long?, lastInsideEvidenceMs: Long?, events: List<String>,
        debug: Map<String, String> = emptyMap(),
    ): String {
        val m = base("engine", tMs, wallMs)
        m["input"] = input
        m["state"] = state
        m["site_id"] = siteId
        m["visit_id"] = visitId
        m["score"] = f(score)
        m["sampling_mode"] = samplingMode
        m["inside_since_ms"] = insideSinceMs
        m["last_inside_evidence_ms"] = lastInsideEvidenceMs
        m["events"] = events
        val d = LinkedHashMap<String, Any?>()
        for (k in debug.keys.sorted()) d[k] = debug[k]
        m["debug"] = d
        return write(m)
    }

    /** Files this recorder writes (and "Delete recordings" removes): calib-*.jsonl. */
    fun isRecordingFile(name: String): Boolean = name.startsWith("calib-") && name.endsWith(".jsonl")

    /** Shown before Start (F11). */
    const val PRIVACY_NOTICE =
        "This file contains your location trace and nearby Wi-Fi hardware addresses. " +
            "It stays on this tablet until you share it."

    fun label(tMs: Long, wallMs: Long, label: CalibLabel): String {
        val m = base("label", tMs, wallMs)
        m["label"] = label.name
        m["text"] = label.text
        return write(m)
    }

    fun stop(tMs: Long, wallMs: Long, reason: String): String {
        val m = base("stop", tMs, wallMs)
        m["reason"] = reason
        return write(m)
    }
}
