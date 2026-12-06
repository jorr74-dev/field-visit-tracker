"""Fix batch F1: stale-OPEN sweep, login throttling, security headers, flags bucketing, activity/battery
flags, secret-key policy, rep PATCH / inactive reps, tz fields, Wi-Fi insert race."""
from __future__ import annotations

import uuid
from datetime import date, timedelta

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select

from app import cli
from app.models import AuditLog, WifiProposal
from app.services import flags as flags_module
from app.services import wifi as wifi_module
from app.services.visits import close_stale_open
from app.settings import InsecureConfigError, Settings

from .conftest import DAY, MGR_PW, closed, ev, heartbeat, local_ms, transition

DAY_MS = 86_400_000


def m(hh, mm=0, day=DAY):
    return local_ms(day, hh, mm)


def sample(t_ms, vid, site="s_alpha"):
    return ev("TRACK_SAMPLE", t_ms, vid, site,
              {"lat": 33.5, "lon": -111.9, "accuracy_m": 8.0, "speed_mps": 0.1, "score": 0.8, "state": "INSIDE"})


def _visit_item(mgr, vid):
    r = mgr.get(f"/api/v1/mgr/visits?date_from={DAY}&date_to={DAY}")
    assert r.status_code == 200, r.text
    return next(x for x in r.json()["items"] if x["visit_id"] == vid)


# ---------------------------------------------------------------- item 2: stale OPEN sweep

def test_stale_open_visit_is_auto_closed_at_last_event_and_real_close_wins(env):
    vid = str(uuid.uuid4())
    arrive, enter, last = m(10), m(10, 2), m(10, 20)
    env.post_ok([transition("LOT_ARRIVE", arrive, vid, "s_alpha"),
                 transition("INSIDE_ENTER", enter, vid, "s_alpha", score=0.8), sample(last, vid)])
    mgr = env.login()
    v = _visit_item(mgr, vid)
    assert v["status"] == "OPEN" and v["auto_closed"] is False  # received just now

    # A second visit whose only event is *received* 1 day + 2 min later (staleness is server receipt time).
    vid2 = str(uuid.uuid4())
    env.clock.ms = m(20) + DAY_MS + 2 * 60_000
    env.post_ok([transition("LOT_ARRIVE", m(12), vid2, "s_beta")])

    t_sweep = m(20) + 2 * DAY_MS
    env.clock.ms = t_sweep
    mgr = env.login()  # the earlier session expired on the fake clock
    v = _visit_item(mgr, vid)
    assert v["status"] == "TRACKING_GAP" and v["auto_closed"] is True
    assert v["auto_closed_at_ms"] == t_sweep
    assert v["inside_intervals"] == [[enter, last]]  # closed at the last evidence, nothing invented
    assert v["inside_seconds"] == (last - enter) // 1000
    assert v["lot_depart_ms"] == last
    assert v["flags"] == []  # it has inside time: a real (if truncated) visit, no extra review flag
    with env.db() as db:
        assert close_stale_open(db, env.clock()) == 0  # idempotent
        db.commit()

    # vid2 was received 23 h 58 min before the sweep: left OPEN.
    assert _visit_item(mgr, vid2)["status"] == "OPEN"
    # Throttle: 3 min later it is 24 h 1 min stale, but the sweep ran < 5 min ago -> still OPEN ...
    env.clock.ms = t_sweep + 3 * 60_000
    assert _visit_item(mgr, vid2)["status"] == "OPEN"
    # ... and swept once 5 minutes have passed.
    env.clock.ms = t_sweep + 6 * 60_000
    v2 = _visit_item(mgr, vid2)
    assert (v2["status"], v2["auto_closed"], v2["inside_intervals"]) == ("TRACKING_GAP", True, [])
    assert v2["flags"] == ["AUTO_CLOSED_NO_ENTRY"]

    # The genuine VISIT_CLOSED arriving late still wins.
    env.post_ok([closed(vid, "s_alpha", arrive, m(10, 30), [[enter, m(10, 25)]], "CONFIRMED", 0.9)])
    v = _visit_item(mgr, vid)
    assert (v["status"], v["auto_closed"], v["auto_closed_at_ms"]) == ("CONFIRMED", False, None)
    assert v["inside_seconds"] == 23 * 60


def test_cli_close_stale_visits(env, monkeypatch, capsys):
    vid = str(uuid.uuid4())
    env.post_ok([transition("LOT_ARRIVE", m(9), vid, "s_alpha")])
    env.clock.ms = m(20) + 3 * DAY_MS
    settings = env.settings
    monkeypatch.setattr(cli.Settings, "from_env", classmethod(lambda cls: settings))
    assert cli.main(["close-stale-visits"]) == 0
    assert "closed 1 stale OPEN visit" in capsys.readouterr().out
    assert cli.main(["close-stale-visits"]) == 0
    assert "closed 0 stale OPEN visit" in capsys.readouterr().out


# ---------------------------------------------------------------- item 3: login throttling

def _login(c, password, username="mgr", **kw):
    return c.post("/api/v1/auth/login", json={"username": username, "password": password}, **kw)


def test_attacker_cannot_lock_manager_out_from_another_address(env):
    attacker = TestClient(env.app, client=("203.0.113.9", 50000))
    for _ in range(5):
        assert _login(attacker, "wrong-password!").status_code == 401
    assert _login(attacker, "wrong-password!").status_code == 429
    office = TestClient(env.app, client=("198.51.100.7", 50000))
    assert _login(office, MGR_PW).status_code == 200


def test_login_delay_is_progressive_not_a_hard_lock(env):
    c = TestClient(env.app, client=("203.0.113.10", 50000))
    for _ in range(5):
        assert _login(c, "wrong-password!").status_code == 401
    r = _login(c, MGR_PW)
    assert r.status_code == 429 and r.headers["Retry-After"] == "15"
    env.clock.ms += 16_000
    assert _login(c, "wrong-password!").status_code == 401  # 6th failure -> delay doubles
    r = _login(c, MGR_PW)
    assert r.status_code == 429 and r.headers["Retry-After"] == "30"
    env.clock.ms += 31_000
    assert _login(c, MGR_PW).status_code == 200


def test_per_ip_throttle_across_usernames(env):
    c = TestClient(env.app, client=("203.0.113.11", 50000))
    for i in range(20):
        assert _login(c, "wrong-password!", username=f"user{i}").status_code == 401
    assert _login(c, MGR_PW).status_code == 429  # fresh username, same spraying address
    assert _login(TestClient(env.app, client=("198.51.100.8", 50000)), MGR_PW).status_code == 200


def test_x_forwarded_for_only_honoured_with_trust_proxy(env):
    c = TestClient(env.app)
    for _ in range(5):
        assert _login(c, "wrong-password!", headers={"X-Forwarded-For": "1.1.1.1"}).status_code == 401
    # Not trusted: the header is ignored, the peer is the same -> still throttled.
    assert _login(c, MGR_PW, headers={"X-Forwarded-For": "2.2.2.2"}).status_code == 429


def test_x_forwarded_for_uses_last_hop_not_forgeable_first_hop(env):
    """Review M5: failures are recorded *with trust on*; changing only the client-controlled first hop must not
    escape the throttle. A regression to hops[0] makes the 429 below a 200."""
    env.settings.trust_proxy = True
    c = TestClient(env.app)
    for _ in range(5):
        assert _login(c, "wrong-password!", headers={"X-Forwarded-For": "9.9.9.9, 5.5.5.5"}).status_code == 401
    r = _login(c, MGR_PW, headers={"X-Forwarded-For": "1.1.1.1, 5.5.5.5"})
    assert r.status_code == 429 and r.headers["Retry-After"] == "15"
    # A different real client (different last hop) is unaffected.
    assert _login(c, MGR_PW, headers={"X-Forwarded-For": "5.5.5.5, 6.6.6.6"}).status_code == 200


# ---------------------------------------------------------------- item 4: security headers

def test_security_headers_on_every_response(env):
    c = env.client()
    responses = [c.get("/healthz"), c.get("/api/v1/mgr/today"), c.get("/api/v1/sites"),
                 c.get("/api/v1/nope"), c.get("/")]
    assert [r.status_code for r in responses][:4] == [200, 401, 401, 404]
    for r in responses:
        assert r.headers["X-Frame-Options"] == "DENY"
        assert r.headers["X-Content-Type-Options"] == "nosniff"
        assert r.headers["Referrer-Policy"] == "same-origin"
        csp = r.headers["Content-Security-Policy"]
        assert "frame-ancestors 'none'" in csp
        for part in ("default-src 'self'", "script-src 'self'", "img-src 'self' data: blob: https://tile.openstreetmap.org",
                     "connect-src 'self'", "object-src 'none'", "base-uri 'self'", "form-action 'self'"):
            assert part in csp


# ---------------------------------------------------------------- item 5: flags bucketing

def test_flags_bucket_events_once_per_request(env, monkeypatch):
    days = [(date.fromisoformat(DAY) - timedelta(days=i)).isoformat() for i in (0, 4, 8)]
    # Last heartbeat of each day reports battery optimisation on -> one per-day flag from each bucket.
    events = [heartbeat(m(h, 0, day=d), battery_optimization_exempt=(h != 11)) for d in days for h in (8, 9, 10, 11)]
    env.post_ok(events)
    calls = {"n": 0}
    real = flags_module.local_date_of

    def counting(t_ms, tz):
        calls["n"] += 1
        return real(t_ms, tz)

    monkeypatch.setattr(flags_module, "local_date_of", counting)
    mgr = env.login()
    d_from = (date.fromisoformat(DAY) - timedelta(days=9)).isoformat()
    r = mgr.get(f"/api/v1/mgr/flags?date_from={d_from}&date_to={DAY}&rep_id=jimmy")
    assert r.status_code == 200
    assert calls["n"] == len(events)  # one bucketing pass, not one scan per rep-day
    bat = [f for f in r.json()["items"] if f["type"] == "BATTERY_OPTIMIZATION_NOT_EXEMPT"]
    assert sorted(f["date"] for f in bat) == sorted(days)  # still evaluated per day from the buckets
    assert all(f["start_ms"] == m(11, 0, day=f["date"]) for f in bat)


# ---------------------------------------------------------------- items 7 + 9: activity / battery flags

def test_activity_permission_is_its_own_low_severity_flag(env):
    env.post_ok([
        ev("HEALTH", m(10), payload={"kind": "PERMISSION_REVOKED", "detail": "android.permission.ACTIVITY_RECOGNITION"}),
        ev("HEALTH", m(11), payload={"kind": "PERMISSION_REVOKED", "detail": "ACCESS_BACKGROUND_LOCATION"}),
    ])
    items = env.login().get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}").json()["items"]
    act = [f for f in items if f["type"] == "ACTIVITY_PERMISSION_MISSING"]
    assert len(act) == 1 and act[0]["severity"] == "low" and act[0]["count"] == 1 and act[0]["start_ms"] == m(10)
    perm = [f for f in items if f["type"] == "TRACKING_UNAVAILABLE" and "permission" in f["detail"]]
    assert len(perm) == 1 and perm[0]["count"] == 1 and perm[0]["start_ms"] == m(11)  # only the location one
    assert all(f["severity"] == "high" for f in items if f["type"] == "TRACKING_UNAVAILABLE")


def test_battery_optimization_not_exempt_flag_and_device_health(env):
    env.post_ok([heartbeat(m(9)), heartbeat(m(10), battery_optimization_exempt=False)])
    mgr = env.login()
    items = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}").json()["items"]
    bat = [f for f in items if f["type"] == "BATTERY_OPTIMIZATION_NOT_EXEMPT"]
    assert len(bat) == 1
    assert (bat[0]["device_id"], bat[0]["severity"], bat[0]["start_ms"], bat[0]["tz_offset_min"]) == \
        (env.device_id, "medium", m(10), -420)
    dev = next(d for d in mgr.get("/api/v1/mgr/devices").json()["items"] if d["device_id"] == env.device_id)
    assert dev["battery_optimization_exempt"] is False
    jimmy = next(x for x in mgr.get(f"/api/v1/mgr/today?date={DAY}").json()["reps"] if x["rep_id"] == "jimmy")
    assert jimmy["device_health"]["battery_optimization_exempt"] is False
    # Fixed later that day: the latest heartbeat decides, so the flag goes away.
    env.post_ok([heartbeat(m(11), battery_optimization_exempt=True)])
    items = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}").json()["items"]
    assert not [f for f in items if f["type"] == "BATTERY_OPTIMIZATION_NOT_EXEMPT"]


# ---------------------------------------------------------------- item 8: secret key policy

@pytest.mark.parametrize("secret", ["", "change-me", "change-me-to-a-long-random-string", "short-but-random-123"])
def test_insecure_secret_refused_in_secure_or_production_mode(secret):
    with pytest.raises(InsecureConfigError):
        Settings(secret_key=secret, cookie_secure=True)
    with pytest.raises(InsecureConfigError):
        Settings(secret_key=secret, env="production")


def test_good_secret_accepted_and_dev_mode_still_lenient():
    good = "Zq8w3n1PZr7d0yKc5Vb2Lx9TgHs4MeJfAaUo6iWq"
    assert Settings(secret_key=good, cookie_secure=True, env="production").secret_key == good
    with pytest.warns(UserWarning):
        dev = Settings(secret_key="")
    assert len(dev.secret_key) >= 32


# ---------------------------------------------------------------- item 10: tz fields, rep PATCH, inactive reps

def test_tz_on_devices_and_enroll_codes(env):
    hb = heartbeat(m(9))
    hb["tz_offset_min"] = -300
    env.post_ok([hb])
    mgr = env.login()
    dev = next(d for d in mgr.get("/api/v1/mgr/devices").json()["items"] if d["device_id"] == env.device_id)
    assert dev["tz_offset_min"] == -300
    r = mgr.post("/api/v1/mgr/enroll-codes", json={"rep_id": "jimmy"})
    assert r.status_code == 201 and r.json()["tz_offset_min"] == -300
    assert mgr.post("/api/v1/mgr/enroll-codes", json={"rep_id": "craig"}).json()["tz_offset_min"] == -420
    items = mgr.get("/api/v1/mgr/enroll-codes").json()["items"]
    assert {(i["rep_id"], i["tz_offset_min"]) for i in items} == {("jimmy", -300), ("craig", -420)}


def test_patch_rep_and_inactive_rep_devices_not_flagged(env):
    vid = str(uuid.uuid4())
    env.post_ok([transition("LOT_ARRIVE", m(9), vid, "s_alpha"),
                 closed(vid, "s_alpha", m(9), m(9, 12), [], "LOT_ONLY", None)])
    mgr = env.login()
    url = f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}&rep_id=jimmy"
    before = {f["type"] for f in mgr.get(url).json()["items"]}
    assert {"LOT_ONLY", "TRACKING_UNAVAILABLE"} <= before  # no heartbeats at all -> gap flag

    token = mgr.headers["X-CSRF-Token"]
    assert mgr.patch("/api/v1/mgr/reps/jimmy", json={"active": False}, headers={"X-CSRF-Token": ""}).status_code == 403
    assert mgr.patch("/api/v1/mgr/reps/jimmy", json={"tier": "A"}).status_code == 422
    assert mgr.patch("/api/v1/mgr/reps/jimmy", json={"name": "  "}).status_code == 422
    assert mgr.patch("/api/v1/mgr/reps/nobody", json={"active": False}).status_code == 404
    r = mgr.patch("/api/v1/mgr/reps/jimmy", json={"active": False, "name": "Jimmy R."},
                  headers={"X-CSRF-Token": token})
    assert r.status_code == 200, r.text
    assert (r.json()["active"], r.json()["name"]) == (False, "Jimmy R.")
    with env.db() as db:
        row = db.scalars(select(AuditLog).where(AuditLog.action == "rep.patch")).one()
        assert row.target == "rep:jimmy" and row.detail["changes"]["active"] == {"old": True, "new": False}

    after = {f["type"] for f in mgr.get(url).json()["items"]}
    assert after == {"LOT_ONLY"}  # visit review items stay; device/health flags stop
    assert "jimmy" not in {x["rep_id"] for x in mgr.get(f"/api/v1/mgr/today?date={DAY}").json()["reps"]}
    assert mgr.patch("/api/v1/mgr/reps/jimmy", json={"active": True}).json()["active"] is True
    assert "TRACKING_UNAVAILABLE" in {f["type"] for f in mgr.get(url).json()["items"]}


def test_every_flag_and_gap_carries_tz(env):
    env.post_ok([heartbeat(m(8)), ev("HEALTH", m(12), payload={"kind": "MOCK_LOCATION", "detail": None})])
    mgr = env.login()
    items = mgr.get(f"/api/v1/mgr/flags?date_from={DAY}&date_to={DAY}").json()["items"]
    assert items and all(f["tz_offset_min"] == -420 for f in items)
    # Values, not key presence: exactly the mock report and the two heartbeat gaps (07:00-08:00, 08:00-19:00).
    got = sorted((f["type"], f["severity"], f["device_id"], f["start_ms"], f["end_ms"]) for f in items)
    assert got == sorted([
        ("MOCK_LOCATION", "high", None, m(12), m(12)),
        ("TRACKING_UNAVAILABLE", "high", None, m(7), m(8)),
        ("TRACKING_UNAVAILABLE", "high", None, m(8), m(19)),
    ])


# ---------------------------------------------------------------- item 12: Wi-Fi proposal insert race

def test_concurrent_duplicate_wifi_proposal_never_500(env, monkeypatch):
    # Simulate the race: the existence check says "absent" although another writer already inserted it.
    monkeypatch.setattr(wifi_module, "_proposal_exists", lambda *a, **k: False)
    vid = str(uuid.uuid4())
    bssid = "a4:2b:b0:11:22:33"
    for _ in range(2):
        env.post_ok([ev("WIFI_PROPOSAL", m(10), vid, "s_alpha", {"bssids": [bssid]})])
    with env.db() as db:
        assert db.scalar(select(func.count()).select_from(WifiProposal)) == 1
    # Processing continued normally: a second distinct visit still promotes the BSSID.
    env.post_ok([ev("WIFI_PROPOSAL", m(11), str(uuid.uuid4()), "s_alpha", {"bssids": [bssid]})])
    sites = env.client().get("/api/v1/sites", headers={"Authorization": f"Bearer {env.token}"}).json()["sites"]
    assert next(s for s in sites if s["site_id"] == "s_alpha")["wifi"] == [bssid]
