package com.ec.visits.engine

/** Hand-written, dependency-free JSON codec for [EngineState]. Round-trip is exact. */
object EngineStateJson {
    const val FORMAT_VERSION = 1

    fun encode(s: EngineState): String = Json.write(toTree(s))

    fun decode(text: String): EngineState {
        val root = Json.parse(text) as? Map<*, *> ?: throw IllegalArgumentException("engine state: not an object")
        val v = root.jNumOrNull("format")?.toInt() ?: FORMAT_VERSION
        require(v == FORMAT_VERSION) { "unsupported engine state format $v" }
        return fromTree(root)
    }

    // ---------- encode ----------

    private fun toTree(s: EngineState): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["format"] = FORMAT_VERSION
        m["newest_fix_ms"] = s.newestFixMs
        m["last_fix"] = s.lastFix?.let { fixTree(it) }
        m["last_speed_mps"] = s.lastSpeedMps
        m["nearest_site_dist_m"] = s.nearestSiteDistM
        m["activity"] = s.activity.name
        m["activity_ms"] = s.activityMs
        m["last_mock_health_ms"] = s.lastMockHealthMs
        m["last_gnss"] = s.lastGnss?.let { gnssTree(it) }
        m["gnss_baseline"] = s.gnssBaseline.map { gnssTree(it) }
        m["recent_scans"] = s.recentScans.map { scanTree(it) }
        val ema = LinkedHashMap<String, Any?>()
        for ((k, v) in s.ema) ema[k] = v
        m["ema"] = ema
        m["sm_high_start_ms"] = s.smHighStartMs
        m["raw_high_start_ms"] = s.rawHighStartMs
        m["sm_low_start_ms"] = s.smLowStartMs
        m["raw_low_start_ms"] = s.rawLowStartMs
        m["stop_run_start_ms"] = s.stopRunStartMs
        m["last_score"] = s.lastScore
        m["last_top_site_id"] = s.lastTopSiteId
        m["visit"] = s.visit?.let { visitTree(it) }
        // F3 keys: optional on decode (pre-F3 snapshots lack them)
        m["vehicle_latched"] = s.vehicleLatched
        m["park_anchor"] = s.parkAnchor?.let { linkedMapOf("lat" to it.lat, "lon" to it.lon) }
        m["latch_far_count"] = s.latchFarCount
        m["latch_first_far_ms"] = s.latchFirstFarMs
        m["inside_floor_ms"] = s.insideFloorMs
        m["possible_run_start_ms"] = s.possibleRunStartMs
        m["possible_pending_ms"] = s.possiblePendingMs
        // F4 keys: optional on decode
        m["device_in_use"] = s.deviceInUse
        m["device_use_clock_ms"] = s.deviceUseClockMs
        m["latch_released_at_ms"] = s.latchReleasedAtMs
        m["released_anchor"] = s.releasedAnchor?.let { linkedMapOf("lat" to it.lat, "lon" to it.lon) }
        m["relatch_count"] = s.relatchCount
        m["fast_fix_count"] = s.fastFixCount
        m["release_visit_id"] = s.releaseVisitId
        m["possible_at_release_ms"] = s.possibleAtReleaseMs
        m["tablet_at_release_ms"] = s.tabletAtReleaseMs
        m["roof_at_release_ms"] = s.roofAtReleaseMs
        // F5 keys: optional on decode
        m["released_by_foot"] = s.releasedByFoot
        m["return_start_ms"] = s.returnStartMs
        m["tablet_at_return_ms"] = s.tabletAtReturnMs
        m["roof_at_return_ms"] = s.roofAtReturnMs
        m["zero_sat_at_return_ms"] = s.zeroSatAtReturnMs
        m["zero_sat_at_release_ms"] = s.zeroSatAtReleaseMs
        m["vehicle_armed"] = s.vehicleArmed // F6, optional on decode
        m["step_window"] = s.stepWindow.map { listOf(it.tMs, it.steps) } // F7, optional on decode
        // F8 keys: optional on decode
        m["armed_at_ms"] = s.armedAtMs
        m["armed_pos"] = s.armedPos?.let { linkedMapOf("lat" to it.lat, "lon" to it.lon) }
        m["last_on_foot_event_ms"] = s.lastOnFootEventMs
        // F9 keys: optional on decode
        m["latch_set_at_ms"] = s.latchSetAtMs
        m["steps_seen"] = s.stepsSeen
        m["last_step_ms"] = s.lastStepMs
        m["step_episode_start_ms"] = s.stepEpisodeStartMs
        m["step_episode_steps"] = s.stepEpisodeSteps
        m["last_walk_start_ms"] = s.lastWalkStartMs
        m["step_released"] = s.stepReleased
        m["step_geo_sum"] = s.stepGeoSum
        m["step_geo_n"] = s.stepGeoN
        m["parked_cn0"] = s.parkedCn0.toList()
        m["tablet_at_step_release_ms"] = s.tabletAtStepReleaseMs
        m["roof_at_step_release_ms"] = s.roofAtStepReleaseMs
        m["zero_sat_at_step_release_ms"] = s.zeroSatAtStepReleaseMs
        // F10 keys: optional on decode
        m["last_walk_end_ms"] = s.lastWalkEndMs
        m["recent_gnss"] = s.recentGnss.map { gnssTree(it) }
        m["return_walk_start_ms"] = s.returnWalkStartMs
        m["return_walk_end_ms"] = s.returnWalkEndMs
        m["indoor_drop_seen_ms"] = s.indoorDropSeenMs
        m["parked_return_blocked"] = s.parkedReturnBlocked
        m["step_drop_ms"] = s.stepDropMs
        // F11 keys: optional on decode
        m["latch_by_drive"] = s.latchByDrive
        m["interval_walks"] = s.intervalWalks.map { listOf(it.first, it.second) }
        m["last_indoor_evidence_ms"] = s.lastIndoorEvidenceMs
        m["last_near_car_fix_ms"] = s.lastNearCarFixMs
        // F12 keys: optional on decode
        m["left_car_no_drive"] = s.leftCarNoDrive
        m["return_win_fixes"] = s.returnWinFixes
        m["return_win_car_fixes"] = s.returnWinCarFixes
        m["recent_fixes"] = s.recentFixes.map { fixTree(it) } // optional on decode (pre-F1 snapshots lack it); kept last
        return m
    }

    private fun fixTree(f: LocationFix): Map<String, Any?> = linkedMapOf(
        "t" to f.tMs, "lat" to f.lat, "lon" to f.lon, "acc" to f.accuracyM,
        "speed" to f.speedMps, "mock" to f.isMock,
    )

    private fun gnssTree(g: GnssSnapshot): Map<String, Any?> =
        linkedMapOf("t" to g.tMs, "sats" to g.usedSatellites, "cn0" to g.avgCn0DbHzTop4)

    private fun scanTree(w: WifiScan): Map<String, Any?> =
        linkedMapOf("t" to w.tMs, "aps" to w.aps.map { listOf(it.bssid, it.rssiDbm) })

    private fun visitTree(v: VisitData): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["visit_id"] = v.visitId
        m["site_id"] = v.siteId
        m["lot_arrive_ms"] = v.lotArriveMs
        m["inside_intervals"] = v.insideIntervals.map { listOf(it.first, it.second) }
        m["inside_start_ms"] = v.insideStartMs
        m["depart_run_start_ms"] = v.departRunStartMs
        m["in_gap"] = v.inGap
        m["gap_start_ms"] = v.gapStartMs
        m["gap_ms"] = v.gapMs
        m["lot_fix_count"] = v.lotFixCount
        m["inside_fix_count"] = v.insideFixCount
        m["site_accs"] = v.siteAccs.map { a ->
            linkedMapOf<String, Any?>(
                "site_id" to a.siteId,
                "lot_sum" to a.lotSum, "lot_n" to a.lotN, "lot_dist_sum" to a.lotDistSum, "lot_signals" to a.lotSignals,
                "inside_sum" to a.insideSum, "inside_n" to a.insideN, "inside_dist_sum" to a.insideDistSum,
                "inside_signals" to a.insideSignals,
            )
        }
        m["wifi_counts"] = v.wifiCounts.entries.map { listOf(it.key, it.value) }
        m["wifi_proposed"] = v.wifiProposed
        m["last_track_sample_ms"] = v.lastTrackSampleMs
        m["possible_inside_ms"] = v.possibleInsideMs // optional on decode (pre-F2 snapshots lack it)
        // F4 keys: optional on decode
        m["in_use_out_of_vehicle_ms"] = v.inUseOutOfVehicleMs
        m["in_use_roof_ms"] = v.inUseRoofMs
        m["tablet_wifi_counts"] = v.tabletWifiCounts.entries.map { listOf(it.key, it.value) }
        m["tablet_top_site_id"] = v.tabletTopSiteId
        m["tablet_top_changed"] = v.tabletTopChanged
        m["tablet_proposed"] = v.tabletProposed
        // F5 keys: optional on decode
        m["tablet_geo_sum"] = v.tabletGeoSum
        m["tablet_geo_n"] = v.tabletGeoN
        m["in_use_zero_sat_ms"] = v.inUseZeroSatMs
        // F6 keys: optional on decode
        m["in_use_latched_stopped_ms"] = v.inUseLatchedStoppedMs
        m["last_possible_credit_ms"] = v.lastPossibleCreditMs
        m["last_tablet_credit_ms"] = v.lastTabletCreditMs
        m["possible_status_only_ms"] = v.possibleStatusOnlyMs // F8, optional on decode
        return m
    }

    // ---------- decode ----------

    private fun fromTree(m: Map<*, *>): EngineState {
        val s = EngineState(
            newestFixMs = m.jNumOrNull("newest_fix_ms")?.toLong(),
            lastFix = m.jObjOrNull("last_fix")?.let { fixFrom(it) },
            lastSpeedMps = m.jNumOrNull("last_speed_mps")?.toFloat(),
            nearestSiteDistM = m.jNumOrNull("nearest_site_dist_m")?.toDouble(),
            activity = Activity.valueOf(m.jStr("activity")),
            activityMs = m.jNumOrNull("activity_ms")?.toLong(),
            lastMockHealthMs = m.jNumOrNull("last_mock_health_ms")?.toLong(),
            lastGnss = m.jObjOrNull("last_gnss")?.let { gnssFrom(it) },
            smHighStartMs = m.jNumOrNull("sm_high_start_ms")?.toLong(),
            rawHighStartMs = m.jNumOrNull("raw_high_start_ms")?.toLong(),
            smLowStartMs = m.jNumOrNull("sm_low_start_ms")?.toLong(),
            rawLowStartMs = m.jNumOrNull("raw_low_start_ms")?.toLong(),
            stopRunStartMs = m.jNumOrNull("stop_run_start_ms")?.toLong(),
            lastScore = m.jNumOrNull("last_score")?.toDouble(),
            lastTopSiteId = m.jStrOrNull("last_top_site_id"),
            visit = m.jObjOrNull("visit")?.let { visitFrom(it) },
        )
        for (g in m.jArr("gnss_baseline")) s.gnssBaseline.add(gnssFrom(g as Map<*, *>))
        for (w in m.jArr("recent_scans")) s.recentScans.add(scanFrom(w as Map<*, *>))
        for (f in m.jArr("recent_fixes")) s.recentFixes.add(fixFrom(f as Map<*, *>))
        s.vehicleLatched = m["vehicle_latched"] as? Boolean ?: false
        s.parkAnchor = m.jObjOrNull("park_anchor")?.let { LatLon(it.jNum("lat").toDouble(), it.jNum("lon").toDouble()) }
        s.latchFarCount = m.jNumOrNull("latch_far_count")?.toInt() ?: 0
        s.latchFirstFarMs = m.jNumOrNull("latch_first_far_ms")?.toLong()
        s.insideFloorMs = m.jNumOrNull("inside_floor_ms")?.toLong()
        s.possibleRunStartMs = m.jNumOrNull("possible_run_start_ms")?.toLong()
        s.possiblePendingMs = m.jNumOrNull("possible_pending_ms")?.toLong() ?: 0L
        s.deviceInUse = m["device_in_use"] as? Boolean ?: false
        s.deviceUseClockMs = m.jNumOrNull("device_use_clock_ms")?.toLong()
        s.latchReleasedAtMs = m.jNumOrNull("latch_released_at_ms")?.toLong()
        s.releasedAnchor = m.jObjOrNull("released_anchor")?.let { LatLon(it.jNum("lat").toDouble(), it.jNum("lon").toDouble()) }
        s.relatchCount = m.jNumOrNull("relatch_count")?.toInt() ?: 0
        s.fastFixCount = m.jNumOrNull("fast_fix_count")?.toInt() ?: 0
        s.releaseVisitId = m.jStrOrNull("release_visit_id")
        s.possibleAtReleaseMs = m.jNumOrNull("possible_at_release_ms")?.toLong() ?: 0L
        s.tabletAtReleaseMs = m.jNumOrNull("tablet_at_release_ms")?.toLong() ?: 0L
        s.roofAtReleaseMs = m.jNumOrNull("roof_at_release_ms")?.toLong() ?: 0L
        s.releasedByFoot = m["released_by_foot"] as? Boolean ?: false
        s.returnStartMs = m.jNumOrNull("return_start_ms")?.toLong()
        s.tabletAtReturnMs = m.jNumOrNull("tablet_at_return_ms")?.toLong() ?: 0L
        s.roofAtReturnMs = m.jNumOrNull("roof_at_return_ms")?.toLong() ?: 0L
        s.zeroSatAtReturnMs = m.jNumOrNull("zero_sat_at_return_ms")?.toLong() ?: 0L
        s.zeroSatAtReleaseMs = m.jNumOrNull("zero_sat_at_release_ms")?.toLong() ?: 0L
        s.vehicleArmed = m["vehicle_armed"] as? Boolean ?: false
        for (x in m.jArr("step_window")) {
            val l = x as List<*>
            s.stepWindow.add(StepUpdate((l[0] as JsonNumber).toLong(), (l[1] as JsonNumber).toInt()))
        }
        s.armedAtMs = m.jNumOrNull("armed_at_ms")?.toLong()
        s.armedPos = m.jObjOrNull("armed_pos")?.let { LatLon(it.jNum("lat").toDouble(), it.jNum("lon").toDouble()) }
        s.lastOnFootEventMs = m.jNumOrNull("last_on_foot_event_ms")?.toLong()
        s.latchSetAtMs = m.jNumOrNull("latch_set_at_ms")?.toLong()
        s.stepsSeen = m["steps_seen"] as? Boolean ?: false
        s.lastStepMs = m.jNumOrNull("last_step_ms")?.toLong()
        s.stepEpisodeStartMs = m.jNumOrNull("step_episode_start_ms")?.toLong()
        s.stepEpisodeSteps = m.jNumOrNull("step_episode_steps")?.toInt() ?: 0
        s.lastWalkStartMs = m.jNumOrNull("last_walk_start_ms")?.toLong()
        s.stepReleased = m["step_released"] as? Boolean ?: false
        s.stepGeoSum = m.jNumOrNull("step_geo_sum")?.toDouble() ?: 0.0
        s.stepGeoN = m.jNumOrNull("step_geo_n")?.toInt() ?: 0
        for (x in m.jArr("parked_cn0")) s.parkedCn0.add((x as JsonNumber).toFloat())
        s.tabletAtStepReleaseMs = m.jNumOrNull("tablet_at_step_release_ms")?.toLong() ?: 0L
        s.roofAtStepReleaseMs = m.jNumOrNull("roof_at_step_release_ms")?.toLong() ?: 0L
        s.zeroSatAtStepReleaseMs = m.jNumOrNull("zero_sat_at_step_release_ms")?.toLong() ?: 0L
        s.lastWalkEndMs = m.jNumOrNull("last_walk_end_ms")?.toLong()
        for (g in m.jArr("recent_gnss")) s.recentGnss.add(gnssFrom(g as Map<*, *>))
        s.returnWalkStartMs = m.jNumOrNull("return_walk_start_ms")?.toLong()
        s.returnWalkEndMs = m.jNumOrNull("return_walk_end_ms")?.toLong()
        s.indoorDropSeenMs = m.jNumOrNull("indoor_drop_seen_ms")?.toLong()
        s.parkedReturnBlocked = m["parked_return_blocked"] as? Boolean ?: false
        s.stepDropMs = m.jNumOrNull("step_drop_ms")?.toLong() ?: 0L
        s.latchByDrive = m["latch_by_drive"] as? Boolean ?: false
        for (x in m.jArr("interval_walks")) {
            val l = x as List<*>
            s.intervalWalks.add(Pair((l[0] as JsonNumber).toLong(), (l[1] as JsonNumber).toLong()))
        }
        s.lastIndoorEvidenceMs = m.jNumOrNull("last_indoor_evidence_ms")?.toLong()
        s.lastNearCarFixMs = m.jNumOrNull("last_near_car_fix_ms")?.toLong()
        s.leftCarNoDrive = m["left_car_no_drive"] as? Boolean ?: false
        s.returnWinFixes = m.jNumOrNull("return_win_fixes")?.toInt() ?: 0
        s.returnWinCarFixes = m.jNumOrNull("return_win_car_fixes")?.toInt() ?: 0
        val ema = m.jObjOrNull("ema")
        if (ema != null) for ((k, v) in ema) s.ema[k as String] = (v as JsonNumber).toDouble()
        return s
    }

    private fun fixFrom(m: Map<*, *>): LocationFix = LocationFix(
        tMs = m.jNum("t").toLong(),
        lat = m.jNum("lat").toDouble(),
        lon = m.jNum("lon").toDouble(),
        accuracyM = m.jNum("acc").toFloat(),
        speedMps = m.jNumOrNull("speed")?.toFloat(),
        isMock = m.jBool("mock"),
    )

    private fun gnssFrom(m: Map<*, *>): GnssSnapshot =
        GnssSnapshot(m.jNum("t").toLong(), m.jNum("sats").toInt(), m.jNum("cn0").toFloat())

    private fun scanFrom(m: Map<*, *>): WifiScan = WifiScan(
        m.jNum("t").toLong(),
        m.jArr("aps").map { a ->
            val l = a as List<*>
            WifiObservation(l[0] as String, (l[1] as JsonNumber).toInt())
        },
    )

    private fun visitFrom(m: Map<*, *>): VisitData {
        val v = VisitData(
            visitId = m.jStr("visit_id"),
            siteId = m.jStr("site_id"),
            lotArriveMs = m.jNum("lot_arrive_ms").toLong(),
            insideStartMs = m.jNumOrNull("inside_start_ms")?.toLong(),
            departRunStartMs = m.jNumOrNull("depart_run_start_ms")?.toLong(),
            inGap = m.jBool("in_gap"),
            gapStartMs = m.jNumOrNull("gap_start_ms")?.toLong(),
            gapMs = m.jNum("gap_ms").toLong(),
            lotFixCount = m.jNum("lot_fix_count").toInt(),
            insideFixCount = m.jNum("inside_fix_count").toInt(),
            wifiProposed = m.jBool("wifi_proposed"),
            lastTrackSampleMs = m.jNumOrNull("last_track_sample_ms")?.toLong(),
            possibleInsideMs = m.jNumOrNull("possible_inside_ms")?.toLong() ?: 0L,
            inUseOutOfVehicleMs = m.jNumOrNull("in_use_out_of_vehicle_ms")?.toLong() ?: 0L,
            inUseRoofMs = m.jNumOrNull("in_use_roof_ms")?.toLong() ?: 0L,
            tabletTopSiteId = m.jStrOrNull("tablet_top_site_id"),
            tabletTopChanged = m["tablet_top_changed"] as? Boolean ?: false,
            tabletProposed = m["tablet_proposed"] as? Boolean ?: false,
            tabletGeoSum = m.jNumOrNull("tablet_geo_sum")?.toDouble() ?: 0.0,
            tabletGeoN = m.jNumOrNull("tablet_geo_n")?.toInt() ?: 0,
            inUseZeroSatMs = m.jNumOrNull("in_use_zero_sat_ms")?.toLong() ?: 0L,
            inUseLatchedStoppedMs = m.jNumOrNull("in_use_latched_stopped_ms")?.toLong() ?: 0L,
            lastPossibleCreditMs = m.jNumOrNull("last_possible_credit_ms")?.toLong(),
            lastTabletCreditMs = m.jNumOrNull("last_tablet_credit_ms")?.toLong(),
            possibleStatusOnlyMs = m.jNumOrNull("possible_status_only_ms")?.toLong() ?: 0L,
        )
        for (x in m.jArr("tablet_wifi_counts")) {
            val l = x as List<*>
            v.tabletWifiCounts[l[0] as String] = (l[1] as JsonNumber).toInt()
        }
        for (iv in m.jArr("inside_intervals")) {
            val l = iv as List<*>
            v.insideIntervals.add(Pair((l[0] as JsonNumber).toLong(), (l[1] as JsonNumber).toLong()))
        }
        for (x in m.jArr("site_accs")) {
            val a = x as Map<*, *>
            v.siteAccs.add(
                SiteAcc(
                    siteId = a.jStr("site_id"),
                    lotSum = a.jNum("lot_sum").toDouble(),
                    lotN = a.jNum("lot_n").toInt(),
                    lotDistSum = a.jNum("lot_dist_sum").toDouble(),
                    lotSignals = a.jNum("lot_signals").toInt(),
                    insideSum = a.jNum("inside_sum").toDouble(),
                    insideN = a.jNum("inside_n").toInt(),
                    insideDistSum = a.jNum("inside_dist_sum").toDouble(),
                    insideSignals = a.jNum("inside_signals").toInt(),
                ),
            )
        }
        for (x in m.jArr("wifi_counts")) {
            val l = x as List<*>
            v.wifiCounts[l[0] as String] = (l[1] as JsonNumber).toInt()
        }
        return v
    }
}
