"""Batch ingest: idempotency, validation, visit lifecycle, convergence, REP_CONFIRM, ownership."""
from __future__ import annotations

import random
import uuid

from sqlalchemy import func, select

from app.models import Event, Visit

from .conftest import DAY, add_site, closed, ev, full_visit, heartbeat, local_ms, transition


def _visit(env, vid):
    mgr = env.login()
    r = mgr.get(f"/api/v1/mgr/visits/{vid}")
    assert r.status_code == 200, r.text
    return r.json()


def test_batch_idempotent_on_event_id(env):
    vid = str(uuid.uuid4())
    events = [transition("LOT_ARRIVE", local_ms(DAY, 9), vid, "s_alpha"), heartbeat(local_ms(DAY, 9, 1))]
    r1 = env.post_ok(events)
    assert r1 == {"accepted": 2, "duplicates": 0, "rejected": []}
    r2 = env.post_ok(events)
    assert r2 == {"accepted": 0, "duplicates": 2, "rejected": []}
    # Duplicate inside one batch
    hb = heartbeat(local_ms(DAY, 9, 2))
    r3 = env.post_ok([hb, hb])
    assert r3 == {"accepted": 1, "duplicates": 1, "rejected": []}
    with env.db() as db:
        assert db.scalar(select(func.count()).select_from(Event)) == 3
        assert db.scalar(select(func.count()).select_from(Visit)) == 1


def test_t_ms_untouched_and_received_at_separate(env):
    t = local_ms(DAY, 9, 13, 7) + 123
    e = heartbeat(t)
    env.post_ok([e])
    with env.db() as db:
        row = db.get(Event, e["event_id"])
        assert row.t_ms == t
        assert row.received_at_ms == env.clock()
        assert "lat" not in row.payload and "lon" not in row.payload


def test_open_until_visit_closed_then_confirmed(env):
    vid = str(uuid.uuid4())
    arrive, enter = local_ms(DAY, 10, 0), local_ms(DAY, 10, 2)
    exit_, depart = local_ms(DAY, 10, 32), local_ms(DAY, 10, 35)
    env.post_ok([transition("LOT_ARRIVE", arrive, vid, "s_alpha"),
                 transition("INSIDE_ENTER", enter, vid, "s_alpha", score=0.8)])
    v = _visit(env, vid)["visit"]
    assert v["status"] == "OPEN"
    assert v["lot_arrive_ms"] == arrive and v["lot_depart_ms"] is None
    assert v["inside_intervals"] == [[enter, None]]
    assert v["local_date"] == DAY

    env.post_ok([transition("INSIDE_EXIT", exit_, vid, "s_alpha", score=0.2),
                 transition("LOT_DEPART", depart, vid, "s_alpha")])
    v = _visit(env, vid)["visit"]
    assert v["status"] == "OPEN"  # still OPEN until VISIT_CLOSED
    assert v["inside_intervals"] == [[enter, exit_]]
    assert v["inside_seconds"] == 30 * 60
    assert v["lot_seconds"] == 35 * 60

    env.post_ok([closed(vid, "s_alpha", arrive, depart, [[enter, exit_]], "CONFIRMED", 0.86)])
    d = _visit(env, vid)
    v = d["visit"]
    assert v["status"] == "CONFIRMED"
    assert v["inside_seconds"] == 1800 and v["lot_seconds"] == 2100
    assert v["confidence"] == 0.86 and v["signals_used"] == ["geo", "gnss"]
    assert v["corrected"] is False
    assert len(d["transitions"]) == 4


def test_out_of_order_and_duplicate_delivery_converge(make_env):
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 11, 0)
    events = full_visit(vid, "s_alpha", arrive, arrive + 120_000, arrive + 1_500_000, arrive + 1_800_000,
                        "CONFIRMED", 0.9)
    events.insert(2, ev("TRACK_SAMPLE", arrive + 300_000, vid, "s_alpha",
                        {"lat": 33.5, "lon": -111.9, "accuracy_m": 6.0, "speed_mps": 0.1, "score": 0.9,
                         "state": "INSIDE"}))
    a = make_env("in_order")
    a.post_ok(events)

    b = make_env("shuffled")
    shuffled = list(events)
    random.Random(7).shuffle(shuffled)
    # Deliver one at a time in shuffled order, re-sending earlier ones as duplicates.
    for i, e in enumerate(shuffled):
        b.post_ok(shuffled[: i + 1][-2:])
    b.post_ok(list(reversed(events)))

    def view(env):
        with env.db() as db:
            v = db.get(Visit, vid)
            return {k: getattr(v, k) for k in ("site_id", "lot_arrive_ms", "lot_depart_ms", "inside_intervals",
                                               "inside_seconds", "lot_seconds", "status", "confidence",
                                               "signals_used", "ambiguous", "candidates", "gap_seconds",
                                               "gap_intervals", "tz_offset_min", "local_date", "corrected")}

    assert view(a) == view(b)
    assert view(a)["status"] == "CONFIRMED"
    with b.db() as db:
        assert db.scalar(select(func.count()).select_from(Visit)) == 1


def test_close_arriving_before_transitions_still_converges(env):
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 12, 0)
    evs = full_visit(vid, "s_alpha", arrive, arrive + 60_000, arrive + 900_000, arrive + 960_000, "CONFIRMED", 0.8)
    env.post_ok([evs[-1]])  # VISIT_CLOSED first
    v1 = _visit(env, vid)["visit"]
    env.post_ok(evs[:-1])
    v2 = _visit(env, vid)["visit"]
    for k in ("status", "inside_seconds", "lot_seconds", "inside_intervals", "lot_arrive_ms", "lot_depart_ms"):
        assert v1[k] == v2[k]
    assert v2["status"] == "CONFIRMED"


def test_lot_only_visit(env):
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 13, 0)
    env.post_ok(full_visit(vid, "s_beta", arrive, None, None, arrive + 12 * 60_000, "LOT_ONLY", None))
    v = _visit(env, vid)["visit"]
    assert v["status"] == "LOT_ONLY"
    assert v["inside_seconds"] == 0 and v["lot_seconds"] == 720
    assert v["inside_intervals"] == []
    assert v["flags"] == ["LOT_ONLY"]


def test_tracking_gap_visit(env):
    vid = str(uuid.uuid4())
    arrive, enter, gap = local_ms(DAY, 14, 0), local_ms(DAY, 14, 1), local_ms(DAY, 14, 20)
    close_at = gap  # closed at the last good fix
    env.post_ok([
        transition("LOT_ARRIVE", arrive, vid, "s_alpha"),
        transition("INSIDE_ENTER", enter, vid, "s_alpha", score=0.8),
        transition("GAP_START", gap, vid, "s_alpha"),
        closed(vid, "s_alpha", arrive, close_at, [[enter, gap]], "TRACKING_GAP", 0.8, gap_seconds=2700),
    ])
    d = _visit(env, vid)
    v = d["visit"]
    assert v["status"] == "TRACKING_GAP"
    assert v["gap_seconds"] == 2700
    assert v["gap_intervals"] == [[gap, None]]
    assert v["flags"] == []  # missing telemetry is not a missed visit
    day = env.login().get(f"/api/v1/mgr/reps/jimmy/day?date={DAY}").json()
    assert any(g["kind"] == "TRACKING_GAP" and g["visit_id"] == vid for g in day["gaps"])


def _ambiguous_close(vid, arrive):
    cands = [{"site_id": "s_alpha", "score": 0.81, "distance_m": 20.0},
             {"site_id": "s_beta", "score": 0.76, "distance_m": 40.0}]
    return closed(vid, "s_alpha", arrive, arrive + 1_800_000, [[arrive + 60_000, arrive + 1_500_000]],
                  "UNVERIFIED", 0.85, ambiguous=True, candidates=cands)


def test_rep_confirm_resolves_ambiguous_and_reevaluates(env):
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 15, 0)
    env.post_ok([transition("LOT_ARRIVE", arrive, vid, "s_alpha"), _ambiguous_close(vid, arrive)])
    v = _visit(env, vid)["visit"]
    assert v["status"] == "UNVERIFIED" and v["ambiguous"] is True
    env.post_ok([ev("REP_CONFIRM", arrive + 1_900_000, vid, "s_beta", {"note": None})])
    v = _visit(env, vid)["visit"]
    assert v["site_id"] == "s_beta"
    assert v["ambiguous"] is False
    assert v["status"] == "CONFIRMED"
    assert v["detected_site_id"] == "s_alpha" and v["rep_confirmed_site_id"] == "s_beta"


def test_rep_confirm_before_close_converges(env):
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 16, 0)
    env.post_ok([transition("LOT_ARRIVE", arrive, vid, "s_alpha"),
                 ev("REP_CONFIRM", arrive + 600_000, vid, "s_beta", {"note": "the spa"})])
    assert _visit(env, vid)["visit"]["status"] == "OPEN"
    env.post_ok([_ambiguous_close(vid, arrive)])
    v = _visit(env, vid)["visit"]
    assert (v["site_id"], v["ambiguous"], v["status"]) == ("s_beta", False, "CONFIRMED")


def test_rep_confirm_low_confidence_stays_unverified_and_implausible_site_ignored(env):
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 15, 0)
    close = _ambiguous_close(vid, arrive)
    close["payload"]["confidence"] = 0.5
    close["payload"]["candidates"][1]["score"] = 0.5  # the chosen site's own evidence is weak too
    env.post_ok([close, ev("REP_CONFIRM", arrive + 1_900_000, vid, "s_beta", {"note": None})])
    v = _visit(env, vid)["visit"]
    assert (v["site_id"], v["ambiguous"], v["status"]) == ("s_beta", False, "UNVERIFIED")

    vid2 = str(uuid.uuid4())
    # A site of jimmy's own territory ~11 km away (batch 4: devices may only report on their own rep's sites).
    add_site(env, "s_far_jimmy", 33.6000, -111.9000)
    env.post_ok([_ambiguous_close(vid2, arrive), ev("REP_CONFIRM", arrive + 1_900_000, vid2, "s_far_jimmy", {})])
    v2 = _visit(env, vid2)["visit"]
    assert (v2["site_id"], v2["ambiguous"], v2["status"]) == ("s_alpha", True, "UNVERIFIED")


def test_payload_validation_rejects_individually(env):
    vid = str(uuid.uuid4())
    now = env.clock()
    good = heartbeat(local_ms(DAY, 9))
    bad = {
        "lat": ev("TRACK_SAMPLE", local_ms(DAY, 9), vid, "s_alpha",
                  {"lat": 95.0, "lon": -111.9, "accuracy_m": 5, "speed_mps": 0, "score": 0.5, "state": "INSIDE"}),
        "old": heartbeat(now - 400 * 86_400_000),
        "future": heartbeat(now + 2 * 86_400_000),
        "tz": ev("HEARTBEAT", local_ms(DAY, 9), payload={}, tz=5000),
        "type": ev("NOPE", local_ms(DAY, 9)),
        "hb_coords": heartbeat(local_ms(DAY, 9), lat=33.5, lon=-111.9),
        "cands": transition("LOT_ARRIVE", local_ms(DAY, 9), vid, "s_alpha",
                            candidates=[{"site_id": "s_alpha", "score": 0.5, "distance_m": 1.0}] * 21),
        "bssid": ev("WIFI_PROPOSAL", local_ms(DAY, 9), vid, "s_alpha", {"bssids": ["not-a-mac"]}),
        "site": transition("LOT_ARRIVE", local_ms(DAY, 9), vid, "no_such_site"),
        "payload": ev("HEARTBEAT", local_ms(DAY, 9), payload=None),
        "bool_t": ev("HEARTBEAT", True, payload={}),  # type: ignore[arg-type]
        "kind": transition("TELEPORT", local_ms(DAY, 9), vid, "s_alpha"),
        "status": closed(vid, "s_alpha", local_ms(DAY, 9), local_ms(DAY, 10), [], "GREAT", 0.9),
        "interval": closed(vid, "s_alpha", local_ms(DAY, 9), local_ms(DAY, 10),
                           [[local_ms(DAY, 11), local_ms(DAY, 12)]], "CONFIRMED", 0.9),
        "far_sample": ev("TRACK_SAMPLE", local_ms(DAY, 9), vid, "s_alpha",
                         {"lat": 33.6, "lon": -111.9, "accuracy_m": 5, "speed_mps": 0, "score": 0.1, "state": "X"}),
        "no_visit": ev("TRACK_SAMPLE", local_ms(DAY, 9), None, "s_alpha",
                       {"lat": 33.5, "lon": -111.9, "accuracy_m": 5, "speed_mps": 0, "score": 0.5, "state": "X"}),
    }
    bad["payload"]["payload"] = None
    bad_no_id = heartbeat(local_ms(DAY, 9))
    del bad_no_id["event_id"]
    r = env.post([good, *bad.values(), bad_no_id, "not an object"])
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["accepted"] == 1 and body["duplicates"] == 0
    assert len(body["rejected"]) == len(bad) + 2
    rejected_ids = {x["event_id"] for x in body["rejected"]}
    for name, e in bad.items():
        assert e["event_id"] in rejected_ids, name
    reasons = {x["event_id"]: x["reason"] for x in body["rejected"]}
    assert "coordinates" in reasons[bad["hb_coords"]["event_id"]]
    assert "unknown site_id" == reasons[bad["site"]["event_id"]]
    with env.db() as db:
        assert db.scalar(select(func.count()).select_from(Visit)) == 0


def test_batch_size_cap(env):
    events = [heartbeat(local_ms(DAY, 9) + i) for i in range(501)]
    r = env.post(events)
    assert r.status_code == 413
    r = env.post(events[:500])
    assert r.status_code == 200 and r.json()["accepted"] == 500


def test_malformed_batch_envelope(env):
    c = env.client()
    auth = {"Authorization": f"Bearer {env.token}"}
    assert c.post("/api/v1/events/batch", headers=auth, json={"events": "x"}).status_code == 422
    assert c.post("/api/v1/events/batch", headers=auth, json=[1, 2]).status_code == 422


def test_device_of_another_rep_cannot_write_visit_or_reuse_event_ids(env):
    other = env.enroll("craig")
    vid = str(uuid.uuid4())
    first = transition("LOT_ARRIVE", local_ms(DAY, 9), vid, "s_alpha")
    env.post_ok([first])
    r = env.post([transition("INSIDE_ENTER", local_ms(DAY, 9, 2), vid, "s_alpha", score=0.9)], token=other["token"])
    body = r.json()
    assert body["accepted"] == 0 and body["rejected"][0]["reason"] == "visit_id belongs to another rep"
    # Re-using another rep's device's event_id is rejected, not counted as a duplicate.
    r = env.post([first], token=other["token"])
    assert r.json()["rejected"][0]["reason"] == "event_id already used by another rep's device"
    with env.db() as db:
        v = db.get(Visit, vid)
        assert v.device_id == env.device_id and v.rep_id == "jimmy" and v.status == "OPEN"


def test_reenrolled_tablet_of_same_rep_finishes_the_visit(env):
    """H2: the old enrolment starts a visit, the tablet is re-enrolled (old token revoked), and the
    queued tail of the visit arrives from the new device_id. It must be accepted and close the visit."""
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 10)
    evs = full_visit(vid, "s_alpha", arrive, arrive + 60_000, arrive + 1_200_000, arrive + 1_500_000,
                     "CONFIRMED", 0.88)
    env.post_ok(evs[:2])  # LOT_ARRIVE, INSIDE_ENTER from the original enrolment
    mgr = env.login()
    assert mgr.post(f"/api/v1/mgr/devices/{env.device_id}/revoke").status_code == 200
    new = env.enroll("jimmy")
    assert new["device_id"] != env.device_id
    # The outbox re-sends everything, including events the old enrolment already delivered.
    body = env.post_ok(evs, token=new["token"])
    assert body == {"accepted": 3, "duplicates": 2, "rejected": []}
    v = _visit(env, vid)["visit"]
    assert v["status"] == "CONFIRMED" and v["inside_seconds"] == 1140 and v["rep_id"] == "jimmy"
    # The revoked enrolment itself can no longer write anything.
    assert env.post([heartbeat(local_ms(DAY, 11))]).status_code == 401


def test_rep_confirm_uses_chosen_sites_score(env):
    """L1: visit confidence (0.85) belongs to the top candidate; the rep picks beta whose own score is 0.55."""
    vid = str(uuid.uuid4())
    arrive = local_ms(DAY, 15, 0)
    close = _ambiguous_close(vid, arrive)
    close["payload"]["candidates"][1]["score"] = 0.55
    env.post_ok([close, ev("REP_CONFIRM", arrive + 1_900_000, vid, "s_beta", {"note": None})])
    v = _visit(env, vid)["visit"]
    assert (v["site_id"], v["ambiguous"], v["status"]) == ("s_beta", False, "UNVERIFIED")
    assert v["confidence"] == 0.55
    # Confirming the detected (top) site keeps the visit confidence and confirms.
    vid2 = str(uuid.uuid4())
    close2 = _ambiguous_close(vid2, arrive)
    close2["payload"]["candidates"][1]["score"] = 0.55
    env.post_ok([close2, ev("REP_CONFIRM", arrive + 1_900_000, vid2, "s_alpha", {"note": None})])
    v2 = _visit(env, vid2)["visit"]
    assert (v2["site_id"], v2["ambiguous"], v2["status"], v2["confidence"]) == ("s_alpha", False, "CONFIRMED", 0.85)
