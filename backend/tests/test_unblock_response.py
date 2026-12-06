"""The admin hotspot unblock returns the sites that got the network back (`restored_site_ids`), so the
dashboard does not have to guess from the page it is on. The older keys stay as they were."""
from __future__ import annotations

import uuid

from sqlalchemy import select

from app.models import AuditLog, Site

from .conftest import ADMIN_PW, DAY, add_site, ev, local_ms

HB = "a4:2b:b0:aa:bb:30"


def _wifi(site, bssids, source=None):
    p = {"bssids": bssids}
    if source is not None:
        p["source"] = source
    return ev("WIFI_PROPOSAL", local_ms(DAY, 10), str(uuid.uuid4()), site, p)


def _block(env):
    """HB is learned at alpha by tablet use, then reported ~200 m away: blocked as jimmy's own hotspot."""
    add_site(env, "s_200", 33.5018, -111.9000)
    env.post_ok([_wifi("s_alpha", [HB], source="TABLET_IN_USE")])
    env.post_ok([_wifi("s_200", [HB], source="TABLET_IN_USE")])
    env.clock.ms += 60_000


def test_unblock_response_lists_every_restored_site(env):
    _block(env)
    admin = env.login("admin", ADMIN_PW)
    r = admin.delete(f"/api/v1/mgr/reps/jimmy/wifi-blocks/{HB}")
    assert r.status_code == 200, r.text
    body = r.json()
    assert body == {"rep_id": "jimmy", "bssid": HB, "unblocked": True, "restored_site_ids": ["s_200", "s_alpha"]}
    with env.db() as db:
        # The response names exactly the sites that now carry the network, and matches the audit row.
        have = sorted(s.site_id for s in db.scalars(select(Site)).all() if HB in (s.wifi or []))
        row = db.scalars(select(AuditLog).where(AuditLog.action == "wifi.rep_unblock_restore")).one()
    assert have == body["restored_site_ids"] == row.detail["site_ids"]


def test_unblock_response_has_an_empty_list_when_nothing_is_restored(env):
    """The block exists but no stored report justifies any site: the key is present and empty."""
    _block(env)
    with env.db() as db:  # drop the stored reports, as a purge of the rep's tracking data would
        from app.models import WifiProposal
        for p in db.scalars(select(WifiProposal).where(WifiProposal.bssid == HB)).all():
            db.delete(p)
        db.commit()
    admin = env.login("admin", ADMIN_PW)
    r = admin.delete(f"/api/v1/mgr/reps/jimmy/wifi-blocks/{HB}")
    assert r.status_code == 200, r.text
    assert r.json() == {"rep_id": "jimmy", "bssid": HB, "unblocked": True, "restored_site_ids": []}
    with env.db() as db:
        assert db.scalars(select(AuditLog).where(AuditLog.action == "wifi.rep_unblock_restore")).all() == []
        assert all(HB not in (s.wifi or []) for s in db.scalars(select(Site)).all())
