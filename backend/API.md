# Field Visit Tracker backend: Manager API (v1)

Device endpoints are specified in `docs/CONTRACT.md` section 3 and are not repeated here.

## Conventions

- Base path `/api/v1`. JSON in and out. Times are epoch ms UTC (`*_ms`); dates are device-local `YYYY-MM-DD`.
- Errors: `{"detail": "message"}` (FastAPI validation errors: `{"detail": [ ... ]}`). Codes: 401 not logged in,
  403 wrong role or bad CSRF, 404 not found, 409 conflict, 413 batch too large, 422 invalid input, 429 login locked.
- **Session**: `POST /auth/login` sets cookie `ecvt_session` (HttpOnly, SameSite=Lax, Path=/, Secure when
  `ECVT_COOKIE_SECURE=1`, lifetime `ECVT_SESSION_HOURS`, default 12 h). The browser sends it automatically
  (`fetch(..., {credentials: "same-origin"})`).
- **CSRF**: every POST/PUT/PATCH/DELETE under `/api/v1/mgr/*` and `/api/v1/auth/logout` must send header
  `X-CSRF-Token: <csrf_token>`. The token comes from the login response or `GET /auth/me`, is bound to the
  session and changes on every login. Missing/wrong token -> 403. GETs need no token.
- Roles: `manager` and `admin` can use everything under `/mgr`; `/mgr/users*` is admin-only. Device bearer tokens
  never work here (401).
- Pagination (where noted): query `page` (1-based, default 1), `page_size` (default 50); response
  `{"items": [...], "page": 1, "page_size": 50, "total": 123}`.
- Date ranges: `date_from`/`date_to` default to today (in `default_tz_offset_min`, see config); max 366 days.
- Visits are always returned in their **effective** form: device-derived values with manager corrections
  applied, plus `corrected: true|false`. `inside_intervals` of an OPEN visit may end in `null` (still inside).
- No sales, revenue or dollar fields exist anywhere in v1. Tier label only.

### Shared objects

**Visit (effective)** as used in lists and timelines:

```json
{
  "visit_id": "6b0c...", "device_id": "d1e2...", "rep_id": "jimmy",
  "site_id": "s_alpha", "detected_site_id": "s_alpha", "rep_confirmed_site_id": null,
  "lot_arrive_ms": 1795017600000, "lot_depart_ms": 1795019700000,
  "inside_intervals": [[1795017660000, 1795019460000]],
  "inside_seconds": 1800, "lot_seconds": 2100, "inside_minutes": 30.0, "lot_minutes": 35.0,
  "status": "CONFIRMED", "confidence": 0.9, "signals_used": ["geo", "gnss"], "ambiguous": false,
  "candidates": [{"site_id": "s_alpha", "score": 0.9, "distance_m": 6.1}],
  "gap_seconds": 0, "gap_intervals": [], "tz_offset_min": -420, "local_date": "2026-11-18",
  "auto_closed": false, "auto_closed_at_ms": null,
  "updated_at_ms": 1795060800000, "corrected": false,
  "site": {"site_id": "s_alpha", "name": "Alpha Salon", "tier": "A", "address": "1 Main St", "city": "Scottsdale",
           "state": "AZ", "zip": "85260", "lat": 33.5, "lon": -111.9, "entrance": null, "footprint": null,
           "lot_radius_m": 120.0, "inside_radius_m": 25.0},
  "flags": []
}
```

`status`: `OPEN | CONFIRMED | LOT_ONLY | UNVERIFIED | TRACKING_GAP`. `flags`: subset of
`LOT_ONLY | SHORT_VISIT | UNVERIFIED` for this visit. `gap_intervals`: `[[start_ms, end_ms|null]]` from GAP_START/GAP_END.
`site` is `null` if the site was deleted.

`auto_closed: true` means the server closed a visit that stayed OPEN with nothing **received by the server** for
more than 24 h (server receipt time, not device `t_ms`; tablet lost/reset before VISIT_CLOSED): status
`TRACKING_GAP`, open inside intervals and `lot_depart_ms` closed at the last TRANSITION/TRACK_SAMPLE time (no inside
time is invented), `auto_closed_at_ms` = when the sweep ran. If the real VISIT_CLOSED arrives later it replaces this
and `auto_closed` returns to `false`; if a further TRANSITION arrives later (queued tail of a live visit) the visit
**reopens** (`OPEN`, `auto_closed: false`) and is swept again only after another 24 h of silence. An auto-closed
visit with zero inside time is raised as `AUTO_CLOSED_NO_ENTRY` and is not counted as a visit. The sweep runs from
`today`, `reps/{id}/day`, `visits`, `scorecard` and `flags` at most once per 5 minutes per server process, and from
`python -m app.cli close-stale-visits` (cron-friendly).

REP_CONFIRM on an ambiguous visit to a site other than the detected one re-evaluates with
**`min(visit confidence, chosen site's candidate score)`** (shown as `confidence`): a rep's tap can lower confidence
but never raise it. If the chosen site is not in `candidates`, `confidence` becomes `null` and the visit stays
`UNVERIFIED`. Re-evaluation never turns an engine-UNVERIFIED visit into `LOT_ONLY`, even with 0 inside seconds
(contract v2: UNVERIFIED may mean "possible inside, entry not confirmed"). REP_CONFIRM on a non-ambiguous visit is
recorded in `rep_confirmed_site_id` only.

**Site**: exactly the contract section 1 object, plus `updated_at_ms` in manager responses.

**Flag**:

```json
{"flag_id": "LOT_ONLY:jimmy:2026-11-18:6b0c...", "type": "LOT_ONLY", "severity": "medium", "rep_id": "jimmy",
 "date": "2026-11-18", "tz_offset_min": -420, "visit_id": "6b0c...", "site_id": "s_alpha",
 "site_name": "Alpha Salon", "device_id": "d1e2...", "start_ms": 1795024800000, "end_ms": 1795025400000,
 "minutes": 10.0, "count": 1, "detail": "stopped on the lot, never detected inside"}
```

| type | severity | rule |
|---|---|---|
| `LOT_ONLY` | medium | LOT_ONLY stop >= 5 min |
| `SHORT_VISIT` | low | CONFIRMED, inside < 10 min |
| `UNVERIFIED` | medium | awaiting review |
| `MOCK_LOCATION` | high | one per rep/day, `count` = reports |
| `TRACKING_UNAVAILABLE` | high | one per heartbeat gap > 30 min inside the work window on a work day (`start_ms`/`end_ms` = gap); plus one per rep/day for "device reported location off" and one for "device reported location permission missing" (fine/background location), with `count` |
| `ACTIVITY_PERMISSION_MISSING` | low | HEALTH `PERMISSION_REVOKED` whose `detail` mentions activity (e.g. `ACTIVITY_RECOGNITION`); location still works, so it is *not* TRACKING_UNAVAILABLE. One per rep/day with `count` |
| `BATTERY_OPTIMIZATION_NOT_EXEMPT` | medium | a device's latest heartbeat of that local day reports `battery_optimization_exempt: false` (tracking may not auto-start). One per device/day, `device_id` set, `start_ms` = that heartbeat |
| `LONG_VISIT` | medium | closed device visit with lot time over 16 h that no manager correction has confirmed yet (visits up to 72 h are accepted; usually a missed departure, e.g. a visit swept over a weekend whose VISIT_CLOSED arrived later). Its inside time is held out of scorecard totals (`held_long_visit_hours`); a correction of the visit's `status` or `inside_intervals` clears the flag and releases the time (a site-only correction does not; batch 8). Visit flag |
| `AUTO_CLOSED_NO_ENTRY` | medium | visit closed by the stale-OPEN sweep (`auto_closed`) whose effective status is TRACKING_GAP with 0 inside seconds (tablet went silent after LOT_ARRIVE). Visit flag (`visit_id`, `site_id` set, `minutes` = lot minutes). Not counted as a visit; a manager correction of status or intervals clears it |

`tz_offset_min` is the visit's offset for visit flags, else the rep's offset for that day (first event that day,
else the latest known, else `default_tz_offset_min`); render `start_ms`/`end_ms` with it. `device_id` is set for
visit and battery flags, else null. Non-visit flags have `visit_id`, `site_id`, `site_name`, `minutes` = null where
not applicable. Device/health flags (everything except LOT_ONLY / SHORT_VISIT / UNVERIFIED / AUTO_CLOSED_NO_ENTRY /
LONG_VISIT) are only produced for **active, tracked** reps. Untracked reps are left out of `GET /mgr/flags` and the
today board unless `include_untracked=true` (or `rep_id` names them). Manual and voided visits raise no flags.
Nothing depends on the hour of a visit. Flags are computed on read, never stored.

**tracking_state**: `OK | STALE (no heartbeat > 30 min) | LOCATION_OFF | PERMISSION_MISSING | NOT_TRACKING |
NO_DATA (device never sent a heartbeat) | NO_DEVICE | OUTSIDE_WORK_HOURS | NOT_TRACKED` (`NOT_TRACKED`: rep has
`tracked: false`, only visible with `include_untracked=true`). `OUTSIDE_WORK_HOURS` describes the device only; an
open visit is always returned in the today board's `open_visit`. `OUTSIDE_WORK_HOURS` = the rep has a
device but "now" (in the rep's latest known tz offset, else `default_tz_offset_min`) is outside the configured work
days/hours, when tracking is off by design; it takes precedence over every state except `NO_DEVICE`.

**Security headers** on every response, including unhandled 500s: `X-Frame-Options: DENY`,
`Content-Security-Policy` (the dashboard's meta policy plus `frame-ancestors 'none'`), `X-Content-Type-Options:
nosniff`, `Referrer-Policy: same-origin`. Every `/api/...` response also carries `Cache-Control: no-store`. When
`ECVT_COOKIE_SECURE=1` (HTTPS), every response carries `Strict-Transport-Security: max-age=31536000`.

---

## Health

`GET /healthz` (no auth) -> `{"ok": true, "version": "0.1.0"}`

## Auth

### POST /api/v1/auth/login

```json
{"username": "craig", "password": "correct horse battery"}
```
200 (+ `Set-Cookie: ecvt_session=...; HttpOnly; Max-Age=43200; Path=/; SameSite=lax`):
```json
{"user": {"id": 2, "username": "craig", "role": "manager", "active": true, "created_at_ms": 1795000000000},
 "csrf_token": "4f1c0b8e...64 hex"}
```
401 `{"detail": "invalid username or password"}`.

Throttling (progressive delay, never an indefinite lock): failures are counted per **(username, client IP)** and per
**client IP** across usernames. After 5 failures for a pair (or 20 for an IP) every further failure imposes a delay of
15 s, 30 s, 60 s, ... capped at 15 min; counters reset after 1 h without a failure, and a successful login clears
the pair. During a delay the server answers 429 `{"detail": "too many failed attempts; try again later"}` with
`Retry-After` seconds, without checking the password. A wrong-password attacker elsewhere therefore cannot lock
a manager out of their own network. Each attempt is counted *before* the password check by an atomic
compare-and-swap, so parallel guesses (threads or worker processes) cannot all slip through one delay window;
simultaneous first failures never error. Rows idle for longer than the 1 h window are deleted whenever a failure is
recorded. Client IP = the direct peer; with `ECVT_TRUST_PROXY=1` (the docker-compose default, safe because the app
port is bound to 127.0.0.1) the last `X-Forwarded-For` hop (the one your proxy appended) is used instead, and the
container's uvicorn trusts proxy headers to match. `ECVT_ENV=production` with `ECVT_TRUST_PROXY=0` logs a startup
warning (behind a proxy every client would share one throttle key).

### POST /api/v1/auth/logout (CSRF)
Body none. 200 `{"ok": true}`; the session is deleted server-side and the cookie cleared.

### GET /api/v1/auth/me
200 `{"user": {...same as login...}, "csrf_token": "4f1c..."}`; 401 when not logged in. Call on page load.

---

## Today board

### GET /api/v1/mgr/today?date=2026-11-18
`date` optional (default today). Active reps only.

```json
{
  "date": "2026-11-18", "now_ms": 1795060800000,
  "reps": [{
    "rep_id": "jimmy", "rep_name": "Jimmy",
    "device_health": {"device_count": 1, "last_heartbeat_ms": 1795017600000, "minutes_since_heartbeat": 12.0,
                      "tracking_state": "OK", "tz_offset_min": -420, "in_work_hours": true,
                      "battery_optimization_exempt": true, "battery_pct": 81, "sampling_mode": "NEAR",
                      "in_work_window": true, "app_version": "0.1.0"},
    "open_visit": { "...": "Visit (effective) with status OPEN, or null" },
    "counts": {"visits": 3, "confirmed": 2, "unverified": 1, "lot_only": 2, "tracking_gap": 0, "open": 1,
               "inside_minutes": 45.0, "lot_minutes": 75.0},
    "flag_count": 6
  }]
}
```
`counts.visits` = CONFIRMED + UNVERIFIED + TRACKING_GAP (LOT_ONLY and OPEN counted separately). Minutes are
summed over all of the rep's visits that day. `device_health.tz_offset_min` = the rep's latest known offset (else
`default_tz_offset_min`); `in_work_hours` = whether "now" is inside the work window in that offset (drives
`OUTSIDE_WORK_HOURS`); `battery_optimization_exempt` comes from the latest heartbeat (null if none).

## Rep day timeline

### GET /api/v1/mgr/reps/{rep_id}/day?date=2026-11-18

```json
{
  "rep_id": "jimmy", "rep_name": "Jimmy", "rep_active": true, "date": "2026-11-18", "tz_offset_min": -420,
  "work_window": {"start_ms": 1795010400000, "end_ms": 1795053600000},
  "visits": [ { "...": "Visit (effective)" } ],
  "gaps": [
    {"kind": "TRACKING_GAP", "start_ms": 1795030800000, "end_ms": null, "visit_id": "6b0c...", "tz_offset_min": -420},
    {"kind": "HEARTBEAT_GAP", "start_ms": 1795014000000, "end_ms": 1795053600000, "visit_id": null,
     "tz_offset_min": -420}
  ],
  "totals": {"visits": 3, "confirmed": 2, "unverified": 1, "lot_only": 2, "tracking_gap": 0, "open": 1,
             "inside_minutes": 45.0, "lot_minutes": 75.0},
  "flags": [ { "...": "Flag" } ]
}
```
Visits ordered by `lot_arrive_ms`. `work_window` is null on non-work days. 404 unknown rep. Top-level
`tz_offset_min` is the offset used for the day's work window / heartbeat gaps; TRACKING_GAP segments carry their
visit's offset. For the map, use
each visit's `site` (anchor/footprint) and `GET /mgr/visits/{id}` for track samples.

## Visits

### GET /api/v1/mgr/visits?date_from=&date_to=&rep_id=&site_id=&status=&page=&page_size=
Paginated (`page_size` max 200), newest first. `site_id` and `status` filter on the effective values.
```json
{"items": [ { "...": "Visit (effective)" } ], "page": 1, "page_size": 50, "total": 6,
 "date_from": "2026-11-18", "date_to": "2026-11-18"}
```

### GET /api/v1/mgr/visits/{visit_id}

```json
{
  "visit": { "...": "Visit (effective)" },
  "device_view": { "...": "Visit as derived from device events, without corrections (no inside_minutes/corrected/site/flags)" },
  "transitions": [{"event_id": "e1", "t_ms": 1795017600000, "tz_offset_min": -420, "received_at_ms": 1795060800000,
                   "site_id": "s_alpha", "kind": "LOT_ARRIVE", "detected_at_ms": 1795017630000, "score": null,
                   "candidates": []}],
  "track_samples": [{"t_ms": 1795018200000, "lat": 33.5, "lon": -111.9, "accuracy_m": 6.5, "speed_mps": 0.0,
                     "score": 0.9, "state": "INSIDE"}],
  "visit_closed_events": [{"event_id": "e5", "t_ms": 1795019700000, "tz_offset_min": -420,
                           "received_at_ms": 1795060800000, "site_id": "s_alpha", "payload": { "...": "contract VISIT_CLOSED payload" }}],
  "rep_confirms": [{"event_id": "e6", "t_ms": 1795019800000, "tz_offset_min": -420, "received_at_ms": 1795060800000,
                    "site_id": "s_beta", "note": null}],
  "wifi_proposals": [{"event_id": "e7", "t_ms": 1795019000000, "tz_offset_min": -420, "received_at_ms": 1795060800000,
                      "site_id": "s_alpha", "bssids": ["a4:2b:b0:11:22:33"]}],
  "corrections": [{"id": 1, "visit_id": "6b0c...", "field": "status", "old_value": "CONFIRMED",
                   "new_value": "UNVERIFIED", "reason": "rep was next door", "username": "craig",
                   "created_at_ms": 1795060900000}],
  "candidate_sites": [ { "...": "site brief (as Visit.site) for the effective, detected and candidate sites" } ]
}
```
404 unknown visit.

### POST /api/v1/mgr/visits/{visit_id}/corrections (CSRF)
Send `reason` plus one or more of `site_id`, `status`, `inside_intervals`. Unknown fields -> 422.
```json
{"reason": "rep was next door", "site_id": "s_beta", "status": "UNVERIFIED",
 "inside_intervals": [[1795017900000, 1795019100000]]}
```
- `status`: `CONFIRMED | LOT_ONLY | UNVERIFIED | TRACKING_GAP`; `site_id` must exist; intervals: <= 50
  integer pairs, end > start, non-overlapping (sorted on save). `inside_seconds` is recomputed from them.
- One audit row per changed field (`old_value` = previous effective value). Fields equal to the current
  effective value are skipped; if nothing changes -> 422. The device-derived row is never modified; later device
  events keep rebuilding it and corrections stay on top.

201: same body as `GET /mgr/visits/{id}` plus `"created": [Correction, ...]`.

## Scorecard

### GET /api/v1/mgr/scorecard?date_from=&date_to=&rep_id=&include_unvisited=true

```json
{
  "date_from": "2026-11-01", "date_to": "2026-11-30", "rep_id": null,
  "orders_connected": false, "orders_status": "orders not connected",
  "totals": {"visit_count": 3, "confirmed_visit_count": 2, "lot_only_count": 2, "auto_closed_no_entry_count": 0,
             "open_visit_count": 1, "total_inside_hours": 0.75, "sites_listed": 3, "sites_visited": 1},
  "sites": [{"site_id": "s_alpha", "name": "Alpha Salon", "tier": "A", "address": "1 Main St", "city": "Scottsdale",
             "rep_id": "jimmy", "active": true, "visit_count": 3, "confirmed_visit_count": 2, "lot_only_count": 1,
             "auto_closed_no_entry_count": 0, "open_visit_count": 1, "total_inside_hours": 0.75,
             "avg_inside_minutes": 15.0, "last_visit_date": "2026-11-18"}]
}
```
Definitions (effective statuses, OPEN visits excluded from every figure except `open_visit_count`):
`visit_count` = CONFIRMED + UNVERIFIED + TRACKING_GAP, **excluding** auto-closed visits with 0 inside seconds;
`auto_closed_no_entry_count` = those excluded visits (each also raises flag `AUTO_CLOSED_NO_ENTRY`; the today board
and rep-day `counts.visits` use the same rule); `confirmed_visit_count` = CONFIRMED; `lot_only_count` =
LOT_ONLY of any length; `total_inside_hours` = sum of inside seconds of closed visits / 3600 (2 dp);
`avg_inside_minutes` = that sum / `visit_count` / 60 (1 dp), null when `visit_count` = 0; `last_visit_date` = latest
`local_date` among `visit_count` visits. `include_unvisited=true` also lists active sites with no visits (limited
to `rep_id`'s territory when given). Sorted by `visit_count` desc, then name. No sales fields while
`orders_connected` is false.

## Flags

### GET /api/v1/mgr/flags?date_from=&date_to=&rep_id=&type=

```json
{"date_from": "2026-11-18", "date_to": "2026-11-18", "rep_id": null,
 "counts": {"LOT_ONLY": 1, "SHORT_VISIT": 1, "TRACKING_UNAVAILABLE": 2, "MOCK_LOCATION": 1, "UNVERIFIED": 1},
 "items": [ { "...": "Flag" } ]}
```
Sorted by date, rep, start time. `type` filters to one flag type (422 if unknown).

## Sites

### GET /api/v1/mgr/sites?q=&rep_id=&active=&page=&page_size=
`q` matches name, address, city or site_id (case-insensitive substring). `page_size` max 500.
```json
{"items": [ { "...": "Site + updated_at_ms" } ], "page": 1, "page_size": 50, "total": 1, "sites_version": 4}
```

### GET /api/v1/mgr/sites/{site_id}
```json
{"site": { "...": "Site + updated_at_ms" }, "sites_version": 4,
 "history": [{"id": 7, "username": "craig", "action": "site.patch",
              "detail": {"changes": {"lot_radius_m": {"old": 120.0, "new": 150.0}}, "reason": "big lot",
                         "sites_version": 4},
              "created_at_ms": 1795060900000}]}
```

### PATCH /api/v1/mgr/sites/{site_id} (CSRF)
Send only the fields to change; any other field (e.g. `tier`, `name`) -> 422.
```json
{"entrance": {"lat": 33.50005, "lon": -111.90002},
 "footprint": [[33.5, -111.9001], [33.5001, -111.9001], [33.5001, -111.9], [33.5, -111.9]],
 "footprint_quality": "UNIT", "lot_radius_m": 150, "inside_radius_m": 20, "active": true,
 "reason": "drew the unit from the storefront"}
```
- `entrance`: `{lat, lon}` or null. `footprint`: >= 3 `[lat, lon]` points (<= 500), valid simple polygon, or null.
- Touching `footprint` or `footprint_quality` sets `footprint_source` to `"manual"` (null if footprint cleared;
  clearing also sets quality `NONE`; a new footprint without a quality defaults to `BUILDING` if it was `NONE`).
- `lot_radius_m` 20..400 (the engine's range; batch 6), `inside_radius_m` 3..300, inside < lot. `active` boolean.
- Any real change bumps the sites version (devices refetch) and writes an audit row. 200:
```json
{"site": { "...": "Site + updated_at_ms" }, "sites_version": 5}
```

## Devices

### GET /api/v1/mgr/devices?rep_id=&include_revoked=true
```json
{"items": [{"device_id": "d1e2...", "rep_id": "jimmy", "rep_name": "Jimmy", "label": "Galaxy Tab A9",
            "app_version": "0.1.0", "created_at_ms": 1795000000000, "revoked_at_ms": null, "revoked": false,
            "last_seen_ms": 1795060000000, "last_heartbeat_ms": 1795059900000,
            "last_heartbeat": {"battery_pct": 81, "location_enabled": true, "fine_permission": true,
                               "background_permission": true, "battery_optimization_exempt": true,
                               "tracking_active": true, "in_work_window": true, "sampling_mode": "FAR",
                               "app_version": "0.1.0", "queue_depth": 0},
            "last_tz_offset_min": -420, "tz_offset_min": -420, "battery_optimization_exempt": true,
            "tracking_state": "OK"}]}
```
`tz_offset_min` = `last_tz_offset_min` if the device ever sent a heartbeat, else `default_tz_offset_min` (always
set; use it to render this device's times). `tracking_state` uses the device's own offset for `OUTSIDE_WORK_HOURS`;
revoked devices report `NO_DEVICE`.

### POST /api/v1/mgr/devices/{device_id}/revoke (CSRF)
No body. 200: the device object above with `revoked: true`. Idempotent. The token stops working immediately (401).

## Enroll codes

### GET /api/v1/mgr/enroll-codes?rep_id=
Only a SHA-256 of each code is stored, so lists show `code_hint` (last 2 chars), never the code.
```json
{"items": [{"id": 3, "code_hint": "7K", "rep_id": "jimmy", "created_by": "craig", "created_at_ms": 1795000000000,
            "expires_at_ms": 1795604800000, "used_at_ms": null, "used_by_device_id": null, "status": "ACTIVE",
            "tz_offset_min": -420}]}
```
`status`: `ACTIVE | USED | EXPIRED`. `tz_offset_min` = the rep's latest known offset (from any of its devices),
else `default_tz_offset_min`.

### POST /api/v1/mgr/enroll-codes (CSRF)
`{"rep_id": "jimmy"}` -> 201: the item above plus `"code": "HQ4M2P7K"` (shown once; single use; 7-day expiry).
422 unknown/inactive rep.

## Reps

### GET /api/v1/mgr/reps
```json
{"items": [{"rep_id": "jimmy", "name": "Jimmy", "active": true, "created_at_ms": 1795000000000,
            "device_count": 1, "active_device_count": 1, "site_count": 212}]}
```

### POST /api/v1/mgr/reps (CSRF)
`{"rep_id": "maria", "name": "Maria"}` -> 201 rep object. `rep_id`: lowercase `a-z 0-9 _ . -`, <= 64. 409 if it exists.

### PATCH /api/v1/mgr/reps/{rep_id} (CSRF)
Any of `{"name": "Maria G.", "active": false}` -> 200 rep object (same shape as the list item). Other fields -> 422;
empty name -> 422; unknown rep -> 404. Each real change writes an audit row (`rep.patch`). An inactive rep is
hidden from `today`, cannot get new enroll codes, and its devices produce no device/health flags
(TRACKING_UNAVAILABLE, MOCK_LOCATION, ACTIVITY_PERMISSION_MISSING, BATTERY_OPTIMIZATION_NOT_EXEMPT); its visit
review flags remain. Devices are not revoked automatically.

## Config

### GET /api/v1/mgr/config
```json
{"work_days": [1, 2, 3, 4, 5, 6], "work_start": "07:00", "work_end": "19:00", "heartbeat_interval_s": 900,
 "default_tz_offset_min": -420,
 "engine_overrides": {"inside_enter_dwell_s": 30},
 "engine_defaults": {"near_radius_m": 400, "stop_speed_mps": 1.5, "lot_arrive_dwell_s": 30,
                     "inside_enter_score": 0.7, "inside_exit_score": 0.3, "inside_enter_dwell_s": 45,
                     "inside_exit_dwell_s": 60, "score_ema_alpha": 0.35, "lot_depart_grace_s": 90,
                     "gap_timeout_s": 300, "gap_close_visit_s": 2700, "ambiguous_margin_score": 0.15,
                     "cn0_drop_db": 8.0, "wifi_strong_dbm": -70, "wifi_learn_min_dbm": -65,
                     "wifi_learn_min_scans": 3, "wifi_learn_min_inside_s": 300, "track_sample_min_interval_s": 15,
                     "possible_inside_score": 0.45, "possible_inside_min_s": 300, "possible_inside_run_s": 60,
                     "latch_release_min_m": 15, "latch_release_fixes": 3,
                     "latch_release_hold_s": 30, "latch_relatch_fixes": 3, "relatch_stay_s": 60,
                     "tablet_use_min_s": 120, "gnss_baseline_min_speed_mps": 3.0, "seed_min_geo": 0.2,
                     "latch_release_steps": 10, "latch_release_steps_window_s": 30,
                     "armed_latch_after_s": 120, "parked_drop_db": 3.0, "parked_return_window_s": 90,
                     "parked_return_db": 1.5},
 "engine_effective": { "...": "defaults with overrides applied (this is what devices get)" }}
```

Engine keys and override ranges (type, min..max inclusive). There are 35 keys, exactly the set the app maps:

| key | default | range |
|---|---|---|
| near_radius_m | 400 | int 50..5000 |
| stop_speed_mps | 1.5 | float 0.1..10 |
| lot_arrive_dwell_s | 30 | int 1..3600 |
| inside_enter_score / inside_exit_score | 0.70 / 0.30 | float 0..1 (exit < enter) |
| inside_enter_dwell_s / inside_exit_dwell_s | 45 / 60 | int 1..3600 |
| score_ema_alpha | 0.35 | float 0.01..1 |
| lot_depart_grace_s | 90 | int 1..3600 |
| gap_timeout_s | 300 | int 30..7200 |
| gap_close_visit_s | 2700 | int 60..86400 (> gap_timeout_s) |
| ambiguous_margin_score | 0.15 | float 0..1 |
| cn0_drop_db | 8.0 | float 0.5..40 |
| wifi_strong_dbm / wifi_learn_min_dbm | -70 / -65 | int -120..0 |
| wifi_learn_min_scans | 3 | int 1..100 |
| wifi_learn_min_inside_s | 300 | int 0..86400 |
| track_sample_min_interval_s | 15 | int 1..3600 |
| possible_inside_score | 0.45 | float 0.2..0.9 (contract v2) |
| possible_inside_min_s | 300 | int 60..3600 (contract v2) |
| possible_inside_run_s | 60 | int 0..600 (engine round 3) |
| latch_release_min_m | 15 | int 5..100 (engine round 3) |
| latch_release_fixes | 3 | int 1..20 (engine round 3) |
| latch_release_hold_s | 30 | int 0..300 (engine v3, batch 6) |
| latch_relatch_fixes | 3 | int 1..20 (engine v3, batch 6) |
| relatch_stay_s | 60 | int 0..600 (engine v3, batch 6) |
| tablet_use_min_s | 120 | int 30..1800 (engine v3, batch 6) |
| gnss_baseline_min_speed_mps | 3.0 | float 1..10 (engine v3, batch 6) |
| seed_min_geo | 0.2 | float 0..1 (engine v3, batch 6) |
| latch_release_steps | 10 | int 3..100 (batch 8) |
| latch_release_steps_window_s | 30 | int 5..300 (batch 8) |
| armed_latch_after_s | 120 | int 30..600 (s) |
| parked_drop_db | 3.0 | float 2.0..6.0 (dB below the parked GNSS level = indoor drop) |
| parked_return_window_s | 90 | int 60..180 (s) |
| parked_return_db | 1.5 | float 1.0..3.0 (dB; must be <= parked_drop_db - 1.0, batch 11) |

### PUT /api/v1/mgr/config (CSRF)
Any subset of `work_days`, `work_start`, `work_end`, `heartbeat_interval_s`, `default_tz_offset_min`,
`engine_overrides`. Supplied keys replace the stored value (`engine_overrides` is replaced as a whole; send `{}` to
reset). Unknown keys -> 422.
```json
{"work_days": [1, 2, 3, 4, 5], "work_end": "18:30", "engine_overrides": {"inside_enter_dwell_s": 30}}
```
Validation: work_days distinct ISO weekdays 1..7; times `HH:MM`, start != end (an end at or before the start means
the window crosses midnight, e.g. 07:00-01:00, and belongs to the day it starts on; batch 6); heartbeat 60..3600 s;
`default_tz_offset_min` -840..840 (only used to pick "today" and the work window for reps that have never sent
an event); engine keys must be contract EngineConfig fields (snake_case) with sane ranges, and
`inside_exit_score < inside_enter_score`, `gap_close_visit_s > gap_timeout_s`,
`parked_return_db <= parked_drop_db - 1.0` (all judged on effective values: override, else default). 200: same
shape as GET.

## Users (admin only)

### GET /api/v1/mgr/users
`{"items": [{"id": 1, "username": "jimmy", "role": "admin", "active": true, "created_at_ms": 1795000000000}]}`

### POST /api/v1/mgr/users (CSRF)
`{"username": "craig", "password": "at-least-10-chars", "role": "manager"}` -> 201 user object.
Username lowercase `a-z 0-9 _ . -` (2..64). 409 duplicate, 422 weak password / bad role.

### PATCH /api/v1/mgr/users/{user_id} (CSRF)
Any of `{"role": "admin", "active": false, "password": "new-password-123"}` -> 200 user object. Deactivation and
password change end that user's sessions. Admins cannot demote or deactivate themselves (400).

---

## Deployment notes

- Postgres: the driver lives in `requirements-postgres.in` (`psycopg[binary]`) and is installed only by the
  Dockerfile (`pip install -r requirements.txt -r requirements-postgres.in`); dev/test use SQLite and do not need it.
- `ECVT_ENV=production` or `ECVT_COOKIE_SECURE=1` makes the server refuse to start unless `ECVT_SECRET_KEY` is set,
  at least 32 characters, and not a placeholder (`change-me...` or any value from `.env.example`).
- `ECVT_TRUST_PROXY`: docker-compose defaults it to `1` (app port bound to 127.0.0.1, reachable only by the local
  reverse proxy). The container's uvicorn follows it: `1` -> `--proxy-headers --forwarded-allow-ips='*'`, `0` ->
  `--no-proxy-headers`. See login throttling above.
- New columns are added on startup by `init_db` (`visit.auto_closed_at_ms`); the old `login_attempt` table is no
  longer used (replaced by `login_throttle`) and can be dropped.

## Changed in fix batch 1

New / changed fields the dashboard should pick up:

- **Visit** (lists, timelines, detail `visit` and `device_view`): `auto_closed` (bool), `auto_closed_at_ms`.
  Stale OPEN visits now become `TRACKING_GAP` with `auto_closed: true`.
- **Flag**: `severity` (`high|medium|low`), `tz_offset_min`, `device_id`; new types `ACTIVITY_PERMISSION_MISSING`
  (low) and `BATTERY_OPTIMIZATION_NOT_EXEMPT` (medium). Activity-recognition PERMISSION_REVOKED no longer raises
  TRACKING_UNAVAILABLE. `GET /mgr/flags` `counts` includes the new types; `?type=` accepts them.
- **tracking_state**: new value `OUTSIDE_WORK_HOURS` (today board and devices).
- **Today** `device_health`: `tz_offset_min`, `in_work_hours`, `battery_optimization_exempt`.
- **Rep day**: top-level `tz_offset_min` and `rep_active`; every `gaps[]` item has `tz_offset_min`.
- **Devices**: `tz_offset_min`, `battery_optimization_exempt`. **Enroll codes**: `tz_offset_min`.
- **New endpoint**: `PATCH /api/v1/mgr/reps/{rep_id}` (`name`, `active`), CSRF required.
- **Login**: throttling is now per (username, IP) + per IP with progressive delay; 429 + `Retry-After` unchanged.
- **Ingest** (device-facing): a visit may be continued by any device of the same rep (re-enrolment); events whose
  `event_id` was already stored for the same rep count as duplicates. Rejection reasons changed to
  `"visit_id belongs to another rep"` / `"event_id already used by another rep's device"`.
- **REP_CONFIRM** to a non-top candidate re-evaluates with that candidate's score (reported as `confidence`).
- **Headers**: X-Frame-Options / CSP with `frame-ancestors 'none'` / nosniff / Referrer-Policy on every response.
- **CLI**: `python -m app.cli close-stale-visits`.

## Changed in fix batch 3

- **New flag** `AUTO_CLOSED_NO_ENTRY` (severity `medium`, visit flag): auto-closed visit with 0 inside seconds.
  `GET /mgr/flags` `counts` and `?type=` include it; it can also appear in a visit's `flags` list.
- **Scorecard**: new `auto_closed_no_entry_count` on every site row and in `totals`; such visits no longer count
  in `visit_count` / `avg_inside_minutes` / `last_visit_date` / `sites_visited`. Today board and rep-day
  `counts.visits` follow the same rule (they still appear under `tracking_gap`).
- **Auto-close semantics**: staleness is 24 h of server **receipt** time (was device `t_ms`); a TRANSITION received
  after an auto-close reopens the visit (`status: OPEN`, `auto_closed: false`, `auto_closed_at_ms: null`).
- **REP_CONFIRM**: `confidence = min(visit confidence, chosen candidate score)`; an engine-UNVERIFIED visit is never
  re-evaluated down to `LOT_ONLY`.
- **Config**: five new engine keys in `engine_defaults` / `engine_effective` / device `GET /api/v1/config`, all
  overridable: `possible_inside_score` 0.45, `possible_inside_min_s` 300, `possible_inside_run_s` 60,
  `latch_release_min_m` 15, `latch_release_fixes` 3 (ranges in the Config section). Add them to the Settings page.
- **Headers**: also on unhandled 500s; `Cache-Control: no-store` on every `/api/` response; HSTS when
  `ECVT_COOKIE_SECURE=1`. The dashboard needs no change (same-origin fetches are unaffected).
- **Login**: no response-shape change. Attempts are counted atomically before the password check; old throttle rows
  are pruned; `ECVT_TRUST_PROXY` defaults to 1 in docker-compose.

## Changed in batch 4 (product-owner decisions, Nov 22)

### 1. Reps only get their own territory (device API)
- `GET /api/v1/sites` returns only sites whose `rep_id` equals the device's rep. `version` is now **per rep**: it
  changes only when one of that rep's sites changes, or a site is reassigned into or out of the territory. A change
  to another rep's site does not make this rep's tablets refetch. A changed version always returns the full
  territory list, which may be empty. Tablets compare versions; they must not treat an empty list as "unchanged".
- Device events (TRANSITION, VISIT_CLOSED, TRACK_SAMPLE, WIFI_PROPOSAL, REP_CONFIRM) for a site outside the device's
  territory are rejected individually: `"site outside this rep's territory"`. Other reps' sites may still appear
  inside `candidates`.
- `PATCH /api/v1/mgr/sites/{id}` accepts `"rep_id": "craig"` (must be an existing rep) to reassign a site. Pipeline
  re-imports reassign the same way. Both reps' tablets get the change. The PATCH response adds
  `"rep_sites_versions": {"jimmy": 7, "craig": 4}` for the old and new owner. `sites_version` stays global.

### 2. No after-hours cutoff
- Nothing server-side rejects, flags or relabels a visit because of its hour. Evening events are ordinary visits.
- Today board: `open_visit` always shows the rep's latest OPEN visit, including one that started before local
  midnight. `tracking_state` may still say `OUTSIDE_WORK_HOURS`, which describes the device only.
- VISIT_CLOSED span limit raised from 24 h to **72 h** (hard reject `"visit longer than 72 h"`). `inside_seconds`,
  `lot_seconds` and `gap_seconds` may be up to 259200. A late close for a visit swept over a weekend is accepted and
  replaces the auto-close. Any closed device visit over **16 h** raises the new flag `LONG_VISIT` (low).
  The 24 h stale-OPEN sweep is unchanged.

### 3. Untracked reps (managers)
- Rep objects (`GET/POST /mgr/reps`, `PATCH /mgr/reps/{id}`) gain `tracked` (bool, default `true`). POST and PATCH
  accept it, and PATCH writes a `rep.patch` audit row.
- `tracked: false` has these effects:
  - `POST /mgr/enroll-codes` returns 409 `"rep is not tracked ..."`.
  - Device enrolment with an older code returns 409 `"rep not tracked; ..."`.
  - Every event from the rep's existing tablets is rejected with reason `"rep not tracked"` (HTTP 200 batch).
  - Device `GET /api/v1/config` adds `"tracking_enabled": false` (`true` for tracked, active reps) so the app stops
    itself.
- Today board and `GET /mgr/flags` omit untracked reps unless `include_untracked=true` (flags also include them when
  `rep_id` names them). With `include_untracked=true` the today row has `"tracked": false` and
  `tracking_state: "NOT_TRACKED"`. Every today row now carries `tracked`.

### 4. Manual visits
Stored as visits with `status: "MANUAL"`, `source: "manual"`. They are never derived from device events: device
events naming a manual `visit_id` are rejected with `"visit_id belongs to a manual visit"`. They are never corrected
through `/corrections` (422), never flagged, and never counted as device visits. All create, edit and void actions
need CSRF. Allowed for tracked and untracked reps.

Every visit object (lists, timelines, detail `visit`/`device_view`) gains `source` (`"device"|"manual"`),
`entered_by`, `manual_reason`, `voided`, `voided_at_ms`, `voided_by`. A manual visit has `inside_seconds: 0` and
`inside_intervals: []`; its duration is `lot_arrive_ms..lot_depart_ms` (`lot_minutes`). Visit detail gains
`"history"`: the audit rows for that visit (`manual_visit.create|edit|void`).

`POST /api/v1/mgr/visits/manual` (manager/admin) -> 201, same body as `GET /mgr/visits/{id}`:
```json
{"rep_id": "jimmy", "site_id": "s_alpha", "start_ms": 1795017600000, "end_ms": 1795023000000,
 "tz_offset_min": -420, "reason": "rep forgot the tablet in the car", "override_territory": false}
```
Validation (422 unless noted):
- `end_ms` must be after `start_ms`, and the span must be **under 16 h**.
- The visit cannot end more than 5 min in the future, or start more than 366 days ago.
- `tz_offset_min` must be -840..840.
- Rep and site must exist, and the site must be in the rep's territory. An **admin** may send
  `override_territory: true`; a manager sending it gets 403.
- A blank `reason` is rejected.

`PATCH /api/v1/mgr/visits/{id}/manual` -> 200. The body is `reason` (required) plus any of `site_id`, `start_ms`,
`end_ms`, `tz_offset_min` (and `override_territory`). It is validated like create and writes an audit row with
`{"changes": {"end_ms": {"old": ..., "new": ...}}, "reason": ...}`. Returns 409 for device visits or voided manual
visits, and 422 if nothing changes.

`POST /api/v1/mgr/visits/{id}/void` `{"reason": "entered twice"}` -> 200 (`visit.voided: true`, audit row). Returns
409 if already voided or not manual. Voided visits are left out of the today board, rep day, flags and scorecard,
and out of `GET /mgr/visits` unless `include_voided=true`.

`GET /mgr/visits?status=MANUAL` filters manual visits. Scorecard site rows and `totals` gain `manual_visit_count`
and `manual_hours` (2 dp). Manual visits are **not** in `visit_count`, `confirmed_visit_count`,
`total_inside_hours`, `avg_inside_minutes`, `last_visit_date` or `sites_visited`. Today/rep-day `counts` gain
`manual` and `manual_minutes`. Manual visits are not in `visits`, `inside_minutes` or `lot_minutes`.

### 5. Purge a rep's tracking data (admin only)
`POST /api/v1/mgr/reps/{rep_id}/purge-tracking` (CSRF) with body `{"confirm_rep_id": "jimmy"}`, which must equal
the URL's rep_id (422 otherwise; 404 unknown rep; 403 for managers). Response 200:
```json
{"rep_id": "jimmy", "purged_by": "admin", "purged_at_ms": 1795060800000,
 "counts": {"track_samples": 1, "heartbeats": 1, "manual_visits_kept": 1, "visit_corrections": 1,
            "wifi_proposals": 1, "visits": 1, "events": 8, "enroll_codes": 2, "devices": 1,
            "wifi_bssids_unlearned": 1}}
```
- **Deleted:**
  - The rep's device-derived visits and their corrections.
  - All of the rep's device events (track samples, heartbeats, health, transitions and the rest; i.e. every flag input).
  - Wi-Fi proposals from the rep's devices.
  - The rep's devices (their tokens stop working) and enroll codes.
  - Learned BSSIDs that no remaining proposal justifies (removed from `site.wifi`; site versions bumped).
- **Kept:** the rep, manual visits, sites, imported Wi-Fi, the Wi-Fi blacklist, and an audit row
  `rep.purge_tracking` with the counts.
- CLI: `python -m app.cli purge-tracking <rep_id> --yes` does the same (refuses without `--yes`; audit user `cli`).

### 6. Wi-Fi seeding by tablet use (device API)
- `WIFI_PROPOSAL` payload gains optional `source`: `"CONFIRMED_VISIT"` (default when absent) or `"TABLET_IN_USE"`.
  Any other value is rejected with `payload.source must be one of ...`.
- `TABLET_IN_USE` promotes its BSSIDs on the **first** proposal. All other rules still apply: locally-administered
  BSSIDs are ignored, a BSSID claimed by sites over 300 m apart is blacklisted and removed everywhere, and the
  50-BSSID list cap holds. `CONFIRMED_VISIT` still needs 2 distinct visits.
- `GET /mgr/sites/{id}` adds `"wifi_sources": [{"bssid": "a4:2b:b0:11:22:33", "source": "TABLET_IN_USE",
  "learned_at_ms": 1795060800000}]`, one per BSSID in `site.wifi`. `source` is `TABLET_IN_USE`,
  `CONFIRMED_VISIT` or `IMPORTED` (`learned_at_ms: null` when it came from the site import). Visit detail
  `wifi_proposals[]` items gain `source`.

### Storage
New tables `rep_sites_version` and `site_wifi_source`. New columns (added on startup): `rep.tracked`,
`visit.source`, `visit.entered_by`, `visit.manual_reason`, `visit.voided_at_ms`, `visit.voided_by`,
`wifi_proposal.source`. Existing rows get `tracked = true`, `source = 'device'` and `'CONFIRMED_VISIT'`.

## Changed in batch 6 (final review r3 + document audit)

### Site reassignment keeps visits in progress (device API)
- When a site's `rep_id` changes (manager PATCH or re-import) the server records `prev_rep_id` and
  `reassigned_at_ms`. `GET /mgr/sites/{id}` adds `"reassignment": {"prev_rep_id": "jimmy", "reassigned_at_ms": ...}`
  (or `null`). The site object itself is unchanged.
- The territory check now also accepts:
  - any event of a visit that already belongs to this rep **at that site** (a visit in progress when the site
    moved can be finished, VISIT_CLOSED included);
  - the previous owner's events with `t_ms` before `reassigned_at_ms`, and every event of a visit that began
    before it (a fully queued visit arriving later).
- New visits by the previous owner after the reassignment are still rejected with
  `"site outside this rep's territory"`.

### Sites version numbers are unique (device API)
- Every per-rep `version` is a freshly drawn global number, including on a rep's first read. No two reps ever share
  a number, so a tablet re-enrolled to another rep that still sends its old `since` always gets the new rep's full
  list. Numbers still only increase. A change touching two territories gives each its own number. A concurrent
  first read no longer errors.

### Purge
- Body gains optional `"clear_blacklist_from_rep": true` (CLI: `--clear-blacklist`). The purge then also removes
  global blacklist entries that the remaining proposals no longer justify (fewer than two sites over 300 m apart
  once this rep's proposals are gone), plus every rep-scoped hotspot entry of the rep. `counts` gains
  `blacklist_cleared` (0 when the option is off).
- Un-learning now covers every (site, BSSID) pair the deleted proposals touched, with or without a learning record,
  so Wi-Fi learned before batch 4 is removed too. BSSIDs from the site import are never removed: imports now record
  them as `IMPORTED`. At startup, Wi-Fi learned before batch 4 is backfilled with its learning source, so
  `wifi_sources` no longer shows it as `IMPORTED`.
- A batch already in flight when a purge commits is refused with 401 `"device no longer enrolled"`. The device is
  re-checked inside the ingest transaction, and the purge takes the rep row lock.

### Wi-Fi: the rep's own hotspot (device API)
- A `TABLET_IN_USE` BSSID is not promoted if the same rep's devices have proposed it at **any other site** (any
  distance), and it is also caught in the reverse order. It is treated as the rep's car, MiFi or phone hotspot:
  removed from and blocked for that rep's territory only (`wifi_rep_blacklist`). Other reps' sites may still learn it.
- Otherwise a `TABLET_IN_USE` proposal still promotes on the first proposal (policy unchanged pending a
  product-owner decision).

### Time credit
- Stale-OPEN sweep: an open inside interval closes at the last evidence of being inside (a TRACK_SAMPLE with
  `state: "INSIDE"`, or the INSIDE_ENTER / GAP_START transition), never at a later lot or car sample. The lot stay
  still ends at the last sample of any kind. OPEN visits show inside time up to the same point.
- `LONG_VISIT` is now **medium**. Until any manager correction of that visit, its inside time is held out of
  `total_inside_hours` and `avg_inside_minutes`. Scorecard rows and `totals` gain `held_long_visit_count` and
  `held_long_visit_hours`. The visit still counts in `visit_count`.
- **72 h cap unchanged:** a visit whose VISIT_CLOSED spans more than 72 h is still rejected (`"visit longer than
  72 h"`). It stays `TRACKING_GAP` (auto-closed by the sweep) and needs a manual visit
  (`POST /mgr/visits/manual`, under 16 h each) to record the real presence.

### Health and flags
- Today board: while a rep has an open visit, device health is judged as in work hours. A dead tablet (`STALE`) or
  location off now shows during an evening visit instead of `OUTSIDE_WORK_HOURS` (`in_work_hours` still reports the
  configured window).
- HEALTH events never decide a visit's owner or keep it from being swept, even if they carry its `visit_id`.
- HEALTH kinds `START_REFUSED` and `KEY_LOST` are accepted. Inside the work window each raises a
  `TRACKING_UNAVAILABLE` flag (high), one per rep/day/kind with `count`. The details are
  `"Android refused to start tracking (START_REFUSED)"` and
  `"device key lost; the tablet must be re-enrolled (KEY_LOST)"`.
  (Contract v3 lists both as "stored only"; this follows the batch-6 brief.)

### Manual visits
- `PATCH /mgr/visits/{id}/manual` re-checks the territory only when `site_id` changes, so a visit created with the
  admin override stays editable by a manager.

### Document-audit fixes
- `VISIT_CLOSED.payload.signals_used` accepts `"tablet_use"` (alongside `geo`, `wifi`, `gnss`). Unknown values are
  still rejected.
- Work windows may cross midnight (`work_start` "07:00", `work_end` "01:00"); only `work_start == work_end` is
  rejected. The window belongs to the day it starts. Rep-day `work_window`, heartbeat-gap and location/permission
  flags, and the today board's `in_work_hours` all handle the wrap, so events after midnight count toward the
  previous day's window.
- `lot_radius_m` is limited to the engine's 20..400 m in manager PATCH and in imports (was 20..1000 and 10..2000).
- Engine config keys added (defaults, overridable, ranges in the Config section): `latch_release_hold_s` 30,
  `latch_relatch_fixes` 3, `relatch_stay_s` 60, `tablet_use_min_s` 120, `gnss_baseline_min_speed_mps` 3.0,
  `seed_min_geo` 0.2. They appear in `engine_defaults` / `engine_effective` and device `GET /api/v1/config`.
  Add them to the Settings page.

### Storage
- New table `wifi_rep_blacklist`.
- New columns `site.prev_rep_id` and `site.reassigned_at_ms` (added on startup).
- `site_wifi_source` rows with source `IMPORTED` are now written by imports. Learning rows for older Wi-Fi are
  backfilled at startup.

## Changed in batch 8 (review r4)

### Purge keeps imported Wi-Fi
- The startup backfill records every fingerprint BSSID that has no record:
  - BSSIDs justified by proposals are recorded as learned.
  - **All others as `IMPORTED`**: they can only have come from the site import, and a purge never removes them.
- An import that lists a BSSID now marks it `IMPORTED` even if it was first learned from proposals: the import
  is authoritative.
- So a pre-batch-6 database keeps its imported networks through a purge, at the purged rep's sites and at other
  reps' sites. One case still depends on a re-import: an imported BSSID that the purged rep also reported on 2+
  visits before batch 6 looks learned after the backfill until the next import lists it.

### Rep hotspot rule: narrower, visible, undoable
- A `TABLET_IN_USE` seed is treated as the rep's own hotspot only if the same rep reported that BSSID at another
  site **more than 150 m away**, or at **2 or more** other sites (batch 11: 3 or more when all are within 150 m). A single adjacent unit (a store's AP heard next
  door) no longer blocks it.
- `GET /mgr/sites/{id}` adds `"wifi_rep_blocks": [{"rep_id": "jimmy", "bssid": "a4:2b:b0:aa:bb:12",
  "reason": "...", "created_at_ms": ...}]`: the hotspot blocks of the site's rep (they apply to the whole
  territory).
- New endpoint `DELETE /api/v1/mgr/reps/{rep_id}/wifi-blocks/{bssid}`: **admin only**, CSRF required. The BSSID
  is normalised (case, `-` or `:`). Returns 200 `{"rep_id": "jimmy", "bssid": "a4:2b:b0:aa:bb:12", "unblocked": true}`
  (plus `restored_site_ids` since Nov 23, see the end of this file),
  404 if no such block, 422 if malformed. Writes audit row `wifi.rep_unblock` (target `rep:<id>`). The BSSID can be
  learned again by later proposals; the rule may block it again if the evidence repeats. (Batch 11 makes this
  true: before it, the old evidence re-blocked at once.)

### Engine config
- Two keys added: `latch_release_steps` 10 (int 3..100) and `latch_release_steps_window_s` 30 (int 5..300). The
  server now offers exactly the keys the app maps (31 at batch 8; 35 since the parked keys, see batch 11) (`engine_defaults` / `engine_effective` / device
  `GET /api/v1/config`). Add them to the Settings page.

| key | default | range |
|---|---|---|
| latch_release_steps | 10 | int 3..100 (batch 8) |
| latch_release_steps_window_s | 30 | int 5..300 (batch 8) |

### Visits, flags, reassignment
- **Inside evidence (sweep):** an INSIDE_ENTER counts as inside evidence up to `max(t_ms, detected_at_ms)`. A
  tablet that dies right after entering keeps the inside time the engine had already observed, so the visit is
  not `AUTO_CLOSED_NO_ENTRY`.
- **LONG_VISIT hold:** released only by a correction of `status` or `inside_intervals`. Every visit object gains
  `corrected_fields` (the corrected field names, e.g. `["site_id"]`).
- **Previous owners:** a site keeps its last **3** previous owners. `GET /mgr/sites/{id}` adds
  `"owner_history": [{"rep_id": "craig", "reassigned_at_ms": ...}, {"rep_id": "jimmy", ...}]`, newest first; the
  existing `reassignment` object is unchanged. Any of those reps may still deliver events with `t_ms` before the
  site moved away from it, and finish a visit it already had there. This holds only while the batch is
  **received within 7 days** of that reassignment. After that, events are rejected with
  `"site outside this rep's territory"`.
- **Purge `clear_blacklist_from_rep`:** a global blacklist entry is cleared only when no proposal for that BSSID
  remains after the purge. An entry that another rep's data contributed to is never cleared.
- **Devices page:** `tracking_state` follows the same rule as the today board. While the device's rep has an open
  visit, health is judged as in work hours.

### HEARTBEAT (device API)
- Two optional booleans: `step_sensor` and `hotspot_filter_active`. Non-boolean values are rejected
  (`payload.<field> must be a boolean`). Other unknown payload keys are still dropped.
- Both are stored with the heartbeat and returned in `GET /mgr/devices` items, as top-level `step_sensor` and
  `hotspot_filter_active` (null when the app did not send them) and inside `last_heartbeat`.

### Storage
- New column `site.owner_history` (JSON, added on startup).

### Not changed here
- The Settings page still refuses midnight-crossing windows (review M-A). That is `app/static`, outside this worker.
- `docs/CONTRACT.md` is stale on the engine keys and HEALTH kinds (review M-3 and L-5). `docs/` was outside this
  brief.

## Changed in batch 11 (review r5)

### Rep-hotspot unblock now works
- `DELETE /api/v1/mgr/reps/{rep_id}/wifi-blocks/{bssid}`: the request and the response are unchanged (in batch 11;
  the response gained `restored_site_ids` on Nov 23, see the end of this file). The admin unblock now also:
  - stores an **allow marker** for (rep, BSSID) (`wifi_rep_allow`, with who and when). The hotspot rule then
    ignores every report received before the unblock, so the evidence that caused the block can no longer
    re-block it.
  - **restores** the BSSID on each of the rep's sites where the stored reports still justify it (a tablet-use
    report, or 2+ visits), with its learning source. Extra audit row `wifi.rep_unblock_restore`
    `{"bssid", "site_ids"}`. Site versions are bumped.
- Only reports received **after** the unblock that meet the rule again re-block the network. The marker is then
  removed and the system writes audit row `wifi.rep_reblock` (username `system`, detail
  `{"bssid", "site_id", "unblocked_at_ms"}`).
- Wi-Fi proposals now store their server receipt time (`wifi_proposal.received_at_ms`; NULL on older rows, which
  count as "before" any unblock).

### Hotspot rule: plaza clusters
- When every other site is within 150 m, it now takes **3 or more** other sites (was 2). One other site more than
  150 m away still triggers the block.

### Engine config
- New check: `parked_return_db <= parked_drop_db - 1.0`, judged on the effective values (the override, else the
  default for each). Otherwise 422, e.g. `"parked_return_db (3.0) must be at least 1.0 dB below parked_drop_db
  (2.0); values not overridden use their defaults"`.
  - Setting `parked_drop_db` 2.0 alone is rejected (default return 1.5).
  - Setting `parked_return_db` 2.5 alone is rejected (default drop 3.0).
- The key table and the defaults example now list all 35 keys, including `armed_latch_after_s` (120, 30..600),
  `parked_drop_db` (3.0, 2.0..6.0), `parked_return_window_s` (90, 60..180) and `parked_return_db` (1.5, 1.0..3.0).
  The Settings page needs labels for these four (unit, range, int/float).

### Site reassignment
- A site still carrying only the batch-6 single previous owner (`prev_rep_id`) keeps that owner in
  `owner_history` when it is reassigned again. The 7-day grace for that owner's queued events continues.

### Confirm a held LONG_VISIT as recorded
- New `POST /api/v1/mgr/visits/{visit_id}/confirm-as-recorded` (manager/admin, CSRF), body `{"reason": "..."}`
  (required, non-blank) -> 201, same body as `GET /mgr/visits/{id}` plus `"created": [correction]`.
- It changes no value. It writes a `visit_correction` row with `field: "confirmed_as_recorded"`,
  `old_value: null`, `new_value: true`, and an audit row `visit.confirm_as_recorded`
  `{"reason", "lot_seconds", "inside_seconds"}`. `corrected_fields` gains `"confirmed_as_recorded"`.
- This releases the hold: the LONG_VISIT flag goes and the inside time counts in the scorecard.
- 409 if the visit has no held LONG_VISIT time; 404 for an unknown visit. A status or `inside_intervals`
  correction still releases the hold too.

### Sites list
- Every `GET /api/v1/mgr/sites` item gains `wifi_tablet_seeded_count`: the number of networks on that site whose
  learning source is `TABLET_IN_USE`. It is computed for the whole page in one grouped query. The site detail's
  `wifi_sources` lists them individually.

### Storage
- New table `wifi_rep_allow`.
- New column `wifi_proposal.received_at_ms` (added on startup).

## Changed Nov 23 (dashboard click-through)

### Unblock response lists the restored sites
- `DELETE /api/v1/mgr/reps/{rep_id}/wifi-blocks/{bssid}` now returns
  `{"rep_id": "jimmy", "bssid": "a4:2b:b0:aa:bb:12", "unblocked": true, "restored_site_ids": ["s_200", "s_alpha"]}`.
  `restored_site_ids` is always present: the ids (sorted) of the rep's sites that got the BSSID back, `[]` when no
  stored report justifies any site. It is the same list as `site_ids` in the `wifi.rep_unblock_restore` audit row
  (that row is still written only when the list is not empty). The three older keys, the status codes and the
  request are unchanged, so a client that ignores unknown keys is not affected.
- Tests: `backend/tests/test_unblock_response.py`.
