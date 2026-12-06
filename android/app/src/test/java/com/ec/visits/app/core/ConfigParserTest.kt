package com.ec.visits.app.core

import com.ec.visits.engine.EngineConfig
import org.junit.Test
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigParserTest {

    @Test
    fun parsesFullServerConfig() {
        val text = """
            {"work_days": [1,2,3,4,5], "work_start": "06:30", "work_end": "18:15", "heartbeat_interval_s": 600,
             "engine": {"near_radius_m": 500, "stop_speed_mps": 1.2, "lot_arrive_dwell_s": 40,
                        "inside_enter_score": 0.75, "inside_exit_score": 0.25, "inside_enter_dwell_s": 50,
                        "inside_exit_dwell_s": 70, "score_ema_alpha": 0.4, "lot_depart_grace_s": 100,
                        "gap_timeout_s": 310, "gap_close_visit_s": 2800, "ambiguous_margin_score": 0.2,
                        "cn0_drop_db": 7.5, "wifi_strong_dbm": -68, "wifi_learn_min_dbm": -60,
                        "wifi_learn_min_scans": 4, "wifi_learn_min_inside_s": 400, "track_sample_min_interval_s": 20}}
        """.trimIndent()
        val c = assertNotNull(ConfigParser.parse(text))
        assertEquals(setOf(1, 2, 3, 4, 5), c.workDays)
        assertEquals(390, c.workStartMin)
        assertEquals(1095, c.workEndMin)
        assertEquals(600, c.heartbeatIntervalS)
        val e = c.engine
        assertEquals(500.0, e.nearRadiusM)
        assertEquals(1.2, e.stopSpeedMps)
        assertEquals(40, e.lotArriveDwellS)
        assertEquals(0.75, e.insideEnterScore)
        assertEquals(0.25, e.insideExitScore)
        assertEquals(50, e.insideEnterDwellS)
        assertEquals(70, e.insideExitDwellS)
        assertEquals(0.4, e.scoreEmaAlpha)
        assertEquals(100, e.lotDepartGraceS)
        assertEquals(310, e.gapTimeoutS)
        assertEquals(2800, e.gapCloseVisitS)
        assertEquals(0.2, e.ambiguousMarginScore)
        assertEquals(7.5, e.cn0DropDb)
        assertEquals(-68, e.wifiStrongDbm)
        assertEquals(-60, e.wifiLearnMinDbm)
        assertEquals(4, e.wifiLearnMinScans)
        assertEquals(400, e.wifiLearnMinInsideS)
        assertEquals(20, e.trackSampleMinIntervalS)
    }

    @Test
    fun missingFieldsTakeDefaults() {
        val c = assertNotNull(ConfigParser.parse("{}"))
        assertEquals(AppConfig.DEFAULT, c)
    }

    @Test
    fun partialEngineOverridesKeepOtherDefaults() {
        val c = assertNotNull(ConfigParser.parse("""{"engine": {"near_radius_m": 300}}"""))
        assertEquals(EngineConfig().copy(nearRadiusM = 300.0), c.engine)
    }

    @Test
    fun integerFieldsAcceptWholeFloats() {
        val c = assertNotNull(ConfigParser.parse("""{"engine": {"lot_arrive_dwell_s": 30.0}}"""))
        assertEquals(30, c.engine.lotArriveDwellS)
    }

    @Test
    fun insaneEngineConfigFallsBack() {
        val c = assertNotNull(ConfigParser.parse("""{"engine": {"inside_enter_score": 0.2, "inside_exit_score": 0.5}}"""))
        assertEquals(EngineConfig(), c.engine)
    }

    @Test
    fun badDocumentsReturnNull() {
        assertNull(ConfigParser.parse("not json"))
        assertNull(ConfigParser.parse("[1,2]"))
        assertNull(ConfigParser.parse(null))
    }

    @Test
    fun badValuesFallBackPerField() {
        val c = assertNotNull(
            ConfigParser.parse("""{"work_days": [0, 3, 9], "work_start": "7am", "work_end": "24:00", "heartbeat_interval_s": 5}"""),
        )
        assertEquals(setOf(3), c.workDays)
        assertEquals(AppConfig.DEFAULT.workStartMin, c.workStartMin)
        assertEquals(AppConfig.DEFAULT.workEndMin, c.workEndMin)
        assertEquals(ConfigParser.MIN_HEARTBEAT_S, c.heartbeatIntervalS)
    }

    // ---- F6 item 2: every EngineConfig field is read from the server's engine object

    /** Listed explicitly: a new engine field without an entry here (and a parser mapping) fails. */
    private val expectedEngineKeys = listOf(
        "near_radius_m", "stop_speed_mps", "lot_arrive_dwell_s", "inside_enter_score", "inside_exit_score",
        "inside_enter_dwell_s", "inside_exit_dwell_s", "score_ema_alpha", "lot_depart_grace_s", "gap_timeout_s",
        "gap_close_visit_s", "ambiguous_margin_score", "cn0_drop_db", "wifi_strong_dbm", "wifi_learn_min_dbm",
        "wifi_learn_min_scans", "wifi_learn_min_inside_s", "track_sample_min_interval_s",
        "possible_inside_score", "possible_inside_min_s", "possible_inside_run_s", "latch_release_min_m",
        "latch_release_fixes", "latch_release_hold_s", "latch_relatch_fixes", "relatch_stay_s", "tablet_use_min_s",
        "gnss_baseline_min_speed_mps", "seed_min_geo",
        // F7
        "latch_release_steps", "latch_release_steps_window_s",
        // F8
        "armed_latch_after_s",
        // F10
        "parked_drop_db", "parked_return_window_s", "parked_return_db",
    )

    private fun snake(camel: String): String = camel.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()

    private fun engineFields(): List<Field> =
        EngineConfig::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }

    @Test
    fun expectedKeysMatchEveryEngineConfigField() {
        assertEquals(35, expectedEngineKeys.size)
        assertEquals(expectedEngineKeys.sorted(), engineFields().map { snake(it.name) }.sorted())
    }

    @Test
    fun everyEngineKeyIsReadFromTheServer() {
        val defaults = EngineConfig()
        for (f in engineFields()) {
            f.isAccessible = true
            val key = snake(f.name)
            val expected: Any = when (val d = f.get(defaults)) {
                is Double -> d + 0.01
                is Int -> d + 1
                else -> throw AssertionError("unexpected type for $key")
            }
            val c = assertNotNull(ConfigParser.parse("""{"engine": {"$key": $expected}}"""), key)
            assertEquals(expected, f.get(c.engine), "engine key $key is not read")
        }
    }

    // ---- F8 item 6: every key is bounded to the server's range

    @Test
    fun everyKeyHasARangeAndDefaultsLieInsideIt() {
        assertEquals(expectedEngineKeys.sorted(), ConfigParser.ENGINE_RANGES.keys.sorted())
        val defaults = EngineConfig()
        for (f in engineFields()) {
            f.isAccessible = true
            val key = snake(f.name)
            val d = (f.get(defaults) as Number).toDouble()
            val r = ConfigParser.ENGINE_RANGES.getValue(key)
            assertTrue(d >= r.start && d <= r.endInclusive, "default of $key ($d) outside $r")
        }
    }

    @Test
    fun outOfRangeValuesKeepTheCompiledDefault() {
        val defaults = EngineConfig()
        for (f in engineFields()) {
            f.isAccessible = true
            val key = snake(f.name)
            val r = ConfigParser.ENGINE_RANGES.getValue(key)
            val isInt = f.get(defaults) is Int
            val below = if (isInt) (r.start - 1.0).toLong().toString() else (r.start - 0.01).toString()
            val above = if (isInt) (r.endInclusive + 1.0).toLong().toString() else (r.endInclusive + 0.01).toString()
            for (bad in listOf(below, above)) {
                val c = assertNotNull(ConfigParser.parse("""{"engine": {"$key": $bad}}"""), key)
                assertEquals(f.get(defaults), f.get(c.engine), "$key = $bad must keep the default")
            }
        }
    }

    @Test
    fun specificF8Bounds() {
        val c = assertNotNull(
            ConfigParser.parse(
                """{"engine": {"latch_release_steps": 1, "latch_release_steps_window_s": 301,
                   "armed_latch_after_s": 29, "seed_min_geo": 1.5, "near_radius_m": 10, "wifi_strong_dbm": 5}}""",
            ),
        )
        assertEquals(EngineConfig(), c.engine)
        val ok = assertNotNull(
            ConfigParser.parse("""{"engine": {"latch_release_steps": 3, "latch_release_steps_window_s": 300, "armed_latch_after_s": 600}}"""),
        )
        assertEquals(EngineConfig().copy(latchReleaseSteps = 3, latchReleaseStepsWindowS = 300, armedLatchAfterS = 600), ok.engine)
    }

    @Test
    fun specificF10Bounds() {
        val bad = assertNotNull(
            ConfigParser.parse("""{"engine": {"parked_drop_db": 1.9, "parked_return_window_s": 181, "parked_return_db": 3.1}}"""),
        )
        assertEquals(EngineConfig(), bad.engine)
        val ok = assertNotNull(
            ConfigParser.parse("""{"engine": {"parked_drop_db": 6.0, "parked_return_window_s": 60, "parked_return_db": 1.0}}"""),
        )
        assertEquals(EngineConfig().copy(parkedDropDb = 6.0, parkedReturnWindowS = 60, parkedReturnDb = 1.0), ok.engine)
    }

    @Test
    fun parkedReturnMustBeAtLeast1dBBelowParkedDrop() {
        // Both in range, but return 2.0 > drop 2.5 - 1.0: both keep the defaults, other keys survive.
        val c = assertNotNull(
            ConfigParser.parse("""{"engine": {"parked_drop_db": 2.5, "parked_return_db": 2.0, "near_radius_m": 500}}"""),
        )
        assertEquals(EngineConfig().parkedDropDb, c.engine.parkedDropDb)
        assertEquals(EngineConfig().parkedReturnDb, c.engine.parkedReturnDb)
        assertEquals(500.0, c.engine.nearRadiusM)
        // A single key can break the pair against the other's default: return 2.5 vs default drop 3.0.
        val one = assertNotNull(ConfigParser.parse("""{"engine": {"parked_return_db": 2.5}}"""))
        assertEquals(EngineConfig(), one.engine)
        // Exactly 1 dB apart is accepted.
        val ok = assertNotNull(ConfigParser.parse("""{"engine": {"parked_drop_db": 3.0, "parked_return_db": 2.0}}"""))
        assertEquals(2.0, ok.engine.parkedReturnDb)
        assertEquals(3.0, ok.engine.parkedDropDb)
        assertTrue(ConfigParser.parkedPairOk(3.0, 2.0))
        assertTrue(!ConfigParser.parkedPairOk(3.0, 2.01))
        assertTrue(ConfigParser.isSane(EngineConfig()))
        assertTrue(!ConfigParser.isSane(EngineConfig().copy(parkedDropDb = 2.0, parkedReturnDb = 1.5)))
    }

    @Test
    fun unknownKeysIgnoredAndOutOfTypeValuesKeepDefaults() {
        val c = assertNotNull(
            ConfigParser.parse(
                """{"engine": {"no_such_key": 5, "lot_arrive_dwell_s": 30.5, "seed_min_geo": "0.5",
                   "latch_release_fixes": true, "possible_inside_min_s": null, "tablet_use_min_s": 90}}""",
            ),
        )
        assertEquals(EngineConfig().copy(tabletUseMinS = 90), c.engine)
    }

    @Test
    fun trackingEnabledDefaultsToTrue() {
        assertEquals(true, assertNotNull(ConfigParser.parse("{}")).trackingEnabled)
        assertEquals(true, assertNotNull(ConfigParser.parse("""{"tracking_enabled": true}""")).trackingEnabled)
        assertEquals(false, assertNotNull(ConfigParser.parse("""{"tracking_enabled": false}""")).trackingEnabled)
        // Not a boolean: treated as missing.
        assertEquals(true, assertNotNull(ConfigParser.parse("""{"tracking_enabled": "no"}""")).trackingEnabled)
    }

    @Test
    fun lateAndMidnightCrossingHoursParse() {
        val c = assertNotNull(ConfigParser.parse("""{"work_start": "07:00", "work_end": "01:00"}"""))
        assertEquals(420, c.workStartMin)
        assertEquals(60, c.workEndMin)
        val m = assertNotNull(ConfigParser.parse("""{"work_start": "07:00", "work_end": "00:00"}"""))
        assertEquals(0, m.workEndMin)
        assertEquals(23 * 60 + 30, assertNotNull(ConfigParser.parse("""{"work_end": "23:30"}""")).workEndMin)
    }

    @Test
    fun hhmm() {
        assertEquals(0, ConfigParser.parseHhMm("00:00"))
        assertEquals(1439, ConfigParser.parseHhMm("23:59"))
        assertNull(ConfigParser.parseHhMm("7:5"))
        assertNull(ConfigParser.parseHhMm("12:60"))
    }
}
