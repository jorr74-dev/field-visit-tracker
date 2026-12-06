package com.ec.visits.app.core

import com.ec.visits.engine.EngineConfig
import com.ec.visits.engine.JsonNumber

/** `GET /api/v1/config` (contract section 3) as typed values. */
data class AppConfig(
    val workDays: Set<Int>,
    val workStartMin: Int,
    val workEndMin: Int,
    val heartbeatIntervalS: Int,
    val engine: EngineConfig,
    /** `tracking_enabled` from the server; a missing field means true. */
    val trackingEnabled: Boolean = true,
) {
    val window: WorkWindow get() = WorkWindow(workDays, workStartMin, workEndMin)

    companion object {
        val DEFAULT = AppConfig(setOf(1, 2, 3, 4, 5, 6), 7 * 60, 19 * 60, 900, EngineConfig())
    }
}

/**
 * Parses the server's snake_case config. Missing or invalid fields fall back to the defaults; a
 * document that is not a JSON object returns null (the caller keeps its previous config).
 * The engine module has no parser for this, so it lives in the app.
 */
object ConfigParser {
    const val MIN_HEARTBEAT_S = 60
    const val MAX_HEARTBEAT_S = 86_400

    fun parse(text: String?): AppConfig? {
        val m = JsonRead.parseObject(text) ?: return null
        val d = AppConfig.DEFAULT
        val rawDays = m["work_days"]
        val days: Set<Int> = if (rawDays is List<*>) {
            rawDays.mapNotNull { (it as? JsonNumber)?.raw?.toIntOrNull() }.filter { it in 1..7 }.toSet()
        } else {
            d.workDays
        }
        val start = parseHhMm(JsonRead.string(m, "work_start")) ?: d.workStartMin
        val end = parseHhMm(JsonRead.string(m, "work_end")) ?: d.workEndMin
        var hb = JsonRead.int(m, "heartbeat_interval_s") ?: d.heartbeatIntervalS
        if (hb < MIN_HEARTBEAT_S) hb = MIN_HEARTBEAT_S
        if (hb > MAX_HEARTBEAT_S) hb = MAX_HEARTBEAT_S
        val enabled = JsonRead.bool(m, "tracking_enabled") ?: true
        return AppConfig(days, start, end, hb, engineFrom(JsonRead.obj(m, "engine")), enabled)
    }

    /** "HH:MM" 24 h -> minutes after midnight, or null. */
    fun parseHhMm(s: String?): Int? {
        if (s == null) return null
        val parts = s.trim().split(":")
        if (parts.size != 2 || parts[1].length != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val mi = parts[1].toIntOrNull() ?: return null
        if (h < 0 || h > 23 || mi < 0 || mi > 59) return null
        return h * 60 + mi
    }

    /**
     * F8: accepted range per engine key: the server's own ranges (backend/API.md engine key table)
     * plus the F7/F8 keys set by the orchestrator. Inclusive. An out-of-range value keeps the
     * compiled default.
     */
    val ENGINE_RANGES: Map<String, ClosedFloatingPointRange<Double>> = linkedMapOf(
        "near_radius_m" to 50.0..5000.0,
        "stop_speed_mps" to 0.1..10.0,
        "lot_arrive_dwell_s" to 1.0..3600.0,
        "inside_enter_score" to 0.0..1.0,
        "inside_exit_score" to 0.0..1.0,
        "inside_enter_dwell_s" to 1.0..3600.0,
        "inside_exit_dwell_s" to 1.0..3600.0,
        "score_ema_alpha" to 0.01..1.0,
        "lot_depart_grace_s" to 1.0..3600.0,
        "gap_timeout_s" to 30.0..7200.0,
        "gap_close_visit_s" to 60.0..86400.0,
        "ambiguous_margin_score" to 0.0..1.0,
        "cn0_drop_db" to 0.5..40.0,
        "wifi_strong_dbm" to -120.0..0.0,
        "wifi_learn_min_dbm" to -120.0..0.0,
        "wifi_learn_min_scans" to 1.0..100.0,
        "wifi_learn_min_inside_s" to 0.0..86400.0,
        "track_sample_min_interval_s" to 1.0..3600.0,
        "possible_inside_score" to 0.2..0.9,
        "possible_inside_min_s" to 60.0..3600.0,
        "possible_inside_run_s" to 0.0..600.0,
        "latch_release_min_m" to 5.0..100.0,
        "latch_release_fixes" to 1.0..20.0,
        "latch_release_hold_s" to 0.0..300.0,
        "latch_relatch_fixes" to 1.0..20.0,
        "relatch_stay_s" to 0.0..600.0,
        "tablet_use_min_s" to 30.0..1800.0,
        "gnss_baseline_min_speed_mps" to 1.0..10.0,
        "seed_min_geo" to 0.0..1.0,
        "latch_release_steps" to 3.0..100.0,
        "latch_release_steps_window_s" to 5.0..300.0,
        "armed_latch_after_s" to 30.0..600.0,
        // F10
        "parked_drop_db" to 2.0..6.0,
        "parked_return_window_s" to 60.0..180.0,
        "parked_return_db" to 1.0..3.0,
    )

    /**
     * Every [EngineConfig] field, as the snake_case of its Kotlin name, read from the server's
     * `engine` object. Unknown keys are ignored; a missing, out-of-type (not a number, or a
     * fractional number for a whole-number field) or out-of-range ([ENGINE_RANGES]) value keeps
     * the compiled default in [base].
     */
    fun engineFrom(m: Map<*, *>?, base: EngineConfig = EngineConfig()): EngineConfig {
        if (m == null) return base
        fun inRange(k: String, v: Double): Boolean {
            val r = ENGINE_RANGES[k] ?: return false // a key without a range is never accepted
            return v >= r.start && v <= r.endInclusive
        }
        fun dbl(k: String, def: Double): Double {
            val v = JsonRead.double(m, k) ?: return def
            return if (inRange(k, v)) v else def
        }
        fun int(k: String, def: Int): Int {
            val v = JsonRead.double(m, k) ?: return def
            if (v != Math.floor(v)) return def
            if (!inRange(k, v)) return def
            return v.toInt()
        }
        val c = EngineConfig(
            nearRadiusM = dbl("near_radius_m", base.nearRadiusM),
            stopSpeedMps = dbl("stop_speed_mps", base.stopSpeedMps),
            lotArriveDwellS = int("lot_arrive_dwell_s", base.lotArriveDwellS),
            insideEnterScore = dbl("inside_enter_score", base.insideEnterScore),
            insideExitScore = dbl("inside_exit_score", base.insideExitScore),
            insideEnterDwellS = int("inside_enter_dwell_s", base.insideEnterDwellS),
            insideExitDwellS = int("inside_exit_dwell_s", base.insideExitDwellS),
            scoreEmaAlpha = dbl("score_ema_alpha", base.scoreEmaAlpha),
            lotDepartGraceS = int("lot_depart_grace_s", base.lotDepartGraceS),
            gapTimeoutS = int("gap_timeout_s", base.gapTimeoutS),
            gapCloseVisitS = int("gap_close_visit_s", base.gapCloseVisitS),
            ambiguousMarginScore = dbl("ambiguous_margin_score", base.ambiguousMarginScore),
            cn0DropDb = dbl("cn0_drop_db", base.cn0DropDb),
            wifiStrongDbm = int("wifi_strong_dbm", base.wifiStrongDbm),
            wifiLearnMinDbm = int("wifi_learn_min_dbm", base.wifiLearnMinDbm),
            wifiLearnMinScans = int("wifi_learn_min_scans", base.wifiLearnMinScans),
            wifiLearnMinInsideS = int("wifi_learn_min_inside_s", base.wifiLearnMinInsideS),
            trackSampleMinIntervalS = int("track_sample_min_interval_s", base.trackSampleMinIntervalS),
            possibleInsideScore = dbl("possible_inside_score", base.possibleInsideScore),
            possibleInsideMinS = int("possible_inside_min_s", base.possibleInsideMinS),
            possibleInsideRunS = int("possible_inside_run_s", base.possibleInsideRunS),
            latchReleaseFixes = int("latch_release_fixes", base.latchReleaseFixes),
            latchReleaseMinM = dbl("latch_release_min_m", base.latchReleaseMinM),
            latchReleaseHoldS = int("latch_release_hold_s", base.latchReleaseHoldS),
            latchRelatchFixes = int("latch_relatch_fixes", base.latchRelatchFixes),
            tabletUseMinS = int("tablet_use_min_s", base.tabletUseMinS),
            gnssBaselineMinSpeedMps = dbl("gnss_baseline_min_speed_mps", base.gnssBaselineMinSpeedMps),
            seedMinGeo = dbl("seed_min_geo", base.seedMinGeo),
            relatchStayS = int("relatch_stay_s", base.relatchStayS),
            latchReleaseSteps = int("latch_release_steps", base.latchReleaseSteps),
            latchReleaseStepsWindowS = int("latch_release_steps_window_s", base.latchReleaseStepsWindowS),
            armedLatchAfterS = int("armed_latch_after_s", base.armedLatchAfterS),
            parkedDropDb = dbl("parked_drop_db", base.parkedDropDb),
            parkedReturnWindowS = int("parked_return_window_s", base.parkedReturnWindowS),
            parkedReturnDb = dbl("parked_return_db", base.parkedReturnDb),
        )
        // F11: parked_return_db must sit at least 1 dB below parked_drop_db (effective values);
        // otherwise both keep the compiled defaults (the server enforces the same rule).
        val cross = if (parkedPairOk(c.parkedDropDb, c.parkedReturnDb)) {
            c
        } else {
            c.copy(parkedDropDb = base.parkedDropDb, parkedReturnDb = base.parkedReturnDb)
        }
        return if (isSane(cross)) cross else base
    }

    fun parkedPairOk(parkedDropDb: Double, parkedReturnDb: Double): Boolean = parkedReturnDb <= parkedDropDb - 1.0

    /** Guards against a config that would break the state machine; the server validates too. */
    fun isSane(c: EngineConfig): Boolean =
        c.nearRadiusM > 0.0 &&
            c.stopSpeedMps > 0.0 &&
            c.insideExitScore < c.insideEnterScore &&
            c.insideEnterScore in 0.0..1.0 &&
            c.insideExitScore in 0.0..1.0 &&
            c.scoreEmaAlpha > 0.0 && c.scoreEmaAlpha <= 1.0 &&
            c.gapCloseVisitS > c.gapTimeoutS &&
            c.gapTimeoutS > 0 &&
            c.lotArriveDwellS > 0 &&
            c.insideEnterDwellS > 0 &&
            c.insideExitDwellS > 0 &&
            c.lotDepartGraceS > 0 &&
            c.trackSampleMinIntervalS > 0 &&
            parkedPairOk(c.parkedDropDb, c.parkedReturnDb)
}
