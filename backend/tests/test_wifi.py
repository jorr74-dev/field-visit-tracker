"""Wi-Fi learning: promotion after 2 visits, blacklist > 300 m, locally-administered ignored."""
from __future__ import annotations

import uuid

from app.models import WifiBlacklist

from .conftest import DAY, add_site, ev, local_ms

AP = "a4:2b:b0:11:22:33"  # universally administered (0xa4 & 0x02 == 0)


def _propose(env, site_id, bssids, visit_id=None):
    vid = visit_id or str(uuid.uuid4())
    env.post_ok([ev("WIFI_PROPOSAL", local_ms(DAY, 10), vid, site_id, {"bssids": bssids})])
    return vid


def _sites(env, since=None):
    q = f"?since={since}" if since is not None else ""
    r = env.client().get(f"/api/v1/sites{q}", headers={"Authorization": f"Bearer {env.token}"})
    body = r.json()
    return body["version"], {s["site_id"]: s for s in body["sites"]}


def test_promotion_after_two_distinct_visits(env):
    v0, _ = _sites(env)
    vid = _propose(env, "s_alpha", [AP.upper()])
    _propose(env, "s_alpha", [AP], visit_id=vid)  # same visit again: still one visit
    v1, sites = _sites(env)
    assert sites["s_alpha"]["wifi"] == [] and v1 == v0
    _propose(env, "s_alpha", [AP])
    v2, sites = _sites(env)
    assert sites["s_alpha"]["wifi"] == [AP]
    assert v2 == v0 + 1


def test_blacklist_when_proposed_for_sites_over_300m_apart(env):
    # A far site in jimmy's own territory (batch 4: a device only reports on its own rep's sites).
    add_site(env, "s_far_jimmy", 33.6000, -111.9000)
    _propose(env, "s_alpha", [AP])
    _propose(env, "s_alpha", [AP])
    _, sites = _sites(env)
    assert sites["s_alpha"]["wifi"] == [AP]
    v_before, _ = _sites(env)
    _propose(env, "s_far_jimmy", [AP])  # ~11 km away: a hotspot / the rep's phone
    v_after, sites = _sites(env)
    assert all(AP not in s["wifi"] for s in sites.values())
    assert v_after == v_before + 1
    with env.db() as db:
        assert db.get(WifiBlacklist, AP) is not None
    # Never promoted again once blacklisted
    _propose(env, "s_alpha", [AP])
    _propose(env, "s_alpha", [AP])
    _, sites = _sites(env)
    assert sites["s_alpha"]["wifi"] == []


def test_neighbouring_sites_within_300m_not_blacklisted(env):
    _propose(env, "s_alpha", [AP])
    _propose(env, "s_beta", [AP])  # ~111 m apart: same plaza, legitimately visible from both
    with env.db() as db:
        assert db.get(WifiBlacklist, AP) is None


def test_locally_administered_bssid_ignored(env):
    local = "02:11:22:33:44:55"  # 0x02 bit set
    also_local = "da:a1:19:00:00:01"  # 0xda & 0x02 != 0 (randomised MAC)
    v0, _ = _sites(env)
    for _ in range(3):
        _propose(env, "s_alpha", [local, also_local])
    v1, sites = _sites(env)
    assert sites["s_alpha"]["wifi"] == []
    assert v1 == v0
