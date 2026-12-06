"""Manager read/write views: corrections, scorecard, flags, today, rep day, visits, sites, devices."""
from __future__ import annotations

import uuid

from app.models import AuditLog, Visit, VisitCorrection
from sqlalchemy import select

from .conftest import DAY, assert_no_financial_keys, closed, ev, full_visit, heartbeat, local_ms, transition


def m(hh, mm=0):
    return local_ms(DAY, hh, mm)


def seed_day(env):
    """Alpha: CONFIRMED 30 min, CONFIRMED 5 min, UNVERIFIED 10 min, LOT_ONLY 10 min, one OPEN.
    Beta: LOT_ONLY 3 min. Heartbeats until 08:00 (last one location off), one mock-location report."""
    ids = {k: str(uuid.uuid4()) for k in ("v1", "v2", "v3", "v4", "v5", "open")}
    events = []
    events += full_visit(ids["v1"], "s_alpha", m(9), m(9, 1), m(9, 31), m(9, 35), "CONFIRMED", 0.9)
    events += full_visit(ids["v2"], "s_alpha", m(11), m(11, 1), m(11, 6), m(11, 8), "CONFIRMED", 0.9)
    events += full_visit(ids["v3"], "s_alpha", m(13), m(13, 1), m(13, 11), m(13, 15), "UNVERIFIED", 0.5)
    events += full_visit(ids["v4"], "s_alpha", m(15), None, None, m(15, 10), "LOT_ONLY", None)
    events += full_visit(ids["v5"], "s_beta", m(16), None, None, m(16, 3), "LOT_ONLY", None)
    events.append(transition("LOT_ARRIVE", m(17), ids["open"], "s_alpha"))
    events += [heartbeat(m(7, 10)), heartbeat(m(7, 25)), heartbeat(m(7, 40)),
               heartbeat(m(8, 0), location_enabled=False)]
    events.append(ev("HEALTH", m(12), payload={"kind": "MOCK_LOCATION", "detail": None}))
    env.post_ok(events)
    return ids


def test_scorecard_math(env):
    seed_day(env)
    mgr = env.login()
    r = mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}")
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["orders_connected"] is False
    assert_no_financial_keys(body)
    rows = {s["site_id"]: s for s in body["sites"]}
    a = rows["s_alpha"]
    assert a["visit_count"] == 3
    assert a["confirmed_visit_count"] == 2
    assert a["lot_only_count"] == 1
    assert a["open_visit_count"] == 1
    assert a["total_inside_hours"] == 0.75  # (1800 + 300 + 600) s
    assert a["avg_inside_minutes"] == 15.0
    assert a["last_visit_date"] == DAY
    b = rows["s_beta"]
    assert (b["visit_count"], b["lot_only_count"], b["avg_inside_minutes"], b["last_visit_date"]) == (0, 1, None, None)
    assert rows["s_far"]["visit_count"] == 0
    t = body["totals"]
    assert (t["visit_count"], t["confirmed_visit_count"], t["lot_only_count"], t["open_visit_count"]) == (3, 2, 2, 1)
    assert t["total_inside_hours"] == 0.75 and t["sites_visited"] == 1 and t["sites_listed"] == 3
    # rep filter limits the unvisited list to that rep's territory
    r = mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}&rep_id=jimmy")
    assert {s["site_id"] for s in r.json()["sites"]} == {"s_alpha", "s_beta"}
    # other days are empty
    r = mgr.get("/api/v1/mgr/scorecard?date_from=2026-11-01&date_to=2026-11-02")
    assert r.json()["totals"]["visit_count"] == 0


def test_each_flag_type(env):
    ids = seed_day(env)
    mgr = env.login()
    r = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}")
    assert r.status_code == 200, r.text
    items = r.json()["items"]
    by_type = {}
    for f in items:
        by_type.setdefault(f["type"], []).append(f)
    assert set(by_type) == {"LOT_ONLY", "SHORT_VISIT", "UNVERIFIED", "MOCK_LOCATION", "TRACKING_UNAVAILABLE"}
    assert [f["visit_id"] for f in by_type["LOT_ONLY"]] == [ids["v4"]]  # the 3-min beta stop is not flagged
    assert [f["visit_id"] for f in by_type["SHORT_VISIT"]] == [ids["v2"]]
    assert [f["visit_id"] for f in by_type["UNVERIFIED"]] == [ids["v3"]]
    assert by_type["MOCK_LOCATION"][0]["count"] == 1
    tu = by_type["TRACKING_UNAVAILABLE"]
    gaps = [f for f in tu if f["end_ms"] == m(19) and f["start_ms"] == m(8)]
    assert len(gaps) == 1, tu  # 08:00 last heartbeat -> 19:00 window end
    assert any("location off" in f["detail"] for f in tu)
    assert all(f["rep_id"] == "jimmy" for f in items)  # craig has no device: nothing to flag
    assert r.json()["counts"]["LOT_ONLY"] == 1
    r = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=SHORT_VISIT")
    assert [f["type"] for f in r.json()["items"]] == ["SHORT_VISIT"]


def test_no_tracking_flag_on_non_work_day_and_full_heartbeats(env):
    mgr = env.login()
    # 2026-11-22 is a Sunday (not a default work day)
    r = mgr.get("/api/v1/mgr/flags?date_from=2026-11-22&date_to=2026-11-22")
    assert r.json()["items"] == []
    # Heartbeats every 15 min across the window: no gap flag
    env.post_ok([heartbeat(m(7) + i * 15 * 60_000) for i in range(49)])
    r = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=TRACKING_UNAVAILABLE")
    assert r.json()["items"] == []


def test_corrections_audit_and_effective_view(env):
    ids = seed_day(env)
    mgr = env.login()
    vid = ids["v1"]
    r = mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                 json={"reason": "rep was next door", "site_id": "s_beta", "status": "UNVERIFIED"})
    assert r.status_code == 201, r.text
    d = r.json()
    assert d["visit"]["site_id"] == "s_beta" and d["visit"]["status"] == "UNVERIFIED"
    assert d["visit"]["corrected"] is True
    assert d["device_view"]["site_id"] == "s_alpha" and d["device_view"]["status"] == "CONFIRMED"
    assert {(c["field"], c["old_value"], c["new_value"]) for c in d["corrections"]} == {
        ("site_id", "s_alpha", "s_beta"), ("status", "CONFIRMED", "UNVERIFIED")}
    assert all(c["username"] == "mgr" and c["reason"] == "rep was next door" for c in d["corrections"])

    # inside_intervals correction recomputes inside time in the effective view only
    r = mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                 json={"reason": "door time", "inside_intervals": [[m(9, 5), m(9, 25)]]})
    assert r.status_code == 201, r.text
    assert r.json()["visit"]["inside_seconds"] == 1200
    assert r.json()["device_view"]["inside_seconds"] == 1800

    with env.db() as db:
        v = db.get(Visit, vid)
        assert (v.site_id, v.status, v.inside_seconds) == ("s_alpha", "CONFIRMED", 1800)
        assert len(db.scalars(select(VisitCorrection).where(VisitCorrection.visit_id == vid)).all()) == 3

    # Re-delivery of device events does not wipe corrections
    env.post_ok([transition("LOT_ARRIVE", m(9), vid, "s_alpha")])
    v = mgr.get(f"/api/v1/mgr/visits/{vid}").json()["visit"]
    assert (v["site_id"], v["status"], v["inside_seconds"], v["corrected"]) == ("s_beta", "UNVERIFIED", 1200, True)

    # Listing and filters use the effective view
    r = mgr.get(f"/api/v1/mgr/visits?date_from={DAY}&date_to={DAY}&site_id=s_beta")
    assert vid in {x["visit_id"] for x in r.json()["items"]}

    bad = [
        {"site_id": "s_far"},                                    # no reason
        {"reason": "  ", "status": "LOT_ONLY"},                  # blank reason
        {"reason": "x", "lot_seconds": 5},                       # field not correctable
        {"reason": "x", "status": "OPEN"},                       # not a final status
        {"reason": "x", "site_id": "nope"},                      # unknown site
        {"reason": "x", "inside_intervals": [[5, 1]]},           # end before start
        {"reason": "x", "status": "UNVERIFIED"},                 # no change
        {"reason": "x"},                                         # nothing to change
    ]
    for body in bad:
        assert mgr.post(f"/api/v1/mgr/visits/{vid}/corrections", json=body).status_code == 422, body
    assert mgr.post("/api/v1/mgr/visits/nope/corrections", json={"reason": "x", "status": "LOT_ONLY"}).status_code == 404


def test_today_board(env):
    ids = seed_day(env)
    mgr = env.login()
    env.clock.ms = m(18)  # inside the 07:00-19:00 work window
    r = mgr.get(f"/api/v1/mgr/today?date={DAY}")
    assert r.status_code == 200, r.text
    reps = {x["rep_id"]: x for x in r.json()["reps"]}
    j = reps["jimmy"]
    assert j["open_visit"]["visit_id"] == ids["open"]
    assert j["open_visit"]["site"]["name"] == "Alpha Salon"
    c = j["counts"]
    assert (c["visits"], c["confirmed"], c["unverified"], c["lot_only"], c["open"]) == (3, 2, 1, 2, 1)
    assert c["inside_minutes"] == 45.0
    assert j["device_health"]["last_heartbeat_ms"] == m(8)
    assert j["device_health"]["tracking_state"] == "LOCATION_OFF"
    assert j["device_health"]["tz_offset_min"] == -420 and j["device_health"]["in_work_hours"] is True
    assert j["device_health"]["battery_optimization_exempt"] is True
    # LOT_ONLY, SHORT_VISIT, UNVERIFIED, MOCK_LOCATION, heartbeat gap 08:00-18:00, location off
    assert j["flag_count"] == 6
    assert reps["craig"]["device_health"]["tracking_state"] == "NO_DEVICE"
    assert reps["craig"]["open_visit"] is None
    # 20:00 local, after the work window. Batch 6: while a visit is still open the rep is working, so the real
    # device problem (location off) shows instead of OUTSIDE_WORK_HOURS.
    env.clock.ms = m(20)
    r = mgr.get(f"/api/v1/mgr/today?date={DAY}")
    j = {x["rep_id"]: x for x in r.json()["reps"]}["jimmy"]
    assert j["open_visit"]["visit_id"] == ids["open"]
    assert j["device_health"]["tracking_state"] == "LOCATION_OFF"
    assert j["device_health"]["in_work_hours"] is False
    # Once that visit is closed: explicit OUTSIDE_WORK_HOURS instead of a stale/location state.
    env.post_ok([closed(ids["open"], "s_alpha", m(17), m(17, 10), [], "LOT_ONLY", None)])
    r = mgr.get(f"/api/v1/mgr/today?date={DAY}")
    j = {x["rep_id"]: x for x in r.json()["reps"]}["jimmy"]
    assert j["open_visit"] is None
    assert j["device_health"]["tracking_state"] == "OUTSIDE_WORK_HOURS"
    assert j["device_health"]["in_work_hours"] is False
    # default date = today in the default tz (clock is 20:00 on DAY local)
    assert mgr.get("/api/v1/mgr/today").json()["date"] == DAY
    assert mgr.get("/api/v1/mgr/today?date=2026-13-01").status_code == 422


def test_rep_day_timeline(env):
    ids = seed_day(env)
    mgr = env.login()
    r = mgr.get(f"/api/v1/mgr/reps/jimmy/day?date={DAY}")
    assert r.status_code == 200, r.text
    d = r.json()
    order = [v["visit_id"] for v in d["visits"]]
    assert order == [ids["v1"], ids["v2"], ids["v3"], ids["v4"], ids["v5"], ids["open"]]
    first = d["visits"][0]
    assert first["site"]["tier"] == "A" and first["site"]["address"] == "1 Main St"
    assert first["inside_intervals"] == [[m(9, 1), m(9, 31)]]
    assert first["inside_minutes"] == 30.0 and first["lot_minutes"] == 35.0
    assert first["status"] == "CONFIRMED" and first["flags"] == []
    assert d["visits"][1]["flags"] == ["SHORT_VISIT"]
    assert {"kind": "HEARTBEAT_GAP", "start_ms": m(8), "end_ms": m(19), "visit_id": None,
            "tz_offset_min": -420} in d["gaps"]
    assert d["tz_offset_min"] == -420
    assert all(f["tz_offset_min"] == -420 for f in d["flags"])
    assert d["work_window"] == {"start_ms": m(7), "end_ms": m(19)}
    assert mgr.get(f"/api/v1/mgr/reps/nobody/day?date={DAY}").status_code == 404


def test_visits_list_and_detail(env):
    ids = seed_day(env)
    env.post_ok([ev("TRACK_SAMPLE", m(9, 10), ids["v1"], "s_alpha",
                    {"lat": 33.5, "lon": -111.9, "accuracy_m": 6.5, "speed_mps": 0.0, "score": 0.9,
                     "state": "INSIDE"})])
    mgr = env.login()
    r = mgr.get(f"/api/v1/mgr/visits?date_from={DAY}&date_to={DAY}&page_size=4")
    body = r.json()
    assert body["total"] == 6 and len(body["items"]) == 4 and body["page"] == 1
    r = mgr.get(f"/api/v1/mgr/visits?date_from={DAY}&date_to={DAY}&page_size=4&page=2")
    assert len(r.json()["items"]) == 2
    r = mgr.get(f"/api/v1/mgr/visits?date_from={DAY}&date_to={DAY}&status=LOT_ONLY")
    assert {x["visit_id"] for x in r.json()["items"]} == {ids["v4"], ids["v5"]}
    r = mgr.get(f"/api/v1/mgr/visits?date_from={DAY}&date_to={DAY}&rep_id=craig")
    assert r.json()["total"] == 0
    assert mgr.get("/api/v1/mgr/visits?status=BOGUS").status_code == 422
    d = mgr.get(f"/api/v1/mgr/visits/{ids['v1']}").json()
    assert [t["kind"] for t in d["transitions"]] == ["LOT_ARRIVE", "INSIDE_ENTER", "INSIDE_EXIT", "LOT_DEPART"]
    assert d["track_samples"][0]["accuracy_m"] == 6.5
    assert len(d["visit_closed_events"]) == 1 and d["corrections"] == []
    assert mgr.get("/api/v1/mgr/visits/nope").status_code == 404


def test_site_search_and_patch(env):
    mgr = env.login()
    r = mgr.get("/api/v1/mgr/sites?q=alp")
    assert [s["site_id"] for s in r.json()["items"]] == ["s_alpha"]
    r = mgr.get("/api/v1/mgr/sites?rep_id=craig")
    assert [s["site_id"] for s in r.json()["items"]] == ["s_far"]
    v0 = r.json()["sites_version"]
    square = [[33.5000, -111.9001], [33.5001, -111.9001], [33.5001, -111.9000], [33.5000, -111.9000]]
    r = mgr.patch("/api/v1/mgr/sites/s_alpha", json={"footprint": square, "reason": "drew the unit",
                                                    "footprint_quality": "UNIT"})
    assert r.status_code == 200, r.text
    s = r.json()["site"]
    assert s["footprint_source"] == "manual" and s["footprint_quality"] == "UNIT" and s["footprint"] == square
    assert r.json()["sites_version"] == v0 + 1
    d = mgr.get("/api/v1/mgr/sites/s_alpha").json()
    assert d["history"][-1]["action"] == "site.patch" and d["history"][-1]["username"] == "mgr"
    assert d["history"][-1]["detail"]["reason"] == "drew the unit"
    bowtie = [[33.5, -111.9], [33.5001, -111.8999], [33.5, -111.8999], [33.5001, -111.9]]
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"footprint": bowtie}).status_code == 422
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"inside_radius_m": 200, "lot_radius_m": 100}).status_code == 422
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"tier": "A"}).status_code == 422
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={}).status_code == 422
    assert mgr.patch("/api/v1/mgr/sites/nope", json={"active": False}).status_code == 404
    r = mgr.patch("/api/v1/mgr/sites/s_far", json={"active": False, "lot_radius_m": 150})
    assert r.status_code == 200 and r.json()["site"]["active"] is False
    with env.db() as db:
        assert len(db.scalars(select(AuditLog).where(AuditLog.action == "site.patch")).all()) == 2


def test_devices_enroll_codes_and_reps(env):
    mgr = env.login()
    r = mgr.post("/api/v1/mgr/enroll-codes", json={"rep_id": "craig"})
    assert r.status_code == 201, r.text
    code = r.json()["code"]
    assert r.json()["status"] == "ACTIVE"
    assert mgr.post("/api/v1/mgr/enroll-codes", json={"rep_id": "ghost"}).status_code == 422
    listed = mgr.get("/api/v1/mgr/enroll-codes?rep_id=craig").json()["items"]
    assert len(listed) == 1 and "code" not in listed[0] and listed[0]["code_hint"] == code[-2:]
    r = env.client().post("/api/v1/device/enroll", json={"enroll_code": code, "device_label": "Craig tab"})
    assert r.status_code == 200 and r.json()["rep_name"] == "Craig"
    assert mgr.get("/api/v1/mgr/enroll-codes?rep_id=craig").json()["items"][0]["status"] == "USED"
    devs = mgr.get("/api/v1/mgr/devices").json()["items"]
    assert {d["rep_id"] for d in devs} == {"jimmy", "craig"}
    reps = {x["rep_id"]: x for x in mgr.get("/api/v1/mgr/reps").json()["items"]}
    assert reps["craig"]["device_count"] == 1 and reps["jimmy"]["site_count"] == 2
    assert mgr.post("/api/v1/mgr/reps", json={"rep_id": "jimmy", "name": "Dup"}).status_code == 409
    assert mgr.post("/api/v1/mgr/devices/nope/revoke").status_code == 404
    cfg = mgr.get("/api/v1/mgr/config").json()
    assert cfg["engine_effective"]["near_radius_m"] == 400 and cfg["engine_overrides"] == {}
