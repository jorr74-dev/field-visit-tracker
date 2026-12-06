"""Shared fixtures: a fresh app + temp SQLite file per test, fake clock, event builders."""
from __future__ import annotations

import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Optional

import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.services import accounts
from app.services.sites import import_sites
from app.settings import Settings

TZ = -420
DAY = "2026-11-18"  # a Wednesday (ISO weekday 3), inside the default work days
ADMIN_PW = "admin-password-123"
MGR_PW = "manager-password-123"

FORBIDDEN_KEY_PARTS = ("sale", "revenue", "dollar", "pace", "threshold", "action", "amount", "price")

SITES: list[dict[str, Any]] = [
    {"site_id": "s_alpha", "name": "Alpha Salon", "address": "1 Main St", "city": "Scottsdale", "state": "AZ",
     "zip": "85260", "tier": "A", "rep_id": "jimmy", "lat": 33.5000, "lon": -111.9000, "entrance": None,
     "footprint": None, "footprint_quality": "NONE", "footprint_source": None, "lot_radius_m": 120,
     "inside_radius_m": 25, "wifi": [], "active": True,
     # Financial junk from an upstream file must be dropped on import:
     "sales_ytd": 12345.67, "revenue": 999, "action": "call owner", "pace": 1.2},
    {"site_id": "s_beta", "name": "Beta Spa", "address": "3 Main St", "city": "Scottsdale", "state": "AZ",
     "zip": "85260", "tier": "B", "rep_id": "jimmy", "lat": 33.5010, "lon": -111.9000,  # ~111 m from alpha
     "footprint_quality": "NONE", "lot_radius_m": 120, "inside_radius_m": 25, "wifi": [], "active": True},
    {"site_id": "s_far", "name": "Far Store", "address": "99 North Rd", "city": "Scottsdale", "state": "AZ",
     "zip": "85255", "tier": "C", "rep_id": "craig", "lat": 33.6000, "lon": -111.9000,  # ~11 km away
     "footprint_quality": "NONE", "lot_radius_m": 120, "inside_radius_m": 25, "wifi": [], "active": True},
]


def local_ms(day: str, hh: int, mm: int = 0, ss: int = 0, tz: int = TZ) -> int:
    d = datetime.fromisoformat(day).replace(hour=hh, minute=mm, second=ss,
                                            tzinfo=timezone(timedelta(minutes=tz)))
    return int(d.timestamp() * 1000)


class Clock:
    def __init__(self, ms: int) -> None:
        self.ms = ms

    def __call__(self) -> int:
        return self.ms


# ---------------------------------------------------------------- event builders

def ev(type_: str, t_ms: int, visit_id: Optional[str] = None, site_id: Optional[str] = None,
       payload: Optional[dict[str, Any]] = None, tz: int = TZ, event_id: Optional[str] = None) -> dict[str, Any]:
    return {"event_id": event_id or str(uuid.uuid4()), "type": type_, "t_ms": t_ms, "tz_offset_min": tz,
            "visit_id": visit_id, "site_id": site_id, "payload": payload if payload is not None else {}}


def transition(kind: str, t_ms: int, visit_id: str, site_id: str, score: Optional[float] = None,
               candidates: Optional[list[dict[str, Any]]] = None) -> dict[str, Any]:
    return ev("TRANSITION", t_ms, visit_id, site_id,
              {"kind": kind, "detected_at_ms": t_ms + 30_000, "score": score, "candidates": candidates or []})


def closed(visit_id: str, site_id: str, arrive: int, depart: int, intervals: list[list[int]], status: str,
           confidence: Optional[float], ambiguous: bool = False, candidates: Optional[list[dict[str, Any]]] = None,
           gap_seconds: int = 0, signals: tuple[str, ...] = ("geo", "gnss")) -> dict[str, Any]:
    inside = sum((b - a) // 1000 for a, b in intervals)
    return ev("VISIT_CLOSED", depart, visit_id, site_id, {
        "lot_arrive_ms": arrive, "lot_depart_ms": depart, "inside_intervals": intervals,
        "inside_seconds": inside, "lot_seconds": (depart - arrive) // 1000, "status": status,
        "confidence": confidence, "signals_used": list(signals), "ambiguous": ambiguous,
        "candidates": candidates or [], "gap_seconds": gap_seconds})


def heartbeat(t_ms: int, **over: Any) -> dict[str, Any]:
    p = {"battery_pct": 81, "location_enabled": True, "fine_permission": True, "background_permission": True,
         "battery_optimization_exempt": True, "tracking_active": True, "in_work_window": True,
         "sampling_mode": "FAR", "app_version": "0.1.0", "queue_depth": 0}
    p.update(over)
    return ev("HEARTBEAT", t_ms, None, None, p)


def full_visit(visit_id: str, site_id: str, arrive: int, enter: Optional[int], exit_: Optional[int], depart: int,
               status: str, confidence: Optional[float] = 0.86, **kw: Any) -> list[dict[str, Any]]:
    evs = [transition("LOT_ARRIVE", arrive, visit_id, site_id)]
    intervals: list[list[int]] = []
    if enter is not None and exit_ is not None:
        evs.append(transition("INSIDE_ENTER", enter, visit_id, site_id, score=confidence))
        evs.append(transition("INSIDE_EXIT", exit_, visit_id, site_id, score=0.2))
        intervals = [[enter, exit_]]
    evs.append(transition("LOT_DEPART", depart, visit_id, site_id))
    evs.append(closed(visit_id, site_id, arrive, depart, intervals, status, confidence, **kw))
    return evs


# ---------------------------------------------------------------- environment

class Env:
    def __init__(self, tmp_path: Path) -> None:
        tmp_path.mkdir(parents=True, exist_ok=True)
        self.clock = Clock(local_ms(DAY, 6, 0))
        self.settings = Settings(database_url=f"sqlite:///{(tmp_path / 'test.sqlite').as_posix()}",
                                 secret_key="test-secret-key", clock=self.clock)
        self.app = create_app(self.settings)
        now = self.clock()
        with self.db() as db:
            accounts.create_user(db, "admin", ADMIN_PW, "admin", now)
            accounts.create_user(db, "mgr", MGR_PW, "manager", now)
            accounts.create_rep(db, "jimmy", "Jimmy", now)
            accounts.create_rep(db, "craig", "Craig", now)
            import_sites(db, SITES, now)
            db.commit()
        # Jimmy's tablet enrolls at 06:00 local, then the clock moves to the end of the work day.
        dev = self.enroll("jimmy")
        self.device_id = dev["device_id"]
        self.token = dev["token"]
        self.clock.ms = local_ms(DAY, 20, 0)

    def db(self):
        return self.app.state.sessionmaker()

    def client(self) -> TestClient:
        return TestClient(self.app)

    def login(self, username: str = "mgr", password: str = MGR_PW) -> TestClient:
        c = TestClient(self.app)
        r = c.post("/api/v1/auth/login", json={"username": username, "password": password})
        assert r.status_code == 200, r.text
        c.headers["X-CSRF-Token"] = r.json()["csrf_token"]
        return c

    def new_code(self, rep_id: str = "jimmy") -> str:
        with self.db() as db:
            code, _ = accounts.create_enroll_code(db, rep_id, "test", self.clock())
            db.commit()
        return code

    def enroll(self, rep_id: str = "jimmy") -> dict[str, Any]:
        r = self.client().post("/api/v1/device/enroll", json={
            "enroll_code": self.new_code(rep_id), "device_label": "Galaxy Tab A9", "app_version": "0.1.0"})
        assert r.status_code == 200, r.text
        return r.json()

    def post(self, events: list[dict[str, Any]], token: Optional[str] = None) -> Any:
        return self.client().post("/api/v1/events/batch",
                                  headers={"Authorization": f"Bearer {token or self.token}"},
                                  json={"batch_id": str(uuid.uuid4()), "sent_at_ms": self.clock(), "events": events})

    def post_ok(self, events: list[dict[str, Any]], token: Optional[str] = None) -> dict[str, Any]:
        r = self.post(events, token)
        assert r.status_code == 200, r.text
        body = r.json()
        assert body["rejected"] == [], body
        return body

    def close(self) -> None:
        self.app.state.engine.dispose()


@pytest.fixture
def env(tmp_path: Path):
    e = Env(tmp_path / "env")
    yield e
    e.close()


@pytest.fixture
def make_env(tmp_path: Path):
    made: list[Env] = []

    def _make(name: str) -> Env:
        e = Env(tmp_path / name)
        made.append(e)
        return e

    yield _make
    for e in made:
        e.close()


def add_site(env: "Env", site_id: str, lat: float, lon: float, rep_id: str = "jimmy", **extra: Any) -> None:
    """Create a site in a rep's territory (devices may only report on their own rep's sites)."""
    with env.db() as db:
        res = import_sites(db, [{"site_id": site_id, "name": f"Site {site_id}", "address": "x", "tier": "C",
                                 "rep_id": rep_id, "lat": lat, "lon": lon, "lot_radius_m": 120,
                                 "inside_radius_m": 25, "active": True, **extra}], env.clock())
        db.commit()
    assert res["errors"] == []


def assert_no_financial_keys(obj: Any) -> None:
    if isinstance(obj, dict):
        for k, v in obj.items():
            low = k.lower()
            assert not any(p in low for p in FORBIDDEN_KEY_PARTS), f"forbidden key {k!r}"
            assert_no_financial_keys(v)
    elif isinstance(obj, list):
        for v in obj:
            assert_no_financial_keys(v)
