"""Batch 6 (review r3 + document audit): reassignment keeps visits, purge vs pre-batch-4 Wi-Fi and blacklist,
unique per-rep versions, engine keys, hotspot seeding, sweep/LONG_VISIT time credit, lows, test gaps,
tablet_use signal, midnight work windows, lot radius range."""
from __future__ import annotations

import uuid

import pytest
from sqlalchemy import delete, func, select

from app.db import init_db
from app.models import Device, Event, SiteWifiSource, Visit, WifiBlacklist, WifiRepBlacklist
from app.services import ingest
from app.services import sites as sites_module
from app.services.purge import purge_rep_tracking
from app.services.sites import import_sites

from .conftest import (ADMIN_PW, DAY, add_site, closed, ev, full_visit, heartbeat, local_ms, transition)

HOUR_MS = 3_600_000
DAY_MS = 24 * HOUR_MS
NEXT_DAY = "2026-11-19"


def m(hh, mm=0, ss=0, day=DAY):
    return local_ms(day, hh, mm, ss)


def _sites(env, token, since=None):
    q = f"?since={since}" if since is not None else ""
    r = env.client().get(f"/api/v1/sites{q}", headers={"Authorization": f"Bearer {token}"})
    assert r.status_code == 200, r.text
    return r.json()


def _ids(body):
    return sorted(s["site_id"] for s in body["sites"])


def _wifi(vid, site, bssids, source=None, t=None):
    p = {"bssids": bssids}
    if source is not None:
        p["source"] = source
    return ev("WIFI_PROPOSAL", t or m(10), vid, site, p)


def _site_wifi(env, site_id):
    with env.db() as db:
        return list(db.get(sites_module.Site, site_id).wifi or [])


def _item(mgr, vid, day=DAY):
    r = mgr.get(f"/api/v1/mgr/visits?date_from={day}&date_to={day}")
    assert r.status_code == 200, r.text
    return next(x for x in r.json()["items"] if x["visit_id"] == vid)


def _purge(env, rep="jimmy", **extra):
    admin = env.login("admin", ADMIN_PW)
    r = admin.post(f"/api/v1/mgr/reps/{rep}/purge-tracking", json={"confirm_rep_id": rep, **extra})
    assert r.status_code == 200, r.text
    return r.json()["counts"]


# ================================================================ 1. H-1 reassignment keeps visits

def test_reassign_mid_visit_then_finish_the_visit(env):
    vid = str(uuid.uuid4())
    env.clock.ms = m(19, 55)
    env.post_ok([transition("LOT_ARRIVE", m(19, 50), vid, "s_beta"),
                 transition("INSIDE_ENTER", m(19, 52), vid, "s_beta", score=0.9)])
    mgr = env.login()
    env.clock.ms = m(19, 56)
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "craig"}).status_code == 200
    env.clock.ms = m(20, 30)
    # Everything after the reassignment instant: accepted because the visit is already jimmy's at s_beta.
    env.post_ok([transition("INSIDE_EXIT", m(20, 10), vid, "s_beta", score=0.2),
                 transition("LOT_DEPART", m(20, 20), vid, "s_beta"),
                 closed(vid, "s_beta", m(19, 50), m(20, 20), [[m(19, 52), m(20, 10)]], "CONFIRMED", 0.9)])
    v = _item(env.login(), vid)
    assert (v["status"], v["rep_id"], v["site_id"], v["inside_seconds"]) == ("CONFIRMED", "jimmy", "s_beta", 18 * 60)
    # A new jimmy visit at s_beta after the reassignment is still refused.
    r = env.post([transition("LOT_ARRIVE", m(20, 25), str(uuid.uuid4()), "s_beta")])
    assert [x["reason"] for x in r.json()["rejected"]] == ["site outside this rep's territory"]
    d = mgr.get("/api/v1/mgr/sites/s_beta").json()
    assert d["reassignment"] == {"prev_rep_id": "jimmy", "reassigned_at_ms": m(19, 56)}


def test_fully_queued_visits_from_before_the_reassignment_arrive_afterwards(env):
    mgr = env.login()
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "craig"}).status_code == 200  # at 20:00
    env.clock.ms = m(21)
    early = str(uuid.uuid4())   # wholly before the move
    span = str(uuid.uuid4())    # began before the move, closed after it
    env.post_ok(full_visit(early, "s_beta", m(11), m(11, 2), m(11, 30), m(11, 35), "CONFIRMED", 0.9)
                + [transition("LOT_ARRIVE", m(19, 40), span, "s_beta"),
                   transition("LOT_DEPART", m(20, 20), span, "s_beta"),
                   closed(span, "s_beta", m(19, 40), m(20, 20), [], "LOT_ONLY", None)])
    with env.db() as db:
        got = {v.visit_id: (v.status, v.rep_id) for v in db.scalars(select(Visit))}
    assert got == {early: ("CONFIRMED", "jimmy"), span: ("LOT_ONLY", "jimmy")}
    # The new owner's tablet cannot touch jimmy's visit.
    craig = env.enroll("craig")
    r = env.post([transition("INSIDE_ENTER", m(19, 45), span, "s_beta")], token=craig["token"])
    assert [x["reason"] for x in r.json()["rejected"]] == ["visit_id belongs to another rep"]


# ================================================================ 2. M-1 purge vs pre-batch-4 Wi-Fi

AP = "a4:2b:b0:11:22:33"


def _learn_confirmed(env, site, bssid):
    env.post_ok([_wifi(str(uuid.uuid4()), site, [bssid]), _wifi(str(uuid.uuid4()), site, [bssid])])
    assert bssid in _site_wifi(env, site)


def _forget_learning_records(env):
    """Simulate Wi-Fi learned before site_wifi_source existed (batch 4)."""
    with env.db() as db:
        db.execute(delete(SiteWifiSource))
        db.commit()


def test_backfill_records_pre_batch4_learning(env):
    _learn_confirmed(env, "s_alpha", AP)
    _forget_learning_records(env)
    mgr = env.login()
    assert mgr.get("/api/v1/mgr/sites/s_alpha").json()["wifi_sources"][0]["source"] == "IMPORTED"
    init_db(env.app.state.engine)  # startup backfill (idempotent)
    init_db(env.app.state.engine)
    assert mgr.get("/api/v1/mgr/sites/s_alpha").json()["wifi_sources"] == \
        [{"bssid": AP, "source": "CONFIRMED_VISIT", "learned_at_ms": m(10)}]


def test_purge_unlearns_wifi_without_a_learning_record_but_keeps_imported(env):
    imported = "00:11:22:33:44:55"
    add_site(env, "s_imp", 33.5003, -111.9000, wifi=[imported])
    _learn_confirmed(env, "s_alpha", AP)
    env.post_ok([_wifi(str(uuid.uuid4()), "s_imp", [imported])])  # rep also saw the imported AP once
    _forget_learning_records(env)
    with env.db() as db:  # the import's own record must survive the simulation
        db.add(SiteWifiSource(site_id="s_imp", bssid=imported, source="IMPORTED", learned_at_ms=1))
        db.commit()
    c = _purge(env)
    assert c["wifi_bssids_unlearned"] == 1
    assert _site_wifi(env, "s_alpha") == [] and _site_wifi(env, "s_imp") == [imported]


def _blacklist_setup(env):
    add_site(env, "s_far_jimmy", 33.6000, -111.9000)
    add_site(env, "s_far2_craig", 33.7000, -111.9000, rep_id="craig")
    craig = env.enroll("craig")
    bx, bz = "a4:2b:b0:00:00:0b", "a4:2b:b0:00:00:0c"
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [bx]), _wifi(str(uuid.uuid4()), "s_far_jimmy", [bx])])
    env.post_ok([_wifi(str(uuid.uuid4()), "s_far", [bz]), _wifi(str(uuid.uuid4()), "s_far2_craig", [bz])],
                token=craig["token"])
    with env.db() as db:
        assert db.get(WifiBlacklist, bx) is not None and db.get(WifiBlacklist, bz) is not None
    return bx, bz


def test_purge_can_clear_blacklist_caused_only_by_the_purged_rep(env):
    bx, bz = _blacklist_setup(env)
    c = _purge(env, clear_blacklist_from_rep=True)
    assert c["blacklist_cleared"] == 1
    with env.db() as db:
        assert db.get(WifiBlacklist, bx) is None       # only jimmy's data justified it
        assert db.get(WifiBlacklist, bz) is not None   # craig's data still does


def test_purge_keeps_blacklist_by_default(env):
    bx, _ = _blacklist_setup(env)
    assert _purge(env)["blacklist_cleared"] == 0
    with env.db() as db:
        assert db.get(WifiBlacklist, bx) is not None


# ================================================================ 3. M-2 unique per-rep versions

def test_every_rep_version_is_unique_and_reenrolment_never_collides(env):
    craig = env.enroll("craig")
    mgr = env.login()
    assert mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}).status_code == 201
    maria = env.enroll("maria")
    vj, vc, vm = (_sites(env, t)["version"] for t in (env.token, craig["token"], maria["token"]))
    assert len({vj, vc, vm}) == 3
    # A tablet re-enrolled from jimmy to craig still sends jimmy's cached version: it must get craig's list.
    body = _sites(env, craig["token"], since=vj)
    assert body["version"] == vc and _ids(body) == ["s_far"]
    # A change touching two territories gives each a distinct fresh number.
    rvs = mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "maria"}).json()["rep_sites_versions"]
    assert set(rvs) == {"jimmy", "maria"} and rvs["jimmy"] != rvs["maria"] and min(rvs.values()) > max(vj, vc, vm)


def test_concurrent_first_sites_read_does_not_500(env, monkeypatch):
    first = _sites(env, env.token)["version"]
    real = sites_module._read_rep_version
    calls = {"n": 0}

    def racy(db, rep_id):  # first read misses the row a concurrent request just created
        calls["n"] += 1
        return None if calls["n"] == 1 else real(db, rep_id)

    monkeypatch.setattr(sites_module, "_read_rep_version", racy)
    assert _sites(env, env.token)["version"] == first


# ================================================================ 5. M-4 hotspot seeding

def test_tablet_in_use_seed_seen_at_another_site_is_the_reps_hotspot(env):
    # Batch 8 (review r4 M-C): the other site must be > 150 m away (one adjacent unit is not enough), so this
    # uses a jimmy site ~200 m away (still under the 300 m global rule).
    add_site(env, "s_200", 33.5018, -111.9000)
    hb = "a4:2b:b0:aa:bb:01"
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [hb], source="TABLET_IN_USE")])
    assert _site_wifi(env, "s_alpha") == [hb]  # first proposal anywhere: promoted at once (unchanged policy)
    env.post_ok([_wifi(str(uuid.uuid4()), "s_200", [hb], source="TABLET_IN_USE")])  # ~200 m away
    assert _site_wifi(env, "s_alpha") == [] and _site_wifi(env, "s_200") == []
    with env.db() as db:
        assert db.get(WifiRepBlacklist, ("jimmy", hb)) is not None
        assert db.get(WifiBlacklist, hb) is None  # not a global blacklist
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [hb], source="TABLET_IN_USE")])
    assert _site_wifi(env, "s_alpha") == []
    # Another rep's store nearby still learns it (rep-scoped block only).
    add_site(env, "s_craig_near", 33.5005, -111.9000, rep_id="craig")
    craig = env.enroll("craig")
    env.post_ok([_wifi(str(uuid.uuid4()), "s_craig_near", [hb], source="TABLET_IN_USE")], token=craig["token"])
    assert _site_wifi(env, "s_craig_near") == [hb]


def test_hotspot_detected_in_reverse_order_too(env):
    add_site(env, "s_200", 33.5018, -111.9000)  # > 150 m (batch 8)
    hb2 = "a4:2b:b0:aa:bb:02"
    env.post_ok([_wifi(str(uuid.uuid4()), "s_200", [hb2])])  # ordinary proposal elsewhere first
    env.post_ok([_wifi(str(uuid.uuid4()), "s_alpha", [hb2], source="TABLET_IN_USE")])
    assert _site_wifi(env, "s_alpha") == []
    with env.db() as db:
        assert db.get(WifiRepBlacklist, ("jimmy", hb2)) is not None


# ================================================================ 6. M-5 time credit

def test_sweep_closes_inside_at_last_inside_sample_not_a_later_car_sample(env):
    vid = str(uuid.uuid4())

    def sample(t, state):
        return ev("TRACK_SAMPLE", t, vid, "s_alpha", {"lat": 33.5, "lon": -111.9, "accuracy_m": 8.0,
                                                       "speed_mps": 0.1, "score": 0.5, "state": state})
    env.post_ok([transition("LOT_ARRIVE", m(10), vid, "s_alpha"),
                 transition("INSIDE_ENTER", m(10, 2), vid, "s_alpha", score=0.8),
                 sample(m(10, 20), "INSIDE"), sample(m(10, 40), "ON_LOT")])
    env.clock.ms = m(20) + 2 * DAY_MS
    v = _item(env.login(), vid)
    assert (v["status"], v["auto_closed"]) == ("TRACKING_GAP", True)
    assert v["inside_intervals"] == [[m(10, 2), m(10, 20)]] and v["inside_seconds"] == 18 * 60
    assert v["lot_depart_ms"] == m(10, 40)  # the lot stay may run to the last sample of any kind


def test_long_visit_inside_time_held_until_corrected(env):
    vid = str(uuid.uuid4())
    arrive, enter = m(18, 55), m(19, 0)
    env.clock.ms = m(20) + 2 * DAY_MS
    env.post_ok([closed(vid, "s_alpha", arrive, arrive + 37 * HOUR_MS, [[enter, enter + HOUR_MS]], "CONFIRMED", 0.9)])
    mgr = env.login()
    url = f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}"
    alpha = next(s for s in mgr.get(url).json()["sites"] if s["site_id"] == "s_alpha")
    assert (alpha["visit_count"], alpha["held_long_visit_count"], alpha["held_long_visit_hours"],
            alpha["total_inside_hours"], alpha["avg_inside_minutes"]) == (1, 1, 1.0, 0.0, None)
    flags = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=LONG_VISIT").json()["items"]
    assert [(f["visit_id"], f["severity"]) for f in flags] == [(vid, "medium")]
    r = mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                 json={"reason": "rep confirms 30 min inside", "inside_intervals": [[enter, enter + 1_800_000]]})
    assert r.status_code == 201, r.text
    sc = mgr.get(url).json()
    alpha = next(s for s in sc["sites"] if s["site_id"] == "s_alpha")
    assert (alpha["held_long_visit_count"], alpha["held_long_visit_hours"], alpha["total_inside_hours"],
            alpha["avg_inside_minutes"]) == (0, 0.0, 0.5, 30.0)
    assert sc["totals"]["held_long_visit_hours"] == 0.0
    assert not mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=LONG_VISIT").json()["items"]


# ================================================================ 7. lows

def test_health_event_cannot_claim_or_keep_open_a_visit(env):
    craig = env.enroll("craig")
    v = str(uuid.uuid4())
    r = env.post([ev("HEALTH", m(9), v, None, {"kind": "BOOT", "detail": None})], token=craig["token"])
    assert r.json()["accepted"] == 1
    env.post_ok([transition("LOT_ARRIVE", m(9, 5), v, "s_alpha")])
    with env.db() as db:
        assert db.get(Visit, v).rep_id == "jimmy"  # owner comes from visit events only

    w = str(uuid.uuid4())
    env.post_ok([transition("LOT_ARRIVE", m(10), w, "s_alpha")])  # received at 20:00
    env.clock.ms = m(20) + 23 * HOUR_MS
    env.post_ok([ev("HEALTH", env.clock() - 1000, w, None, {"kind": "SERVICE_RESTARTED", "detail": None})])
    env.clock.ms = m(20) + 25 * HOUR_MS
    assert _item(env.login(), w)["status"] == "TRACKING_GAP"  # the HEALTH receipt did not keep it alive


def _manual(**over):
    body = {"rep_id": "jimmy", "site_id": "s_alpha", "start_ms": m(10), "end_ms": m(11, 30), "tz_offset_min": -420,
            "reason": "rep forgot the tablet"}
    body.update(over)
    return body


def test_manual_edit_rechecks_territory_only_when_the_site_changes(env):
    admin, mgr = env.login("admin", ADMIN_PW), env.login()
    r = admin.post("/api/v1/mgr/visits/manual", json=_manual(site_id="s_far", override_territory=True))
    assert r.status_code == 201, r.text
    vid = r.json()["visit"]["visit_id"]
    url = f"/api/v1/mgr/visits/{vid}/manual"
    assert mgr.patch(url, json={"reason": "ran longer", "end_ms": m(11, 45)}).status_code == 200
    assert mgr.patch(url, json={"reason": "was at beta", "site_id": "s_beta"}).status_code == 200
    assert mgr.patch(url, json={"reason": "back to far", "site_id": "s_far"}).status_code == 422


def test_purge_wins_over_a_batch_already_in_flight(env):
    with env.db() as db1:
        dev = db1.get(Device, env.device_id)  # authenticated before the purge committed
        db1.commit()  # as current_device does after authenticating
        with env.db() as db2:
            purge_rep_tracking(db2, "jimmy", "admin", env.clock())
            db2.commit()
        with pytest.raises(ingest.BatchError) as e:
            ingest.ingest_batch(db1, dev, {"batch_id": "b", "sent_at_ms": 1, "events": [heartbeat(m(9))]},
                                env.clock(), env.settings)
        assert e.value.status == 401
        db1.rollback()
    with env.db() as db:
        assert db.scalar(select(func.count()).select_from(Event)) == 0


# ================================================================ 8. test gaps

def test_purge_leaves_another_reps_data_intact(env):
    craig = env.enroll("craig")
    cw = "a4:2b:b0:cc:00:01"
    cv = str(uuid.uuid4())
    craig_events = (full_visit(cv, "s_far", m(9), m(9, 1), m(9, 31), m(9, 35), "CONFIRMED", 0.9)
                    + [heartbeat(m(9, 40)), _wifi(cv, "s_far", [cw], source="TABLET_IN_USE")])
    env.post_ok(craig_events, token=craig["token"])
    jv = str(uuid.uuid4())
    env.post_ok(full_visit(jv, "s_alpha", m(10), m(10, 1), m(10, 31), m(10, 35), "CONFIRMED", 0.9)
                + [_wifi(jv, "s_alpha", [AP], source="TABLET_IN_USE")])
    _purge(env)
    with env.db() as db:
        assert db.scalar(select(func.count()).select_from(Event).where(Event.rep_id == "craig")) == len(craig_events)
        assert db.get(Visit, cv).status == "CONFIRMED" and db.get(Visit, jv) is None
    assert _site_wifi(env, "s_far") == [cw] and _site_wifi(env, "s_alpha") == []
    assert _ids(_sites(env, craig["token"])) == ["s_far"]  # craig's tablet still works


def test_cross_rep_blacklist(env):
    """Restored: the same BSSID reported by two reps' tablets at sites > 300 m apart is blacklisted everywhere."""
    craig = env.enroll("craig")
    _learn_confirmed(env, "s_alpha", AP)
    env.post_ok([_wifi(str(uuid.uuid4()), "s_far", [AP])], token=craig["token"])  # ~11 km away
    with env.db() as db:
        assert db.get(WifiBlacklist, AP) is not None
    assert _site_wifi(env, "s_alpha") == [] and _site_wifi(env, "s_far") == []


def test_start_refused_and_key_lost_accepted_and_flagged_in_work_hours(env):
    events = [ev("HEALTH", m(10), payload={"kind": "START_REFUSED", "detail": "foreground service not allowed"}),
              ev("HEALTH", m(11), payload={"kind": "KEY_LOST", "detail": None}),
              ev("HEALTH", m(6, 30), payload={"kind": "START_REFUSED", "detail": None}),   # before the window
              ev("HEALTH", m(19, 30), payload={"kind": "KEY_LOST", "detail": None})]       # after the window
    assert env.post_ok(events)["accepted"] == 4
    items = env.login().get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&type=TRACKING_UNAVAILABLE").json()
    got = {f["detail"]: (f["count"], f["start_ms"], f["severity"]) for f in items["items"]
           if "START_REFUSED" in f["detail"] or "KEY_LOST" in f["detail"]}
    assert got == {"Android refused to start tracking (START_REFUSED)": (1, m(10), "high"),
                   "device key lost; the tablet must be re-enrolled (KEY_LOST)": (1, m(11), "high")}


# ================================================================ audit defects

def test_visit_closed_with_tablet_use_signal_is_accepted(env):
    vid = str(uuid.uuid4())
    c = closed(vid, "s_alpha", m(10), m(10, 30), [[m(10, 2), m(10, 28)]], "CONFIRMED", 0.8,
               signals=("geo", "tablet_use"))
    env.post_ok([c])
    with env.db() as db:
        v = db.get(Visit, vid)
        assert (v.status, v.signals_used) == ("CONFIRMED", ["geo", "tablet_use"])
    bad = closed(str(uuid.uuid4()), "s_alpha", m(11), m(11, 30), [], "LOT_ONLY", None, signals=("geo", "magic"))
    assert [x["reason"] for x in env.post([bad]).json()["rejected"]] == ["payload.signals_used invalid"]


def test_work_window_across_midnight(env):
    mgr = env.login()
    r = mgr.put("/api/v1/mgr/config", json={"work_start": "07:00", "work_end": "01:00"})
    assert r.status_code == 200 and (r.json()["work_start"], r.json()["work_end"]) == ("07:00", "01:00")
    assert mgr.put("/api/v1/mgr/config", json={"work_end": "07:00"}).status_code == 422  # empty window
    # Heartbeats every 20 min from 07:00 to 00:40 the next morning; the 00:20 one reports location off.
    hbs = [heartbeat(m(7) + i * 20 * 60_000, location_enabled=(i != 52)) for i in range(54)]
    env.clock.ms = m(2, 0, day=NEXT_DAY)
    env.post_ok(hbs)
    mgr = env.login()
    items = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={NEXT_DAY}&type=TRACKING_UNAVAILABLE").json()
    # No false gap after midnight (the window runs to 01:00), and the after-midnight location-off report
    # belongs to the window that started on DAY.
    assert [(f["date"], f["detail"], f["start_ms"]) for f in items["items"]] == \
        [(DAY, "device reported location off", m(0, 20, day=NEXT_DAY))]
    day = mgr.get(f"/api/v1/mgr/reps/jimmy/day?date={DAY}").json()
    assert day["work_window"] == {"start_ms": m(7), "end_ms": m(1, 0, day=NEXT_DAY)}
    env.clock.ms = m(0, 50, day=NEXT_DAY)  # inside the window that started yesterday
    j = next(x for x in mgr.get("/api/v1/mgr/today").json()["reps"] if x["rep_id"] == "jimmy")
    assert j["device_health"]["in_work_hours"] is True and j["device_health"]["tracking_state"] == "OK"
    env.clock.ms = m(1, 30, day=NEXT_DAY)
    j = next(x for x in mgr.get("/api/v1/mgr/today").json()["reps"] if x["rep_id"] == "jimmy")
    assert j["device_health"]["in_work_hours"] is False
    assert j["device_health"]["tracking_state"] == "OUTSIDE_WORK_HOURS"


def test_lot_radius_range_matches_the_engine(env):
    mgr = env.login()
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"lot_radius_m": 400}).status_code == 200
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"lot_radius_m": 401}).status_code == 422
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"lot_radius_m": 19}).status_code == 422
    with env.db() as db:
        bad = import_sites(db, [{"site_id": "s_big", "name": "Big", "lat": 33.4, "lon": -111.9, "lot_radius_m": 401}],
                           env.clock())
        ok = import_sites(db, [{"site_id": "s_ok", "name": "Ok", "lat": 33.4, "lon": -111.9, "lot_radius_m": 400}],
                          env.clock())
        db.commit()
    assert bad["inserted"] == 0 and "lot_radius_m" in bad["errors"][0]
    assert ok["inserted"] == 1
