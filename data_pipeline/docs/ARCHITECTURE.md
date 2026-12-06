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

The company's existing order app is a React SPA. A web page cannot track location in the background with the screen off, cannot read Wi-Fi scans or GNSS signal strength, and is killed by Android when not in front. So:

- **Native Android app** (Kotlin, sideloaded, MDM-locked later) does the sensing.
- **Standalone backend + manager dashboard** (Python/FastAPI) stores and reports.
- **Order-app integration is an adapter**: deploy the backend at a subdomain (e.g. `visits.example.com`) or reverse-proxied path, link it from the tablet menu, and later read orders/clients through its `/api`. The visit layer needs no changes to the order app's code.

## 3. Building vs parking lot: the detection design

Plain geofencing cannot do this: Android geofences are reliable only at 100-150 m radius and fire 2-6 minutes late. GPS alone is 5-20 m outdoors and worse indoors. So the app fuses four independent signals into an "inside score" per site:

| Signal | What it says | Source |
|---|---|---|
| Geometry | Fix is inside the building footprint polygon (accuracy-weighted), or within the entrance radius when no footprint exists | Fused location + footprint from OpenStreetMap, editable by a manager |
| GNSS signal drop | Satellite signal strength (C/N0) falls sharply vs the outdoor baseline measured while driving: roof overhead | `GnssStatus` |
| Wi-Fi fingerprint | The store's own access points seen at strong signal. Learned automatically from confirmed visits, never typed in | Wi-Fi scan results (no connection needed) |
| Motion | Rep left the vehicle: IN_VEHICLE ended, walking seen. While IN_VEHICLE the inside score is capped at zero | Activity Recognition |

State machine per stop:

```
IDLE -> NEAR -> ON_LOT -> INSIDE -> ON_LOT -> DEPARTED
                   ^________|  (step out to the car and back in = same visit, two inside intervals)
```

- `ON_LOT`: within the site's lot radius and stopped (not a drive-by).
- `INSIDE`: smoothed inside score >= enter threshold, sustained (default 45 s). Start time is **backdated** to the first sample of the sustained run, so the timer starts at the door, not 45 s later.
- Exit: score <= exit threshold sustained (default 60 s), or IN_VEHICLE, or outside the lot radius. End time backdated the same way.
- Hysteresis (0.70 in / 0.30 out) stops flapping from GPS drift indoors.

Visit outcome labels (text, never colour alone):

- `CONFIRMED`: inside interval(s) with high confidence.
- `LOT_ONLY`: stopped on the property, never detected inside.
- `UNVERIFIED`: inside detected at low confidence, or site ambiguous (two accounts in one plaza) until the rep one-taps which store.
- `TRACKING_GAP`: telemetry missing during the stop (location off, permission revoked, tablet off). Missing telemetry is **not** a missed visit.

### No 100-geofence cap

The app does not depend on OS geofences. It keeps the full site list on the tablet with a local spatial index and runs a workday foreground service with adaptive sampling:

| Mode | When | Sampling |
|---|---|---|
| FAR | > 400 m from every site | balanced power, ~60 s |
| NEAR | within 400 m of a site | high accuracy, 5 s |
| INSIDE | in a visit | 10 s + Wi-Fi scan every 30 s |

GPS works without a data connection, so Wi-Fi-only tablets still track; events queue offline and sync later.

### Honest limits

- The tablet is the sensor. A tablet left in the car reads as `LOT_ONLY`. Since orders are taken on the tablet, that is the correct signal, but it is a policy point for reps.
- Strip-mall units: OSM usually has the whole building, not the unit. First visits may come back `UNVERIFIED` between neighbours; the Wi-Fi fingerprint resolves it after it is learned, and a manager can draw the unit in the site editor.
- Not field-tested until it runs on a real tablet. Pilot bar from the decision doc: >= 95 of 100 hand-logged visits captured, <= 2 false.
- Mock-location apps are detected and flagged, not prevented. MDM is the real lock.

## 4. Privacy and policy defaults

- Tracks only inside the configured work window (default Mon-Sat 07:00-19:00 tablet-local). Outside it the service stops.
- Raw GPS samples are uploaded **only near accounts** (inside lot radius). No continuous vehicle trail is stored. Between stops the server only gets heartbeats without coordinates.
- Persistent notification while tracking (Android requires it; also the written-notice anchor).
- Reps never see revenue. The rep app and rep-scoped API carry tier labels A/B/C/O only.
- Duration is coverage evidence, not proof of selling quality. Flags are review items, never automatic penalties.

## 5. Components

```
field_visit_tracker/
  docs/            ARCHITECTURE.md, CONTRACT.md, DEPLOY.md
  backend/         FastAPI + SQLAlchemy (SQLite dev, Postgres prod), manager dashboard (static HTML/JS + Leaflet)
  android/
    engine/        pure Kotlin/JVM detection engine. No Android imports. Fully unit tested.
    sim/           JVM CLI: synthetic day scenarios -> engine -> events JSON (demo + regression)
    app/           Android app: foreground service, sensors, offline outbox, sync, rep UI
  data_pipeline/   builds sites.json (rep-safe) from the national map data + OSM building footprints
  evidence/        worker receipts, test logs
```

Trust boundary: the tablet computes transitions (it has the sensors); the server stores raw near-site samples and transitions, rebuilds visits from them, sanity-checks, and keeps every manager correction in an audit log.

## 6. Plug-in path to the order app

1. Deploy backend container + Postgres on a small managed host. Point `visits.example.com` (Cloudflare DNS) at it.
2. Manager login: local accounts now; `AuthProvider` interface allows swapping to the order app's session/SSO.
3. `OrdersSource` interface: `NullOrdersSource` now (dashboard says "orders not connected"); `OrderAppOrdersSource` later reads `/api/orders` with an Admin role to light up "order without visit" and "sales per visit-hour" for managers only.
4. Tablets: sideload APK, enroll with a one-time code from the dashboard.

## 7. Open items for the business owner

1. Tablet models, Android versions, cellular vs Wi-Fi only.
2. Admin role or API access on the order app.
3. Written location-tracking notice/policy across the reps' states.
4. Hosting choice and who holds DNS.
