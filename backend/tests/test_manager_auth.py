"""Manager auth: login/logout/me, rate limit, role enforcement, CSRF, cookie attributes."""
from __future__ import annotations

from fastapi.testclient import TestClient

from .conftest import ADMIN_PW, MGR_PW


def test_login_me_logout(env):
    c = TestClient(env.app)
    assert c.get("/api/v1/auth/me").status_code == 401
    r = c.post("/api/v1/auth/login", json={"username": "MGR", "password": MGR_PW})
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["user"]["username"] == "mgr" and body["user"]["role"] == "manager"
    assert "password_hash" not in body["user"]
    cookie = r.headers["set-cookie"].lower()
    assert "httponly" in cookie and "samesite=lax" in cookie and "secure" not in cookie
    csrf = body["csrf_token"]
    me = c.get("/api/v1/auth/me")
    assert me.status_code == 200 and me.json()["csrf_token"] == csrf
    # logout needs CSRF
    assert c.post("/api/v1/auth/logout").status_code == 403
    assert c.post("/api/v1/auth/logout", headers={"X-CSRF-Token": csrf}).status_code == 200
    c.cookies.clear()
    assert c.get("/api/v1/auth/me").status_code == 401


def test_logged_out_session_cookie_is_dead(env):
    c = TestClient(env.app)
    r = c.post("/api/v1/auth/login", json={"username": "mgr", "password": MGR_PW})
    raw = c.cookies.get("ecvt_session")
    csrf = r.json()["csrf_token"]
    c.post("/api/v1/auth/logout", headers={"X-CSRF-Token": csrf})
    c2 = TestClient(env.app, cookies={"ecvt_session": raw})
    assert c2.get("/api/v1/mgr/today").status_code == 401


def test_bad_password_and_rate_limit(env):
    c = TestClient(env.app)
    for _ in range(5):
        r = c.post("/api/v1/auth/login", json={"username": "mgr", "password": "wrong-password!"})
        assert r.status_code == 401
    # Delayed (not locked): after the 5th failure the next attempt must wait 15 s, even with the right password
    r = c.post("/api/v1/auth/login", json={"username": "mgr", "password": MGR_PW})
    assert r.status_code == 429 and r.headers["Retry-After"] == "15"
    # Unknown user gets the same 401 as a wrong password
    assert c.post("/api/v1/auth/login", json={"username": "ghost", "password": "x"}).status_code == 401
    # The 15 s delay passes: the right password works again
    env.clock.ms += 16_000
    assert c.post("/api/v1/auth/login", json={"username": "mgr", "password": MGR_PW}).status_code == 200


def test_secure_cookie_when_configured(env):
    env.settings.cookie_secure = True
    r = TestClient(env.app).post("/api/v1/auth/login", json={"username": "mgr", "password": MGR_PW})
    assert "secure" in r.headers["set-cookie"].lower()


def test_device_token_cannot_reach_manager_api(env):
    c = env.client()
    h = {"Authorization": f"Bearer {env.token}"}
    for path in ("/api/v1/mgr/today", "/api/v1/mgr/visits", "/api/v1/mgr/sites", "/api/v1/mgr/users",
                 "/api/v1/mgr/devices", "/api/v1/mgr/config", "/api/v1/auth/me"):
        assert c.get(path, headers=h).status_code == 401, path


def test_manager_cannot_hit_admin_only(env):
    mgr = env.login()
    assert mgr.get("/api/v1/mgr/users").status_code == 403
    r = mgr.post("/api/v1/mgr/users", json={"username": "newbie", "password": "long-enough-pw", "role": "manager"})
    assert r.status_code == 403
    assert mgr.patch("/api/v1/mgr/users/1", json={"active": False}).status_code == 403
    admin = env.login("admin", ADMIN_PW)
    assert admin.get("/api/v1/mgr/users").status_code == 200
    r = admin.post("/api/v1/mgr/users", json={"username": "craig", "password": "long-enough-pw", "role": "manager"})
    assert r.status_code == 201, r.text
    assert r.json()["role"] == "manager"
    r = admin.post("/api/v1/mgr/users", json={"username": "craig", "password": "long-enough-pw", "role": "manager"})
    assert r.status_code == 409
    r = admin.post("/api/v1/mgr/users", json={"username": "x2", "password": "short", "role": "manager"})
    assert r.status_code == 422
    assert env.login("craig", "long-enough-pw").get("/api/v1/mgr/today").status_code == 200


def test_csrf_required_on_state_changes(env):
    mgr = env.login()
    token = mgr.headers.pop("X-CSRF-Token")
    assert mgr.get("/api/v1/mgr/reps").status_code == 200  # reads need no CSRF
    assert mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}).status_code == 403
    r = mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}, headers={"X-CSRF-Token": "f" * 64})
    assert r.status_code == 403
    assert mgr.put("/api/v1/mgr/config", json={}).status_code == 403
    assert mgr.patch("/api/v1/mgr/sites/s_alpha", json={"active": False}).status_code == 403
    # Token from another session is not accepted
    other = env.login()
    other_token = other.headers["X-CSRF-Token"]
    assert other_token != token
    r = mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}, headers={"X-CSRF-Token": other_token})
    assert r.status_code == 403
    r = mgr.post("/api/v1/mgr/reps", json={"rep_id": "maria", "name": "Maria"}, headers={"X-CSRF-Token": token})
    assert r.status_code == 201, r.text
    assert r.json()["rep_id"] == "maria"
