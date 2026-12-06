package com.ec.visits.app.calib

import com.ec.visits.engine.Json
import com.ec.visits.engine.JsonNumber
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Debug-only: the calibration line serialisers. */
class CalibLinesTest {

    private val t = 1_795_000_000_000L
    private val wall = t + 1_234L

    private fun obj(line: String): Map<*, *> {
        assertTrue(!line.contains('\n'), "one object per line")
        return Json.parse(line) as Map<*, *>
    }

    private fun num(m: Map<*, *>, k: String): Double = (m[k] as JsonNumber).toDouble()

    private fun assertEnvelope(m: Map<*, *>, type: String) {
        assertEquals(type, m["type"])
        assertEquals(t.toString(), m["t_ms"].toString())
        assertEquals(wall.toString(), m["wall_ms"].toString())
    }

    @Test
    fun fileNameUsesLocalTime() {
        val az = ZoneId.of("America/Phoenix")
        val ms = LocalDateTime.of(2026, 11, 23, 7, 5, 9).atZone(az).toInstant().toEpochMilli()
        assertEquals("calib-20261123-070509.jsonl", CalibLines.fileName(ms, az))
    }

    @Test
    fun autoStopAfterThreeHours() {
        assertTrue(!CalibLines.shouldAutoStop(1_000L, 1_000L + 3 * 3_600_000L - 1))
        assertTrue(CalibLines.shouldAutoStop(1_000L, 1_000L + 3 * 3_600_000L))
    }

    @Test
    fun header() {
        val m = obj(CalibLines.header(t, wall, "0.1.0", "SM-X210", 34, 42L, true))
        assertEnvelope(m, "header")
        assertEquals("SM-X210", m["device_model"])
        assertEquals(true, m["step_sensor"])
        assertEquals("42", m["wall_minus_elapsed_ms"].toString())
    }

    @Test
    fun fixKeepsEverythingAndNullsMissingValues() {
        val m = obj(CalibLines.fix(t, wall, t - 900L, 33.5812108, -111.8788535, 7.5f, 0.4f, true, "fused", false))
        assertEnvelope(m, "fix")
        assertEquals(33.5812108, num(m, "lat"))
        assertEquals(-111.8788535, num(m, "lon"))
        assertEquals(7.5, num(m, "accuracy_m"))
        assertEquals(0.4f.toDouble(), num(m, "speed_mps"), 1e-6)
        assertEquals(true, m["has_speed"])
        assertEquals("fused", m["provider"])
        assertEquals((t - 900L).toString(), m["location_time_ms"].toString())
        val n = obj(CalibLines.fix(t, wall, t, 1.0, 2.0, null, 3.0f, false, null, true))
        assertNull(n["accuracy_m"])
        assertNull(n["speed_mps"], "no speed without hasSpeed")
        assertEquals(false, n["has_speed"])
        assertNull(n["provider"])
        assertEquals(true, n["mock"])
        assertNull(obj(CalibLines.fix(t, wall, t, 1.0, 2.0, Float.NaN, null, true, "gps", false))["accuracy_m"])
    }

    @Test
    fun gnssSummaryAndFullList() {
        val m = obj(
            CalibLines.gnss(
                t, wall,
                floatArrayOf(40f, 0f, 35f, 30f, 25f, 20f),
                booleanArrayOf(true, false, true, true, false, false),
            ),
        )
        assertEnvelope(m, "gnss")
        assertEquals("6", m["satellites"].toString())
        assertEquals("5", m["sats_with_signal"].toString())
        assertEquals("3", m["used"].toString())
        assertEquals((40.0 + 35.0 + 30.0 + 25.0) / 4.0, num(m, "top4_mean_cn0"), 1e-4)
        assertEquals(listOf(40.0, 0.0, 35.0, 30.0, 25.0, 20.0), (m["cn0"] as List<*>).map { (it as JsonNumber).toDouble() })
        // No satellite with signal: counts are zero and the mean is null, the list is still written.
        val none = obj(CalibLines.gnss(t, wall, floatArrayOf(0f, 0f), booleanArrayOf(false, false)))
        assertEquals("0", none["sats_with_signal"].toString())
        assertNull(none["top4_mean_cn0"])
        assertEquals(2, (none["cn0"] as List<*>).size)
    }

    @Test
    fun stepActivityScreenLabelStop() {
        val s = obj(CalibLines.step(t, wall, 123_456_789_000L, t - 3_000L))
        assertEnvelope(s, "step")
        assertEquals("123456789000", s["sensor_timestamp_ns"].toString())
        assertEquals((t - 3_000L).toString(), s["sensor_t_ms"].toString())

        val a = obj(CalibLines.activity(t, wall, "IN_VEHICLE", "ENTER", t - 40_000L))
        assertEnvelope(a, "activity")
        assertEquals("IN_VEHICLE", a["activity"])
        assertEquals("ENTER", a["transition"])
        assertEquals((t - 40_000L).toString(), a["event_t_ms"].toString())

        val sc = obj(CalibLines.screen(t, wall, "USER_PRESENT", true))
        assertEnvelope(sc, "screen")
        assertEquals("USER_PRESENT", sc["event"])
        assertEquals(true, sc["in_use"])
        assertNull(obj(CalibLines.screen(t, wall, "SCREEN_ON", null))["in_use"])

        val l = obj(CalibLines.label(t, wall, CalibLabel.WALKING_TO_DOOR))
        assertEnvelope(l, "label")
        assertEquals("WALKING_TO_DOOR", l["label"])
        assertEquals("WALKING TO DOOR", l["text"])

        val st = obj(CalibLines.stop(t, wall, "3 hour limit"))
        assertEnvelope(st, "stop")
        assertEquals("3 hour limit", st["reason"])
    }

    @Test
    fun wifiHasBssidRssiFrequencyAndNoSsid() {
        val line = CalibLines.wifi(t, wall, listOf(WifiRow("A4:5E:60:11:22:33", -55, 2437), WifiRow("da:a1:19:44:55:66", -71, 5180)))
        val m = obj(line)
        assertEnvelope(m, "wifi")
        assertEquals("2", m["count"].toString())
        val first = (m["results"] as List<*>)[0] as Map<*, *>
        assertEquals("a4:5e:60:11:22:33", first["bssid"])
        assertEquals("-55", first["rssi_dbm"].toString())
        assertEquals("2437", first["frequency_mhz"].toString())
        assertEquals(setOf("bssid", "rssi_dbm", "frequency_mhz"), first.keys)
        assertTrue(!line.contains("\"ssid\""), "never an SSID key")
    }

    @Test
    fun engineStateLine() {
        val m = obj(
            CalibLines.engine(
                t, wall, "fix", "INSIDE", "s_alpha", "v1", 0.83f, "INSIDE", t - 60_000L, t - 5_000L,
                listOf("TRANSITION:INSIDE_ENTER", "TRACK_SAMPLE"),
            ),
        )
        assertEnvelope(m, "engine")
        assertEquals("fix", m["input"])
        assertEquals("INSIDE", m["state"])
        assertEquals("s_alpha", m["site_id"])
        assertEquals(0.83f.toDouble(), num(m, "score"), 1e-6)
        assertEquals(listOf("TRANSITION:INSIDE_ENTER", "TRACK_SAMPLE"), m["events"])
        val idle = obj(CalibLines.engine(t, wall, "tick", "IDLE", null, null, null, "FAR", null, null, emptyList()))
        assertNull(idle["site_id"])
        assertNull(idle["score"])
        assertEquals(emptyList<Any?>(), idle["events"])
    }

    @Test
    fun engineLineCarriesTheDebugSnapshot() {
        val m = obj(
            CalibLines.engine(
                t, wall, "gnss", "ON_LOT", "s_alpha", "v1", 0.4f, "NEAR", null, null, emptyList(),
                mapOf("vehicle_latched" to "true", "armed" to "false", "parked_level_db" to "31.5"),
            ),
        )
        val d = m["debug"] as Map<*, *>
        assertEquals("true", d["vehicle_latched"])
        assertEquals("false", d["armed"])
        assertEquals("31.5", d["parked_level_db"])
        // Keys are written in a stable (sorted) order.
        assertEquals(listOf("armed", "parked_level_db", "vehicle_latched"), d.keys.toList())
        // Without a snapshot the field is an empty object, not missing.
        val none = obj(CalibLines.engine(t, wall, "tick", "IDLE", null, null, null, "FAR", null, null, emptyList()))
        assertEquals(emptyMap<Any?, Any?>(), none["debug"])
    }

    @Test
    fun recordingFileNames() {
        assertTrue(CalibLines.isRecordingFile("calib-20261123-070509.jsonl"))
        assertTrue(!CalibLines.isRecordingFile("calib-20261123-070509.jsonl.tmp"))
        assertTrue(!CalibLines.isRecordingFile("sites.json"))
        assertTrue(!CalibLines.isRecordingFile("engine_state.json"))
    }

    @Test
    fun privacyNoticeIsThePlainWordsOne() {
        assertEquals(
            "This file contains your location trace and nearby Wi-Fi hardware addresses. " +
                "It stays on this tablet until you share it.",
            CalibLines.PRIVACY_NOTICE,
        )
    }

    @Test
    fun countsPerKindAndNoStepSensor() {
        val c = CalibCounts()
        repeat(3) { c.add(CalibCounts.Kind.FIX) }
        c.add(CalibCounts.Kind.GNSS)
        c.add(CalibCounts.Kind.LABEL)
        assertEquals(3, c.get(CalibCounts.Kind.FIX))
        assertEquals(
            listOf("Fixes: 3", "GNSS: 1", "Steps: 0", "Activity: 0", "Wi-Fi: 0", "Labels: 1"),
            c.summary(hasStepSensor = true),
        )
        assertEquals("Steps: NO STEP SENSOR", c.summary(hasStepSensor = false)[2])
        c.reset()
        assertEquals(0, c.get(CalibCounts.Kind.FIX))
    }

    @Test
    fun labelsAreThePlainTextOnes() {
        assertEquals(
            listOf("IN CAR DRIVING", "IN CAR PARKED", "WALKING TO DOOR", "AT DOOR OUTSIDE", "INSIDE STORE", "WALKING TO CAR"),
            CalibLabel.values().map { it.text },
        )
    }
}
