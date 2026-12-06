"""Fix batch F3 (review r2-backend): proxy trust, receipt-time sweep + reopen, AUTO_CLOSED_NO_ENTRY,
REP_CONFIRM confidence cap, throttle concurrency + pruning, headers on 500 / no-store / HSTS, possible-inside
status rule, and the contract section 4 rules that had no test."""
from __future__ import annotations

import logging
import threading
import uuid
from pathlib import Path

from fastapi.testclient import TestClient
from sqlalchemy import select

from app.main import create_app
from app.models import LoginThrottle, Visit
from app.services import config as config_module
from app.services import throttle
from app.services.common import local_date_of
from app.services.visits import LOT_ONLY, UNVERIFIED, status_rule
from app.settings import Settings

from .conftest import DAY, MGR_PW, closed, ev, full_visit, heartbeat, local_ms, transition

BACKEND = Path(__file__).resolve().parent.parent
HOUR_MS = 3_600_000
DAY_MS = 24 * HOUR_MS
GOOD_SECRET = "Zq8w3n1PZr7d0yKc5Vb2Lx9TgHs4MeJfAaUo6iWq"


def m(hh, mm=0, ss=0):
    return local_ms(DAY, hh, mm, ss)


def _item(mgr, vid, day=DAY):
    r = mgr.get(f"/api/v1/mgr/visits?date_from={day}&date_to={day}")
    assert r.status_code == 200, r.text
    return next(x for x in r.json()["items"] if x["visit_id"] == vid)


def _visit(env, vid):
    r = env.login().get(f"/api/v1/mgr/visits/{vid}")
    assert r.status_code == 200, r.text
    return r.json()["visit"]


def _flags(env, day=DAY, **q):
    extra = "".join(f"&{k}={v}" for k, v in q.items())
    r = env.login().get(f"/api/v1/mgr/flags?date_from={day}&date_to={day}{extra}")
    assert r.status_code == 200, r.text
    return r.json()["items"]


def _login(c, password, username="mgr", **kw):
    return c.post("/api/v1/auth/login", json={"username": username, "password": password}, **kw)


def _amb_close(vid, arrive, confidence, cands, intervals=None, status="UNVERIFIED"):
    ivs = [[arrive + 60_000, arrive + 1_500_000]] if intervals is None else intervals
    return closed(vid, "s_alpha", arrive, arrive + 1_800_000, ivs, status, confidence, ambiguous=True,
                  candidates=cands)


# ---------------------------------------------------------------- 1. H1 proxy trust

def test_compose_trusts_proxy_by_default_and_uvicorn_matches():
    compose = (BACKEND / "docker-compose.yml").read_text(encoding="utf-8")
    assert "ECVT_TRUST_PROXY: ${ECVT_TRUST_PROXY:-1}" in compose
    assert '"127.0.0.1:8000:8000"' in compose  # the reason trusting the proxy is safe
    docker = (BACKEND / "Dockerfile").read_text(encoding="utf-8")
    assert "ECVT_TRUST_PROXY" in docker
    assert "--proxy-headers --forwarded-allow-ips='*'" in docker  # trusted: same decision as the app
    assert "--no-proxy-headers" in docker                          # not trusted: uvicorn ignores them too


def test_production_without_trust_proxy_logs_startup_warning(tmp_path, caplog):
    def build(name, trust):
        s = Settings(database_url=f"sqlite:///{(tmp_path / name).as_posix()}", secret_key=GOOD_SECRET,
                     env="production", cookie_secure=True, trust_proxy=trust)
        with caplog.at_level(logging.WARNING, logger="ecvt"):
            app = create_app(s)
        app.state.engine.dispose()

    build("a.sqlite", trust=False)
    assert any("ECVT_TRUST_PROXY" in r.getMessage() and r.levelno == logging.WARNING for r in caplog.records)
    caplog.clear()
    build("b.sqlite", trust=True)
    assert not any("ECVT_TRUST_PROXY" in r.getMessage() for r in caplog.records)


# ---------------------------------------------------------------- 2. M1 receipt-time sweep, reopen

def test_sweep_uses_receipt_time_and_a_late_transition_reopens(env):
    vid = str(uuid.uuid4())
    t0 = env.clock() - 30 * HOUR_MS  # tablet clock 30 h behind the server: allowed (60-day window)
    day = local_date_of(t0, -420)
    env.post_ok([transition("LOT_ARRIVE", t0, vid, "s_alpha"),
                 transition("INSIDE_ENTER", t0 + 60_000, vid, "s_alpha", score=0.8)])
    mgr = env.login()
    v = _item(mgr, vid, day)
    assert (v["status"], v["auto_closed"]) == ("OPEN", False)  # device time is 30 h old, receipt is now

    env.clock.ms += 25 * HOUR_MS  # 25 h of server time without anything received
    mgr = env.login()
    v = _item(mgr, vid, day)
    assert (v["status"], v["auto_closed"]) == ("TRACKING_GAP", True)
    # last evidence = the enter itself, at the time the engine decided it (detected_at = t + 30 s; batch 8 L-1)
    assert v["inside_intervals"] == [[t0 + 60_000, t0 + 90_000]]

    # The tablet's queued tail arrives: a later TRANSITION reopens the visit instead of being re-closed.
    env.post_ok([transition("INSIDE_EXIT", t0 + 600_000, vid, "s_alpha", score=0.2)])
    v = _item(mgr, vid, day)
    assert (v["status"], v["auto_closed"], v["auto_closed_at_ms"]) == ("OPEN", False, None)
    assert v["inside_intervals"] == [[t0 + 60_000, t0 + 600_000]]

    env.clock.ms += 25 * HOUR_MS  # quiet again: swept again, closed at the new last evidence
    mgr = env.login()
    v = _item(mgr, vid, day)
    assert (v["status"], v["auto_closed"], v["auto_closed_at_ms"]) == ("TRACKING_GAP", True, env.clock())
    assert v["inside_intervals"] == [[t0 + 60_000, t0 + 600_000]] and v["lot_depart_ms"] == t0 + 600_000


# ---------------------------------------------------------------- 3. M2 AUTO_CLOSED_NO_ENTRY

def test_auto_closed_no_entry_is_flagged_and_not_counted(env):
    dead = str(uuid.uuid4())
    ok = str(uuid.uuid4())
    env.post_ok([transition("LOT_ARRIVE", m(9), dead, "s_alpha")]
                + full_visit(ok, "s_alpha", m(11), m(11, 1), m(11, 21), m(11, 25), "CONFIRMED", 0.9))
    env.clock.ms = m(20) + 2 * DAY_MS
    mgr = env.login()
    sc = mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}").json()  # also runs the sweep
    alpha = next(s for s in sc["sites"] if s["site_id"] == "s_alpha")
    assert (alpha["visit_count"], alpha["confirmed_visit_count"], alpha["auto_closed_no_entry_count"],
            alpha["lot_only_count"], alpha["avg_inside_minutes"]) == (1, 1, 1, 0, 20.0)
    assert (sc["totals"]["visit_count"], sc["totals"]["auto_closed_no_entry_count"]) == (1, 1)
    assert _item(mgr, dead)["status"] == "TRACKING_GAP"

    day = mgr.get(f"/api/v1/mgr/reps/jimmy/day?date={DAY}").json()
    assert (day["totals"]["visits"], day["totals"]["tracking_gap"], day["totals"]["confirmed"]) == (1, 1, 1)

    flags = [f for f in _flags(env) if f["type"] == "AUTO_CLOSED_NO_ENTRY"]
    assert [(f["visit_id"], f["severity"], f["site_id"], f["tz_offset_min"]) for f in flags] == \
        [(dead, "medium", "s_alpha", -420)]

    # A manager review (correction) resolves it.
    r = mgr.post(f"/api/v1/mgr/visits/{dead}/corrections", json={"reason": "tablet died in the lot", "status": "LOT_ONLY"})
    assert r.status_code == 201, r.text
    assert not [f for f in _flags(env) if f["type"] == "AUTO_CLOSED_NO_ENTRY"]
    alpha = next(s for s in mgr.get(f"/api/v1/mgr/scorecard?date_from={DAY}&date_to={DAY}").json()["sites"]
                 if s["site_id"] == "s_alpha")
    assert (alpha["visit_count"], alpha["auto_closed_no_entry_count"], alpha["lot_only_count"]) == (1, 0, 1)


# ---------------------------------------------------------------- 4. M3 confidence never raised by a tap

def test_rep_confirm_cannot_raise_confidence_above_the_visits(env):
    """The review's exact case: visit confidence 0.5, chosen candidate 0.76 -> stays UNVERIFIED at 0.5."""
    vid = str(uuid.uuid4())
    cands = [{"site_id": "s_alpha", "score": 0.81, "distance_m": 20.0},
             {"site_id": "s_beta", "score": 0.76, "distance_m": 40.0}]
    env.post_ok([_amb_close(vid, m(15), 0.5, cands), ev("REP_CONFIRM", m(15, 40), vid, "s_beta", {"note": None})])
    v = _visit(env, vid)
    assert (v["site_id"], v["ambiguous"], v["status"], v["confidence"]) == ("s_beta", False, "UNVERIFIED", 0.5)


# ---------------------------------------------------------------- 5. M4 throttle concurrency

def test_simultaneous_first_failure_never_500(env, monkeypatch):
    c = TestClient(env.app, client=("203.0.113.20", 50000))
    assert _login(c, "wrong-password!").status_code == 401  # rows now exist
    real = throttle._read
    calls = {"n": 0}

    def racy(db, key):  # first read misses the row another request just inserted
        calls["n"] += 1
        return None if calls["n"] == 1 else real(db, key)

    monkeypatch.setattr(throttle, "_read", racy)
    assert _login(c, "wrong-password!").status_code == 401  # insert conflict -> retried as update
    with env.db() as db:
        assert real(db, throttle.pair_key("mgr", "203.0.113.20"))[0] == 2
        assert real(db, throttle.ip_key("203.0.113.20"))[0] == 2


def test_compare_and_swap_stops_a_second_request_with_the_same_snapshot(env, monkeypatch):
    s = env.settings
    key = throttle.pair_key("mgr", "198.51.100.99")
    now0 = env.clock()
    with env.db() as db:
        for _ in range(5):
            assert throttle.charge(db, key, 5, now0, s)[0] == 0
        db.commit()
        now1 = now0 + 16_000  # the 15 s delay has passed
        stale = throttle._read(db, key)
        assert throttle.charge(db, key, 5, now1, s)[0] == 0  # request A admitted, sets a 30 s delay
        real = throttle._read
        snapshots = iter([stale])
        monkeypatch.setattr(throttle, "_read", lambda d, k: next(snapshots, None) or real(d, k))
        wait, ch = throttle.charge(db, key, 5, now1, s)  # request B decided on the pre-A snapshot
        assert (wait, ch) == (30_000, None)
        assert real(db, key)[0] == 6  # only A was charged


def test_parallel_guesses_cannot_share_one_delay_window(env):
    peer = ("203.0.113.30", 50000)
    c = TestClient(env.app, client=peer)
    for _ in range(5):
        assert _login(c, "wrong-password!").status_code == 401
    env.clock.ms += 16_000  # exactly one attempt is due now
    barrier = threading.Barrier(6)
    results: list[int] = []
    lock = threading.Lock()

    def guess():
        cl = TestClient(env.app, client=peer)
        barrier.wait(timeout=30)
        code = _login(cl, "wrong-password!").status_code
        with lock:
            results.append(code)

    threads = [threading.Thread(target=guess) for _ in range(6)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=60)
    assert sorted(results) == [401] + [429] * 5


# ---------------------------------------------------------------- 6. M5 is in test_fix_batch1 (rewritten)

# ---------------------------------------------------------------- 8. L4 headers

def test_security_headers_on_unhandled_500(env, monkeypatch):
    def boom(cfg):
        raise RuntimeError("boom")

    monkeypatch.setattr(config_module, "device_config", boom)
    c = TestClient(env.app, raise_server_exceptions=False)
    r = c.get("/api/v1/config", headers={"Authorization": f"Bearer {env.token}"})
    assert r.status_code == 500
    assert r.headers["X-Frame-Options"] == "DENY"
    assert "frame-ancestors 'none'" in r.headers["Content-Security-Policy"]
    assert r.headers["X-Content-Type-Options"] == "nosniff"
    assert r.headers["Referrer-Policy"] == "same-origin"
    assert r.headers["Cache-Control"] == "no-store"


def test_no_store_on_api_and_hsts_only_with_secure_cookies(env):
    c = env.client()
    auth = {"Authorization": f"Bearer {env.token}"}
    for r in (c.get("/api/v1/sites", headers=auth), c.get("/api/v1/mgr/today"), c.post("/api/v1/auth/login",
              json={"username": "mgr", "password": MGR_PW})):
        assert r.headers["Cache-Control"] == "no-store"
    assert "Cache-Control" not in c.get("/healthz").headers
    assert "Strict-Transport-Security" not in c.get("/healthz").headers
    env.settings.cookie_secure = True
    for r in (c.get("/healthz"), c.get("/api/v1/sites", headers=auth)):
        assert r.headers["Strict-Transport-Security"] == "max-age=31536000"


# ---------------------------------------------------------------- 9. L5 pruning

def test_throttle_rows_older_than_window_are_pruned_on_failure(env):
    assert _login(TestClient(env.app, client=("203.0.113.40", 50000)), "wrong-password!").status_code == 401
    env.clock.ms += env.settings.login_window_s * 1000 + 1000
    assert _login(TestClient(env.app, client=("203.0.113.41", 50000)), "wrong-password!").status_code == 401
    with env.db() as db:
        keys = set(db.scalars(select(LoginThrottle.key)).all())
    assert keys == {throttle.pair_key("mgr", "203.0.113.41"), throttle.ip_key("203.0.113.41")}


# ---------------------------------------------------------------- 11. contract section 4 rules

def test_rep_confirm_on_non_ambiguous_visit_is_ignored(env):
    vid = str(uuid.uuid4())
    env.post_ok(full_visit(vid, "s_alpha", m(9), m(9, 1), m(9, 31), m(9, 35), "CONFIRMED", 0.86)
                + [ev("REP_CONFIRM", m(9, 40), vid, "s_beta", {"note": None})])
    v = _visit(env, vid)
    assert (v["site_id"], v["status"], v["confidence"], v["ambiguous"]) == ("s_alpha", "CONFIRMED", 0.86, False)
    assert (v["detected_site_id"], v["rep_confirmed_site_id"]) == ("s_alpha", "s_beta")


def test_rep_confirm_to_plausible_non_candidate_has_null_confidence(env):
    vid = str(uuid.uuid4())
    cands = [{"site_id": "s_alpha", "score": 0.81, "distance_m": 20.0}]  # s_beta (~111 m) is not listed
    env.post_ok([_amb_close(vid, m(15), 0.85, cands), ev("REP_CONFIRM", m(15, 40), vid, "s_beta", {"note": None})])
    v = _visit(env, vid)
    assert (v["site_id"], v["ambiguous"], v["confidence"], v["status"]) == ("s_beta", False, None, "UNVERIFIED")


def test_permission_missing_heartbeat_raises_tracking_unavailable(env):
    env.post_ok([heartbeat(m(9), fine_permission=False), heartbeat(m(10), background_permission=False),
                 heartbeat(m(11))])
    perm = [f for f in _flags(env, type="TRACKING_UNAVAILABLE") if f["detail"].endswith("permission missing")]
    assert [(f["count"], f["start_ms"], f["end_ms"], f["severity"]) for f in perm] == [(2, m(9), m(10), "high")]
    assert not _flags(env, type="ACTIVITY_PERMISSION_MISSING")


def test_location_off_heartbeat_outside_work_window_is_not_flagged(env):
    env.post_ok([heartbeat(m(6, 30), location_enabled=False), heartbeat(m(19, 30), location_enabled=False)])
    assert not [f for f in _flags(env) if f["detail"] == "device reported location off"]
    env.post_ok([heartbeat(m(12), location_enabled=False)])  # control: inside the window
    off = [f for f in _flags(env) if f["detail"] == "device reported location off"]
    assert [(f["count"], f["start_ms"]) for f in off] == [(1, m(12))]


def test_last_visit_closed_by_t_ms_then_event_id_wins(env):
    vid = str(uuid.uuid4())
    a = closed(vid, "s_alpha", m(10), m(10, 30), [[m(10, 1), m(10, 29)]], "CONFIRMED", 0.9)
    b = closed(vid, "s_alpha", m(10), m(10, 40), [[m(10, 1), m(10, 5)]], "UNVERIFIED", 0.5)
    env.post_ok([b])
    env.post_ok([a])  # arrives later but is older by t_ms
    v = _visit(env, vid)
    assert (v["status"], v["lot_depart_ms"], v["inside_seconds"]) == ("UNVERIFIED", m(10, 40), 240)

    tie = str(uuid.uuid4())
    x = closed(tie, "s_alpha", m(12), m(12, 30), [[m(12, 1), m(12, 29)]], "CONFIRMED", 0.9)
    y = closed(tie, "s_alpha", m(12), m(12, 30), [], "LOT_ONLY", None)
    x["event_id"], y["event_id"] = "close-tie-b", "close-tie-a"  # same t_ms: larger event_id wins
    env.post_ok([x, y])
    assert _visit(env, tie)["status"] == "CONFIRMED"


def test_lot_only_flag_boundary_is_inclusive_at_300_s(env):
    at300, at299 = str(uuid.uuid4()), str(uuid.uuid4())
    env.post_ok(full_visit(at300, "s_alpha", m(13), None, None, m(13, 5), "LOT_ONLY", None)
                + full_visit(at299, "s_beta", m(14), None, None, local_ms(DAY, 14, 4, 59), "LOT_ONLY", None))
    flagged = {f["visit_id"] for f in _flags(env, type="LOT_ONLY")}
    assert at300 in flagged and at299 not in flagged


# ---------------------------------------------------------------- 12. status_rule possible-inside

def test_status_rule_possible_inside():
    assert status_rule(0, 0.95, False) == LOT_ONLY
    assert status_rule(0, 0.95, False, possible_inside=True) == UNVERIFIED
    assert status_rule(120, 0.95, False, possible_inside=True) == "CONFIRMED"
    assert status_rule(30, 0.95, False) == UNVERIFIED


def test_rep_confirm_never_downgrades_zero_inside_unverified_to_lot_only(env):
    vid = str(uuid.uuid4())
    cands = [{"site_id": "s_alpha", "score": 0.6, "distance_m": 20.0},
             {"site_id": "s_beta", "score": 0.55, "distance_m": 40.0}]
    env.post_ok([_amb_close(vid, m(16), 0.6, cands, intervals=[]),
                 ev("REP_CONFIRM", m(16, 40), vid, "s_beta", {"note": None})])
    v = _visit(env, vid)
    assert (v["site_id"], v["ambiguous"], v["inside_seconds"], v["status"]) == ("s_beta", False, 0, "UNVERIFIED")
    with env.db() as db:
        assert db.get(Visit, vid).status == "UNVERIFIED"
