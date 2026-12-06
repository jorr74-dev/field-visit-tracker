# Field Visit Tracker: Shared Contract (v1)

This file is authoritative for every component. If code and this file disagree, the file wins; report the conflict, do not silently diverge. All times are epoch milliseconds UTC (`*_ms`) unless stated. All IDs are strings. JSON keys are snake_case. Kotlin names are camelCase equivalents.

## 1. Site (account location)

Produced by `data_pipeline`, served by backend `GET /api/v1/sites`, consumed by the Android app and engine.

```json
{
  "site_id": "jimmy_ea6c28677d145283673e",
  "name": "EXAMPLE CIGAR LOUNGE",
  "address": "9375 E EXAMPLE BLVD. #175",
  "city": "SCOTTDALE", "state": "AZ", "zip": "85260",
  "tier": "C",                         // "A" | "B" | "C" | "O" | null. Label only.
  "rep_id": "jimmy",                   // owning territory, informational
  "lat": 33.5812108, "lon": -111.8788535,   // geocoded address point
  "entrance": {"lat": 33.58121, "lon": -111.87885} | null,  // manager-set door pin
  "footprint": [[lat, lon], ...] | null,    // single outer ring, closed or open, >= 3 points
  "footprint_quality": "UNIT" | "BUILDING" | "NONE",
  "footprint_source": "osm:way/123" | "manual" | null,
  "lot_radius_m": 120,                 // property radius around the anchor
  "inside_radius_m": 25,               // fallback when footprint is null
  "wifi": ["aa:bb:cc:dd:ee:ff", ...],  // learned BSSIDs, lowercase, may be empty
  "active": true
}
```

Anchor point for distance math = `entrance` if set, else footprint centroid if footprint set, else `lat/lon`.

**Never** include sales, revenue, dollar amounts, pace, tier thresholds or `action` notes in any Site, rep-facing API, the Android app, or data_pipeline output. Tier label only.

`GET /api/v1/sites` response: `{"version": 17, "sites": [Site, ...]}`. `?since=17` returns `{"version": 17, "sites": []}` with HTTP 200 when unchanged (the version is a single integer bumped on any site change; a changed version always returns the full list).

## 2. Engine inputs (Kotlin, `com.ec.visits.engine`)

```kotlin
data class LocationFix(val tMs: Long, val lat: Double, val lon: Double, val accuracyM: Float,
                       val speedMps: Float?, val isMock: Boolean = false)
enum class Activity { IN_VEHICLE, ON_FOOT, STILL, UNKNOWN }   // WALKING/RUNNING map to ON_FOOT, ON_BICYCLE to UNKNOWN
data class ActivityUpdate(val tMs: Long, val activity: Activity)   // the activity now current
data class WifiObservation(val bssid: String, val rssiDbm: Int)
data class WifiScan(val tMs: Long, val aps: List<WifiObservation>)
data class GnssSnapshot(val tMs: Long, val usedSatellites: Int, val avgCn0DbHzTop4: Float)
```

Engine API (single-threaded, deterministic, no clocks, no I/O; time comes only from input timestamps):

```kotlin
class VisitEngine(config: EngineConfig, sites: List<Site>) {
  fun updateSites(sites: List<Site>)
  fun onLocation(fix: LocationFix): List<EngineEvent>
  fun onActivity(u: ActivityUpdate): List<EngineEvent>
  fun onWifi(scan: WifiScan): List<EngineEvent>
  fun onGnss(s: GnssSnapshot): List<EngineEvent>
  fun onTick(tMs: Long): List<EngineEvent>          // called at least every 30 s; drives timeouts
  fun samplingMode(): SamplingMode                  // FAR | NEAR | INSIDE
  fun snapshot(): EngineState                       // serializable; restore after process death
  fun restore(state: EngineState)
  fun currentStatus(): EngineStatus                 // for the rep UI: state, siteId, insideSinceMs, score
}
```

`EngineConfig` defaults (all overridable from server config):

| Field | Default | Meaning |
|---|---|---|
| nearRadiusM | 400 | FAR -> NEAR switch |
| stopSpeedMps | 1.5 | below = stopped |
| lotArriveDwellS | 30 | stopped within lot radius this long -> LOT_ARRIVE (backdated to first stopped sample) |
| insideEnterScore | 0.70 | |
| insideExitScore | 0.30 | |
| insideEnterDwellS | 45 | sustained run length; INSIDE_ENTER backdated to run start |
| insideExitDwellS | 60 | sustained run length; INSIDE_EXIT backdated to run start |
| scoreEmaAlpha | 0.35 | smoothing of the per-fix inside score |
| lotDepartGraceS | 90 | outside lot radius or IN_VEHICLE moving this long -> LOT_DEPART (backdated) |
| gapTimeoutS | 300 | no fix this long while ON_LOT/INSIDE -> TRACKING_GAP_START |
| gapCloseVisitS | 2700 | gap this long -> close visit with status TRACKING_GAP at last good fix |
| ambiguousMarginScore | 0.15 | top two candidate sites closer than this -> ambiguous |
| cn0DropDb | 8.0 | drop vs outdoor baseline counted as full indoor evidence |
| wifiStrongDbm | -70 | fingerprint BSSID at/above this = strong indoor evidence |
| wifiLearnMinDbm | -65 | |
| wifiLearnMinScans | 3 | |
| wifiLearnMinInsideS | 300 | |
| trackSampleMinIntervalS | 15 | rate limit for TRACK_SAMPLE emission |

### Inside score (per candidate site, per fix), value in [0,1]

1. `geo`: if footprint present, signed distance `d` from fix to polygon in metres (negative inside); `geo = normalCdf(-d / max(3, 0.7 * accuracyM))`. If no footprint, `d = dist(fix, anchor) - inside_radius_m`, same formula.
2. `gnss`: `clamp((baselineCn0 - currentCn0) / cn0DropDb, 0, 1)`; baseline = rolling median of `avgCn0DbHzTop4` while activity is IN_VEHICLE or speed > 5 m/s (last 10 min). Unknown when no baseline or no snapshot in the last 60 s.
3. `wifi`: 1.0 if any site BSSID seen at >= wifiStrongDbm in the last 60 s; 0.5 if seen weaker; 0.0 if the site has a fingerprint and none seen in a scan from the last 60 s; unknown if the site has no fingerprint or there is no recent scan.
4. Combine: weighted mean over **known** signals with weights geo 0.45, wifi 0.35, gnss 0.20 (renormalised over the known ones).
5. Gates: if current activity is IN_VEHICLE, or speed > stopSpeedMps * 2, score = 0. If distance to anchor > lot_radius_m, score = 0.
6. Smooth with EMA (`scoreEmaAlpha`). Threshold tests use the smoothed score.

`confidence` reported on INSIDE_ENTER/visit close = mean smoothed score over the inside interval(s), and `signals_used` lists which of geo/wifi/gnss contributed.

### Engine events (output)

```kotlin
sealed class EngineEvent {
  data class Transition(val kind: TransitionKind, val visitId: String, val siteId: String,
                        val tMs: Long,            // effective (backdated) time
                        val detectedAtMs: Long,   // when the engine decided
                        val score: Float?, val candidates: List<Candidate>) : EngineEvent()
  data class VisitClosed(val summary: VisitSummary) : EngineEvent()
  data class TrackSample(val visitId: String, val siteId: String, val fix: LocationFix,
                         val score: Float, val state: String) : EngineEvent()
  data class WifiProposal(val siteId: String, val visitId: String, val bssids: List<String>) : EngineEvent()
  data class Health(val kind: HealthKind, val tMs: Long, val detail: String?) : EngineEvent()
}
enum class TransitionKind { LOT_ARRIVE, INSIDE_ENTER, INSIDE_EXIT, LOT_DEPART, GAP_START, GAP_END }
enum class HealthKind { MOCK_LOCATION }
data class Candidate(val siteId: String, val score: Float, val distanceM: Float)
```

`visitId` is a UUID string created by the engine at LOT_ARRIVE using an injected `idGenerator: () -> String` (deterministic in tests). One visit = one continuous presence on a property, with zero or more inside intervals.

`VisitSummary`: `visitId, siteId, lotArriveMs, lotDepartMs, insideIntervals: List<Pair<Long,Long>>, insideSeconds, lotSeconds (total on property incl. inside), status, confidence, signalsUsed, ambiguous: Boolean, candidates, gapSeconds`.

Status rule at close: `TRACKING_GAP` if closed by gapCloseVisitS; else `CONFIRMED` if insideSeconds >= 60 and confidence >= 0.70 and not ambiguous; else `UNVERIFIED` if insideSeconds > 0; else `LOT_ONLY`.

Drive-by rule: no LOT_ARRIVE unless stopped for lotArriveDwellS inside the lot radius. Mock fixes (`isMock`) are ignored for state and produce one `Health(MOCK_LOCATION)` per 10 min.

## 3. Device -> server events

`POST /api/v1/events/batch`, header `Authorization: Bearer <device_token>`.

```json
{
  "batch_id": "uuid",
  "sent_at_ms": 1795000000000,
  "events": [
    {"event_id": "uuid", "type": "TRANSITION", "t_ms": 1795000000000, "tz_offset_min": -420,
     "visit_id": "uuid", "site_id": "…",
     "payload": {"kind": "INSIDE_ENTER", "detected_at_ms": 1795000045000, "score": 0.83,
                 "candidates": [{"site_id": "…", "score": 0.83, "distance_m": 6.1}]}},
    {"event_id": "uuid", "type": "VISIT_CLOSED", "t_ms": …, "tz_offset_min": -420, "visit_id": "…", "site_id": "…",
     "payload": {"lot_arrive_ms": …, "lot_depart_ms": …, "inside_intervals": [[start_ms, end_ms]],
                 "inside_seconds": 1830, "lot_seconds": 2100, "status": "CONFIRMED", "confidence": 0.86,
                 "signals_used": ["geo","gnss"], "ambiguous": false, "candidates": [], "gap_seconds": 0}},
    {"event_id": "uuid", "type": "TRACK_SAMPLE", "t_ms": …, "tz_offset_min": -420, "visit_id": "…", "site_id": "…",
     "payload": {"lat": 33.5, "lon": -111.8, "accuracy_m": 7.5, "speed_mps": 0.2, "score": 0.81, "state": "INSIDE"}},
    {"event_id": "uuid", "type": "WIFI_PROPOSAL", "t_ms": …, "tz_offset_min": -420, "visit_id": "…", "site_id": "…",
     "payload": {"bssids": ["aa:bb:cc:dd:ee:ff"]}},
    {"event_id": "uuid", "type": "REP_CONFIRM", "t_ms": …, "tz_offset_min": -420, "visit_id": "…", "site_id": "<chosen site>",
     "payload": {"note": null}},
    {"event_id": "uuid", "type": "HEARTBEAT", "t_ms": …, "tz_offset_min": -420, "visit_id": null, "site_id": null,
     "payload": {"battery_pct": 81, "location_enabled": true, "fine_permission": true, "background_permission": true,
                 "battery_optimization_exempt": true, "tracking_active": true, "in_work_window": true,
                 "sampling_mode": "FAR", "app_version": "0.1.0", "queue_depth": 0}},
    {"event_id": "uuid", "type": "HEALTH", "t_ms": …, "tz_offset_min": -420, "visit_id": null, "site_id": null,
     "payload": {"kind": "MOCK_LOCATION" | "LOCATION_DISABLED" | "PERMISSION_REVOKED" | "SERVICE_RESTARTED" | "BOOT", "detail": null}}
  ]
}
```

Response 200: `{"accepted": n, "duplicates": n, "rejected": [{"event_id": "…", "reason": "…"}]}`. Idempotent on `event_id`: re-sending is safe and counted as duplicate. `t_ms` is device time and is never rewritten; the server stores its own `received_at_ms` separately. HEARTBEAT never carries coordinates. A rejected event must not fail the batch.

Other device endpoints:

- `POST /api/v1/device/enroll` `{"enroll_code": "ABC123", "device_label": "Galaxy Tab A9 Jimmy", "app_version": "0.1.0"}` -> `{"device_id": "…", "token": "…", "rep_id": "jimmy", "rep_name": "Jimmy"}`. Codes are single-use, created by a manager, expire after 7 days.
- `GET /api/v1/sites[?since=N]` (device token) -> section 1.
- `GET /api/v1/config` (device token) -> `{"work_days": [1,2,3,4,5,6], "work_start": "07:00", "work_end": "19:00", "heartbeat_interval_s": 900, "engine": { EngineConfig fields in snake_case }}` (work_days ISO: Monday=1).

## 4. Server visit model

The server upserts one `visit` row per `visit_id` from TRANSITION and VISIT_CLOSED events (VISIT_CLOSED is authoritative for totals; before it arrives the visit is `OPEN` and totals are derived from transitions so far). Rows: `visit_id, device_id, rep_id, site_id, lot_arrive_ms, lot_depart_ms, inside_intervals, inside_seconds, lot_seconds, status (OPEN|CONFIRMED|LOT_ONLY|UNVERIFIED|TRACKING_GAP), confidence, signals_used, ambiguous, candidates, gap_seconds, tz_offset_min, local_date (derived from lot_arrive_ms + tz_offset_min), corrected (bool)`.

Manager corrections never edit the device-derived row in place: they write a `visit_correction` (who, when, field, old, new, reason) and the API returns the effective (corrected) view plus `corrected: true`. REP_CONFIRM on an ambiguous visit sets site_id, clears `ambiguous`, and re-evaluates UNVERIFIED -> CONFIRMED using the status rule.

Wi-Fi learning: a BSSID is promoted into `site.wifi` when proposed on >= 2 distinct visits for that site; any BSSID proposed for two sites more than 300 m apart is blacklisted (hotspots, the rep's own phone) and removed everywhere. Locally-administered BSSIDs (second-least-significant bit of the first octet set) are ignored. Promotion bumps the sites version.

Flags (computed, manager-only): `LOT_ONLY` stop >= 5 min; `SHORT_VISIT` CONFIRMED with inside < 10 min; `TRACKING_UNAVAILABLE` no heartbeat for > 30 min inside the work window on a work day, or heartbeat reporting location off / permission missing; `MOCK_LOCATION`; `UNVERIFIED` visit awaiting review. Flags are review items only.

## 5. Roles

- `device` (bearer token): only the endpoints in section 3.
- `manager` / `admin` (session cookie, username + password hashed with scrypt/pbkdf2 from stdlib): everything under `/api/v1/mgr/*` and the dashboard. `admin` additionally manages users.
- No rep web login in v1.
