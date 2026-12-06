"""Batch 11 (review r5): working rep-hotspot unblock, plaza clusters, owner history from batch-6 rows,
confirm-as-recorded for held LONG_VISITs, tablet-seeded count on the sites list. (Parked-key and 35-key config
tests are in test_device_api.)"""
from __future__ import annotations

import uuid

from sqlalchemy import event, select

from app.models import AuditLog, Site, WifiRepAllow, WifiRepBlacklist

from .conftest import ADMIN_PW, DAY, add_site, closed, ev, local_ms, transition

HOUR_MS = 3_600_000
DAY_MS = 24 * HOUR_MS
HB = "a4:2b:b0:aa:bb:20"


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


def _blocked(env, bssid=HB):
    with env.db() as db:
        return db.get(WifiRepBlacklist, ("jimmy", bssid)) is not None


def _block_then_unblock(env):
    """Learn HB at alpha by tablet use, get it blocked by a report ~200 m away, then an admin unblocks it."""
    add_site(env, "s_200", 33.5018, -111.9000)
    env.post_ok([_wifi("s_alpha", [HB], source="TABLET_IN_USE")])
    env.post_ok([_wifi("s_200", [HB], source="TABLET_IN_USE")])
    assert _blocked(env) and _site_wifi(env, "s_alpha") == []
    env.clock.ms += 60_000  # the unblock happens after the reports that caused the block were received
    admin = env.login("admin", ADMIN_PW)
    r = admin.delete(f"/api/v1/mgr/reps/jimmy/wifi-blocks/{HB}")
    assert r.status_code == 200, r.text
    return admin


# ================================================================ 1. M-1 unblock works

def test_unblock_restores_the_network_where_stored_reports_justify_it(env):
    admin = _block_then_unblock(env)
    assert not _blocked(env)
    assert _site_wifi(env, "s_alpha") == [HB]        # back without any new report
    assert _site_wifi(env, "s_200") == [HB]          # its tablet-use report justifies it too
    srcs = {s["bssid"]: s["source"] for s in admin.get("/api/v1/mgr/sites/s_alpha").json()["wifi_sources"]}
    assert srcs == {HB: "TABLET_IN_USE"}
    with env.db() as db:
        marker = db.get(WifiRepAllow, ("jimmy", HB))
        assert marker is not None and marker.allowed_by == "admin" and marker.allowed_at_ms == env.clock()
        row = db.scalars(select(AuditLog).where(AuditLog.action == "wifi.rep_unblock_restore")).one()
        assert row.detail == {"bssid": HB, "site_ids": ["s_200", "s_alpha"]}


def test_after_unblock_a_report_at_the_store_does_not_reblock(env):
    _block_then_unblock(env)
    env.post_ok([_wifi("s_alpha", [HB], source="TABLET_IN_USE")])  # the old s_200 report no longer counts
    env.post_ok([_wifi("s_alpha", [HB])])
    assert _site_wifi(env, "s_alpha") == [HB] and not _blocked(env)


def test_fresh_post_unblock_evidence_at_a_far_site_reblocks(env):
    _block_then_unblock(env)
    env.post_ok([_wifi("s_alpha", [HB], source="TABLET_IN_USE")])  # fresh, at the store: fine
    assert not _blocked(env)
    env.post_ok([_wifi("s_200", [HB])])                              # fresh, ~200 m away: meets the rule again
    assert _blocked(env) and _site_wifi(env, "s_alpha") == []
    with env.db() as db:
        assert db.get(WifiRepAllow, ("jimmy", HB)) is None          # marker removed
        row = db.scalars(select(AuditLog).where(AuditLog.action == "wifi.rep_reblock")).one()
        assert (row.username, row.target, row.detail["bssid"], row.detail["site_id"]) == \
            ("system", "rep:jimmy", HB, "s_200")


# ================================================================ 5. L-3 plaza cluster

def test_three_accounts_within_150m_in_one_plaza_do_not_block(env):
    add_site(env, "s_adj", 33.5003, -111.9000)  # alpha, s_adj, beta: all within ~111 m of each other
    env.post_ok([_wifi("s_alpha", [HB], source="TABLET_IN_USE")])
    env.post_ok([_wifi("s_adj", [HB])])
    env.post_ok([_wifi("s_beta", [HB])])
    env.post_ok([_wifi("s_adj", [HB], source="TABLET_IN_USE")])
    assert not _blocked(env)
    assert HB in _site_wifi(env, "s_alpha")


# ================================================================ 4. L-2 batch-6 owner kept

def test_batch6_row_reassigned_again_keeps_its_previous_owner(env):
    mgr = env.login()
    assert mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}).status_code == 201
    t1 = env.clock()
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "craig"}).status_code == 200  # jimmy -> craig
    with env.db() as db:  # what a batch-6 row looks like: prev_rep_id only, no owner_history
        s = db.get(Site, "s_beta")
        s.owner_history = None
        db.commit()
    env.clock.ms += DAY_MS
    mgr = env.login()  # the 12 h session expired on the fake clock
    t2 = env.clock()
    assert mgr.patch("/api/v1/mgr/sites/s_beta", json={"rep_id": "maria"}).status_code == 200  # craig -> maria
    env.clock.ms += 60_000
    vid = str(uuid.uuid4())
    env.post_ok([transition("LOT_ARRIVE", m(11), vid, "s_beta"),
                 closed(vid, "s_beta", m(11), m(11, 20), [], "LOT_ONLY", None)])  # jimmy's queued visit lands
    hist = mgr.get("/api/v1/mgr/sites/s_beta").json()["owner_history"]
    assert hist == [{"rep_id": "craig", "reassigned_at_ms": t2}, {"rep_id": "jimmy", "reassigned_at_ms": t1}]


# ================================================================ 6. L-4 confirm as recorded

def test_confirm_as_recorded_releases_a_held_long_visit_without_changing_values(env):
    vid = str(uuid.uuid4())
    arrive, enter = m(18, 55), m(19, 0)
    env.clock.ms = m(20) + 2 * DAY_MS
    env.post_ok([closed(vid, "s_alpha", arrive, arrive + 37 * HOUR_MS, [[enter, enter + HOUR_MS]], "CONFIRMED", 0.9)])
    mgr = env.login()
    url = f"/api/v1/mgr/visits/{vid}/confirm-as-recorded"
    sc_url = f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}"
    alpha = next(s for s in mgr.get(sc_url).json()["sites"] if s["site_id"] == "s_alpha")
    assert (alpha["held_long_visit_hours"], alpha["total_inside_hours"]) == (1.0, 0.0)
    assert mgr.post(url, json={}).status_code == 422                      # reason required
    assert mgr.post(url, json={"reason": "   "}).status_code == 422
    r = mgr.post(url, json={"reason": "all-day trade show, times are right"})
    assert r.status_code == 201, r.text
    v = r.json()["visit"]
    assert (v["status"], v["inside_seconds"], v["lot_seconds"], v["inside_intervals"]) == \
        ("CONFIRMED", 3600, 37 * 3600, [[enter, enter + HOUR_MS]])     # nothing changed
    assert v["flags"] == [] and v["corrected_fields"] == ["confirmed_as_recorded"]
    assert [(c["field"], c["old_value"], c["new_value"]) for c in r.json()["corrections"]] == \
        [("confirmed_as_recorded", None, True)]
    alpha = next(s for s in mgr.get(sc_url).json()["sites"] if s["site_id"] == "s_alpha")
    assert (alpha["held_long_visit_hours"], alpha["total_inside_hours"], alpha["avg_inside_minutes"]) == (0.0, 1.0, 60.0)
    with env.db() as db:
        row = db.scalars(select(AuditLog).where(AuditLog.action == "visit.confirm_as_recorded")).one()
        assert (row.username, row.target, row.detail["reason"]) == \
            ("mgr", f"visit:{vid}", "all-day trade show, times are right")
    assert mgr.post(url, json={"reason": "again"}).status_code == 409   # nothing held any more
    normal = str(uuid.uuid4())
    env.post_ok([closed(normal, "s_beta", m(9), m(9, 30), [[m(9, 1), m(9, 29)]], "CONFIRMED", 0.9)])
    assert mgr.post(f"/api/v1/mgr/visits/{normal}/confirm-as-recorded", json={"reason": "x"}).status_code == 409
    assert mgr.post("/api/v1/mgr/visits/nope/confirm-as-recorded", json={"reason": "x"}).status_code == 404


# ================================================================ 7. sites list count

def test_sites_list_counts_tablet_seeded_networks_in_one_query(env):
    add_site(env, "s_imp", 33.5500, -111.9000, wifi=["00:11:22:33:44:55"])
    env.post_ok([_wifi("s_alpha", [HB], source="TABLET_IN_USE")])
    other = "a4:2b:b0:aa:bb:21"
    env.post_ok([_wifi("s_alpha", [other]), _wifi("s_alpha", [other])])  # learned from 2 visits, not tablet use
    assert sorted(_site_wifi(env, "s_alpha")) == sorted([HB, other])
    mgr = env.login()
    statements: list[str] = []

    def count(conn, cursor, statement, params, context, executemany):
        if "site_wifi_source" in statement:
            statements.append(statement)

    engine = env.app.state.engine
    event.listen(engine, "before_cursor_execute", count)
    try:
        items = mgr.get("/api/v1/mgr/sites?page_size=50").json()["items"]
    finally:
        event.remove(engine, "before_cursor_execute", count)
    by_id = {s["site_id"]: s["wifi_tablet_seeded_count"] for s in items}
    assert by_id == {"s_alpha": 1, "s_beta": 0, "s_far": 0, "s_imp": 0}
    assert len(statements) == 1  # one grouped query for the whole page, not one per site
