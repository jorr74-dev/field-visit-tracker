"""calib_report.py against a hand-built recording whose answers are known."""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import calib_report as cr  # noqa: E402

S = 1000


def recording():
    """0-120 s driving (C/N0 40), 120-180 parked (38), 180-200 walk to door (20 steps),
    200-210 at door (36), 210-810 inside (25; engine INSIDE 240-800), 810-830 walk to car, 830-900 parked."""
    rows = [{"type": "header", "t_ms": 0, "wall_ms": 0, "format": 1, "app_version": "0.1.0",
             "device_model": "SM-X210", "android_sdk": 34, "step_sensor": True}]
    marks = [(0, "IN_CAR_DRIVING"), (120, "IN_CAR_PARKED"), (180, "WALKING_TO_DOOR"), (200, "AT_DOOR_OUTSIDE"),
             (210, "INSIDE_STORE"), (810, "WALKING_TO_CAR"), (830, "IN_CAR_PARKED")]
    for t, lab in marks:
        rows.append({"type": "label", "t_ms": t * S, "label": lab})

    def cn0(t):
        return 40 if t < 120 else 38 if t < 180 else 37 if t < 200 else 36 if t < 210 else 25 if t < 810 else 37 if t < 830 else 38

    for t in range(0, 900, 10):
        inside = 210 <= t < 810
        rows.append({"type": "gnss", "t_ms": t * S + 1, "top4_mean_cn0": cn0(t)})
        rows.append({"type": "fix", "t_ms": t * S + 2, "accuracy_m": 30.0 if inside else 6.0,
                     "has_speed": not inside, "speed_mps": None if inside else 0.0})
        state = "INSIDE" if 240 <= t < 800 else "ON_LOT" if t >= 120 else "IDLE"
        rows.append({"type": "engine", "t_ms": t * S + 3, "state": state, "site_id": "s1" if t >= 120 else None,
                     "events": ["Transition"] if t in (240, 800) else []})
    for i in range(20):
        rows.append({"type": "step", "t_ms": (180 + i) * S + 5, "sensor_t_ms": (180 + i) * S + 5})
    for t in range(220, 800, 20):
        rows.append({"type": "step", "t_ms": t * S + 5, "sensor_t_ms": t * S + 5})
    rows.append({"type": "activity", "t_ms": 150 * S, "event_t_ms": 125 * S, "activity": "IN_VEHICLE", "transition": "EXIT"})
    rows.append({"type": "activity", "t_ms": 400 * S, "event_t_ms": 390 * S, "activity": "IN_VEHICLE", "transition": "ENTER"})
    for t in range(0, 900, 30):
        res = [{"bssid": "aa:bb:cc:dd:ee:01", "rssi_dbm": -50 if 210 <= t < 810 else -80, "frequency_mhz": 2437}]
        if t < 120:
            res = [{"bssid": "11:22:33:44:55:66", "rssi_dbm": -42, "frequency_mhz": 2412}]
        rows.append({"type": "wifi", "t_ms": t * S + 7, "count": len(res), "results": res})
    rows.append({"type": "stop", "t_ms": 900 * S, "reason": "USER"})
    return rows


def write(tmp_path, rows, tail=""):
    p = tmp_path / "calib-test.jsonl"
    p.write_text("\n".join(json.dumps(r) for r in rows) + "\n" + tail, encoding="utf-8")
    return str(p)


def test_known_recording(tmp_path):
    rows, bad = cr.load(write(tmp_path, recording()))
    rep = cr.analyse(rows, bad)
    assert bad == 0 and rep["warnings"] == []
    assert rep["label_seconds"]["INSIDE_STORE"] == 600 and rep["label_seconds"]["IN_CAR_PARKED"] == 130
    assert rep["cn0_top4_by_label"]["IN_CAR_DRIVING"]["median"] == 40
    assert rep["cn0_drop_vs_driving_db"] == {"IN_CAR_PARKED": 2, "WALKING_TO_DOOR": 3, "AT_DOOR_OUTSIDE": 4,
                                             "INSIDE_STORE": 15, "WALKING_TO_CAR": 3}
    assert rep["accuracy_m_by_label"]["INSIDE_STORE"]["median"] == 30
    assert rep["fix_has_speed_pct_by_label"]["INSIDE_STORE"] == 0
    assert rep["fix_has_speed_pct_by_label"]["IN_CAR_PARKED"] == 100
    assert rep["steps_per_walk_to_door"] == [20]
    assert rep["steps_per_min_by_label"]["IN_CAR_PARKED"] == 0
    assert rep["inside_step_gap_s"]["median"] == 20
    assert rep["activity_lag_s"]["median"] == 17.5
    assert len(rep["false_in_vehicle"]) == 1 and rep["false_in_vehicle"][0]["label"] == "INSIDE_STORE"
    net = rep["wifi_store_candidates"]
    assert len(net) == 1 and net[0]["bssid_tail"] == "ee:01" and net[0]["inside_minus_car_db"] == 30
    v = rep["visits_vs_labels"]
    assert v == [{"true_inside_s": 600, "engine_inside_s_within": 560, "enter_lag_s": 30, "exit_lag_s": -10,
                  "pieces": 1, "captured": True}]
    assert rep["engine_inside_s_outside_labelled_inside"] == 0
    assert "CAPTURED" in cr.render(rep)


def test_cut_off_recording_and_missing_labels(tmp_path):
    rows = [r for r in recording() if r["type"] not in ("stop", "step")
            and not (r["type"] == "label" and r["label"] == "AT_DOOR_OUTSIDE")]
    loaded, bad = cr.load(write(tmp_path, rows, tail='{"type":"fix","t_ms":9'))
    rep = cr.analyse(loaded, bad)
    assert bad == 1
    w = " | ".join(rep["warnings"])
    assert "cut off" in w and "AT_DOOR_OUTSIDE" in w and "step sensor but no step" in w
    cr.render(rep)


def test_missed_visit_and_no_site(tmp_path):
    rows = recording()
    for r in rows:
        if r["type"] == "engine":
            r["state"], r["site_id"] = "IDLE", None
    loaded, bad = cr.load(write(tmp_path, rows))
    rep = cr.analyse(loaded, bad)
    assert rep["visits_vs_labels"][0]["captured"] is False
    assert any("never had a site" in w for w in rep["warnings"])
    assert "MISSED" in cr.render(rep)


def test_empty_file(tmp_path):
    p = tmp_path / "x.jsonl"
    p.write_text("", encoding="utf-8")
    assert cr.main([str(p)]) == 2
