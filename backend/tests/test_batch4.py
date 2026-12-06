"""Batch 4 (product-owner decisions): rep territory, no after-hours cutoff + 72 h cap / LONG_VISIT, untracked
reps, manual visits, tracking-data purge, Wi-Fi TABLET_IN_USE seeding."""
from __future__ import annotations

import uuid

from sqlalchemy import func, select

from app import cli
from app.models import AuditLog, Event, Rep, Visit, WifiProposal

from .conftest import (ADMIN_PW, DAY, add_site, closed, ev, full_visit, heartbeat, local_ms, transition)

HOUR_MS = 3_600_000
DAY_MS = 24 * HOUR_MS
AP = "a4:2b:b0:11:22:33"


def m(hh, mm=0, ss=0, day=DAY):
    return local_ms(day, hh, mm, ss)


def _sites(env, token, since=None):
    q = f"?since={since}" if since is not None else ""
    r = env.client().get(f"/api/v1/sites{q}", headers={"Authorization": f"Bearer {token}"})
    assert r.status_code == 200, r.text
    return r.json()


def _ids(body):
    return sorted(s["site_id"] for s in body["sites"])


def _item(mgr, vid, day=DAY, **q):
    extra = "".join(f"&{k}={v}" for k, v in q.items())
    r = mgr.get(f"/api/v1/mgr/visits?date_from={day}&date_to={day}{extra}")
    assert r.status_code == 200, r.text
    return next((x for x in r.json()["items"] if x["visit_id"] == vid), None)


def _wifi(vid, site, bssids, source=None, t=None):
    p = {"bssids": bssids}
    if source is not None:
        p["source"] = source
    return ev("WIFI_PROPOSAL", t or m(10), vid, site, p)


# ================================================================ 1. territory

def test_device_gets_only_its_reps_territory(env):
    craig = env.enroll("craig")
    assert _ids(_sites(env, env.token)) == ["s_alpha", "s_beta"]
    assert _ids(_sites(env, craig["token"])) == ["s_far"]


def test_other_reps_site_change_does_not_force_a_refetch(env):
    craig = env.enroll("craig")
    vj, vc = _sites(env, env.token)["version"], _sites(env, craig["token"])["version"]
    mgr = env.login()
    r = mgr.patch("/api/v1/mgr/sites/s_far", json={"lot_radius_m": 150})
    assert r.status_code == 200, r.text
    assert set(r.json()["rep_sites_versions"]) == {"craig"}
    assert _sites(env, env.token, since=vj) == {"version": vj, "sites": []}  # jimmy: unchanged
    body = _sites(env, craig["token"], since=vc)
    assert body["version"] != vc and _ids(body) == ["s_far"] and body["sites"][0]["lot_radius_m"] == 150


def test_reassigning_a_site_reaches_both_reps_tablets(env):
    craig = env.enroll("craig")
    vj, vc = _sites(env, env.token)["version"], _sites(env, craig["token"])["version"]
    mgr = env.login()
    r = mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "craig"})
    assert r.status_code == 200, r.text
    assert set(r.json()["rep_sites_versions"]) == {"jimmy", "craig"}
    j = _sites(env, env.token, since=vj)
    assert j["version"] != vj and _ids(j) == ["s_alpha"]           # removed for jimmy
    c = _sites(env, craig["token"], since=vc)
    assert c["version"] != vc and _ids(c) == ["s_beta", "s_far"]   # added for craig
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "nobody"}).status_code == 422
    # Jimmy's tablet can no longer report new visits on s_beta (batch 6: events timed before the reassignment,
    # i.e. before 20:00 here, are still accepted from the previous owner; see test_batch6).
    r = env.post([transition("LOT_ARRIVE", m(20), str(uuid.uuid4()), "s_beta")])
    assert [x["reason"] for x in r.json()["rejected"]] == ["site outside this rep's territory"]

    # Reassignment through the pipeline import works the same way (s_far: craig -> jimmy).
    vj2, vc2 = j["version"], c["version"]
    add_site(env, "s_far", 33.6000, -111.9000, rep_id="jimmy")
    j2 = _sites(env, env.token, since=vj2)
    assert j2["version"] != vj2 and _ids(j2) == ["s_alpha", "s_far"]
    c2 = _sites(env, craig["token"], since=vc2)
    assert c2["version"] != vc2 and _ids(c2) == ["s_beta"]


def test_new_reps_first_list_and_later_assignment(env):
    mgr = env.login()
    assert mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}).status_code == 201
    maria = env.enroll("maria")
    first = _sites(env, maria["token"])
    assert first["sites"] == [] and first["version"] >= 1
    assert _sites(env, maria["token"], since=first["version"]) == {"version": first["version"], "sites": []}
    assert mgr.patch("/api/v1/mgr/sites/s_far", json={"rep_id": "maria"}).status_code == 200
    later = _sites(env, maria["token"], since=first["version"])
    assert later["version"] > first["version"] and _ids(later) == ["s_far"]


def test_events_for_another_reps_site_are_rejected_individually(env):
    vid = str(uuid.uuid4())
    bad = transition("LOT_ARRIVE", m(9), vid, "s_far")  # craig's site
    good = heartbeat(m(9))
    r = env.post([bad, good, _wifi(str(uuid.uuid4()), "s_far", [AP])])
    body = r.json()
    assert r.status_code == 200 and body["accepted"] == 1
    assert [(x["event_id"], x["reason"]) for x in body["rejected"]][0] == \
        (bad["event_id"], "site outside this rep's territory")
    assert len(body["rejected"]) == 2


# ================================================================ 2. no after-hours cutoff, 72 h cap, LONG_VISIT

def test_evening_visit_is_an_ordinary_visit(env):
    env.clock.ms = m(23, 50)
    vid = str(uuid.uuid4())
    env.post_ok(full_visit(vid, "s_alpha", m(21, 30), m(21, 35), m(23, 20), m(23, 30), "CONFIRMED", 0.9))
    mgr = env.login()
    v = _item(mgr, vid)
    assert (v["status"], v["local_date"], v["flags"], v["inside_minutes"]) == ("CONFIRMED", DAY, [], 105.0)
    flags = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}").json()["items"]
    assert not [f for f in flags if f["visit_id"] == vid]
    day = mgr.get(f"/api/v1/mgr/reps/jimmy/day?date={DAY}").json()
    assert [x["visit_id"] for x in day["visits"]] == [vid] and day["totals"]["confirmed"] == 1


def test_open_evening_visit_always_shows_on_today(env):
    vid = str(uuid.uuid4())
    env.clock.ms = m(23, 0)
    env.post_ok([transition("LOT_ARRIVE", m(22, 30), vid, "s_alpha"), heartbeat(m(22, 55))])
    mgr = env.login()
    j = next(x for x in mgr.get("/api/v1/mgr/today").json()["reps"] if x["rep_id"] == "jimmy")
    # Batch 6: with a visit open the rep is working, so health is judged as in work hours ...
    assert j["device_health"]["tracking_state"] == "OK" and j["device_health"]["in_work_hours"] is False
    assert j["open_visit"]["visit_id"] == vid                              # ... and the visit is shown
    # ... so a tablet that dies during the evening visit shows as STALE rather than OUTSIDE_WORK_HOURS.
    env.clock.ms = m(23, 40)
    j = next(x for x in mgr.get("/api/v1/mgr/today").json()["reps"] if x["rep_id"] == "jimmy")
    assert j["device_health"]["tracking_state"] == "STALE" and j["open_visit"]["visit_id"] == vid
    # After midnight the board's date is the next day, but the visit that started last night still shows.
    env.clock.ms = m(0, 30) + DAY_MS
    body = mgr.get("/api/v1/mgr/today").json()
    assert body["date"] == "2026-11-19"
    j = next(x for x in body["reps"] if x["rep_id"] == "jimmy")
    assert j["open_visit"]["visit_id"] == vid and j["open_visit"]["local_date"] == DAY


def test_weekend_swept_visit_accepts_late_close_over_24h_and_flags_long_visit(env):
    vid = str(uuid.uuid4())
    arrive, enter = m(18, 55), m(19, 0)
    env.post_ok([transition("LOT_ARRIVE", arrive, vid, "s_alpha"),
                 transition("INSIDE_ENTER", enter, vid, "s_alpha", score=0.9)])
    env.clock.ms = m(20) + 2 * DAY_MS
    mgr = env.login()
    assert _item(mgr, vid)["status"] == "TRACKING_GAP"  # swept
    depart = arrive + 37 * HOUR_MS
    env.post_ok([closed(vid, "s_alpha", arrive, depart, [[enter, enter + HOUR_MS]], "CONFIRMED", 0.9)])
    v = _item(mgr, vid)
    assert (v["status"], v["auto_closed"], v["lot_seconds"]) == ("CONFIRMED", False, 37 * 3600)
    assert v["flags"] == ["LONG_VISIT"]
    long = [f for f in mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=LONG_VISIT").json()["items"]]
    assert [(f["visit_id"], f["severity"]) for f in long] == [(vid, "medium")]  # batch 6: low -> medium


def test_visit_span_hard_cap_is_72h(env):
    vid = str(uuid.uuid4())
    depart = m(9)
    r = env.post([closed(vid, "s_alpha", depart - 73 * HOUR_MS, depart, [], "LOT_ONLY", None)])
    assert [x["reason"] for x in r.json()["rejected"]] == ["visit longer than 72 h"]
    ok = str(uuid.uuid4())
    env.post_ok([closed(ok, "s_alpha", depart - 71 * HOUR_MS, depart, [], "LOT_ONLY", None)])


def test_long_visit_threshold_is_strictly_over_16h(env):
    at16, over16 = str(uuid.uuid4()), str(uuid.uuid4())
    env.post_ok([closed(at16, "s_alpha", m(1), m(17), [], "LOT_ONLY", None),
                 closed(over16, "s_beta", m(2), m(18, 0, 1), [], "LOT_ONLY", None)])
    items = env.login().get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=LONG_VISIT").json()["items"]
    assert [f["visit_id"] for f in items] == [over16]


# ================================================================ 3. untracked reps

def test_untracked_rep(env):
    vid = str(uuid.uuid4())
    env.post_ok(full_visit(vid, "s_alpha", m(9), None, None, m(9, 12), "LOT_ONLY", None))
    pending_code = env.new_code("jimmy")
    mgr = env.login()
    r = mgr.patch("/api/v1/mgr/reps/jimmy", json={"tracked": False})
    assert r.status_code == 200 and r.json()["tracked"] is False
    with env.db() as db:
        row = db.scalars(select(AuditLog).where(AuditLog.action == "rep.patch")).one()
        assert row.detail["changes"]["tracked"] == {"old": True, "new": False}

    auth = {"Authorization": f"Bearer {env.token}"}
    assert env.client().get("/api/v1/config", headers=auth).json()["tracking_enabled"] is False
    hb = heartbeat(m(10))
    body = env.post([hb, transition("LOT_ARRIVE", m(10), str(uuid.uuid4()), "s_alpha")]).json()
    assert body["accepted"] == 0 and [(x["event_id"], x["reason"]) for x in body["rejected"]][0] == \
        (hb["event_id"], "rep not tracked")
    assert {x["reason"] for x in body["rejected"]} == {"rep not tracked"}

    r = mgr.post("/api/v1/mgr/enroll-codes", json={"rep_id": "jimmy"})
    assert r.status_code == 409 and "not tracked" in r.json()["detail"]
    r = env.client().post("/api/v1/device/enroll", json={"enroll_code": pending_code, "device_label": "x"})
    assert r.status_code == 409 and "not tracked" in r.json()["detail"]

    assert "jimmy" not in {x["rep_id"] for x in mgr.get(f"/api/v1/mgr/today?date={DAY}").json()["reps"]}
    reps = {x["rep_id"]: x for x in mgr.get(f"/api/v1/mgr/today?date={DAY}&include_untracked=true").json()["reps"]}
    assert reps["jimmy"]["tracked"] is False and reps["jimmy"]["device_health"]["tracking_state"] == "NOT_TRACKED"

    url = f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}"
    assert not [f for f in mgr.get(url).json()["items"] if f["rep_id"] == "jimmy"]
    assert [f["type"] for f in mgr.get(url + "&rep_id=jimmy").json()["items"]] == ["LOT_ONLY"]
    assert [f["type"] for f in mgr.get(url + "&include_untracked=true").json()["items"]] == ["LOT_ONLY"]

    assert mgr.patch("/api/v1/mgr/reps/jimmy", json={"tracked": True}).json()["tracked"] is True
    assert env.client().get("/api/v1/config", headers=auth).json()["tracking_enabled"] is True


def test_rep_created_untracked_cannot_get_enrol_codes(env):
    mgr = env.login()
    r = mgr.post("/api/v1/mgr/reps", json={"rep_id": "boss", "name": "The Boss", "tracked": False})
    assert r.status_code == 201 and r.json()["tracked"] is False
    r = mgr.post("/api/v1/mgr/enroll-codes", json={"rep_id": "boss"})
    assert r.status_code == 409 and "not tracked" in r.json()["detail"]


# ================================================================ 4. manual visits

def _manual(**over):
    body = {"rep_id": "jimmy", "site_id": "s_alpha", "start_ms": m(10), "end_ms": m(11, 30), "tz_offset_min": -420,
            "reason": "rep forgot the tablet in the car"}
    body.update(over)
    return body


def test_manual_visit_lifecycle(env):
    mgr = env.login()
    tok = mgr.headers.pop("X-CSRF-Token")
    assert mgr.post("/api/v1/mgr/visits/manual", json=_manual()).status_code == 403  # CSRF
    mgr.headers["X-CSRF-Token"] = tok
    r = mgr.post("/api/v1/mgr/visits/manual", json=_manual())
    assert r.status_code == 201, r.text
    d = r.json()
    v = d["visit"]
    vid = v["visit_id"]
    assert (v["status"], v["source"], v["entered_by"], v["manual_reason"]) == \
        ("MANUAL", "manual", "mgr", "rep forgot the tablet in the car")
    assert (v["lot_arrive_ms"], v["lot_depart_ms"], v["lot_minutes"], v["inside_seconds"], v["voided"],
            v["flags"], v["local_date"]) == (m(10), m(11, 30), 90.0, 0, False, [], DAY)
    assert [h["action"] for h in d["history"]] == ["manual_visit.create"]

    sc = mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}").json()
    alpha = next(s for s in sc["sites"] if s["site_id"] == "s_alpha")
    assert (alpha["manual_visit_count"], alpha["manual_hours"], alpha["visit_count"],
            alpha["confirmed_visit_count"], alpha["total_inside_hours"]) == (1, 1.5, 0, 0, 0.0)
    assert (sc["totals"]["manual_visit_count"], sc["totals"]["manual_hours"]) == (1, 1.5)
    day = mgr.get(f"/api/v1/mgr/reps/jimmy/day?date={DAY}").json()
    assert (day["totals"]["manual"], day["totals"]["manual_minutes"], day["totals"]["visits"]) == (1, 90.0, 0)
    assert _item(mgr, vid, status="MANUAL")["visit_id"] == vid

    # Never mixed with device data: no corrections, and device events cannot target it.
    assert mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                    json={"reason": "x", "status": "CONFIRMED"}).status_code == 422
    r = env.post([transition("INSIDE_EXIT", m(10, 30), vid, "s_alpha")])
    assert [x["reason"] for x in r.json()["rejected"]] == ["visit_id belongs to a manual visit"]

    # Edit with audit row
    r = mgr.patch(f"/api/v1/mgr/visits/{vid}/manual", json={"reason": "it ran until noon", "end_ms": m(12)})
    assert r.status_code == 200, r.text
    assert r.json()["visit"]["lot_minutes"] == 120.0
    assert [h["action"] for h in r.json()["history"]] == ["manual_visit.create", "manual_visit.edit"]
    assert r.json()["history"][1]["detail"]["changes"] == {"end_ms": {"old": m(11, 30), "new": m(12)}}
    assert mgr.patch(f"/api/v1/mgr/visits/{vid}/manual", json={"reason": "nothing"}).status_code == 422

    # Void with audit row; voided visits drop out of the scorecard and default lists
    r = mgr.post(f"/api/v1/mgr/visits/{vid}/void", json={"reason": "entered twice"})
    assert r.status_code == 200 and r.json()["visit"]["voided"] is True
    assert r.json()["history"][-1]["action"] == "manual_visit.void"
    alpha = next(s for s in mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}").json()["sites"]
                 if s["site_id"] == "s_alpha")
    assert (alpha["manual_visit_count"], alpha["manual_hours"]) == (0, 0.0)
    assert _item(mgr, vid) is None
    assert _item(mgr, vid, include_voided="true")["voided"] is True
    assert mgr.patch(f"/api/v1/mgr/visits/{vid}/manual", json={"reason": "x", "end_ms": m(13)}).status_code == 409
    assert mgr.post(f"/api/v1/mgr/visits/{vid}/void", json={"reason": "again"}).status_code == 409


def test_manual_visit_validation_and_admin_territory_override(env):
    mgr = env.login()
    post = lambda c, **o: c.post("/api/v1/mgr/visits/manual", json=_manual(**o))  # noqa: E731
    assert post(mgr, end_ms=m(10)).status_code == 422                          # end not after start
    assert post(mgr, start_ms=m(1), end_ms=m(17)).status_code == 422            # exactly 16 h: must be under
    assert post(mgr, start_ms=m(1), end_ms=m(17) - 1).status_code == 201
    assert post(mgr, start_ms=m(19), end_ms=m(21)).status_code == 422           # ends in the future (now 20:00)
    assert post(mgr, site_id="s_far").status_code == 422                       # craig's site
    assert post(mgr, site_id="s_far", override_territory=True).status_code == 403  # managers cannot override
    assert post(mgr, reason="  ").status_code == 422
    assert post(mgr, rep_id="nobody").status_code == 422
    admin = env.login("admin", ADMIN_PW)
    r = post(admin, site_id="s_far", override_territory=True)
    assert r.status_code == 201, r.text
    assert r.json()["history"][0]["detail"]["override_territory"] is True
    # Allowed for an untracked rep too (managers' own visits).
    assert mgr.post("/api/v1/mgr/reps", json={"rep_id": "boss", "name": "Boss", "tracked": False}).status_code == 201
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "boss"}).status_code == 200
    assert post(mgr, rep_id="boss", site_id="s_beta").status_code == 201
    # Device visits cannot be edited or voided through the manual endpoints.
    dvid = str(uuid.uuid4())
    env.post_ok(full_visit(dvid, "s_alpha", m(9), m(9, 1), m(9, 20), m(9, 25), "CONFIRMED", 0.9))
    assert mgr.post(f"/api/v1/mgr/visits/{dvid}/void", json={"reason": "x"}).status_code == 409
    assert mgr.patch(f"/api/v1/mgr/visits/{dvid}/manual", json={"reason": "x", "end_ms": m(10)}).status_code == 409


# ================================================================ 5. purge

def _seed_tracking(env):
    vid = str(uuid.uuid4())
    events = full_visit(vid, "s_alpha", m(9), m(9, 1), m(9, 31), m(9, 35), "CONFIRMED", 0.9)
    events += [heartbeat(m(9, 40)),
               ev("TRACK_SAMPLE", m(9, 10), vid, "s_alpha", {"lat": 33.5, "lon": -111.9, "accuracy_m": 6.0,
                                                              "speed_mps": 0.0, "score": 0.9, "state": "INSIDE"}),
               _wifi(vid, "s_alpha", [AP], source="TABLET_IN_USE")]
    env.post_ok(events)
    return vid, len(events)


def test_purge_rep_tracking(env):
    vid, n_events = _seed_tracking(env)
    mgr = env.login()
    manual = mgr.post("/api/v1/mgr/visits/manual", json=_manual()).json()["visit"]["visit_id"]
    assert mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                    json={"reason": "check", "status": "UNVERIFIED"}).status_code == 201
    env.new_code("jimmy")
    assert _ids(_sites(env, env.token)) == ["s_alpha", "s_beta"]
    assert _sites(env, env.token)["sites"][0]["wifi"] == [AP]

    url = "/api/v1/mgr/reps/jimmy/purge-tracking"
    assert mgr.post(url, json={"confirm_rep_id": "jimmy"}).status_code == 403  # admin only
    admin = env.login("admin", "admin-password-123")
    assert admin.post(url, json={"confirm_rep_id": "craig"}).status_code == 422
    assert admin.post("/api/v1/mgr/reps/nobody/purge-tracking", json={"confirm_rep_id": "nobody"}).status_code == 404
    r = admin.post(url, json={"confirm_rep_id": "jimmy"})
    assert r.status_code == 200, r.text
    c = r.json()["counts"]
    assert (c["visits"], c["visit_corrections"], c["events"], c["track_samples"], c["heartbeats"],
            c["wifi_proposals"], c["wifi_bssids_unlearned"], c["devices"], c["enroll_codes"],
            c["manual_visits_kept"]) == (1, 1, n_events, 1, 1, 1, 1, 1, 2, 1)

    assert env.post([heartbeat(m(11))]).status_code == 401  # device gone
    with env.db() as db:
        assert db.scalar(select(func.count()).select_from(Event).where(Event.rep_id == "jimmy")) == 0
        assert [v.visit_id for v in db.scalars(select(Visit).where(Visit.rep_id == "jimmy"))] == [manual]
        assert db.scalar(select(func.count()).select_from(WifiProposal)) == 0
        assert db.get(Rep, "jimmy") is not None
        row = db.scalars(select(AuditLog).where(AuditLog.action == "rep.purge_tracking")).one()
        assert row.username == "admin" and row.target == "rep:jimmy" and row.detail["counts"]["visits"] == 1
    site = admin.get("/api/v1/mgr/sites/s_alpha").json()
    assert site["site"]["wifi"] == [] and site["wifi_sources"] == []  # learned only from purged data


def test_cli_purge_tracking(env, monkeypatch, capsys):
    _seed_tracking(env)
    settings = env.settings
    monkeypatch.setattr(cli.Settings, "from_env", classmethod(lambda cls: settings))
    assert cli.main(["purge-tracking", "jimmy"]) == 2
    assert "--yes" in capsys.readouterr().err
    assert cli.main(["purge-tracking", "nobody", "--yes"]) == 2
    assert cli.main(["purge-tracking", "jimmy", "--yes"]) == 0
    out = capsys.readouterr().out
    assert "purged tracking data for jimmy" in out and "devices=1" in out and "visits=1" in out
    with env.db() as db:
        assert db.scalars(select(AuditLog).where(AuditLog.action == "rep.purge_tracking")).one().username == "cli"


# ================================================================ 6. Wi-Fi TABLET_IN_USE

def test_tablet_in_use_promotes_on_first_proposal(env):
    v0 = _sites(env, env.token)["version"]
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [AP.upper()], source="TABLET_IN_USE")])
    body = _sites(env, env.token)
    assert next(s for s in body["sites"] if s["site_id"] == "s_alpha")["wifi"] == [AP]
    assert body["version"] == v0 + 1
    mgr = env.login()
    assert mgr.get("/api/v1/mgr/sites/s_alpha").json()["wifi_sources"] == \
        [{"bssid": AP, "source": "TABLET_IN_USE", "learned_at_ms": env.clock()}]
    with env.db() as db:
        assert db.scalars(select(WifiProposal.source)).all() == ["TABLET_IN_USE"]


def test_default_source_still_needs_two_visits_and_is_recorded(env):
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [AP])])
    assert _sites(env, env.token)["sites"][0]["wifi"] == []
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [AP], source="CONFIRMED_VISIT")])
    assert _sites(env, env.token)["sites"][0]["wifi"] == [AP]
    srcs = env.login().get("/api/v1/mgr/sites/s_alpha").json()["wifi_sources"]
    assert [(s["bssid"], s["source"]) for s in srcs] == [(AP, "CONFIRMED_VISIT")]


def test_tablet_in_use_obeys_every_other_rule(env):
    add_site(env, "s_far_jimmy", 33.6000, -111.9000)
    local = "02:11:22:33:44:55"
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [local], source="TABLET_IN_USE")])
    assert _sites(env, env.token)["sites"][0]["wifi"] == []  # locally administered: ignored
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [AP], source="TABLET_IN_USE")])
    assert next(s for s in _sites(env, env.token)["sites"] if s["site_id"] == "s_alpha")["wifi"] == [AP]
    env.post_ok([_wifi(str(uuid.uuid4()), "s_far_jimmy", [AP], source="TABLET_IN_USE")])  # 11 km away
    sites = _sites(env, env.token)["sites"]
    assert all(AP not in s["wifi"] for s in sites)  # blacklisted everywhere, not promoted at the far site
    assert env.login().get("/api/v1/mgr/sites/s_alpha").json()["wifi_sources"] == []
    too_many = [f"a4:2b:b0:00:00:{i:02x}" for i in range(51)]
    bad_src = _wifi(str(uuid.uuid4()), "s_alpha", [AP], source="WHATEVER")
    r = env.post([_wifi(str(uuid.uuid4()), "s_alpha", too_many, source="TABLET_IN_USE"), bad_src]).json()
    assert r["accepted"] == 0 and len(r["rejected"]) == 2
    assert "at most 50" in r["rejected"][0]["reason"] and "payload.source" in r["rejected"][1]["reason"]


def test_imported_bssid_is_reported_as_imported(env):
    add_site(env, "s_imp", 33.55, -111.9, wifi=["00:11:22:33:44:55"])
    assert env.login().get("/api/v1/mgr/sites/s_imp").json()["wifi_sources"] == \
        [{"bssid": "00:11:22:33:44:55", "source": "IMPORTED", "learned_at_ms": None}]
