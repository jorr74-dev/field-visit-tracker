"""Batch 8 (review r4): purge keeps imported Wi-Fi on a pre-batch-6 database, narrower and visible rep-hotspot
rule with admin unblock, inside evidence at detected_at, LONG_VISIT release rule, owner history with a 7-day
grace, blacklist clearing never overrides another rep's evidence, Devices health during an open visit, and the
new optional HEARTBEAT fields."""
from __future__ import annotations

import uuid

from sqlalchemy import delete, select

from app.db import init_db
from app.models import AuditLog, SiteWifiSource, Site, WifiBlacklist, WifiRepBlacklist
from app.services.sites import import_sites

from .conftest import ADMIN_PW, DAY, add_site, closed, ev, heartbeat, local_ms, transition

HOUR_MS = 3_600_000
DAY_MS = 24 * HOUR_MS
AP = "a4:2b:b0:11:22:33"


def m(hh, mm=0, ss=0, day=DAY):
    return local_ms(day, hh, mm, ss)


def _wifi(site, bssids, source=None):
    p = {"bssids": bssids}
    if source is not None:
        p["source"] = source
    return ev("WIFI_PROPOSAL", m(10), str(uuid.uuid4()), site, p)


def _site_wifi(env, site_id):
    with env.db() as db:
        return list(db.get(Site, site_id).wifi or [])


def _sources(mgr, site_id):
    return {s["bssid"]: s["source"] for s in mgr.get(f"/api/v1/mgr/sites/{site_id}").json()["wifi_sources"]}


def _purge(env, **extra):
    admin = env.login("admin", ADMIN_PW)
    r = admin.post("/api/v1/mgr/reps/jimmy/purge-tracking", json={"confirm_rep_id": "jimmy", **extra})
    assert r.status_code == 200, r.text
    return r.json()["counts"]


def _item(mgr, vid, day=DAY):
    r = mgr.get(f"/api/v1/mgr/visits?date_from={day}&date_to={day}")
    assert r.status_code == 200, r.text
    return next(x for x in r.json()["items"] if x["visit_id"] == vid)


# ================================================================ 1. M-B purge vs imported Wi-Fi

def test_purge_keeps_imported_wifi_on_a_pre_batch6_database(env):
    imp1 = "00:11:22:33:44:01"  # imported at a jimmy site; jimmy reported it once (not enough to learn it)
    imp2 = "00:11:22:33:44:02"  # imported at a site later moved to craig; jimmy reported it on 2 visits
    add_site(env, "s_imp", 33.5003, -111.9000, wifi=[imp1])
    add_site(env, "s_moved", 33.5006, -111.9000, wifi=[imp2])
    env.post_ok([_wifi("s_imp", [imp1]), _wifi("s_moved", [imp2]), _wifi("s_moved", [imp2]),
                 _wifi("s_alpha", [AP]), _wifi("s_alpha", [AP])])
    mgr = env.login()
    assert mgr.patch("/api/v1/mgr/sites/s_moved", json={"rep_id": "craig"}).status_code == 200
    # A database from before batch 6: imports never wrote records, so there are none at all (nothing hand-made).
    with env.db() as db:
        db.execute(delete(SiteWifiSource))
        db.commit()
    init_db(env.app.state.engine)  # startup backfill
    assert _sources(mgr, "s_imp") == {imp1: "IMPORTED"}             # unjustified -> must have been imported
    assert _sources(mgr, "s_moved") == {imp2: "CONFIRMED_VISIT"}    # justified: cannot be told apart yet
    assert _sources(mgr, "s_alpha") == {AP: "CONFIRMED_VISIT"}
    # The next pipeline import lists imp2 for its store: the import is authoritative.
    with env.db() as db:
        import_sites(db, [{"site_id": "s_moved", "name": "Site s_moved", "address": "x", "tier": "C",
                           "rep_id": "craig", "lat": 33.5006, "lon": -111.9000, "lot_radius_m": 120,
                           "inside_radius_m": 25, "active": True, "wifi": [imp2]}], env.clock())
        db.commit()
    assert _sources(mgr, "s_moved") == {imp2: "IMPORTED"}
    c = _purge(env)
    assert c["wifi_bssids_unlearned"] == 1                              # only the learned-only AP
    assert _site_wifi(env, "s_imp") == [imp1]                           # purged rep's own site
    assert _site_wifi(env, "s_moved") == [imp2]                         # another rep's site
    assert _site_wifi(env, "s_alpha") == []


# ================================================================ 2. M-C rep hotspot: narrower, visible, undoable

def test_adjacent_unit_does_not_make_a_hotspot(env):
    add_site(env, "s_adj", 33.5003, -111.9000)  # ~33 m: the next unit in the same strip
    hb = "a4:2b:b0:aa:bb:10"
    env.post_ok([_wifi("s_alpha", [hb], source="TABLET_IN_USE")])
    env.post_ok([_wifi("s_adj", [hb])])  # the store's AP heard strongly next door
    env.post_ok([_wifi("s_adj", [hb], source="TABLET_IN_USE")])
    assert _site_wifi(env, "s_alpha") == [hb]
    with env.db() as db:
        assert db.get(WifiRepBlacklist, ("jimmy", hb)) is None


def test_close_other_sites_make_a_hotspot_only_from_three(env):
    """Batch 11 (review r5 L-3) moved the threshold: with every other site within 150 m it takes 3 other sites
    (batch 8 blocked at 2)."""
    add_site(env, "s_adj", 33.5003, -111.9000)    # ~33 m from alpha
    add_site(env, "s_adj2", 33.5007, -111.9000)   # ~78 m from alpha, ~33 m from beta
    hb = "a4:2b:b0:aa:bb:11"
    env.post_ok([_wifi("s_alpha", [hb], source="TABLET_IN_USE")])
    env.post_ok([_wifi("s_adj", [hb])])           # 1 other site, 33 m: not enough
    env.post_ok([_wifi("s_beta", [hb])])          # 2 other sites (alpha, s_adj), all close: not enough
    assert _site_wifi(env, "s_alpha") == [hb]
    with env.db() as db:
        assert db.get(WifiRepBlacklist, ("jimmy", hb)) is None
    env.post_ok([_wifi("s_adj2", [hb])])          # 3 other sites (alpha, s_adj, beta): the rep's hotspot
    assert _site_wifi(env, "s_alpha") == []
    with env.db() as db:
        assert db.get(WifiRepBlacklist, ("jimmy", hb)) is not None


def test_rep_blocks_are_listed_and_an_admin_can_unblock(env):
    add_site(env, "s_200", 33.5018, -111.9000)  # ~200 m
    hb = "a4:2b:b0:aa:bb:12"
    env.post_ok([_wifi("s_alpha", [hb], source="TABLET_IN_USE"), _wifi("s_200", [hb], source="TABLET_IN_USE")])
    mgr = env.login()
    blocks = mgr.get("/api/v1/mgr/sites/s_alpha").json()["wifi_rep_blocks"]
    assert [(b["rep_id"], b["bssid"]) for b in blocks] == [("jimmy", hb)] and blocks[0]["reason"]
    assert mgr.get("/api/v1/mgr/sites/s_far").json()["wifi_rep_blocks"] == []  # craig's territory: none
    url = f"/api/v1/mgr/reps/jimmy/wifi-blocks/{hb}"
    assert mgr.delete(url).status_code == 403  # admin only
    admin = env.login("admin", ADMIN_PW)
    tok = admin.headers.pop("X-CSRF-Token")
    assert admin.delete(url).status_code == 403  # CSRF
    admin.headers["X-CSRF-Token"] = tok
    assert admin.delete("/api/v1/mgr/reps/jimmy/wifi-blocks/not-a-mac").status_code == 422
    r = admin.delete(f"/api/v1/mgr/reps/jimmy/wifi-blocks/{hb.upper()}")  # normalised like device input
    body = r.json()  # the three original keys are unchanged; `restored_site_ids` was added later
    assert r.status_code == 200 and {k: body[k] for k in ("rep_id", "bssid", "unblocked")} == \
        {"rep_id": "jimmy", "bssid": hb, "unblocked": True}
    assert admin.delete(url).status_code == 404
    assert mgr.get("/api/v1/mgr/sites/s_alpha").json()["wifi_rep_blocks"] == []
    with env.db() as db:
        row = db.scalars(select(AuditLog).where(AuditLog.action == "wifi.rep_unblock")).one()
        assert (row.username, row.target, row.detail) == ("admin", "rep:jimmy", {"bssid": hb})


# ================================================================ 3. engine keys: see test_device_api (35 keys now)

# ================================================================ 4. lows

def test_inside_evidence_uses_detected_at_of_inside_enter(env):
    vid = str(uuid.uuid4())
    enter = m(10, 1)
    env.post_ok([transition("LOT_ARRIVE", m(10), vid, "s_alpha"),
                 ev("TRANSITION", enter, vid, "s_alpha", {"kind": "INSIDE_ENTER", "detected_at_ms": enter + 45_000,
                                                          "score": 0.8, "candidates": []})])
    env.clock.ms = m(20) + 2 * DAY_MS
    mgr = env.login()
    v = _item(mgr, vid)
    assert (v["status"], v["auto_closed"], v["inside_intervals"], v["inside_seconds"]) == \
        ("TRACKING_GAP", True, [[enter, enter + 45_000]], 45)
    assert v["flags"] == []  # not AUTO_CLOSED_NO_ENTRY: the engine had observed 45 s inside
    alpha = next(s for s in mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}").json()["sites"]
                 if s["site_id"] == "s_alpha")
    assert (alpha["visit_count"], alpha["auto_closed_no_entry_count"]) == (1, 0)


def test_long_visit_hold_released_only_by_status_or_interval_correction(env):
    vid = str(uuid.uuid4())
    arrive, enter = m(18, 55), m(19, 0)
    env.clock.ms = m(20) + 2 * DAY_MS
    env.post_ok([closed(vid, "s_alpha", arrive, arrive + 37 * HOUR_MS, [[enter, enter + HOUR_MS]], "CONFIRMED", 0.9)])
    mgr = env.login()
    url = f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}"
    assert mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                    json={"reason": "it was the spa", "site_id": "s_beta"}).status_code == 201
    beta = next(s for s in mgr.get(url).json()["sites"] if s["site_id"] == "s_beta")
    assert (beta["held_long_visit_count"], beta["held_long_visit_hours"], beta["total_inside_hours"]) == (1, 1.0, 0.0)
    assert _item(mgr, vid)["flags"] == ["LONG_VISIT"]  # a site-only correction is no judgement on the time
    assert mgr.post(f"/api/v1/mgr/visits/{vid}/corrections",
                    json={"reason": "reviewed", "status": "UNVERIFIED"}).status_code == 201
    beta = next(s for s in mgr.get(url).json()["sites"] if s["site_id"] == "s_beta")
    assert (beta["held_long_visit_count"], beta["held_long_visit_hours"], beta["total_inside_hours"]) == (0, 0.0, 1.0)
    assert "LONG_VISIT" not in _item(mgr, vid)["flags"]


def test_owner_history_keeps_three_previous_owners(env):
    mgr = env.login()
    for rid in ("maria", "lee", "kim"):
        assert mgr.post("/api/v1/mgr/reps", json={"rep_id": rid, "name": rid.title()}).status_code == 201
    t1 = env.clock()
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "craig"}).status_code == 200   # jimmy -> craig
    env.clock.ms += 60_000
    t2 = env.clock()
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "maria"}).status_code == 200   # craig -> maria
    env.clock.ms += 60_000
    # A -> B -> C while jimmy's tablet was offline: its queued visit from before the first move still lands.
    vid = str(uuid.uuid4())
    env.post_ok([transition("LOT_ARRIVE", m(11), vid, "s_beta"),
                 closed(vid, "s_beta", m(11), m(11, 20), [], "LOT_ONLY", None)])
    hist = mgr.get("/api/v1/mgr/sites/s_beta").json()["owner_history"]
    assert hist == [{"rep_id": "craig", "reassigned_at_ms": t2}, {"rep_id": "jimmy", "reassigned_at_ms": t1}]
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "lee"}).status_code == 200
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "kim"}).status_code == 200
    hist = mgr.get("/api/v1/mgr/sites/s_beta").json()["owner_history"]
    assert [h["rep_id"] for h in hist] == ["lee", "maria", "craig"]  # last 3 only, newest first


def test_previous_owner_grace_ends_7_days_after_the_reassignment(env):
    mgr = env.login()
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "craig"}).status_code == 200  # at DAY 20:00
    env.clock.ms = m(20) + 6 * DAY_MS
    env.post_ok([transition("LOT_ARRIVE", m(11), str(uuid.uuid4()), "s_beta")])  # received after 6 days: ok
    env.clock.ms = m(20) + 8 * DAY_MS
    r = env.post([transition("LOT_ARRIVE", m(12), str(uuid.uuid4()), "s_beta")])  # after 8 days: refused
    assert [x["reason"] for x in r.json()["rejected"]] == ["site outside this rep's territory"]


def test_clear_blacklist_never_removes_an_entry_another_rep_contributed_to(env):
    craig = env.enroll("craig")
    bj = "a4:2b:b0:00:00:0d"
    env.post_ok([_wifi("s_alpha", [bj])])
    env.post_ok([_wifi("s_far", [bj])], token=craig["token"])  # ~11 km: global 300 m rule, both reps involved
    with env.db() as db:
        assert db.get(WifiBlacklist, bj) is not None
    assert _purge(env, clear_blacklist_from_rep=True)["blacklist_cleared"] == 0
    with env.db() as db:
        assert db.get(WifiBlacklist, bj) is not None


def test_devices_page_health_counts_an_open_visit_as_work_hours(env):
    vid = str(uuid.uuid4())
    env.clock.ms = m(23)
    env.post_ok([transition("LOT_ARRIVE", m(22, 30), vid, "s_alpha"), heartbeat(m(22, 55))])
    mgr = env.login()
    dev = next(d for d in mgr.get("/api/v1/mgr/devices").json()["items"] if d["device_id"] == env.device_id)
    assert dev["tracking_state"] == "OK"
    env.post_ok([closed(vid, "s_alpha", m(22, 30), m(22, 50), [], "LOT_ONLY", None)])
    dev = next(d for d in mgr.get("/api/v1/mgr/devices").json()["items"] if d["device_id"] == env.device_id)
    assert dev["tracking_state"] == "OUTSIDE_WORK_HOURS"


# ================================================================ 5. HEARTBEAT fields

def test_heartbeat_step_sensor_and_hotspot_filter_are_stored_and_shown(env):
    env.post_ok([heartbeat(m(9), step_sensor=True, hotspot_filter_active=False, something_new="dropped")])
    dev = next(d for d in env.login().get("/api/v1/mgr/devices").json()["items"]
               if d["device_id"] == env.device_id)
    assert (dev["step_sensor"], dev["hotspot_filter_active"]) == (True, False)
    assert dev["last_heartbeat"]["step_sensor"] is True and "something_new" not in dev["last_heartbeat"]
    bad = heartbeat(m(9, 5), step_sensor="yes")
    assert [x["reason"] for x in env.post([bad]).json()["rejected"]] == ["payload.step_sensor must be a boolean"]
    # Older apps omit both fields: shown as null.
    env.post_ok([heartbeat(m(9, 10))])
    dev = next(d for d in env.login().get("/api/v1/mgr/devices").json()["items"]
               if d["device_id"] == env.device_id)
    assert (dev["step_sensor"], dev["hotspot_filter_active"]) == (None, None)
