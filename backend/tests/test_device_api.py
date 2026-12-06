"""Enrollment, device auth, sites versioning, device config, financial-key guard."""
from __future__ import annotations

import pytest

from app.services.config import ENGINE_DEFAULTS
from app.services.sites import SITE_KEYS

from .conftest import DAY, assert_no_financial_keys, heartbeat, local_ms


def test_enroll_returns_contract_shape_and_code_is_single_use(env):
    code = env.new_code("jimmy")
    c = env.client()
    r = c.post("/api/v1/device/enroll", json={"enroll_code": code, "device_label": "Tab B", "app_version": "0.1.0"})
    assert r.status_code == 200, r.text
    body = r.json()
    assert set(body) == {"device_id", "token", "rep_id", "rep_name"}
    assert body["rep_id"] == "jimmy" and body["rep_name"] == "Jimmy"
    # Token works
    assert c.get("/api/v1/sites", headers={"Authorization": f"Bearer {body['token']}"}).status_code == 200
    # Second use of the same code fails
    r2 = c.post("/api/v1/device/enroll", json={"enroll_code": code, "device_label": "Tab C"})
    assert r2.status_code == 400


def test_enroll_code_normalisation_and_expiry(env):
    code = env.new_code("jimmy")
    c = env.client()
    env.clock.ms += 7 * 86_400_000 + 1  # just past 7 days
    r = c.post("/api/v1/device/enroll", json={"enroll_code": code, "device_label": "Tab"})
    assert r.status_code == 400
    code2 = env.new_code("jimmy")
    pretty = f" {code2[:4].lower()}-{code2[4:]} "
    r = c.post("/api/v1/device/enroll", json={"enroll_code": pretty, "device_label": "Tab"})
    assert r.status_code == 200, r.text


def test_enroll_unknown_code_rejected(env):
    r = env.client().post("/api/v1/device/enroll", json={"enroll_code": "NOPE1234", "device_label": "Tab"})
    assert r.status_code == 400


def test_token_hash_only_is_stored(env):
    from app.models import Device

    with env.db() as db:
        d = db.get(Device, env.device_id)
        assert d.token_hash != env.token and len(d.token_hash) == 64


def test_device_auth_failures(env):
    c = env.client()
    assert c.get("/api/v1/sites").status_code == 401
    assert c.get("/api/v1/sites", headers={"Authorization": "Bearer wrong-token"}).status_code == 401
    assert c.get("/api/v1/sites", headers={"Authorization": f"Basic {env.token}"}).status_code == 401
    assert c.post("/api/v1/events/batch", json={"batch_id": "b", "sent_at_ms": 1, "events": []}).status_code == 401
    assert c.get("/api/v1/config").status_code == 401


def test_revoked_device_gets_401(env):
    mgr = env.login()
    assert env.post_ok([heartbeat(local_ms(DAY, 8))])["accepted"] == 1
    r = mgr.post(f"/api/v1/mgr/devices/{env.device_id}/revoke")
    assert r.status_code == 200 and r.json()["revoked"] is True
    assert env.post([heartbeat(local_ms(DAY, 9))]).status_code == 401
    r = env.client().get("/api/v1/sites", headers={"Authorization": f"Bearer {env.token}"})
    assert r.status_code == 401


def test_sites_version_and_since(env):
    auth = {"Authorization": f"Bearer {env.token}"}
    c = env.client()
    r = c.get("/api/v1/sites", headers=auth)
    assert r.status_code == 200
    v = r.json()["version"]
    # Batch 4: jimmy's tablet gets jimmy's territory only (s_far belongs to craig).
    assert v >= 1 and sorted(s["site_id"] for s in r.json()["sites"]) == ["s_alpha", "s_beta"]
    r = c.get(f"/api/v1/sites?since={v}", headers=auth)
    assert r.status_code == 200 and r.json() == {"version": v, "sites": []}
    # A manager edit bumps the version; an old `since` then gets the full list.
    mgr = env.login()
    r = mgr.patch("/api/v1/mgr/sites/s_alpha", json={"entrance": {"lat": 33.50005, "lon": -111.90002}})
    assert r.status_code == 200, r.text
    assert r.json()["sites_version"] == v + 1
    assert r.json()["rep_sites_versions"] == {"jimmy": v + 1}
    r = c.get(f"/api/v1/sites?since={v}", headers=auth)
    assert r.json()["version"] == v + 1 and len(r.json()["sites"]) == 2
    alpha = next(s for s in r.json()["sites"] if s["site_id"] == "s_alpha")
    assert alpha["entrance"] == {"lat": 33.50005, "lon": -111.90002}
    # A no-op patch does not bump.
    r = mgr.patch("/api/v1/mgr/sites/s_alpha", json={"entrance": {"lat": 33.50005, "lon": -111.90002}})
    assert r.json()["sites_version"] == v + 1


def test_no_financial_keys_in_any_site_response(env):
    auth = {"Authorization": f"Bearer {env.token}"}
    sites = env.client().get("/api/v1/sites", headers=auth).json()["sites"]
    for s in sites:
        assert set(s) == set(SITE_KEYS)
        assert_no_financial_keys(s)
    mgr = env.login()
    for s in mgr.get("/api/v1/mgr/sites").json()["items"]:
        assert set(s) == set(SITE_KEYS) | {"updated_at_ms", "wifi_tablet_seeded_count"}  # count: batch 11
        assert_no_financial_keys(s)
    one = mgr.get("/api/v1/mgr/sites/s_alpha").json()
    assert_no_financial_keys(one["site"])
    r = mgr.patch("/api/v1/mgr/sites/s_alpha", json={"lot_radius_m": 150})
    assert_no_financial_keys(r.json()["site"])
    # Financial fields cannot be written either.
    r = mgr.patch("/api/v1/mgr/sites/s_alpha", json={"sales_ytd": 5})
    assert r.status_code == 422


def test_device_config_shape(env):
    auth = {"Authorization": f"Bearer {env.token}"}
    r = env.client().get("/api/v1/config", headers=auth)
    assert r.status_code == 200
    body = r.json()
    assert body["work_days"] == [1, 2, 3, 4, 5, 6]
    assert body["work_start"] == "07:00" and body["work_end"] == "19:00"
    assert body["heartbeat_interval_s"] == 900
    assert body["engine"] == ENGINE_DEFAULTS
    # Pinned explicitly (not derived from the module) so a dropped or renamed engine key fails here.
    assert set(body["engine"]) == {
        "near_radius_m", "stop_speed_mps", "lot_arrive_dwell_s", "inside_enter_score", "inside_exit_score",
        "inside_enter_dwell_s", "inside_exit_dwell_s", "score_ema_alpha", "lot_depart_grace_s", "gap_timeout_s",
        "gap_close_visit_s", "ambiguous_margin_score", "cn0_drop_db", "wifi_strong_dbm", "wifi_learn_min_dbm",
        "wifi_learn_min_scans", "wifi_learn_min_inside_s", "track_sample_min_interval_s",
        # contract v2 + engine round 3
        "possible_inside_score", "possible_inside_min_s", "possible_inside_run_s", "latch_release_min_m",
        "latch_release_fixes",
        # engine v3 (batch 6)
        "latch_release_hold_s", "latch_relatch_fixes", "relatch_stay_s", "tablet_use_min_s",
        "gnss_baseline_min_speed_mps", "seed_min_geo",
        # batch 8 + orchestrator round: the app maps 35 keys and the server offers exactly those
        "latch_release_steps", "latch_release_steps_window_s", "armed_latch_after_s", "parked_drop_db", "parked_return_window_s", "parked_return_db",
    }
    assert len(body["engine"]) == 35
    assert (body["engine"]["armed_latch_after_s"], body["engine"]["parked_drop_db"],
            body["engine"]["parked_return_window_s"], body["engine"]["parked_return_db"]) == (120, 3.0, 90, 1.5)
    assert (body["engine"]["latch_release_steps"], body["engine"]["latch_release_steps_window_s"]) == (10, 30)
    assert (body["engine"]["latch_release_hold_s"], body["engine"]["latch_relatch_fixes"],
            body["engine"]["relatch_stay_s"], body["engine"]["tablet_use_min_s"],
            body["engine"]["gnss_baseline_min_speed_mps"], body["engine"]["seed_min_geo"]) == (30, 3, 60, 120, 3.0, 0.2)
    assert (body["engine"]["possible_inside_score"], body["engine"]["possible_inside_min_s"],
            body["engine"]["possible_inside_run_s"], body["engine"]["latch_release_min_m"],
            body["engine"]["latch_release_fixes"]) == (0.45, 300, 60, 15, 3)
    assert set(body) == {"work_days", "work_start", "work_end", "heartbeat_interval_s", "engine", "tracking_enabled"}
    assert body["tracking_enabled"] is True
    mgr = env.login()
    r = mgr.put("/api/v1/mgr/config", json={"engine_overrides": {"inside_enter_dwell_s": 30}, "work_end": "18:30"})
    assert r.status_code == 200, r.text
    body = env.client().get("/api/v1/config", headers=auth).json()
    assert body["engine"]["inside_enter_dwell_s"] == 30 and body["work_end"] == "18:30"
    assert mgr.put("/api/v1/mgr/config", json={"engine_overrides": {"bogus_field": 1}}).status_code == 422
    assert mgr.put("/api/v1/mgr/config", json={"engine_overrides": {"inside_enter_score": 1.5}}).status_code == 422
    # Batch 6: a window may cross midnight; only an empty window (start == end, here 18:30) is invalid.
    assert mgr.put("/api/v1/mgr/config", json={"work_start": "18:30"}).status_code == 422
    assert mgr.put("/api/v1/mgr/config", json={"work_days": [0, 9]}).status_code == 422


@pytest.mark.parametrize("key,ok,bad", [
    ("possible_inside_score", 0.6, 0.95), ("possible_inside_score", 0.2, 0.1),
    ("possible_inside_min_s", 600, 30), ("possible_inside_min_s", 3600, 3601),
    ("possible_inside_run_s", 0, 601), ("latch_release_min_m", 5, 101),
    ("latch_release_fixes", 20, 0),
    ("latch_release_hold_s", 0, 301), ("latch_relatch_fixes", 20, 21), ("relatch_stay_s", 600, 601),
    ("tablet_use_min_s", 30, 29), ("tablet_use_min_s", 1800, 1801),
    ("gnss_baseline_min_speed_mps", 1.0, 0.9), ("gnss_baseline_min_speed_mps", 10.0, 10.5),
    ("seed_min_geo", 0.0, -0.1), ("seed_min_geo", 1.0, 1.1),
    ("latch_release_steps", 3, 2), ("latch_release_steps", 100, 101),
    ("latch_release_steps_window_s", 5, 4), ("latch_release_steps_window_s", 300, 301), ("armed_latch_after_s", 30, 29), ("armed_latch_after_s", 600, 601),
    # Parked keys alone (the other one stays at its default; batch 11 requires return <= drop - 1.0):
    ("parked_drop_db", 2.5, 1.9), ("parked_drop_db", 6.0, 6.1),
    ("parked_return_window_s", 60, 59), ("parked_return_window_s", 180, 181),
    ("parked_return_db", 1.0, 0.9), ("parked_return_db", 2.0, 3.1),
])
def test_v2_engine_keys_overridable_and_range_checked(env, key, ok, bad):
    mgr = env.login()
    r = mgr.put("/api/v1/mgr/config", json={"engine_overrides": {key: ok}})
    assert r.status_code == 200, r.text
    auth = {"Authorization": f"Bearer {env.token}"}
    assert env.client().get("/api/v1/config", headers=auth).json()["engine"][key] == ok
    assert mgr.put("/api/v1/mgr/config", json={"engine_overrides": {key: bad}}).status_code == 422


def test_parked_return_must_stay_1db_below_parked_drop(env):
    """Review r5 M-2, judged on effective values (override or default for each key)."""
    mgr = env.login()
    put = lambda o: mgr.put("/api/v1/mgr/config", json={"engine_overrides": o})  # noqa: E731
    r = put({"parked_drop_db": 2.0, "parked_return_db": 3.0})
    assert r.status_code == 422 and "parked_return_db" in r.json()["detail"] and "1.0 dB" in r.json()["detail"]
    assert put({"parked_drop_db": 2.0, "parked_return_db": 1.0}).status_code == 200    # range ends, exactly 1 dB
    assert put({"parked_drop_db": 4.0, "parked_return_db": 3.0}).status_code == 200    # return's upper bound
    assert put({"parked_return_db": 2.5}).status_code == 422                            # drop default 3.0
    assert put({"parked_drop_db": 2.0}).status_code == 422                              # return default 1.5
    auth = {"Authorization": f"Bearer {env.token}"}
    eng = env.client().get("/api/v1/config", headers=auth).json()["engine"]
    assert (eng["parked_drop_db"], eng["parked_return_db"]) == (4.0, 3.0)  # rejected PUTs changed nothing


def test_healthz(env):
    r = env.client().get("/healthz")
    assert r.status_code == 200 and r.json()["ok"] is True
