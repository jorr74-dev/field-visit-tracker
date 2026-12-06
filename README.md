# Field Visit Tracker

Automatic field-visit tracking for a sales team. An Android tablet works out, with no tapping by the rep, when it
arrived on a customer's property, when it actually went **inside the building**, and when it left. A FastAPI
backend stores the events, rebuilds visits and serves a manager dashboard.

The hard part is telling "inside the store" from "sitting in the car in the parking lot". Plain geofencing cannot do
that, so the engine fuses four independent signals into an inside score per site:

| Signal | What it tells the engine |
|---|---|
| Geometry | The location fix is inside the building footprint polygon (accuracy-weighted) |
| GNSS signal drop | Satellite signal strength falls sharply against the outdoor baseline: a roof is overhead |
| Wi-Fi fingerprint | The store's own access points are heard at strong signal (learned from confirmed visits) |
| Motion | Whether the rep is still in the vehicle or has left it |

Visits come out labelled `CONFIRMED`, `LOT_ONLY`, `UNVERIFIED` or `TRACKING_GAP`. Missing telemetry is never
reported as a missed visit.

The full design is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and the shared wire contract in
[docs/CONTRACT.md](docs/CONTRACT.md).

## Status

Working code with a simulator and test suites. **It has not been field-tested on a real tablet yet**, so every
detection threshold is still a simulator estimate. [docs/FIELD-TEST.md](docs/FIELD-TEST.md) is the plan for the
first real recording.

## Layout

```
android/         Kotlin
  engine/        Visit detection engine: pure Kotlin, deterministic, no clocks and no I/O
  sim/           Sensor simulator and scenario runner for the engine
  app/           Android app: tracking service, sync, permissions, calibration recorder
backend/         Python / FastAPI / SQLAlchemy: device API, ingest, visit rebuild, manager API
  app/static/    Manager dashboard (plain JavaScript + Leaflet)
data_pipeline/   Python: turns an account list into sites with building footprints
                 (OpenStreetMap and Microsoft building footprints), plus a human review loop
tools/           Calibration report for field recordings; worker launcher used during the build
docs/            Architecture, contract, field-test plan
```

Roughly 19,000 lines of Kotlin, 14,000 of Python and 4,000 of JavaScript.

## Running the tests

Backend, data pipeline and tools (the Dockerfile uses Python 3.12):

```bash
cd backend
python -m venv .venv && .venv/Scripts/pip install -r requirements.txt   # bin/pip on macOS/Linux
.venv/Scripts/python -m pytest -q

cd ../data_pipeline && ../backend/.venv/Scripts/python -m pytest -q
cd ../tools         && ../backend/.venv/Scripts/python -m pytest -q tests
```

Android engine, simulator and app unit tests need a JDK and the Android SDK; `tools/setup_toolchain.sh` shows the
toolchain the project was built with, and `android/gw.sh` wraps Gradle.

## Running the backend locally

```bash
cd backend
cp .env.example .env        # then set real secrets; the server refuses placeholder keys in production mode
docker compose up --build
```

`backend/API.md` documents every endpoint.

## About this repository

This is a code-only export of a private project.

- **No customer data is included.** The account list, geocodes, building-footprint review data, field evidence and
  build logs are left out. Site names and addresses that appear in tests and documents are made-up examples.
- Business exclusion rules load from a local file that is not committed (`data_pipeline/input/exclusions.local.json`).
- The data pipeline scripts expect input files that are not published, so they will not run end to end from this
  repository. Their tests do.
- Git history was not carried over.

## How it was built

Designed and directed by Jimmy Orr, a regional sales manager, and built with AI coding agents working from written
briefs against a shared contract, with independent review rounds and a test suite gating each batch.
