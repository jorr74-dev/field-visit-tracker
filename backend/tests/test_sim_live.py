"""Orchestrator contract check: every scenario the CURRENT simulator writes is POSTed unmodified.

Run with ECVT_SIM_DIR pointing at a fresh `sim --out <dir>` output (one sub-directory per scenario, each with
events.json). Skipped when the variable is not set, so the normal suite does not depend on a Gradle run.
"""
from __future__ import annotations

import json
import os
from pathlib import Path

import pytest
from sqlalchemy import select

from app.models import Visit
from app.services.sites import import_sites

from .test_sim_fixtures import _sites_for

SIM_DIR = os.environ.get("ECVT_SIM_DIR")
SCENARIOS = sorted(p.name for p in Path(SIM_DIR).iterdir() if (p / "events.json").is_file()) if SIM_DIR else []

pytestmark = pytest.mark.skipif(not SIM_DIR, reason="ECVT_SIM_DIR not set")


def _load(scenario: str) -> tuple[str, dict]:
    raw = (Path(SIM_DIR) / scenario / "events.json").read_text(encoding="utf-8")
    return raw, json.loads(raw)


def test_new_discriminators_are_present_in_the_generated_set():
    """The features added on Nov 22 must actually appear in what the simulator wrote."""
    signals, sources, kinds = set(), set(), set()
    for s in SCENARIOS:
        for e in _load(s)[1]["events"]:
            p = e.get("payload") or {}
            kinds.add(e["type"])
            if e["type"] == "VISIT_CLOSED":
                signals.update(p.get("signals_used") or [])
            if e["type"] == "WIFI_PROPOSAL":
                sources.add(p.get("source"))
    assert "tablet_use" in signals, signals
    assert "TABLET_IN_USE" in sources, sources
    assert {"TRANSITION", "VISIT_CLOSED", "TRACK_SAMPLE"} <= kinds


@pytest.mark.parametrize("scenario", SCENARIOS)
def test_current_simulator_output_is_accepted_unmodified(make_env, scenario):
    raw, body = _load(scenario)
    env = make_env(f"live_{scenario}")
    with env.db() as db:
        res = import_sites(db, _sites_for(body), env.clock())
        db.commit()
    assert res["errors"] == []
    env.clock.ms = body["sent_at_ms"] + 60_000

    auth = {"Authorization": f"Bearer {env.token}", "Content-Type": "application/json"}
    events = body["events"]
    if len(events) <= 500:
        # exact bytes as written by the simulator
        r = env.client().post("/api/v1/events/batch", headers=auth, content=raw.encode("utf-8"))
        assert r.status_code == 200, r.text
        results = [r.json()]
    else:
        # The server caps a batch at 500 events and the app's outbox uploads in chunks; the simulator writes
        # one file. Split it the way the outbox would (events themselves are untouched).
        results = []
        for i in range(0, len(events), 400):
            chunk = {"batch_id": f"{body['batch_id'][:-4]}{i:04d}", "sent_at_ms": body["sent_at_ms"],
                     "events": events[i:i + 400]}
            r = env.client().post("/api/v1/events/batch", headers=auth, json=chunk)
            assert r.status_code == 200, r.text
            results.append(r.json())
    for result in results:
        assert result["rejected"] == [], result["rejected"][:5]
    assert sum(x["accepted"] for x in results) == len(events)

    closes = {e["visit_id"]: e for e in body["events"] if e["type"] == "VISIT_CLOSED"}
    with env.db() as db:
        visits = {v.visit_id: v for v in db.scalars(select(Visit)).all()}
        assert set(closes) <= set(visits)
        for vid, e in closes.items():
            v, c = visits[vid], e["payload"]
            assert v.status == c["status"], (vid, v.status, c["status"])
            assert v.inside_seconds == c["inside_seconds"]
            assert v.site_id == e["site_id"]
            assert sorted(v.signals_used or []) == sorted(c["signals_used"])
        # no visit is left OPEN when the simulator closed everything it opened
        opened = {e["visit_id"] for e in body["events"] if e["type"] == "TRANSITION"}
        if opened <= set(closes):
            assert [v.visit_id for v in visits.values() if v.status == "OPEN"] == []
