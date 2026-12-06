# Field Visit Tracker: first field test on a real tablet

Written Nov 27 2026. Nothing here has been run on a tablet yet. The debug APK is
`android/app/build/outputs/apk/debug/app-debug.apk` (built Nov 22 from the batch 12 tree; no app or engine
source has changed since).

There are two levels. Level 1 needs only the tablet. Level 2 also needs the server reachable over https.

## Level 1: sensor recording (no server, no enrolment)

This replaces the simulator's guessed numbers with measured ones. It does not test visit detection.

1. Copy `app-debug.apk` to the tablet and install it (Android asks to allow installs from that source).
2. Open the app. On the first screen (server address / enrol code) tap **Calibration**.
3. Grant location (Allow all the time if offered), physical activity and notifications.
4. Tap **Start** while parked outside, before driving. Check the counters: Fixes, GNSS and Wi-Fi should all
   be climbing within a minute. "NO STEP SENSOR" means this tablet model has none; note it and carry on.
5. Tap the label for what you are doing, at the moment it changes:
   IN CAR DRIVING -> IN CAR PARKED -> WALKING TO DOOR -> AT DOOR OUTSIDE (pause a few seconds) ->
   INSIDE STORE -> WALKING TO CAR -> IN CAR PARKED -> IN CAR DRIVING.
6. Do a normal visit. Carry the tablet the way a rep would. Lock the screen for part of it.
7. Back in the car, sit for two minutes before driving off (this is the "sitting in the car" case).
8. Tap **Stop**, then **Share file** and send the `calib-*.jsonl` file to the developer.

A recording stops by itself after 3 hours. The file holds a location trace and nearby Wi-Fi hardware
addresses; it stays on the tablet until shared. **Delete recordings** removes them.

Useful mix for the first batch: a stand-alone store, a strip-mall unit, a small store with no Wi-Fi, one visit
with the tablet left in the car, and one stop where you never go in.

## Level 2: visit detection (tablet enrolled)

The recorder runs the real engine alongside the sensors, but the engine only has stores to detect once the
tablet is enrolled and has pulled its site list. Enrolment needs an **https** server address; the debug build
allows plain http only to the tablet itself.

Not set up yet: a server the tablet can reach. Options are in `docs/ARCHITECTURE.md` section 6; the quickest
for a test is the backend on the office machine behind the existing private network's https address, with the
tablet joined to that network. That is a host change and needs the owner's go-ahead.

Once enrolled, the same recording also shows what the engine decided, second by second.

## Reading a recording

```
backend/.venv/Scripts/python tools/calib_report.py <calib-file.jsonl> [--json out.json]
```

It prints, per label: GNSS signal strength and the drop against driving, reported accuracy, whether fixes
carry speed, fix and Wi-Fi scan intervals, step rates (in-car steps are the false ones), activity-recognition
lag, any IN_VEHICLE reported while out of the car, the networks that separate inside from the car, and (level 2)
the engine's inside time against the INSIDE STORE labels with enter and exit lag. Each line names the
simulator guess it replaces. Warnings cover a cut-off file, a dead sensor, a label never tapped and an
engine with no site in range.

The label taps are the ground truth, so the lags are as accurate as the taps. Tests:
`tools/tests/test_calib_report.py` (a hand-built recording with known answers).

## What counts as done

The pilot bar is in `docs/ARCHITECTURE.md` section 3: at least 95 of 100 hand-logged visits captured and at
most 2 false. One recording proves nothing either way; it tells us which simulator numbers were wrong.

The manager's own tablet data is temporary and gets wiped (the manager is not tracked).
