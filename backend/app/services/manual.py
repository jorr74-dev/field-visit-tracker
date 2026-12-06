"""Manual visits (batch 4): entered by a manager, status MANUAL, source "manual".

They live in the visit table so timelines and lists show them, but they are never rebuilt from device events,
never corrected through visit_correction, never counted as device visits (scorecard has its own
manual_visit_count / manual_hours columns), and are kept by the tracking-data purge. Every create / edit / void
writes an audit_log row.
"""
from __future__ import annotations

import uuid
from typing import Any, Optional

from sqlalchemy.orm import Session

from ..models import Rep, Site, Visit
from . import visits as visit_svc
from .common import audit, local_date_of

EDITABLE_FIELDS = ("site_id", "start_ms", "end_ms", "tz_offset_min")


class ManualVisitError(ValueError):
    def __init__(self, status: int, detail: str) -> None:
        super().__init__(detail)
        self.status = status
        self.detail = detail


def _int(v: Any, name: str) -> int:
    if isinstance(v, bool) or not isinstance(v, int):
        raise ManualVisitError(422, f"{name} must be an integer")
    return v


def _check(db: Session, *, rep_id: str, site_id: Any, start_ms: Any, end_ms: Any, tz_offset_min: Any,
           is_admin: bool, override_territory: bool, now_ms: int, check_territory: bool = True) -> tuple[Rep, Site]:
    rep = db.get(Rep, rep_id) if isinstance(rep_id, str) else None
    if rep is None:
        raise ManualVisitError(422, "rep_id must reference an existing rep")
    site = db.get(Site, site_id) if isinstance(site_id, str) else None
    if site is None:
        raise ManualVisitError(422, "site_id must reference an existing site")
    start, end = _int(start_ms, "start_ms"), _int(end_ms, "end_ms")
    tz = _int(tz_offset_min, "tz_offset_min")
    if not -840 <= tz <= 840:
        raise ManualVisitError(422, "tz_offset_min must be -840..840")
    if end <= start:
        raise ManualVisitError(422, "end_ms must be after start_ms")
    if end - start >= visit_svc.MANUAL_MAX_SPAN_MS:
        raise ManualVisitError(422, "a manual visit must be shorter than 16 h")
    if end > now_ms + visit_svc.MANUAL_FUTURE_TOLERANCE_MS:
        raise ManualVisitError(422, "a manual visit cannot end in the future")
    if start < now_ms - visit_svc.MANUAL_MAX_AGE_MS:
        raise ManualVisitError(422, "a manual visit cannot start more than 366 days ago")
    if check_territory and site.rep_id != rep.rep_id:
        if override_territory and not is_admin:
            raise ManualVisitError(403, "only an admin can override the territory check")
        if not override_territory:
            raise ManualVisitError(422, "site does not belong to this rep (an admin may set override_territory)")
    return rep, site


def _reason(reason: Optional[str]) -> str:
    r = (reason or "").strip()
    if not r:
        raise ManualVisitError(422, "reason is required")
    return r[:1000]


def _apply(v: Visit, site_id: str, start: int, end: int, tz: int, now_ms: int) -> None:
    v.site_id = site_id
    v.detected_site_id = site_id
    v.lot_arrive_ms = start
    v.lot_depart_ms = end
    v.lot_seconds = (end - start) // 1000
    v.tz_offset_min = tz
    v.local_date = local_date_of(start, tz)
    v.updated_at_ms = now_ms


def snapshot(v: Visit) -> dict[str, Any]:
    return {"site_id": v.site_id, "start_ms": v.lot_arrive_ms, "end_ms": v.lot_depart_ms,
            "tz_offset_min": v.tz_offset_min}


def create_manual_visit(db: Session, *, rep_id: str, site_id: str, start_ms: int, end_ms: int, tz_offset_min: int,
                        reason: str, username: str, is_admin: bool, override_territory: bool,
                        now_ms: int) -> Visit:
    why = _reason(reason)
    rep, site = _check(db, rep_id=rep_id, site_id=site_id, start_ms=start_ms, end_ms=end_ms,
                       tz_offset_min=tz_offset_min, is_admin=is_admin, override_territory=override_territory,
                       now_ms=now_ms)
    v = Visit(visit_id=f"manual-{uuid.uuid4().hex}", device_id="manual", rep_id=rep.rep_id,
              rep_confirmed_site_id=None, inside_intervals=[], inside_seconds=0, status=visit_svc.MANUAL,
              confidence=None, signals_used=[], ambiguous=False, candidates=[], gap_seconds=0, gap_intervals=[],
              corrected=False, auto_closed_at_ms=None, source=visit_svc.SOURCE_MANUAL, entered_by=username,
              manual_reason=why)
    _apply(v, site.site_id, start_ms, end_ms, tz_offset_min, now_ms)
    db.add(v)
    db.flush()
    audit(db, username, "manual_visit.create", f"visit:{v.visit_id}",
          {**snapshot(v), "rep_id": rep.rep_id, "reason": why,
           "override_territory": bool(override_territory and site.rep_id != rep.rep_id)}, now_ms)
    return v


def _require_manual(v: Visit) -> None:
    if v.source != visit_svc.SOURCE_MANUAL:
        raise ManualVisitError(409, "not a manual visit; device visits are changed with corrections")
    if v.voided_at_ms is not None:
        raise ManualVisitError(409, "manual visit is voided")


def edit_manual_visit(db: Session, v: Visit, changes: dict[str, Any], reason: str, username: str,
                      is_admin: bool, override_territory: bool, now_ms: int) -> Visit:
    _require_manual(v)
    why = _reason(reason)
    unknown = set(changes) - set(EDITABLE_FIELDS)
    if unknown or not changes:
        raise ManualVisitError(422, f"send at least one of {EDITABLE_FIELDS}")
    before = snapshot(v)
    after = {**before, **changes}
    # Territory is re-checked only when the site changes (review r3): a visit created with the admin override,
    # or whose site was reassigned later, stays editable by a manager for its times.
    _check(db, rep_id=v.rep_id, site_id=after["site_id"], start_ms=after["start_ms"], end_ms=after["end_ms"],
           tz_offset_min=after["tz_offset_min"], is_admin=is_admin, override_territory=override_territory,
           now_ms=now_ms, check_territory=after["site_id"] != before["site_id"])
    diff = {k: {"old": before[k], "new": after[k]} for k in EDITABLE_FIELDS if before[k] != after[k]}
    if not diff:
        raise ManualVisitError(422, "no change")
    _apply(v, after["site_id"], after["start_ms"], after["end_ms"], after["tz_offset_min"], now_ms)
    audit(db, username, "manual_visit.edit", f"visit:{v.visit_id}", {"changes": diff, "reason": why}, now_ms)
    db.flush()
    return v


def void_manual_visit(db: Session, v: Visit, reason: str, username: str, now_ms: int) -> Visit:
    _require_manual(v)
    why = _reason(reason)
    v.voided_at_ms = now_ms
    v.voided_by = username
    v.updated_at_ms = now_ms
    audit(db, username, "manual_visit.void", f"visit:{v.visit_id}", {"reason": why, **snapshot(v)}, now_ms)
    db.flush()
    return v
