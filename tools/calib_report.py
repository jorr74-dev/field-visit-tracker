#!/usr/bin/env python
"""Read one calibration recording (calib-*.jsonl from the debug app) and print the measured values
that replace the simulator's guesses (docs/"Simulator numbers that only a device
recording can replace"), plus how the engine did against the tester's own labels.

Usage: python tools/calib_report.py calib-20261201-101500.jsonl [--json out.json]

Stdlib only. The tester's label taps are the ground truth; they are as accurate as the taps.
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
from collections import Counter, defaultdict

LABELS = ["IN_CAR_DRIVING", "IN_CAR_PARKED", "WALKING_TO_DOOR", "AT_DOOR_OUTSIDE", "INSIDE_STORE", "WALKING_TO_CAR"]
IN_CAR = {"IN_CAR_DRIVING", "IN_CAR_PARKED"}


def load(path):
    rows, bad = [], 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                r = json.loads(line)
            except ValueError:
                bad += 1  # a recording cut off mid-line (battery, kill) ends with a partial line
                continue
            if isinstance(r, dict) and "type" in r and isinstance(r.get("t_ms"), (int, float)):
                rows.append(r)
            else:
                bad += 1
    rows.sort(key=lambda r: r["t_ms"])
    return rows, bad


def segments(rows):
    """[(label, start_ms, end_ms)] from label markers; the last one ends at the last line."""
    marks = [(r["t_ms"], r.get("label")) for r in rows if r["type"] == "label"]
    if not marks:
        return []
    end = rows[-1]["t_ms"]
    return [(lab, t, marks[i + 1][0] if i + 1 < len(marks) else end) for i, (t, lab) in enumerate(marks)]


def label_at(segs, t):
    for lab, a, b in segs:
        if a <= t < b:
            return lab
    return segs[-1][0] if segs and t == segs[-1][2] else None


def q(vals, p):
    vals = sorted(vals)
    if not vals:
        return None
    if len(vals) == 1:
        return vals[0]
    k = (len(vals) - 1) * p
    lo = int(k)
    hi = min(lo + 1, len(vals) - 1)
    return vals[lo] + (vals[hi] - vals[lo]) * (k - lo)


def dist(vals):
    vals = [v for v in vals if isinstance(v, (int, float))]
    if not vals:
        return None
    return {"n": len(vals), "p10": round(q(vals, .1), 2), "median": round(statistics.median(vals), 2), "p90": round(q(vals, .9), 2)}


def merge_intervals(iv):
    out = []
    for a, b in sorted(iv):
        if out and a <= out[-1][1]:
            out[-1][1] = max(out[-1][1], b)
        else:
            out.append([a, b])
    return out


def analyse(rows, bad=0):
    rep = {"bad_lines": bad, "warnings": []}
    warn = rep["warnings"].append
    head = next((r for r in rows if r["type"] == "header"), None)
    rep["header"] = {k: head.get(k) for k in ("format", "app_version", "device_model", "android_sdk", "step_sensor")} if head else None
    if not head:
        warn("no header line: not a calibration recording, or the file is cut at the start")
    stop = next((r for r in rows if r["type"] == "stop"), None)
    rep["stop_reason"] = stop.get("reason") if stop else None
    if not stop:
        warn("no stop line: the recording was cut off (app killed, battery, or shared while running)")
    rep["duration_s"] = round((rows[-1]["t_ms"] - rows[0]["t_ms"]) / 1000) if rows else 0
    counts = Counter(r["type"] for r in rows)
    rep["lines"] = dict(counts)
    for kind in ("fix", "gnss", "wifi", "activity", "label", "engine"):
        if not counts.get(kind):
            warn(f"no '{kind}' lines at all")
    if head and head.get("step_sensor") and not counts.get("step"):
        warn("tablet reports a step sensor but no step line was recorded")

    segs = segments(rows)
    secs = defaultdict(float)
    for lab, a, b in segs:
        secs[lab] += (b - a) / 1000
    rep["label_seconds"] = {lab: round(secs[lab]) for lab in LABELS if lab in secs}
    for lab in LABELS:
        if lab not in secs:
            warn(f"label never tapped: {lab}")
    if not segs:
        return rep

    by = lambda kind: [(label_at(segs, r["t_ms"]), r) for r in rows if r["type"] == kind]

    # --- GNSS signal strength (top-4 mean C/N0) per label, and the drops the engine thresholds rest on
    cn0 = defaultdict(list)
    for lab, r in by("gnss"):
        if lab and isinstance(r.get("top4_mean_cn0"), (int, float)):
            cn0[lab].append(r["top4_mean_cn0"])
    rep["cn0_top4_by_label"] = {lab: dist(cn0[lab]) for lab in LABELS if cn0.get(lab)}
    med = {lab: statistics.median(v) for lab, v in cn0.items() if v}
    base = med.get("IN_CAR_DRIVING")
    if base is not None:
        rep["cn0_drop_vs_driving_db"] = {lab: round(base - m, 2) for lab, m in med.items() if lab != "IN_CAR_DRIVING"}
    else:
        warn("no GNSS lines while IN CAR DRIVING: the driving baseline cannot be measured")

    # --- fixes: accuracy, speed presence, interval
    acc, spd, tfix = defaultdict(list), defaultdict(list), defaultdict(list)
    for lab, r in by("fix"):
        if not lab:
            continue
        if isinstance(r.get("accuracy_m"), (int, float)):
            acc[lab].append(r["accuracy_m"])
        spd[lab].append(1 if r.get("has_speed") else 0)
        tfix[lab].append(r["t_ms"])
    rep["accuracy_m_by_label"] = {lab: dist(acc[lab]) for lab in LABELS if acc.get(lab)}
    rep["fix_has_speed_pct_by_label"] = {lab: round(100 * sum(v) / len(v)) for lab, v in spd.items() if v}
    rep["fix_interval_s_by_label"] = {
        lab: dist([(b - a) / 1000 for a, b in zip(t, t[1:]) if b - a < 300_000]) for lab, t in tfix.items() if len(t) > 2}

    # --- steps: rate per label (in-car steps are the false ones), gaps while inside
    st = defaultdict(list)
    for lab, r in by("step"):
        if lab:
            st[lab].append(r.get("sensor_t_ms", r["t_ms"]))
    rep["steps_per_min_by_label"] = {lab: round(len(st[lab]) / (secs[lab] / 60), 2) for lab in LABELS if secs.get(lab, 0) >= 5}
    ins = sorted(st.get("INSIDE_STORE", []))
    rep["inside_step_gap_s"] = dist([(b - a) / 1000 for a, b in zip(ins, ins[1:])])
    walk = [(a, b) for lab, a, b in segs if lab == "WALKING_TO_DOOR"]
    rep["steps_per_walk_to_door"] = [sum(1 for t in st.get("WALKING_TO_DOOR", []) if a <= t < b) for a, b in walk]

    # --- activity recognition: delivery lag, and IN_VEHICLE reported while the tester was not in the car
    lags, false_veh, trans = [], [], []
    for lab, r in by("activity"):
        lag = (r["t_ms"] - r["event_t_ms"]) / 1000 if isinstance(r.get("event_t_ms"), (int, float)) else None
        if lag is not None:
            lags.append(lag)
        trans.append({"t_s": round((r["t_ms"] - rows[0]["t_ms"]) / 1000), "activity": r.get("activity"),
                      "transition": r.get("transition"), "lag_s": None if lag is None else round(lag, 1), "label": lab})
        if r.get("activity") == "IN_VEHICLE" and str(r.get("transition", "")).upper().startswith("ENTER") and lab and lab not in IN_CAR:
            false_veh.append(trans[-1])
    rep["activity_lag_s"] = dist(lags)
    rep["activity_transitions"] = trans
    rep["false_in_vehicle"] = false_veh

    # --- Wi-Fi: scan interval, and the networks that separate inside from the car
    wt = defaultdict(list)
    rssi = defaultdict(lambda: defaultdict(list))
    for lab, r in by("wifi"):
        if not lab:
            continue
        wt[lab].append(r["t_ms"])
        for x in r.get("results") or []:
            if isinstance(x.get("rssi_dbm"), (int, float)) and x.get("bssid"):
                rssi[x["bssid"]][lab].append(x["rssi_dbm"])
    rep["wifi_scan_interval_s_by_label"] = {
        lab: dist([(b - a) / 1000 for a, b in zip(t, t[1:])]) for lab, t in wt.items() if len(t) > 2}
    n_in = len(wt.get("INSIDE_STORE", []))
    nets = []
    for bssid, d in rssi.items():
        inside = d.get("INSIDE_STORE", [])
        if n_in and len(inside) >= max(2, n_in // 2):  # heard on at least half the inside scans
            car = d.get("IN_CAR_PARKED", [])
            door = d.get("AT_DOOR_OUTSIDE", [])
            m = statistics.median(inside)
            nets.append({"bssid_tail": bssid[-5:], "inside_median_dbm": m, "inside_scans": len(inside),
                         "parked_car_median_dbm": statistics.median(car) if car else None,
                         "door_outside_median_dbm": statistics.median(door) if door else None,
                         "inside_minus_car_db": round(m - statistics.median(car), 1) if car else None})
    rep["wifi_store_candidates"] = sorted(nets, key=lambda n: -n["inside_median_dbm"])[:8]

    # --- engine against the labels: seconds the engine said INSIDE vs the tester's INSIDE STORE spans
    eng = [r for r in rows if r["type"] == "engine"]
    if eng:
        state_secs = defaultdict(lambda: defaultdict(float))
        eng_inside = []
        for a, b in zip(eng, eng[1:] + [None]):
            end = b["t_ms"] if b else rows[-1]["t_ms"]
            lab = label_at(segs, a["t_ms"])
            if lab:
                state_secs[lab][str(a.get("state"))] += (end - a["t_ms"]) / 1000
            if str(a.get("state")).upper() == "INSIDE":
                eng_inside.append((a["t_ms"], end))
        rep["engine_state_seconds_by_label"] = {lab: {s: round(v) for s, v in d.items()} for lab, d in state_secs.items()}
        truth = merge_intervals([(a, b) for lab, a, b in segs if lab == "INSIDE_STORE"])
        det = merge_intervals(eng_inside)
        visits = []
        for a, b in truth:
            hit = [(x, y) for x, y in det if y > a and x < b]
            overlap = sum(min(y, b) - max(x, a) for x, y in hit) / 1000
            visits.append({"true_inside_s": round((b - a) / 1000), "engine_inside_s_within": round(overlap),
                           "enter_lag_s": round((hit[0][0] - a) / 1000) if hit else None,
                           "exit_lag_s": round((hit[-1][1] - b) / 1000) if hit else None,
                           "pieces": len(hit), "captured": bool(hit)})
        rep["visits_vs_labels"] = visits
        outside = sum(y - x for x, y in det) / 1000 - sum(v["engine_inside_s_within"] for v in visits)
        rep["engine_inside_s_outside_labelled_inside"] = round(outside)
        rep["engine_events"] = dict(Counter(e for r in eng for e in (r.get("events") or [])))
        if not any(r.get("site_id") for r in eng):
            warn("the engine never had a site in range: tablet not enrolled, or this store is not in its site list; "
                 "sensor numbers are still valid, the engine-vs-label section is not")
    return rep


def render(rep):
    L = []
    P = L.append
    h = rep.get("header") or {}
    P(f"Device: {h.get('device_model')} (Android SDK {h.get('android_sdk')}), app {h.get('app_version')}, "
      f"step sensor: {h.get('step_sensor')}")
    P(f"Length: {rep['duration_s']} s; stop: {rep.get('stop_reason')}; unreadable lines: {rep['bad_lines']}")
    P("Lines: " + ", ".join(f"{k} {v}" for k, v in sorted(rep["lines"].items())))
    P("Seconds per label: " + ", ".join(f"{k} {v}" for k, v in rep.get("label_seconds", {}).items()))
    for w in rep["warnings"]:
        P(f"WARNING: {w}")

    def table(title, key, unit=""):
        d = rep.get(key)
        if not d:
            return
        P(f"\n{title}")
        for lab in LABELS:
            v = d.get(lab)
            if isinstance(v, dict):
                P(f"  {lab:<16} median {v['median']}{unit}  (p10 {v['p10']}, p90 {v['p90']}, n {v['n']})")
            elif v is not None:
                P(f"  {lab:<16} {v}{unit}")

    table("GNSS top-4 C/N0, dB-Hz (sim guess: 40 open sky)", "cn0_top4_by_label")
    table("C/N0 drop vs driving, dB (sim: parked 2; indoor 4 + 0.9/m; engine parked_drop_db 3.0)", "cn0_drop_vs_driving_db", " dB")
    table("Reported accuracy, m (sim: 5-10 outdoors, 25-40 by a wall)", "accuracy_m_by_label", " m")
    table("Fixes carrying speed, % (sim: none indoors)", "fix_has_speed_pct_by_label", " %")
    table("Fix interval, s", "fix_interval_s_by_label", " s")
    table("Steps per minute (sim: walking 108/min, in-car bursts)", "steps_per_min_by_label")
    if rep.get("inside_step_gap_s"):
        v = rep["inside_step_gap_s"]
        P(f"\nGap between steps while inside: median {v['median']} s, p90 {v['p90']} s (sim aq: 20 s; engine clamp 90 s)")
    if rep.get("steps_per_walk_to_door"):
        P(f"Steps on each walk to the door: {rep['steps_per_walk_to_door']}")
    if rep.get("activity_lag_s"):
        v = rep["activity_lag_s"]
        P(f"\nActivity delivery lag: median {v['median']} s, p90 {v['p90']} s (sim: 20-60 s)")
    for t in rep.get("activity_transitions", []):
        P(f"  +{t['t_s']} s {t['activity']} {t['transition']} lag {t['lag_s']} s while {t['label']}")
    P(f"False IN_VEHICLE while out of the car: {len(rep.get('false_in_vehicle', []))}")
    table("Wi-Fi scan interval, s (Android throttles background scans)", "wifi_scan_interval_s_by_label", " s")
    if rep.get("wifi_store_candidates"):
        P("\nNetworks heard on most inside scans (last 5 characters of the address):")
        for n in rep["wifi_store_candidates"]:
            P(f"  ..{n['bssid_tail']} inside {n['inside_median_dbm']} dBm, at door {n['door_outside_median_dbm']}, "
              f"parked car {n['parked_car_median_dbm']} (inside minus car {n['inside_minus_car_db']} dB)")
    if rep.get("visits_vs_labels") is not None:
        P("\nEngine vs the tester's INSIDE STORE labels:")
        for i, v in enumerate(rep["visits_vs_labels"], 1):
            P(f"  visit {i}: labelled {v['true_inside_s']} s, engine inside {v['engine_inside_s_within']} s, "
              f"enter lag {v['enter_lag_s']} s, exit lag {v['exit_lag_s']} s, pieces {v['pieces']}, "
              f"{'CAPTURED' if v['captured'] else 'MISSED'}")
        P(f"  engine INSIDE time outside any labelled inside span: {rep['engine_inside_s_outside_labelled_inside']} s")
        P(f"  engine events: {rep.get('engine_events')}")
        for lab, d in rep.get("engine_state_seconds_by_label", {}).items():
            P(f"  {lab:<16} " + ", ".join(f"{s} {v} s" for s, v in sorted(d.items())))
    return "\n".join(L)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("file")
    ap.add_argument("--json", help="also write the full result as JSON")
    a = ap.parse_args(argv)
    rows, bad = load(a.file)
    if not rows:
        print("no readable lines in", a.file)
        return 2
    rep = analyse(rows, bad)
    print(render(rep))
    if a.json:
        with open(a.json, "w", encoding="utf-8") as fh:
            json.dump(rep, fh, indent=1)
    return 0


if __name__ == "__main__":
    sys.exit(main())
