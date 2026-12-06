"""M6 cross-component contract test: real batch bodies from the Kotlin engine's WireFormat (via the
simulator) are POSTed unmodified. Any rejection here is an integration finding, not a fixture bug."""
from __future__ import annotations

import json
from collections import defaultdict
from pathlib import Path
from typing import Any

import pytest
from sqlalchemy import select

from app.models import Visit
from app.services.sites import import_sites

FIXTURES = Path(__file__).parent / "fixtures"
FALLBACK_POINT = (33.5812108, -111.8788535)  # contract example site, used only if a fixture has no samples

# scenario -> [(status, inside interval count, ambiguous)] in lot_arrive order
EXPECTED: dict[str, list[tuple[str, int, bool]]] = {
    "a": [("CONFIRMED", 1, False)],                              # normal visit
    "b": [("LOT_ONLY", 0, False)],                               # loiter in the lot
    "d": [("UNVERIFIED", 1, True)],                              # ambiguous plaza
    "f": [("CONFIRMED", 2, False)],                              # step out to the car and back in
    "h": [("TRACKING_GAP", 1, False), ("CONFIRMED", 1, False)],  # gap closes visit 1, then a second visit
}

# scenario -> [(site_id, confidence, lot_depart_ms)] as written by the simulator's VISIT_CLOSED events
PINNED: dict[str, list[tuple[str, float, int]]] = {
    "a": [("site_a", 0.805, 1795002490000)],
    "b": [("site_a", 0.007, 1795001525000)],
    "d": [("site_p1", 0.759, 1795001880000)],
    "f": [("site_a", 0.773, 1795002255000)],
    "h": [("site_a", 0.836, 1795000910000), ("site_a", 0.714, 1795004359000)],
}


def _sites_for(body: dict[str, Any]) -> list[dict[str, Any]]:
    """Create a site for every simulator site_id (event or candidate), placed at the mean of its own
    TRACK_SAMPLE fixes; candidate-only sites sit ~45 m north per extra site (plaza neighbours)."""
    ids: set[str] = set()
    pts: dict[str, list[tuple[float, float]]] = defaultdict(list)
    for e in body["events"]:
        if e.get("site_id"):
            ids.add(e["site_id"])
        for c in (e.get("payload") or {}).get("candidates") or []:
            ids.add(c["site_id"])
        if e["type"] == "TRACK_SAMPLE":
            pts[e["site_id"]].append((e["payload"]["lat"], e["payload"]["lon"]))
    every = [p for v in pts.values() for p in v]
    base = (sum(p[0] for p in every) / len(every), sum(p[1] for p in every) / len(every)) if every else FALLBACK_POINT
    sites = []
    for i, sid in enumerate(sorted(ids)):
        own = pts.get(sid)
        if own:
            lat, lon = sum(p[0] for p in own) / len(own), sum(p[1] for p in own) / len(own)
        else:
            lat, lon = base[0] + 0.0004 * (i + 1), base[1]
        sites.append({"site_id": sid, "name": f"Sim {sid}", "address": "sim", "tier": "B", "rep_id": "jimmy",
                      "lat": lat, "lon": lon, "lot_radius_m": 120, "inside_radius_m": 25, "active": True})
    return sites


@pytest.mark.parametrize("scenario", sorted(EXPECTED))
def test_simulator_batch_is_accepted_unmodified(make_env, scenario):
    raw = (FIXTURES / f"sim_{scenario}_events.json").read_text(encoding="utf-8")
    body = json.loads(raw)
    env = make_env(f"sim_{scenario}")
    with env.db() as db:
        res = import_sites(db, _sites_for(body), env.clock())
        db.commit()
    assert res["errors"] == []
    env.clock.ms = body["sent_at_ms"] + 60_000  # server receives the batch shortly after it was sent

    auth = {"Authorization": f"Bearer {env.token}"}
    # Send the exact bytes from the fixture file (no re-serialisation).
    r = env.client().post("/api/v1/events/batch", headers={**auth, "Content-Type": "application/json"},
                          content=raw.encode("utf-8"))
    assert r.status_code == 200, r.text
    result = r.json()
    assert result["rejected"] == [], result["rejected"][:5]
    assert result["accepted"] == len(body["events"]) and result["duplicates"] == 0

    with env.db() as db:
        visits = sorted(db.scalars(select(Visit)).all(), key=lambda v: v.lot_arrive_ms)
        got = [(v.status, len(v.inside_intervals), bool(v.ambiguous)) for v in visits]
        closes = [e for e in body["events"] if e["type"] == "VISIT_CLOSED"]
        for v in visits:
            close_ev = next(e for e in closes if e["visit_id"] == v.visit_id)
            c = close_ev["payload"]
            assert v.inside_seconds == c["inside_seconds"] and v.lot_arrive_ms == c["lot_arrive_ms"]
            # Review F3 item 13: site id, confidence and departure come through unchanged.
            assert v.site_id == close_ev["site_id"]
            assert v.confidence == c["confidence"]
            assert v.lot_depart_ms == c["lot_depart_ms"]
            assert v.local_date == "2026-11-18"
        pinned = [(v.site_id, v.confidence, v.lot_depart_ms) for v in visits]
    assert got == EXPECTED[scenario]
    assert pinned == PINNED[scenario]

    # Re-delivering the same batch (outbox retry) is fully idempotent.
    r = env.client().post("/api/v1/events/batch", headers={**auth, "Content-Type": "application/json"},
                          content=raw.encode("utf-8"))
    assert r.json() == {"accepted": 0, "duplicates": len(body["events"]), "rejected": []}
