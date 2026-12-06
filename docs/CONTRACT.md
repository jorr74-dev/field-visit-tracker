# Field Visit Tracker: Shared Contract (v4)

This file is authoritative for every component. If code and this file disagree, the file wins; report the conflict, do not silently diverge. All times are epoch milliseconds UTC (`*_ms`) unless stated. All IDs are strings. JSON keys are snake_case. Kotlin names are camelCase equivalents.

v4 (Nov 22 2026) brings this file back up to the code after engine batches F6-F12, app batches F6-F11 and backend batches 6, 8 and 11. It was written by reading the code:
- engine `android/engine/src/main/kotlin/com/ec/visits/engine/`;
- app `android/app/src/main/java/com/ec/visits/app/`;
- backend `backend/app/`.

Sections changed since v3 are marked "(v4, Nov 22 2026)". Identical copies live in `android/docs/CONTRACT.md` and `backend/docs/CONTRACT.md`. Where components still differ from each other, the text says **GAP**; the full list is in the open-items list (not published).

## 1. Site (account location) (v4, Nov 22 2026)

Produced by `data_pipeline`, served by backend `GET /api/v1/sites`, consumed by the Android app and engine.

```json
{
  "site_id": "jimmy_ea6c28677d145283673e",
  "name": "EXAMPLE CIGAR LOUNGE",
  "address": "9375 E EXAMPLE BLVD. #175",
  "city": "SCOTTDALE", "state": "AZ", "zip": "85260",
  "tier": "C",                         // "A" | "B" | "C" | "O" | null. Label only.
  "rep_id": "jimmy",                   // owning territory; decides which tablets receive the site
  "lat": 33.5812108, "lon": -111.8788535,   // geocoded address point
  "entrance": {"lat": 33.58121, "lon": -111.87885} | null,  // manager-set door pin
  "footprint": [[lat, lon], ...] | null,    // single outer ring, closed or open, >= 3 points
  "footprint_quality": "UNIT" | "BUILDING" | "NONE",
  "footprint_source": "osm:way/123" | "msft:<quadkey>" | "overture:<id>" | "traced:esri/<key>" | "manual" | null,
  "lot_radius_m": 120,                 // property radius around the anchor, 20..400
  "inside_radius_m": 25,               // fallback when footprint is null, 3..300 on the engine
  "wifi": ["aa:bb:cc:dd:ee:ff", ...],  // learned or imported BSSIDs, lowercase, may be empty
  "active": true
}
```

Anchor point for distance math = `entrance` if set, else footprint centroid if a usable footprint is set, else `lat/lon`.

Limits:
- **Engine** (`SiteJson.kt:5-9`): clamps `lot_radius_m` to 20..400 and `inside_radius_m` to 3..300 (missing -> 120 / 25). It drops a footprint whose centroid is more than 300 m from `lat/lon`. A ring under 3 vertices or 10 m2 counts as no footprint.
- **Server:** accepts `lot_radius_m` 20..400 in manager PATCH and import (`services/sites.py:255,397`), and `inside_radius_m` 3..300 in both PATCH and import (shared constants, fixed Nov 23; import also requires inside < lot).

**Never** include sales, revenue, dollar amounts, pace, tier thresholds or `action` notes in any Site, rep-facing API, the Android app, or data_pipeline output. Tier label only.

`GET /api/v1/sites` (device token) returns only the sites whose `rep_id` is the device's rep (inactive ones included): `{"version": 17, "sites": [Site, ...]}`.
- **Version:** per rep, and drawn from one global counter, so no two reps ever share a number and numbers only increase. It changes when one of the rep's sites changes or a site moves into or out of the territory.
- **`?since=N`:** returns `{"version": N, "sites": []}` with HTTP 200 when unchanged. A changed version always returns the full territory list, which may be empty. An empty list with a new version means "no sites".

## 2. Engine inputs (Kotlin, `com.ec.visits.engine`) (v4, Nov 22 2026)

```kotlin
data class LocationFix(val tMs: Long, val lat: Double, val lon: Double, val accuracyM: Float,
                       val speedMps: Float?, val isMock: Boolean = false)
enum class Activity { IN_VEHICLE, ON_FOOT, STILL, UNKNOWN }   // WALKING/RUNNING map to ON_FOOT, ON_BICYCLE to UNKNOWN
data class ActivityUpdate(val tMs: Long, val activity: Activity,
                          val eventTMs: Long? = null)          // v4: the transition's true time
data class StepUpdate(val tMs: Long, val steps: Int)           // v4: steps detected since the previous update
data class WifiObservation(val bssid: String, val rssiDbm: Int)
data class WifiScan(val tMs: Long, val aps: List<WifiObservation>)
data class GnssSnapshot(val tMs: Long, val usedSatellites: Int, val avgCn0DbHzTop4: Float)
data class DeviceUse(val tMs: Long, val inUse: Boolean)       // screen on AND unlocked = true
```

**Activity transitions carry a true event time (v4).** Android delivers activity transitions late (20-60 s is common). The engine ignores any input more than 5 s older than its newest fix, so the app sends two times (`core/Timebase.kt:69-90`, `TrackingService.kt:1206`):
- `tMs` = the event time clamped to no earlier than now - 4 s;
- `eventTMs` = the transition's own, unclamped time on the same timebase.

The engine uses `eventTMs` to reject transitions that are already out of date:
- an IN_VEHICLE timed before the latest latch release, or before a later-timed ON_FOOT, is ignored completely (it describes the drive that already ended);
- an ON_FOOT timed before the event that set the current latch is ignored (it describes the walk back to the car);
- an ON_FOOT timed at or before a step release does not count as new walking.

`eventTMs = null` keeps the pre-v4 behaviour; the app always sets it.

**Steps (v4).** The app forwards Android's hardware step detector (`TYPE_STEP_DETECTOR`) as `StepUpdate`. Steps are a latch input only. They are never inside evidence and never appear in `signals_used`.

**Zero-satellite snapshot.** `GnssSnapshot(0, 0f)` means GNSS is listening and no satellite has signal (deep indoors). The app sends it only in NEAR or INSIDE mode, with location on, after GNSS has been registered for 30 s (`core/Misc.kt` `GnssMath.snapshotFor`). The engine never puts it into a baseline or a parked level. It counts as full roof and indoor evidence.

**Device use.** The app reports `inUse = true` when the screen comes on unlocked or on `ACTION_USER_PRESENT`, and `false` on screen off. It sends the current state when sensors start and `false` when they stop. Nothing about screen content, apps or touches is read.

Engine API (single-threaded, deterministic, no clocks, no I/O):

```kotlin
class VisitEngine(config: EngineConfig, sites: List<Site>, idGenerator: () -> String = { UUID.randomUUID().toString() }) {
  fun updateSites(sites: List<Site>)                // the open visit's sites keep their geometry until it closes
  fun onLocation(fix: LocationFix): List<EngineEvent>
  fun onActivity(u: ActivityUpdate): List<EngineEvent>
  fun onSteps(u: StepUpdate): List<EngineEvent>     // v4
  fun onDeviceUse(u: DeviceUse): List<EngineEvent>
  fun onWifi(scan: WifiScan): List<EngineEvent>
  fun onGnss(s: GnssSnapshot): List<EngineEvent>
  fun onTick(tMs: Long): List<EngineEvent>          // at least every 30 s; drives timeouts and the armed time-out
  fun closeOpenVisitNow(tMs: Long, status: VisitStatus? = null): List<EngineEvent>   // v4
  fun carryVehicleLatchFrom(previous: EngineState)  // v4: keep the latch across an app-side engine rebuild
  fun samplingMode(): SamplingMode                  // FAR | NEAR | INSIDE
  fun snapshot(): EngineState
  fun restore(state: EngineState)
  fun currentStatus(): EngineStatus                 // + lastInsideEvidenceMs (v4)
}
fun VisitEngine.debugSnapshot(): Map<String, String>   // debug recorder only; not part of the contract
```

**`closeOpenVisitNow`** ends the open visit now:
- lot departure is at the last fix;
- an open inside interval ends at the last fix;
- an open gap is accrued first.

With `status = null` the normal status rule decides, except that a gap still open at close gives TRACKING_GAP unless the visit qualifies as CONFIRMED. The app passes TRACKING_GAP explicitly only when location permission is gone.

**`EngineStatus.lastInsideEvidenceMs`** is the latest of these, or null:
- the end of the latest inside interval (now while one is open);
- the last possible-inside credit;
- the last tablet-use credit.

Input hygiene:
- Inputs more than 5 s older than the newest fix are ignored.
- Non-finite or out-of-range fixes and C/N0 values are ignored.
- A fix with the same timestamp as the previous one is ignored.
- Derived speed is the median over up to 6 fixes of the last 65 s, counting only displacement beyond `hypot(acc1, acc2)`.

### EngineConfig: the 35 keys (v4, Nov 22 2026)

The server offers exactly these 35 keys in `engine_defaults`, in `engine_effective` and in the device `GET /api/v1/config` `engine` object (`backend/app/services/config.py:15-94`). The app maps all 35 with the same ranges (`core/AppConfig.kt:66-103`, `:127-163`). The defaults equal `EngineConfig` (`Model.kt:57-115`).

Type is the server's validation type. "int" keys must be whole numbers: the server rejects a fraction (422), and the app keeps the compiled default. The app accepts the 2 int keys stored as Double (`near_radius_m`, `latch_release_min_m`) with fractions, which is harmless. Out of range: the server answers 422; the app keeps the compiled default for that key.

| # | Key | Default | Type | Range | Meaning |
|---|---|---|---|---|---|
| 1 | near_radius_m | 400 | int | 50..5000 | FAR -> NEAR switch |
| 2 | stop_speed_mps | 1.5 | float | 0.1..10 | below = stopped; 2x = vehicle gate |
| 3 | lot_arrive_dwell_s | 30 | int | 1..3600 | stopped in a lot this long -> LOT_ARRIVE |
| 4 | inside_enter_score | 0.70 | float | 0..1 | |
| 5 | inside_exit_score | 0.30 | float | 0..1 | must be < enter |
| 6 | inside_enter_dwell_s | 45 | int | 1..3600 | sustained run for INSIDE_ENTER |
| 7 | inside_exit_dwell_s | 60 | int | 1..3600 | sustained run for INSIDE_EXIT |
| 8 | score_ema_alpha | 0.35 | float | 0.01..1 | score smoothing |
| 9 | lot_depart_grace_s | 90 | int | 1..3600 | departure evidence this long -> LOT_DEPART |
| 10 | gap_timeout_s | 300 | int | 30..7200 | no fix -> GAP_START |
| 11 | gap_close_visit_s | 2700 | int | 60..86400 | no fix -> close as TRACKING_GAP; must be > gap_timeout_s |
| 12 | ambiguous_margin_score | 0.15 | float | 0..1 | top two sites closer than this -> ambiguous |
| 13 | cn0_drop_db | 8.0 | float | 0.5..40 | drop vs driving baseline = full GNSS indoor evidence |
| 14 | wifi_strong_dbm | -70 | int | -120..0 | strong fingerprint hit; tablet-seeding threshold |
| 15 | wifi_learn_min_dbm | -65 | int | -120..0 | confirmed-visit learning threshold |
| 16 | wifi_learn_min_scans | 3 | int | 1..100 | scans a BSSID must appear in |
| 17 | wifi_learn_min_inside_s | 300 | int | 0..86400 | inside time before a confirmed-visit proposal (never under 60) |
| 18 | track_sample_min_interval_s | 15 | int | 1..3600 | TRACK_SAMPLE rate limit |
| 19 | possible_inside_score | 0.45 | float | 0.2..0.9 | smoothed score at/above = possibly inside |
| 20 | possible_inside_min_s | 300 | int | 60..3600 | possible-inside + status-only credit that makes a stop UNVERIFIED |
| 21 | possible_inside_run_s | 60 | int | 0..600 | continuous run before possible-inside credit starts |
| 22 | latch_release_min_m | 15 | int | 5..100 | displacement-release distance floor; "at the car" radius floor |
| 23 | latch_release_fixes | 3 | int | 1..20 | far fixes for a displacement release |
| 24 | latch_release_hold_s | 30 | int | 0..300 | far fixes must span at least this long |
| 25 | latch_relatch_fixes | 3 | int | 1..20 | at-car fixes that re-latch; also the fixes the parked-return cut needs |
| 26 | relatch_stay_s | 60 | int | 0..600 | after a foot or step release, time back at the car before re-latching |
| 27 | tablet_use_min_s | 120 | int | 30..1800 | tablet use that keeps a stop off LOT_ONLY; seeding minimum |
| 28 | gnss_baseline_min_speed_mps | 3.0 | float | 1..10 | last fix faster than this -> driving baseline sample |
| 29 | seed_min_geo | 0.2 | float | 0..1 | mean geometry needed for seeding and for step-release corroboration |
| 30 | latch_release_steps | 10 | int | 3..100 | steps within the window that act as ON_FOOT |
| 31 | latch_release_steps_window_s | 30 | int | 5..300 | step window; also the gap that splits walking episodes |
| 32 | armed_latch_after_s | 120 | int | 30..600 | armed state becomes a full latch after this long (unless it stays armed, below) |
| 33 | parked_drop_db | 3.0 | float | 2.0..6.0 | C/N0 this far below the parked level = indoor |
| 34 | parked_return_window_s | 90 | int | 60..180 | window after a walk for the parked-return cut |
| 35 | parked_return_db | 1.5 | float | 1.0..3.0 | within this of the parked level = back at the car's level |

Cross-key rules, checked on the effective values (override, else default) by both server (`config.py:184-193`) and app (`AppConfig.kt:164-191`):
- `inside_exit_score < inside_enter_score`;
- `gap_close_visit_s > gap_timeout_s`;
- **`parked_return_db <= parked_drop_db - 1.0`**. On the server, breaking this gives 422, for example when `parked_drop_db` 2.0 is set alone against the default return of 1.5. In the app, `parked_drop_db` and `parked_return_db` both fall back to their compiled defaults and the other keys are kept.

If any other sanity check fails (`isSane`), the app falls back to the compiled defaults for every engine key (`AppConfig.kt:171`).

Fixed engine constants (`VisitEngine.kt:20-75`):

| Constant | Value |
|---|---|
| Wi-Fi/GNSS freshness | 60 s |
| GNSS baseline window / maximum age | 10 min / 2 h |
| Credit cap per step | 30 s |
| Roof evidence for seeding | 60 s |
| Speed-spike protection | 60 s, 3 consistent fast fixes |
| "At the car" accuracy limit | 25 m |
| Armed-move distance | 15 m |
| Parked level | median of the first 12 samples after the car stops |
| Indoor-drop window / unblock window / at-level window | 30 s / 15 s / 20 s |
| Walking-episode start clamp | last step - 90 s |
| Indoor-geometry evidence | geo >= 0.5 and geoInfo >= 0.5 |
| CONFIRMED | >= 60 s inside and confidence >= 0.70 |
| Score weights | geo 0.45, Wi-Fi 0.35, GNSS 0.20 |

### Inside score (per candidate site, per fix)

Candidates are the sites whose lot radius contains the fix, plus every site already in the open visit.

1. **Gate (score 0)** when any of these holds:
   - `distance to anchor - accuracyM > lot_radius_m`;
   - the latch is set;
   - activity is IN_VEHICLE and the latch is **not** merely armed;
   - speed > `2 x stop_speed_mps`.

   An armed latch does not gate the score, but it blocks INSIDE_ENTER (see the vehicle latch section).
2. **Geometry:** `sigma = max(3, 0.7 * accuracyM)`. `d` is the signed distance to the usable footprint (negative inside); with no footprint, `d = dist(anchor) - inside_radius_m`. `geo = normalCdf(-d / sigma)`.
3. **Geometry weight:** `0.45 * geoInfo`, where `geoInfo = clamp(inradiusM / sigma, 0.2, 1.0)`. `inradiusM` is the maximum interior depth of the footprint (about a 12 x 12 grid), or `inside_radius_m` with no footprint.
4. **Wi-Fi:** 1.0 if a site BSSID was heard at >= wifi_strong_dbm in the last 60 s; 0.5 if heard weaker; 0.0 if a recent scan missed it. Unknown when the site has no fingerprint or there is no recent scan.
5. **GNSS:** `clamp((baseline - cn0) / cn0_drop_db, 0, 1)`.
   - The baseline is the median of the last 10 minutes of snapshots taken while the last fix (at most 30 s old) was faster than `gnss_baseline_min_speed_mps`, with at least 4 satellites used.
   - Unknown when there is no snapshot in the last 60 s, no baseline, or the baseline is more than 2 h old.
6. **Combine:** weighted mean over the known signals, renormalised, then EMA-smoothed. Threshold tests use the smoothed score of the top-ranked candidate.

### Vehicle latch (v4, Nov 22 2026)

The latch keeps a rep sitting in a parked car from scoring as inside. It also lets the engine credit a rep who left the car without the walk being seen. Plain-language reasons for each rule are in `docs/ARCHITECTURE.md` section 3.

**States.** The latch is either **latched** (scores gated), **armed** (an IN_VEHICLE was heard, but the engine is not sure it means driving), or **released**. Flags kept alongside:
- `latchByDrive`: the latch was set by a fix above the vehicle gate;
- `stepReleased`: the current release came from steps only;
- `leftCarNoDrive`: some release proved the rep left the car, and no fix above the gate has been seen since;
- `parkedReturnBlocked`: set after a parked-return cut.

**Protection.** The engine is "protected" when it is not latched and either an inside interval is open, or the last release was more than 60 s ago. A fresh engine that was never released is **not** protected (v3 said otherwise).

**Set by a fix above the vehicle gate:**
- When armed, the fix latches at once (`latchByDrive`).
- When not armed, it latches unless the engine is protected. A protected engine needs 3 consecutive fast fixes whose displacement matches the speed.

Either way, an open inside interval ends at the exit cap (below), and the park anchor is the next fix at or below `stop_speed_mps`.

**Set or arm by IN_VEHICLE** (when not stale):
- protected, or released with the latest fix below stop speed -> **arm**;
- `leftCarNoDrive` and not latched -> **arm**;
- already latched with the latest fix below stop speed -> nothing (the parked level and anchor are kept);
- otherwise -> latch at `eventTMs` (not `latchByDrive`).

**While armed:**
- the score is not gated, but there is no INSIDE_ENTER;
- possible-inside credit goes to the status-only accumulator;
- tablet use counts for status only;
- there is no Wi-Fi seeding.

**Leaving the armed state:**
- **Fix above the gate:** latched by drive.
- **Moved more than 15 m from the arm position at more than stop speed:** latched, not by drive, with the anchor taken at the next stopped fix.
- **`armed_latch_after_s` elapsed** (checked on fixes and ticks): an open inside interval ends at the arm time, or earlier at the exit cap. The engine then stays armed if `leftCarNoDrive` is set, a possible-inside run is active, or GNSS reads indoor now. Otherwise it latches here, not by drive.
- **ON_FOOT or a step release:** disarms.

**Parked GNSS level.** The parked level is learned only while latched by drive, not armed, with an anchor and the tablet stopped. It is the median of the first 12 snapshots that have at least 4 satellites and C/N0 > 0. It is then frozen until the next latch.

**Release:**
1. **ON_FOOT.** Not stale. Clears `stepReleased`.
2. **Steps.** At least `latch_release_steps` steps within `latch_release_steps_window_s`, with the latest fix not faster than `stop_speed_mps`. Never while latched without an anchor. This acts exactly as an ON_FOOT release. If the latch was set or armed, it is a **step release**:
   - New inside time then needs corroboration: a GNSS drop now (a zero-satellite snapshot, or >= `parked_drop_db` below the parked level), or mean geometry since the release >= `seed_min_geo` while C/N0 is not at the parked level. Without it, possible-inside credit is status-only.
   - Seeding additionally needs 60 s of in-use time showing the drop.
3. **Displacement.** `latch_release_fixes` fixes farther than `max(latch_release_min_m, 1.5 x accuracy)` from the anchor, spanning >= `latch_release_hold_s`. INSIDE_ENTER is then never backdated before the release fix itself (v3 said "the first far fix").

Every release sets `leftCarNoDrive`.

**Re-latch.** An "at-car" fix has accuracy <= 25 m and is within `max(latch_release_min_m, accuracy)` of the remembered anchor. It takes `latch_relatch_fixes` consecutive at-car fixes.
- **After a displacement release with no ON_FOOT since:** re-latch at once.
  - Discarded: possible-inside, tablet, roof and zero-satellite credit since the release.
- **After a foot or step release:** the return must also last `relatch_stay_s` with no new ON_FOOT.
  - Discarded: tablet, roof and zero-satellite credit since the return began (or since the step release, when there was one).
  - Kept: possible-inside credit.

In both cases discarded tablet time moves to the status-only tablet accumulator, Wi-Fi seeding evidence is cleared, and recorded inside time is always kept.

**Status-only credit.** This credit counts toward the UNVERIFIED floor, never toward inside time, tracking-extension evidence or seeding:
- possible-inside credit earned while armed, while a step release is uncorroborated, or while `parkedReturnBlocked`;
- time stopped at the site with no possible-inside score, while armed with `leftCarNoDrive` set (any score);
- time stopped at the site with no possible-inside score, while latched by drive with a parked level known, when two consecutive GNSS snapshots (<= 30 s apart, latest <= 60 s old) read indoor;
- tablet use while latched or armed and stopped (`inUseLatchedStoppedMs`).

**Exit cap by walking episode.** When an inside interval is ended by vehicle evidence, its end is no later than the walk to the car. Vehicle evidence means a moving IN_VEHICLE, a latched low-score exit, a fix above the gate latching, or the armed state latching.
- Walking episodes come from steps (steps <= `latch_release_steps_window_s` apart, reaching `latch_release_steps`), or from ON_FOOT event times when no step input was ever received. At most 64 are kept per interval.
- Indoor evidence during the interval is either:
  - two consecutive indoor-looking GNSS snapshots (zero satellites; >= `parked_drop_db` below the parked level; or, with no parked level, >= half of `cn0_drop_db` below the baseline); or
  - a fix with smoothed score >= enter, geo >= 0.5 and geoInfo >= 0.5.
- The cap is the earliest episode that ends at or after the last indoor evidence. With no indoor evidence recorded, the cap is the latest episode. With indoor evidence after every episode, there is no cap.
- The episode start is clamped to `max(start, last step - 90 s)` and is never before the interval start.

**Parked-return cut.**
- The earliest walking episode during an open interval is the candidate.
- Once `parked_return_window_s` has passed after it ends, the interval is cut at the walk's start only if all of these hold:
  1. the median C/N0 over the window (>= 3 samples) is >= parked level - `parked_return_db`;
  2. an indoor drop (30 s median, >= 3 samples, >= `parked_drop_db` below the level) was seen earlier in the interval, before the walk;
  3. at least `latch_relatch_fixes` fixes in the window were **conclusively at the car**, and they were the majority. Conclusively at the car means an at-car fix whose whole accuracy circle lies outside every visit site.
- After a cut, re-entry is blocked (status-only credit) until a 15 s median shows the drop again.
- Without a parked level nothing happens.

### Transitions and backdating

- **LOT_ARRIVE:** stopped (speed < stop speed) within a lot radius for `lot_arrive_dwell_s`. Backdated to the first stopped fix.
- **INSIDE_ENTER:**
  - Needs: smoothed score >= enter for `inside_enter_dwell_s`, with no departure evidence, not armed, corroborated (after a step release), and not `parkedReturnBlocked`.
  - Backdated to the earlier of the smoothed and raw run starts, but never before LOT_ARRIVE, the previous interval's end, or a displacement-release fix.
- **INSIDE_EXIT:** smoothed score <= exit for `inside_exit_dwell_s`, or a moving IN_VEHICLE. Backdated to the earliest of:
  - the smoothed low-run start;
  - the raw low-run start, computed with Wi-Fi from the latest scan only;
  - on a moving IN_VEHICLE, the departure-run start;
  - on vehicle evidence, the exit cap.

  The armed time-out, the parked-return cut, a gap and `closeOpenVisitNow` also end intervals, as described above.
- **LOT_DEPART:** departure evidence for `lot_depart_grace_s`, backdated to the start of the run. Departure evidence is either every visit site having `distance - accuracy > lot_radius_m`, or a moving IN_VEHICLE. A fix spanning the boundary is neutral.
- **GAP_START / GAP_END:** with no fix for `gap_timeout_s`, GAP_START is placed at the last fix and closes the open interval there. The next fix gives GAP_END. With no fix for `gap_close_visit_s`, the visit closes as TRACKING_GAP.
- **No clock cutoff:** the engine never closes a visit by hour or duration.

### Possible-inside credit

A run starts when the top candidate is not gated and its smoothed score is >= `possible_inside_score`. Each step adds `min(dt, 30 s)`. Credit starts once the run has lasted `possible_inside_run_s`, backdated to the run start. It goes to `possibleInsideMs`, or to the status-only accumulator in the cases listed above.

### Tablet use

Every input credits the time since the previous input, capped at 30 s, while a visit is open and the tablet is in use:
- **Released:** credit goes to `inUseOutOfVehicleMs`. Within it, roof time accrues while roof evidence is >= 0.5, zero-satellite time while a zero-satellite snapshot is <= 60 s old, and, after a step release, drop time while GNSS shows the drop.
- **Latched or armed and stopped:** credit goes to `inUseLatchedStoppedMs` (status only).

### Visit status at close (v4, Nov 22 2026)

0. A status passed to `closeOpenVisitNow` is used as is.
1. `TRACKING_GAP` if closed by `gap_close_visit_s`.
2. else `CONFIRMED` if inside >= 60 s, confidence >= 0.70 and not ambiguous.
3. else `TRACKING_GAP` if closed by `closeOpenVisitNow` with a gap still open.
4. else `UNVERIFIED` if any of these holds:
   - inside > 0;
   - `possibleInsideMs + possibleStatusOnlyMs >= possible_inside_min_s`;
   - `inUseOutOfVehicleMs + inUseLatchedStoppedMs >= tablet_use_min_s`.
5. else `LOT_ONLY`.

`confidence` is the chosen site's mean smoothed score over the inside fixes, or over all lot fixes when there were none. `signals_used` is a subset of `geo`, `wifi`, `gnss` for the chosen site, plus **`tablet_use`** when the tablet total in rule 4 reaches `tablet_use_min_s`. `ambiguous` needs inside time and a top-two margin under `ambiguous_margin_score`. An UNVERIFIED visit may have 0 inside seconds.

Mock fixes are ignored and produce one `Health(MOCK_LOCATION)` per 10 min.

### Wi-Fi learning on the device

Each source proposes at most once per visit. Locally administered BSSIDs and BSSIDs already in the fingerprint are never proposed. BSSIDs are ordered by scan count.

- **CONFIRMED_VISIT:**
  - Counting: while inside, scans count BSSIDs at >= `wifi_learn_min_dbm`.
  - Proposed when inside time is >= `max(wifi_learn_min_inside_s, 60)`, the top site leads by the ambiguity margin with a mean >= 0.70, and a BSSID appears in >= `wifi_learn_min_scans` scans.
- **TABLET_IN_USE:**
  - Counting: while in use and released (not latched, not armed), scans count BSSIDs at >= `wifi_strong_dbm`.
  - Proposed when all hold:
    - released;
    - `inUseOutOfVehicleMs >= tablet_use_min_s`;
    - roof time >= 60 s;
    - mean geometry over the in-use fixes >= `seed_min_geo` (always required; zero satellites no longer bypass it);
    - after a step release, >= 60 s of in-use time showing the drop;
    - the top site is unambiguous or stable;
    - a BSSID appears in >= `wifi_learn_min_scans` scans.
- **App-side hotspot filter** (`core/Sensors.kt:59-140`):
  - The connected Wi-Fi network is treated as the rep's own hotspot when its BSSID is locally administered, or its gateway is in a phone-tether range (192.168.43.0/24, 192.168.49.0/24, 172.20.10.0/28). It is also treated as one when it is metered after one of those was seen in the same connection.
  - Hotspot BSSIDs are dropped from every scan, and the last 5 are remembered on the tablet only.
  - A merely metered network is dropped only while connected.

### Engine events (output)

```kotlin
sealed class EngineEvent {
  data class Transition(val kind: TransitionKind, val visitId: String, val siteId: String,
                        val tMs: Long, val detectedAtMs: Long, val score: Float?, val candidates: List<Candidate>)
  data class VisitClosed(val summary: VisitSummary)
  data class TrackSample(val visitId: String, val siteId: String, val fix: LocationFix, val score: Float, val state: String)
  data class WifiProposal(val siteId: String, val visitId: String, val bssids: List<String>, val tMs: Long,
                          val source: WifiProposalSource = WifiProposalSource.CONFIRMED_VISIT)
  data class Health(val kind: HealthKind, val tMs: Long, val detail: String?)
}
enum class TransitionKind { LOT_ARRIVE, INSIDE_ENTER, INSIDE_EXIT, LOT_DEPART, GAP_START, GAP_END }
enum class WifiProposalSource { CONFIRMED_VISIT, TABLET_IN_USE }
enum class HealthKind { MOCK_LOCATION }       // the engine's only kind; the app adds six more (section 3)
enum class VisitStatus { CONFIRMED, LOT_ONLY, UNVERIFIED, TRACKING_GAP }
```

`VisitSummary`: `visitId, siteId, lotArriveMs, lotDepartMs, insideIntervals, insideSeconds, lotSeconds, status, confidence, signalsUsed, ambiguous, candidates (only when >= 2 ranked), gapSeconds`. TRACK_SAMPLE is emitted only within a visit site's lot radius, at most every `track_sample_min_interval_s`.

## 3. Device -> server (v4, Nov 22 2026)

`POST /api/v1/events/batch`, `Authorization: Bearer <device_token>`, body `{"batch_id": "...", "sent_at_ms": ..., "events": [...]}`. Event envelope: `event_id, type, t_ms, tz_offset_min, visit_id, site_id, payload`.

| type | payload |
|---|---|
| TRANSITION | `kind`, `detected_at_ms`, `score`, `candidates[{site_id, score, distance_m}]` |
| VISIT_CLOSED | `lot_arrive_ms, lot_depart_ms, inside_intervals, inside_seconds, lot_seconds, status, confidence, signals_used, ambiguous, candidates, gap_seconds` |
| TRACK_SAMPLE | `lat, lon, accuracy_m, speed_mps, score, state` (`ON_LOT` / `INSIDE`) |
| WIFI_PROPOSAL | `bssids` (1..50), `source` (`CONFIRMED_VISIT` default / `TABLET_IN_USE`) |
| REP_CONFIRM | `note` |
| HEARTBEAT | `battery_pct, location_enabled, fine_permission, background_permission, battery_optimization_exempt, tracking_active, in_work_window, sampling_mode, app_version, queue_depth`, plus optional booleans **`step_sensor`** and **`hotspot_filter_active`** (v4). No coordinates and no visit/site id, ever. Non-boolean values for the two optional fields are rejected. |
| HEALTH | `kind`, `detail` (<= 500 chars) |

- **`signals_used`:** the server accepts `geo`, `wifi`, `gnss` and `tablet_use` (`ingest.py:29`). Any other value is rejected.
- **HEALTH kinds** (all 7; `ingest.py:27` = app `core/WireEvents.kt:13-15`):

| kind | sent by | server effect (flags inside the work window) |
|---|---|---|
| `MOCK_LOCATION` | engine | MOCK_LOCATION (high) |
| `LOCATION_DISABLED` | app, per state change | TRACKING_UNAVAILABLE |
| `PERMISSION_REVOKED` | app, per state change | detail mentioning "activity" -> ACTIVITY_PERMISSION_MISSING (low); else TRACKING_UNAVAILABLE |
| `SERVICE_RESTARTED` | app, unclean restart | stored only |
| `BOOT` | app, boot or app update | stored only |
| `START_REFUSED` | app, Android refused to start tracking (at most hourly) | TRACKING_UNAVAILABLE, one per rep/day, with count (v4; v3 said "stored only") |
| `KEY_LOST` | app, the device token could not be decrypted (re-enrolment needed) | TRACKING_UNAVAILABLE, one per rep/day, with count (v4) |

HEALTH events never decide a visit's owner or keep a visit from being swept.

**Batch cap and client chunking (v4):**
- **Server:** at most **500 events** per batch (`settings.py:61`); more gives HTTP 413 for the whole batch. Other whole-batch errors: 422 malformed body; 409 concurrent write conflict (resend, idempotent); 401 `device no longer enrolled` when the device was revoked or purged during the request.
- **App** (`core/SyncPolicy.kt:23-26`, `core/SyncRunner.kt`):
  - Sends the oldest rows first, at most **200 events** and about **900 KB** per batch (always at least one event).
  - On 413, or on 422 with the server's own JSON body, it halves the batch until the offending event is alone. A lone refused event is held (never dropped) when it is a TRANSITION, VISIT_CLOSED, REP_CONFIRM, or HEALTH KEY_LOST/START_REFUSED; otherwise it is dropped and counted in diagnostics.
  - 5 consecutive 400/500 replies with the same first event switch to the same ladder. 502/503/504 and network errors never count.
  - A 2xx deletes rows only when `accepted + duplicates + rejected` equals the batch size.

Response 200: `{"accepted": n, "duplicates": n, "rejected": [{"event_id", "reason"}]}`. Idempotent on `event_id`, also across devices of the same rep. A rejected event never fails the batch. Accepted `t_ms` window: 60 days back to 6 h ahead of server time.

Per-event rejection reasons include:
- `rep not tracked` (every event);
- `site outside this rep's territory`;
- `unknown site_id`;
- `visit_id belongs to another rep`;
- `visit_id belongs to a manual visit`;
- `event_id already used by another rep's device`;
- `visit longer than 72 h`;
- `TRACK_SAMPLE too far from site (samples are only stored near accounts)` (> max(1000 m, 3 x lot radius));
- `payload.signals_used invalid`;
- `payload.source must be one of ...`;
- `t_ms outside the accepted window`.

**Territory and previous-owner grace (v4)** (`ingest.py:362-400`, `sites.py:282-301`):
- **Owner history:** a site keeps its last **3** previous owners with the time it moved away from each (`owner_history`, newest first; batch-6 rows with only `prev_rep_id` are carried into it).
- **Grace:** while a batch is received within **7 days** of the site moving away from a previous owner, that owner may still deliver:
  - events with `t_ms` before the move;
  - every event of a visit that began before the move (also when queued whole), including its VISIT_CLOSED;
  - every event of a visit it already has at that site.
- After 7 days, or for new visits after the move, the reason is `site outside this rep's territory`.

**Other device endpoints:**
- `POST /api/v1/device/enroll` `{"enroll_code", "device_label", "app_version"}` -> `{"device_id", "token", "rep_id", "rep_name"}`. Errors:
  - 400 `invalid, used or expired enroll code`;
  - 409 `rep not tracked; ...`;
  - 409 `enrollment conflict, retry`.

  The app shows the server's 409 detail when present (`core/Misc.kt:274-275`).
- `GET /api/v1/sites[?since=N]` -> section 1.
- `GET /api/v1/config` -> `{"work_days", "work_start", "work_end", "heartbeat_interval_s", "engine": {35 keys}, "tracking_enabled"}`.
  - `tracking_enabled` is false for untracked or inactive reps; the app treats a missing field as true.
  - When false, the app closes any open visit with the normal status rule, stops tracking and cancels its alarms. It keeps uploading its outbox and re-checks config every 6 h and on app open.

### Work window on the tablet (v4, Nov 22 2026)

- **Wrap past midnight.** The window is tablet-local and belongs to the day it starts. `work_end <= work_start` means the window ends the next day: 07:00-01:00 runs until 01:00 the next morning (`core/WorkWindow.kt:9-27`).
  - The server accepts any `work_start != work_end` (`config.py:215-218`).
  - The server's rep-day work window, heartbeat-gap and location/permission flags and `in_work_hours` all handle the wrap.
  - **GAP:** the app treats `start == end` as a 24 h window; the server never sends it.
- **Decision every 30 s** (`TrackingPolicy`, `TrackingService.kt:550-599`):
  - STOP if `tracking_enabled` is false;
  - TRACK inside the window;
  - otherwise EXTEND, only while the visit that was open at the window end keeps looking real: an inside interval is open, or `lastInsideEvidenceMs` is at most 30 min older than the later of itself and the window end.
- **On STOP** the app closes the open visit (`closeOpenVisitNow`) with the normal status rule. It passes TRACKING_GAP only when location permission is gone.
- **No clock cutoff:** a real evening visit is timed in full.

## 4. Server visit model (v4, Nov 22 2026)

Visits are rebuilt from all stored TRANSITION, VISIT_CLOSED, TRACK_SAMPLE and REP_CONFIRM events, ordered by `(t_ms, event_id)`; the latest VISIT_CLOSED is authoritative.
- **Statuses:** `OPEN | CONFIRMED | LOT_ONLY | UNVERIFIED | TRACKING_GAP | MANUAL`.
- **Visit fields:** `visit_id, device_id, rep_id, site_id, detected_site_id, rep_confirmed_site_id, lot_arrive_ms, lot_depart_ms, inside_intervals, inside_seconds, lot_seconds, status, confidence, signals_used, ambiguous, candidates, gap_seconds, gap_intervals, tz_offset_min, local_date, corrected, corrected_fields, auto_closed, auto_closed_at_ms, source ("device"|"manual"), entered_by, manual_reason, voided, voided_at_ms, voided_by`.

- **Ownership:** by rep. Any non-revoked device of the same rep may continue a visit.
- **Stale-OPEN sweep:** an OPEN visit with nothing *received* for 24 h becomes TRACKING_GAP with `auto_closed_at_ms`.
  - An open inside interval closes at the last inside evidence: an INSIDE track sample, `max(t_ms, detected_at_ms)` of INSIDE_ENTER, or GAP_START. It never closes at a later lot or car sample.
  - The lot stay ends at the last sample of any kind.
  - A later VISIT_CLOSED replaces the auto-close. A TRANSITION received after the sweep reopens the visit.
  - The sweep runs from the manager read endpoints (at most every 5 min) and from `python -m app.cli close-stale-visits`.
- **AUTO_CLOSED_NO_ENTRY:** an auto-closed TRACKING_GAP with 0 inside seconds. It raises a flag and is not counted as a visit.
- **72 h cap:** a VISIT_CLOSED spanning more than 72 h is rejected.
- **LONG_VISIT (medium):** a closed device visit with lot time over 16 h.
  - Until it is released, its inside time is **held** out of `total_inside_hours` and `avg_inside_minutes` (`held_long_visit_count`, `held_long_visit_hours`). It still counts in `visit_count`.
  - Released by a correction of `status` or `inside_intervals`, or by **confirm-as-recorded** (below).
- **No hour rule.** While a rep has an open visit, the today board and the devices page judge device health as in work hours.
- **MANUAL visits:** manager-entered, under 16 h, in the rep's territory unless an admin overrides. Editable and voidable with audit rows. They are never touched by device events, never corrected, never flagged, and counted only in `manual_*` figures.
- **REP_CONFIRM:** applies only to ambiguous visits, for a candidate or a site within 300 m. The chosen site's confidence becomes `min(visit, chosen candidate score)`, and the visit is never demoted to LOT_ONLY.
- **Corrections:** audited rows on top of the device row. `corrected_fields` lists the corrected field names.

**Wi-Fi learning on the server** (`services/wifi.py`):
- **Promotion:** `CONFIRMED_VISIT` promotes after 2 distinct visits; `TABLET_IN_USE` on the first proposal. Locally administered and blacklisted BSSIDs are ignored.
- **Global blacklist:** a BSSID proposed for two sites more than 300 m apart.
- **Rep hotspot rule (v4):** a `TABLET_IN_USE` seed (now, or earlier at another site) that the same rep also reports at other sites is treated as that rep's own hotspot when either:
  - one of those sites is more than 150 m away; or
  - there are 3 or more other sites.

  It is then removed from and blocked for that rep's territory only.
- **Unblock (v4):** an admin unblock stores an allow marker; afterwards only reports received after the unblock count toward the rule. The unblock restores the BSSID on every site of the rep where the stored reports still justify it. Fresh evidence re-blocks (audit `wifi.rep_reblock`).
- **Learning source:** recorded per BSSID (`CONFIRMED_VISIT`, `TABLET_IN_USE`, `IMPORTED`). Imports mark their BSSIDs `IMPORTED`, and a purge never removes them.

**Manager endpoints added in batches 8 and 11 (v4)** (all CSRF; full shapes in `backend/API.md`):

| Endpoint | Role | Effect |
|---|---|---|
| `DELETE /api/v1/mgr/reps/{rep_id}/wifi-blocks/{bssid}` | admin | Unblock a rep hotspot entry. 200 `{"rep_id", "bssid", "unblocked": true, "restored_site_ids": [...]}`; 404 no such block; 422 malformed BSSID. Audit `wifi.rep_unblock` (+ `wifi.rep_unblock_restore` with `site_ids`). `restored_site_ids` (added Nov 23, always present, may be `[]`) is the same list as the audit row's `site_ids`; the dashboard names those sites in its banner. |
| `POST /api/v1/mgr/visits/{visit_id}/confirm-as-recorded` | manager/admin | Body `{"reason"}` (required). Changes no value. Writes correction `field: "confirmed_as_recorded"` and audit `visit.confirm_as_recorded`, and releases a held LONG_VISIT. 201 = visit detail + `created`; 409 when nothing is held; 404 unknown visit. |
| `GET /api/v1/mgr/sites` items: `wifi_tablet_seeded_count` | manager/admin | Number of the site's networks whose learning source is `TABLET_IN_USE`. |
| `GET /api/v1/mgr/sites/{id}`: `owner_history`, `wifi_rep_blocks`, `wifi_sources` | manager/admin | Previous owners (newest first), the rep's hotspot blocks, and the learning source per BSSID. |
| `GET /api/v1/mgr/devices` items: `step_sensor`, `hotspot_filter_active` | manager/admin | From the latest heartbeat (null if not sent). |

**Flags** (computed on read, review items only):

| type | severity | rule |
|---|---|---|
| `LOT_ONLY` | medium | effective LOT_ONLY with lot >= 5 min |
| `SHORT_VISIT` | low | CONFIRMED with inside < 10 min |
| `UNVERIFIED` | medium | effective UNVERIFIED |
| `AUTO_CLOSED_NO_ENTRY` | medium | swept, TRACKING_GAP, 0 inside |
| `LONG_VISIT` | medium | lot over 16 h, not yet released |
| `MOCK_LOCATION` | high | per rep/day with count |
| `TRACKING_UNAVAILABLE` | high | heartbeat gap > 30 min in the work window; location off; location permission missing; START_REFUSED; KEY_LOST |
| `ACTIVITY_PERMISSION_MISSING` | low | PERMISSION_REVOKED naming activity |
| `BATTERY_OPTIMIZATION_NOT_EXEMPT` | medium | latest heartbeat of the day says not exempt |

Device and health flags are produced only for active, tracked reps.

**Purge** (`POST /mgr/reps/{id}/purge-tracking`, admin) deletes the rep's device data. Optionally (`clear_blacklist_from_rep`) it also clears blacklist entries that no remaining proposal justifies. **GAP:** an imported BSSID that the purged rep also reported on 2+ visits before batch 6 is recorded as learned and is removed by a purge until a re-import lists it (`API.md:721-723`).

## 5. Roles

- `device` (bearer token): section 3 only.
- `manager` / `admin` (session cookie + CSRF): `/api/v1/mgr/*` and the dashboard. Only `admin` can:
  - manage users;
  - override territory on manual visits;
  - purge a rep's tracking data;
  - unblock rep hotspot entries.
- Reps have `tracked` (default true). An untracked rep's devices get `tracking_enabled: false`, and all their events are rejected.
- No rep web login in v1.

## Change history

- v2 (2026-11-21): geometry weight scaling; possible-inside evidence; server ownership by rep and stale sweep.
- v3 (2026-11-22): vehicle latch with hold and re-latch; tablet use and Wi-Fi seeding; per-rep territory; untracked reps; manual visits; 72 h cap; no after-hours cutoff.
- v4 (2026-11-22, later): 35 engine keys with ranges and the parked pair rule; activity event time; steps; armed latch; left-the-car state; status-only credit; exit cap by walking episode; parked GNSS level and parked-return cut; `closeOpenVisitNow`; HEARTBEAT optional fields; `tablet_use` accepted; 7 HEALTH kinds with flags; batch cap and chunking; past-midnight windows; previous-owner grace; rep hotspot rule and unblock; confirm-as-recorded; held LONG_VISIT; `wifi_tablet_seeded_count`.
