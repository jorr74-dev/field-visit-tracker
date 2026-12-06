"""Visit model: deterministic rebuild from stored events, effective (corrected) view, corrections.

Convergence: the visit row is always recomputed from the full set of stored events for the
visit_id, sorted by (t_ms, event_id). Delivery order and duplicates therefore cannot change the
result.
"""
from __future__ import annotations

from typing import Any, Iterable, Optional

from sqlalchemy import func, select
from sqlalchemy.orm import Session

from ..models import Event, Site, Visit, VisitCorrection
from .common import haversine_m, local_date_of, minutes
from .sites import site_anchor

OPEN = "OPEN"
CONFIRMED = "CONFIRMED"
LOT_ONLY = "LOT_ONLY"
UNVERIFIED = "UNVERIFIED"
TRACKING_GAP = "TRACKING_GAP"
MANUAL = "MANUAL"  # manager-entered visit; never produced by, or corrected into, a device status
CLOSED_STATUSES = (CONFIRMED, LOT_ONLY, UNVERIFIED, TRACKING_GAP)  # device-derived final statuses only
ALL_STATUSES = (OPEN,) + CLOSED_STATUSES + (MANUAL,)
VISIT_EVENT_TYPES = ("TRANSITION", "VISIT_CLOSED", "TRACK_SAMPLE", "WIFI_PROPOSAL", "REP_CONFIRM")
SOURCE_DEVICE = "device"
SOURCE_MANUAL = "manual"
MANUAL_MAX_SPAN_MS = 16 * 3_600_000
MANUAL_MAX_AGE_MS = 366 * 86_400_000
MANUAL_FUTURE_TOLERANCE_MS = 5 * 60_000

CONFIRM_MIN_INSIDE_S = 60
CONFIRM_MIN_CONFIDENCE = 0.70
REP_CONFIRM_MAX_DISTANCE_M = 300.0

CORRECTABLE_FIELDS = ("site_id", "status", "inside_intervals")
# Batch 11 (review r5 L-4): a correction row that changes no value; it confirms a held LONG_VISIT as recorded.
CONFIRM_AS_RECORDED = "confirmed_as_recorded"


def status_rule(inside_seconds: int, confidence: Optional[float], ambiguous: bool,
                possible_inside: bool = False) -> str:
    """Contract section 2 + v2 amendment (excluding TRACKING_GAP, which only the engine decides).

    v2: UNVERIFIED if inside_seconds > 0 **or** the engine accumulated enough possible-inside time. The server
    never sees that accumulator; it only knows the engine's verdict. So when re-evaluating a visit the engine
    already closed as UNVERIFIED, pass possible_inside=True: zero inside time then still means "could not
    confirm entry" and must never be downgraded to LOT_ONLY."""
    if inside_seconds >= CONFIRM_MIN_INSIDE_S and confidence is not None and confidence >= CONFIRM_MIN_CONFIDENCE \
            and not ambiguous:
        return CONFIRMED
    if inside_seconds > 0 or possible_inside:
        return UNVERIFIED
    return LOT_ONLY


def _key(e: Event) -> tuple[int, str]:
    return (e.t_ms, e.event_id)


def _pair(transitions: list[Event], start_kind: str, end_kind: str) -> list[list[Optional[int]]]:
    out: list[list[Optional[int]]] = []
    open_t: Optional[int] = None
    for e in transitions:
        kind = e.payload.get("kind")
        if kind == start_kind and open_t is None:
            open_t = e.t_ms
        elif kind == end_kind and open_t is not None:
            out.append([open_t, e.t_ms])
            open_t = None
    if open_t is not None:
        out.append([open_t, None])
    return out


def _interval_seconds(intervals: Iterable[list], until_ms: Optional[int]) -> int:
    total = 0
    for iv in intervals:
        start, end = iv[0], iv[1]
        if end is None:
            end = until_ms
        if start is not None and end is not None and end > start:
            total += (end - start) // 1000
    return int(total)


def rebuild_visit(db: Session, visit_id: str, now_ms: int) -> Optional[Visit]:
    events = list(db.scalars(select(Event).where(Event.visit_id == visit_id)).all())
    transitions = sorted((e for e in events if e.type == "TRANSITION"), key=_key)
    closes = sorted((e for e in events if e.type == "VISIT_CLOSED"), key=_key)
    confirms = sorted((e for e in events if e.type == "REP_CONFIRM"), key=_key)
    if not transitions and not closes:
        return None

    # Owner from device visit events only: a HEALTH event may carry any visit_id (review r3 LOW).
    owner = min((e for e in events if e.type in VISIT_EVENT_TYPES), key=lambda e: (e.received_at_ms, e.event_id))
    gap_intervals = _pair(transitions, "GAP_START", "GAP_END")
    visit = db.get(Visit, visit_id)
    if visit is not None and visit.source == SOURCE_MANUAL:
        return visit  # manual visits are never derived from device events (ingest also rejects such events)
    # A genuine VISIT_CLOSED always wins over the stale-OPEN sweep (and clears its marker).
    auto_closed_at = visit.auto_closed_at_ms if (visit is not None and not closes) else None
    # A TRANSITION received after the sweep proves the tablet is alive and the visit continues: reopen it
    # (the sweep re-closes it if it then goes quiet for another 24 h of server time). ">=" is safe: the sweep
    # only fires when every event was received more than 24 h before auto_closed_at.
    if auto_closed_at is not None and any(t.received_at_ms >= auto_closed_at for t in transitions):
        auto_closed_at = None

    if closes:
        c = closes[-1]
        p = c.payload
        site_id = c.site_id
        lot_arrive = p["lot_arrive_ms"]
        lot_depart = p["lot_depart_ms"]
        intervals = [[iv[0], iv[1]] for iv in p["inside_intervals"]]
        inside_seconds = int(p["inside_seconds"])
        lot_seconds = int(p["lot_seconds"])
        status = p["status"]
        confidence = p.get("confidence")
        signals = list(p.get("signals_used") or [])
        ambiguous = bool(p.get("ambiguous"))
        candidates = list(p.get("candidates") or [])
        gap_seconds = int(p.get("gap_seconds") or 0)
        tz = c.tz_offset_min
    else:
        arrivals = [t for t in transitions if t.payload.get("kind") == "LOT_ARRIVE"]
        departs = [t for t in transitions if t.payload.get("kind") == "LOT_DEPART"]
        first = arrivals[0] if arrivals else transitions[0]
        lot_arrive = first.t_ms
        tz = first.tz_offset_min
        lot_depart = departs[-1].t_ms if departs else None
        site_id = transitions[-1].site_id
        intervals = _pair(transitions, "INSIDE_ENTER", "INSIDE_EXIT")
        last_t = max(e.t_ms for e in events if e.type in ("TRANSITION", "TRACK_SAMPLE"))
        if lot_depart is not None:
            last_t = max(last_t, lot_depart)
        # Review r3 M-5: an open inside interval only extends to the last evidence of being inside (an INSIDE
        # track sample, or an INSIDE_ENTER / GAP_START transition), never to later lot or car samples.
        # Review r4 L-1: INSIDE_ENTER is backdated; the engine had observed the rep inside until it decided, so
        # its evidence time is max(t_ms, detected_at_ms).
        inside_evidence: list[int] = []
        for e in events:
            p = e.payload or {}
            if e.type == "TRACK_SAMPLE" and p.get("state") == "INSIDE":
                inside_evidence.append(e.t_ms)
            elif e.type == "TRANSITION" and p.get("kind") == "INSIDE_ENTER":
                det = p.get("detected_at_ms")
                inside_evidence.append(max(e.t_ms, det) if isinstance(det, int) else e.t_ms)
            elif e.type == "TRANSITION" and p.get("kind") == "GAP_START":
                inside_evidence.append(e.t_ms)
        last_inside_t = max(inside_evidence) if inside_evidence else None
        if last_inside_t is not None:
            last_t = max(last_t, last_inside_t)  # the lot stay covers the observed inside time
        intervals = [[s, e if e is not None else max(s, last_inside_t if last_inside_t is not None else s)]
                     if auto_closed_at is not None else [s, e] for s, e in intervals]
        inside_seconds = _interval_seconds(intervals, last_inside_t)
        lot_seconds = max(0, ((lot_depart if lot_depart is not None else last_t) - lot_arrive) // 1000)
        scores = [t.payload.get("score") for t in transitions
                  if t.payload.get("kind") == "INSIDE_ENTER" and t.payload.get("score") is not None]
        confidence = round(sum(scores) / len(scores), 4) if scores else None
        signals = []
        ambiguous = False
        with_cands = [t for t in transitions if t.payload.get("candidates")]
        candidates = list(with_cands[-1].payload["candidates"]) if with_cands else []
        gap_seconds = _interval_seconds([g for g in gap_intervals if g[1] is not None], None)
        status = OPEN

        if auto_closed_at is not None:
            # Stale-OPEN sweep: inside intervals closed at the last inside evidence (above); the lot stay ends
            # at the last evidence of any kind. Nothing is credited beyond what was observed.
            status = TRACKING_GAP
            inside_seconds = _interval_seconds(intervals, None)
            if lot_depart is None:
                lot_depart = last_t
            lot_seconds = max(0, (lot_depart - lot_arrive) // 1000)

    detected_site_id = site_id
    rep_confirmed_site_id: Optional[str] = None
    if confirms:
        rc = confirms[-1]
        rep_confirmed_site_id = rc.site_id
        if ambiguous and rc.site_id and _rep_choice_plausible(db, rc.site_id, site_id, candidates):
            if rc.site_id != site_id:
                # The visit confidence belongs to the detected (top) site. A rep's tap may lower it to the
                # chosen site's own candidate score but never raise it: min(visit, chosen). A plausible site
                # that is not a listed candidate has no score of its own -> None (stays UNVERIFIED).
                chosen = candidate_score(candidates, rc.site_id)
                if chosen is None:
                    confidence = None
                elif confidence is not None:
                    confidence = min(float(confidence), chosen)
                else:
                    confidence = chosen
            site_id = rc.site_id
            ambiguous = False
            if status == UNVERIFIED:
                # The engine already judged this UNVERIFIED (v2: possibly with possible-inside evidence and zero
                # inside time); a re-evaluation may promote it but never demote it to LOT_ONLY.
                status = status_rule(inside_seconds, confidence, ambiguous=False, possible_inside=True)

    # Query before touching the row so autoflush never sees a half-filled Visit.
    has_corrections = db.scalar(
        select(VisitCorrection.id).where(VisitCorrection.visit_id == visit_id).limit(1)) is not None
    is_new = visit is None
    if visit is None:
        visit = Visit(visit_id=visit_id, source=SOURCE_DEVICE)
    visit.device_id = owner.device_id
    visit.rep_id = owner.rep_id
    visit.site_id = site_id
    visit.detected_site_id = detected_site_id
    visit.rep_confirmed_site_id = rep_confirmed_site_id
    visit.lot_arrive_ms = lot_arrive
    visit.lot_depart_ms = lot_depart
    visit.inside_intervals = intervals
    visit.inside_seconds = inside_seconds
    visit.lot_seconds = int(lot_seconds)
    visit.status = status
    visit.confidence = confidence
    visit.signals_used = signals
    visit.ambiguous = ambiguous
    visit.candidates = candidates
    visit.gap_seconds = gap_seconds
    visit.gap_intervals = gap_intervals
    visit.tz_offset_min = tz
    visit.local_date = local_date_of(lot_arrive, tz)
    visit.corrected = has_corrections
    visit.auto_closed_at_ms = auto_closed_at
    visit.updated_at_ms = now_ms
    if is_new:
        db.add(visit)
    db.flush()
    return visit


STALE_OPEN_MS = 24 * 3_600_000


def close_stale_open(db: Session, now_ms: int) -> int:
    """Close OPEN visits whose newest event was *received* more than 24 h ago as TRACKING_GAP at their last
    evidence time (see rebuild_visit). Idempotent; returns the number closed. A later VISIT_CLOSED still wins,
    and a TRANSITION received after the sweep reopens the visit."""
    closed = 0
    for v in db.scalars(select(Visit).where(Visit.status == OPEN)).all():
        # Server receipt time, not device t_ms: a tablet clock running behind (accepted up to 60 days) or a
        # backlog delivered late must not get a live visit closed.
        newest = db.scalar(select(func.max(Event.received_at_ms)).where(
            Event.visit_id == v.visit_id, Event.type.in_(VISIT_EVENT_TYPES)))  # HEALTH never keeps a visit open
        if newest is None or now_ms - newest <= STALE_OPEN_MS:
            continue
        v.auto_closed_at_ms = now_ms
        db.flush()
        rebuild_visit(db, v.visit_id, now_ms)
        closed += 1
    return closed


def candidate_score(candidates: list[Any], site_id: str) -> Optional[float]:
    for c in candidates:
        if isinstance(c, dict) and c.get("site_id") == site_id and c.get("score") is not None:
            return float(c["score"])
    return None


def _rep_choice_plausible(db: Session, chosen: str, detected: str, candidates: list[dict]) -> bool:
    """Rep may pick a listed candidate, or any site within 300 m of the detected site."""
    if chosen == detected or chosen in {c.get("site_id") for c in candidates if isinstance(c, dict)}:
        return True
    a, b = db.get(Site, chosen), db.get(Site, detected)
    if a is None or b is None:
        return False
    pa, pb = site_anchor(a), site_anchor(b)
    return haversine_m(pa[0], pa[1], pb[0], pb[1]) <= REP_CONFIRM_MAX_DISTANCE_M


# ---------------------------------------------------------------- views

def device_view(v: Visit) -> dict[str, Any]:
    return {
        "visit_id": v.visit_id,
        "device_id": v.device_id,
        "rep_id": v.rep_id,
        "site_id": v.site_id,
        "detected_site_id": v.detected_site_id,
        "rep_confirmed_site_id": v.rep_confirmed_site_id,
        "lot_arrive_ms": v.lot_arrive_ms,
        "lot_depart_ms": v.lot_depart_ms,
        "inside_intervals": [list(iv) for iv in (v.inside_intervals or [])],
        "inside_seconds": v.inside_seconds,
        "lot_seconds": v.lot_seconds,
        "status": v.status,
        "confidence": v.confidence,
        "signals_used": list(v.signals_used or []),
        "ambiguous": bool(v.ambiguous),
        "candidates": list(v.candidates or []),
        "gap_seconds": v.gap_seconds,
        "gap_intervals": [list(g) for g in (v.gap_intervals or [])],
        "tz_offset_min": v.tz_offset_min,
        "local_date": v.local_date,
        "auto_closed": v.auto_closed_at_ms is not None,
        "auto_closed_at_ms": v.auto_closed_at_ms,
        "source": v.source or SOURCE_DEVICE,
        "entered_by": v.entered_by,
        "manual_reason": v.manual_reason,
        "voided": v.voided_at_ms is not None,
        "voided_at_ms": v.voided_at_ms,
        "voided_by": v.voided_by,
        "updated_at_ms": v.updated_at_ms,
    }


def effective_view(v: Visit, corrections: list[VisitCorrection]) -> dict[str, Any]:
    eff = device_view(v)
    for c in sorted(corrections, key=lambda c: c.id):
        if c.field == "site_id":
            eff["site_id"] = c.new_value
        elif c.field == "status":
            eff["status"] = c.new_value
        elif c.field == "inside_intervals":
            eff["inside_intervals"] = [list(iv) for iv in c.new_value]
            eff["inside_seconds"] = _interval_seconds(c.new_value, None)
    eff["corrected"] = bool(corrections)
    eff["corrected_fields"] = sorted({c.field for c in corrections})
    eff["inside_minutes"] = minutes(eff["inside_seconds"])
    eff["lot_minutes"] = minutes(eff["lot_seconds"])
    return eff


def corrections_for(db: Session, visit_ids: list[str]) -> dict[str, list[VisitCorrection]]:
    out: dict[str, list[VisitCorrection]] = {vid: [] for vid in visit_ids}
    for i in range(0, len(visit_ids), 500):
        chunk = visit_ids[i:i + 500]
        for c in db.scalars(select(VisitCorrection).where(VisitCorrection.visit_id.in_(chunk))).all():
            out.setdefault(c.visit_id, []).append(c)
    return out


def effective_views(db: Session, visits: list[Visit]) -> list[dict[str, Any]]:
    corr = corrections_for(db, [v.visit_id for v in visits])
    return [effective_view(v, corr.get(v.visit_id, [])) for v in visits]


def correction_dict(c: VisitCorrection) -> dict[str, Any]:
    return {"id": c.id, "visit_id": c.visit_id, "field": c.field, "old_value": c.old_value,
            "new_value": c.new_value, "reason": c.reason, "username": c.username,
            "created_at_ms": c.created_at_ms}


# ---------------------------------------------------------------- corrections

class CorrectionError(ValueError):
    pass


def validate_intervals(value: Any) -> list[list[int]]:
    if not isinstance(value, list) or len(value) > 50:
        raise CorrectionError("inside_intervals must be a list of at most 50 [start_ms, end_ms] pairs")
    out: list[list[int]] = []
    for iv in value:
        if (not isinstance(iv, (list, tuple)) or len(iv) != 2
                or any(isinstance(x, bool) or not isinstance(x, int) for x in iv)):
            raise CorrectionError("each interval must be [start_ms, end_ms] integers")
        if iv[1] <= iv[0]:
            raise CorrectionError("interval end must be after start")
        out.append([iv[0], iv[1]])
    out.sort()
    for a, b in zip(out, out[1:]):
        if b[0] < a[1]:
            raise CorrectionError("intervals must not overlap")
    return out


def apply_correction(db: Session, visit: Visit, changes: dict[str, Any], reason: str, username: str,
                     now_ms: int) -> list[VisitCorrection]:
    if visit.source == SOURCE_MANUAL:
        raise CorrectionError("manual visits are edited with PATCH /mgr/visits/{id}/manual, not corrections")
    if not reason or not reason.strip():
        raise CorrectionError("reason is required")
    if not changes:
        raise CorrectionError("at least one of site_id, status, inside_intervals is required")
    for f in changes:
        if f not in CORRECTABLE_FIELDS:
            raise CorrectionError(f"field {f} cannot be corrected")
    existing = corrections_for(db, [visit.visit_id])[visit.visit_id]
    current = effective_view(visit, existing)
    rows: list[VisitCorrection] = []
    for f in CORRECTABLE_FIELDS:
        if f not in changes:
            continue
        new = changes[f]
        if f == "site_id":
            if not isinstance(new, str) or db.get(Site, new) is None:
                raise CorrectionError("site_id must reference an existing site")
        elif f == "status":
            if new not in CLOSED_STATUSES:
                raise CorrectionError(f"status must be one of {CLOSED_STATUSES}")
        elif f == "inside_intervals":
            new = validate_intervals(new)
        old = current[f]
        if old == new:
            continue
        rows.append(VisitCorrection(visit_id=visit.visit_id, field=f, old_value=old, new_value=new,
                                    reason=reason.strip(), username=username, created_at_ms=now_ms))
    if not rows:
        raise CorrectionError("no change: values equal the current effective view")
    for r in rows:
        db.add(r)
    # Bookkeeping flag only (contract column); device-derived values are untouched.
    visit.corrected = True
    db.flush()
    return rows
