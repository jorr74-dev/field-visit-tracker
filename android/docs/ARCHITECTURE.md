# Field Visit Tracker: Architecture

Drafted 2026-11-21; vehicle latch and calibration recorder sections updated 2026-11-22 (contract v4).
Status: standalone, plug-in-ready module. It does not touch any CRM, order system or other live system.

## 1. What it does

Company Samsung Galaxy tablets automatically record, per account visit:

- when the rep's tablet arrived on the property (parking lot),
- when it actually went **inside the building**,
- when it came back out, and when it left the property.

The visit timer is **inside time**. Lot time is tracked separately. A rep who pulls into the lot and sits there produces a `LOT_ONLY` stop with zero inside minutes, which is exactly the case a manager wants visible.

Managers get a web dashboard: today board, per-rep day timeline with map, account scorecard, flags, site editor, device health.

## 2. Why this is not a browser feature

The company's existing order app is a React SPA. A web page cannot track location in the background with the screen off. It cannot read Wi-Fi scans or GNSS signal strength, and Android kills it when it is not in front. So:

- **Native Android app** (Kotlin, sideloaded, MDM-locked later) does the sensing.
- **Standalone backend + manager dashboard** (Python/FastAPI) stores and reports.
- **Order-app integration is an adapter**: deploy the backend at a subdomain (e.g. `visits.example.com`) or reverse-proxied path, link it from the tablet menu, and later read orders/clients through its `/api`. The visit layer needs no changes to the order app's code.

## 3. Building vs parking lot: the detection design

Plain geofencing cannot do this. Android geofences are reliable only at 100-150 m radius and fire 2-6 minutes late. GPS alone is accurate to 5-20 m outdoors and worse indoors. So the app fuses independent signals into an "inside score" per site:

| Signal | What it says | Source |
|---|---|---|
| Geometry | The fix is inside the building footprint polygon (accuracy-weighted), or within the entrance radius when no footprint exists | Fused location + footprint from OpenStreetMap or Microsoft building footprints, editable by a manager |
| GNSS signal drop | Satellite signal strength (C/N0) falls sharply versus the outdoor baseline measured while driving, or versus the level measured in the parked car: roof overhead | `GnssStatus` |
| Wi-Fi fingerprint | The store's own access points are heard at strong signal. Learned automatically from confirmed visits, or on the first visit from the rep using the tablet in the store (screen on and unlocked, out of the vehicle, under a roof). Never typed in | Wi-Fi scan results (no connection needed) |
| Motion | Whether the rep is in the vehicle or has left it. See "The vehicle latch" below | Activity Recognition, the hardware step detector, fix displacement and speed |

State machine per stop:

```
IDLE -> NEAR -> ON_LOT -> INSIDE -> ON_LOT -> DEPARTED
                   ^________|  (step out to the car and back in = same visit, two inside intervals)
```

- `ON_LOT`: within the site's lot radius and stopped (not a drive-by).
- `INSIDE`: smoothed inside score >= enter threshold, sustained (default 45 s). The start time is **backdated** to the first sample of the sustained run, so the timer starts at the door, not 45 s later.
- Exit: one of these ends the inside interval:
  - score <= exit threshold, sustained (default 60 s);
  - vehicle evidence (see below);
  - departure from the lot.

  The end time is backdated the same way.
- Hysteresis (0.70 in / 0.30 out) stops flapping from GPS drift indoors.

Visit outcome labels (text, never colour alone):

- `CONFIRMED`: inside interval(s) with high confidence.
- `LOT_ONLY`: stopped on the property and never detected inside. There was also no sustained "possibly inside" evidence, and no tablet use on the stop of 2 min or more.
- `UNVERIFIED`: one of these:
  - inside detected at low confidence;
  - site ambiguous (two accounts in one plaza) until the rep one-taps which store;
  - entry not confirmed but likely, in which case the visit may show zero inside minutes.
- `TRACKING_GAP`: telemetry missing during the stop (location off, permission revoked, tablet off). Missing telemetry is **not** a missed visit.

### The vehicle latch, in plain language (updated Nov 22 2026, contract v4)

Every part of this exists to guard against one of two errors. Each item says which.

- **Error A (the worst one): a real visit reported as LOT_ONLY.**
- **Error B: a rep sitting in the car next to the glass credited as inside.**

1. **The latch.** When the tablet drives (a fix faster than about 11 km/h), the engine "latches": while latched, nothing counts as inside. The spot where the car stops is remembered as the park anchor.
   - *Guards against B:* Wi-Fi heard through the windscreen and a roof-like signal in the car cannot make a parked rep look inside.
2. **Release.** The latch opens when one of these happens:
   - Activity Recognition reports walking;
   - the step detector counts 10 steps within 30 s while the tablet is not moving like a car;
   - the tablet moves more than 15 m from where the car stopped and stays away for 30 s.

   *Guards against A:* Activity Recognition often misses a 10-second walk from car to door. Steps and displacement are independent ways to notice it.
3. **Step release needs a second witness.** A release that came from steps alone is treated with suspicion, because handling the tablet in the car also produces steps. Before any inside time counts, there must also be:
   - a satellite-signal drop versus the parked level; or
   - the position plausibly inside the building while the signal is not at the parked level.

   Until then, time only keeps the visit from being LOT_ONLY.
   - *Guards against B* without giving up on A.
4. **Armed state.** A late or stray "in vehicle" report should not end a visit on its own:
   - when the rep is inside, or was released more than a minute ago, the report only **arms** the latch;
   - the latch is set only by a real drive, by moving off at car speed, or after 2 minutes with no sign of being inside;
   - reports whose true time lies before the latest release are ignored completely, because they describe the drive that already ended.

   While armed, no new inside time starts, but time still keeps the visit off LOT_ONLY.
   - *Guards against A* (a false "in vehicle" at the counter) and *B* (a real return to the car).
5. **Left-the-car state.** Once a release has proved the rep left the car, a later "in vehicle" report can stop new inside time. It can never stop that time from keeping the visit at least UNVERIFIED. Only a fix at driving speed ends this state.
   - *Guards against A:* sim scenario ao, a false "in vehicle" two minutes after release, had been LOT_ONLY on 23 of 30 seeds before this.
6. **Status-only credit.** Some evidence keeps a visit at UNVERIFIED but never counts as inside minutes or as Wi-Fi seeding evidence:
   - time while armed or unconfirmed;
   - tablet use in a parked car;
   - a never-released rep whose satellite signal reads indoor twice in a row.
   - *Guards against A* without inventing inside minutes (B).
7. **Exit cap by walking episode.** When the visit ends because the rep drove off, the inside time ends no later than the walk back to the car. That walk is the earliest walking episode after which nothing looked indoor. Browsing with steps cannot pull the end back more than 90 s before a walk's last step.
   - *Guards against B:* a rep who sat in the car for ten minutes before driving off does not get those minutes as inside time. A rep who browsed with steps is not cut short.
8. **Parked GNSS level.** After a real drive, the tablet's satellite signal in the parked car is measured: the first 12 readings, then frozen until the next drive. "Indoors" then means at least 3 dB below that level, which a store's roof gives and a car seat does not. Learning stops after those 12 readings so that a rep who walked inside unnoticed cannot turn indoor readings into "the car level".
   - *Guards against B* (in-car readings) and *A* (a level learned from indoor readings).
9. **Parked-return cut.** If the signal dropped indoors, the rep then walked, and 90 s later the signal is back within 1.5 dB of the car level, the inside time ends at the walk. The cut also needs at least 3 good fixes, the majority, that are clearly at the car and clearly outside the store. Without those fixes it does nothing, because a glass-front counter can read like the car.
   - *Guards against B:* car time is not counted after the walk out.
   - *Guards against A:* a counter by the glass is not cut. Sim ap had been cut short on 17 seeds.
   - The two thresholds must stay at least 1 dB apart. Server and app both enforce it.
10. **Re-latch.** Coming back to the car re-latches. That takes 3 good fixes at the car; after a walk or a step release, the rep must also stay there 60 s. Tablet use since the return, which was in the car, is moved to status-only. Inside time already recorded is never taken away.
    - *Guards against B*, while keeping a mid-visit trip to the car for samples from losing the visit (A).

Every threshold above is overridable from the server (35 engine settings, contract section 2). **None of them has been measured on a real tablet yet**; see the open-items list (not published).

### No 100-geofence cap

The app does not depend on OS geofences. It keeps the rep's own territory on the tablet (only the sites assigned to that rep, never the national list) with a local spatial index, and runs a workday foreground service with adaptive sampling:

| Mode | When | Sampling |
|---|---|---|
| FAR | > 400 m from every site | balanced power, ~60 s |
| NEAR | within 400 m of a site | high accuracy, 5 s |
| INSIDE | in a visit | 10 s + Wi-Fi scan every 30 s |

GPS works without a data connection, so Wi-Fi-only tablets still track; events queue offline and sync later. The app uploads at most 200 events per request; the server accepts up to 500.

### Honest limits

- The tablet is the sensor:
  - A tablet *left* in the car reads as `LOT_ONLY`. Since orders are taken on the tablet, that is the correct signal, but it is a policy point for reps.
  - A tablet *used* in the parked car for 2 minutes or more reads `UNVERIFIED` with zero inside minutes. This is a deliberate trade: never call a real visit LOT_ONLY.
- Strip-mall units: OSM usually has the whole building, not the unit. First visits may come back `UNVERIFIED` between neighbours. The Wi-Fi fingerprint resolves it once learned, and a manager can draw the unit in the site editor.
- Not field-tested until it runs on a real tablet. Pilot bar from the decision doc: >= 95 of 100 hand-logged visits captured, <= 2 false.
- Mock-location apps are detected and flagged, not prevented. MDM is the real lock.

### Calibration recorder (debug builds only; added Nov 22 2026)

The simulator's sensor numbers are guesses. The recorder exists to replace them with measurements from a real tablet.

- **What it records:** one JSON object per line (JSON Lines), each with `type`, `t_ms` (tracking timebase) and `wall_ms`:
  - `header`: app version, device model, Android SDK, timebase offset, and whether the tablet has a step sensor;
  - every location fix (lat, lon, accuracy, speed, provider, mock flag);
  - every GNSS status (satellite counts, top-4 mean C/N0, and the full per-satellite C/N0 list);
  - every hardware step;
  - every activity transition (with its true event time);
  - every Wi-Fi scan (BSSID, RSSI, frequency; **never the SSID**);
  - screen on/off/unlock events (never screen content);
  - after every input, the engine's state: state, site, score, sampling mode, emitted events, and a debug snapshot (latched, armed, step-released, park anchor, latch-by-drive, parked C/N0 level, top-4 C/N0, possible-inside and status-only time, walking episodes, parked-return block, left-the-car flag);
  - ground-truth `label` lines the tester taps: IN CAR DRIVING, IN CAR PARKED, WALKING TO DOOR, AT DOOR OUTSIDE, INSIDE STORE, WALKING TO CAR;
  - a `stop` line.

  Sources: `android/app/src/debug/java/com/ec/visits/app/calib/CalibLines.kt`, `CalibrationService.kt`.
- **Where the file lives:** `calib-<yyyyMMdd-HHmmss>.jsonl` in the app's external files directory under `calibration/`, i.e. `Android/data/com.ec.visits/files/calibration/`. If external storage is unavailable, it goes in the internal `files/calibration/`. The file holds a raw location trace and Wi-Fi hardware addresses, and the screen says so before Start. In the external directory it can also be read over USB/MTP; the screen does not mention that.
- **What it does with the file: nothing.**
  - It uses its own private engine.
  - It writes nothing to the outbox and uploads nothing.
  - The file leaves the tablet only if the tester presses Share, which is a manual Android share intent.
  - "Delete recordings" removes every `calib-*.jsonl`.
  - Recording stops by itself after 3 hours.
- **Release build:** the recorder does not exist there. The recorder code, its activity, service, receiver and FileProvider all live under `src/debug/`. The release build has only a stub that reports "not available" (`src/release/java/com/ec/visits/app/CalibrationEntry.kt`).
- **Status:** compiled, never run on a tablet.

## 4. Privacy and policy defaults

- **Work window.** Tracks inside the configured work window, default Mon-Sat 07:00-19:00 tablet-local. A window may run past midnight, e.g. 07:00-01:00.
- **After the window ends,** tracking continues only while the visit open at that moment still looks real: inside now, or inside evidence within the last 30 minutes. The visit is then closed and the service stops. There is no fixed time cutoff, so evening events are timed in full.
- **Switched-off reps.** A manager can switch tracking off for a rep (`tracked: false`, e.g. managers who carry a tablet); that tablet then stops collecting.
- **Location samples.** Raw GPS samples are uploaded **only near accounts** (inside the lot radius). No continuous vehicle trail is stored. Between stops the server only gets heartbeats without coordinates.
- **Notification.** A persistent notification shows while tracking (Android requires it; it is also the written-notice anchor).
- **Rep's own hotspot.** The tablet ignores the rep's own phone hotspot or tether and never sends its name. The server also blocks a network that one rep reports at far-apart stores.
- **No revenue.** Reps never see revenue. The rep app and rep-scoped API carry tier labels A/B/C/O only.
- **Coverage, not quality.** Duration is coverage evidence, not proof of selling quality. Flags are review items, never automatic penalties.

## 5. Components

```
field_visit_tracker/
  docs/            ARCHITECTURE.md, CONTRACT.md, DEPLOY.md
  backend/         FastAPI + SQLAlchemy (SQLite dev, Postgres prod), manager dashboard (static HTML/JS + Leaflet)
  android/
    engine/        pure Kotlin/JVM detection engine. No Android imports. Fully unit tested.
    sim/           JVM CLI: synthetic day scenarios -> engine -> events JSON (demo + regression, 30-seed table)
    app/           Android app: foreground service, sensors, offline outbox, sync, rep UI; debug-only calibration recorder
  data_pipeline/   builds sites.json (rep-safe) from the national map data + OSM / Microsoft building footprints
  evidence/        worker receipts, test logs
```

Trust boundary: the tablet computes transitions (it has the sensors). The server stores raw near-site samples and transitions, rebuilds visits from them, sanity-checks, and keeps every manager correction in an audit log.

## 6. Plug-in path to the order app

1. Deploy backend container + Postgres on a small managed host. Point `visits.example.com` (Cloudflare DNS) at it.
2. Manager login: local accounts now; `AuthProvider` interface allows swapping to the order app's session/SSO.
3. `OrdersSource` interface: `NullOrdersSource` now (dashboard says "orders not connected"). `OrderAppOrdersSource` later reads `/api/orders` with an Admin role to light up "order without visit" and "sales per visit-hour" for managers only.
4. Tablets: sideload APK, enroll with a one-time code from the dashboard.

## 7. Open items for the business owner

1. Tablet models, Android versions, cellular vs Wi-Fi only.
2. Admin role or API access on the order app.
3. Written location-tracking notice/policy across the reps' states.
4. Hosting choice and who holds DNS.
5. Wi-Fi seeding policy: instant (first tablet-use proposal) or provisional. See the open-items list (not published).
