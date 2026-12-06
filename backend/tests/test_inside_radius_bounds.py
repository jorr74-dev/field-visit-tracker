"""Site import and manager PATCH must accept exactly the inside-radius range the tablet engine honours
(SiteJson.kt clamps inside_radius_m to 3..300), so the dashboard never shows a value the tablet ignores."""
from __future__ import annotations

import pytest

from app.services import sites as sites_svc
from app.services.sites import import_sites


def _row(sid, inside, lot=400):
    return {"site_id": sid, "name": f"Site {sid}", "address": "x", "tier": "C", "rep_id": "jimmy",
            "lat": 33.45, "lon": -112.07, "lot_radius_m": lot, "inside_radius_m": inside, "active": True}


def _import(env, row):
    with env.db() as db:
        res = import_sites(db, [row], env.clock())
        db.commit()
    return res


def test_range_constants_match_the_engine():
    assert (sites_svc.INSIDE_RADIUS_MIN_M, sites_svc.INSIDE_RADIUS_MAX_M) == (3.0, 300.0)


@pytest.mark.parametrize("inside", [3, 3.0, 25, 300])
def test_import_accepts_the_engine_range(env, inside):
    res = _import(env, _row(f"ok_{inside}", inside))
    assert res["errors"] == []


@pytest.mark.parametrize("inside", [1, 2.99, 300.01, 400, 500])
def test_import_rejects_values_the_engine_would_clamp(env, inside):
    res = _import(env, _row(f"bad_{inside}", inside))
    assert len(res["errors"]) == 1 and "inside_radius_m" in res["errors"][0]


def test_import_rejects_inside_not_smaller_than_lot(env):
    res = _import(env, _row("bad_lot", 120, lot=120))
    assert len(res["errors"]) == 1 and "smaller than lot_radius_m" in res["errors"][0]


@pytest.mark.parametrize("inside,code", [(3, 200), (300, 200), (2.99, 422), (300.01, 422)])
def test_manager_patch_uses_the_same_bounds(env, inside, code):
    assert _import(env, _row("p1", 25))["errors"] == []
    mgr = env.login()
    r = mgr.patch("/api/v1/mgr/sites/p1", json={"inside_radius_m": inside})
    assert r.status_code == code
