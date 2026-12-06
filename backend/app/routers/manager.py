"""Manager API under /api/v1/mgr (session cookie, roles manager/admin; CSRF on state changes)."""
from __future__ import annotations

import logging
from datetime import date
from typing import Any, Optional

from fastapi import APIRouter, Body, Depends, HTTPException, Query, Request
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import delete, func, or_, select
from sqlalchemy.orm import Session

from ..deps import CurrentUser, get_db, now_ms, require_admin, require_manager
from ..models import (AuditLog, Device, EnrollCode, Event, Rep, Site, SiteWifiSource, User, UserSession, Visit,
                      VisitCorrection)
from ..security import hash_password
from ..services import accounts
from ..services import config as config_svc
from ..services import flags as flags_svc
from ..services import scorecard as scorecard_svc
from ..services import manual as manual_svc
from ..services import visits as visit_svc
from ..services import wifi as wifi_svc
from ..services.common import audit, date_range, local_date_of, minutes, parse_date
from ..services.purge import purge_rep_tracking
from ..services.sites import (SiteValidationError, get_sites_version, owner_history, patch_site, rep_sites_versions,
                              serialize_site, site_brief)
from .auth import user_dict

router = APIRouter(prefix="/api/v1/mgr", tags=["manager"], dependencies=[Depends(require_manager)])

MAX_RANGE_DAYS = 366
STALE_HEARTBEAT_MS = 30 * 60_000


# ---------------------------------------------------------------- helpers

def _date(value: Optional[str], name: str) -> date:
    try:
        return parse_date(value)  # type: ignore[arg-type]
    except ValueError:
        raise HTTPException(status_code=422, detail=f"{name} must be YYYY-MM-DD")


def _today(db: Session, now: int) -> date:
    cfg = config_svc.get_config(db)
    return date.fromisoformat(local_date_of(now, cfg["default_tz_offset_min"]))


def _range(db: Session, now: int, date_from: Optional[str], date_to: Optional[str]) -> tuple[date, date]:
    today = _today(db, now)
    d_to = _date(date_to, "date_to") if date_to else today
    d_from = _date(date_from, "date_from") if date_from else d_to
    if d_to < d_from:
        raise HTTPException(status_code=422, detail="date_to before date_from")
    if (d_to - d_from).days >= MAX_RANGE_DAYS:
        raise HTTPException(status_code=422, detail=f"range longer than {MAX_RANGE_DAYS} days")
    return d_from, d_to


def _page(items: list[Any], page: int, page_size: int) -> dict[str, Any]:
    start = (page - 1) * page_size
    return {"items": items[start:start + page_size], "page": page, "page_size": page_size, "total": len(items)}


SWEEP_INTERVAL_MS = 5 * 60_000
log = logging.getLogger("ecvt.manager")


def maybe_close_stale(request: Request, db: Session, now: int) -> None:
    """Run the stale-OPEN sweep at most once per 5 minutes per process (manager list/read endpoints)."""
    st = request.app.state
    with st.stale_sweep_lock:
        last = st.last_stale_sweep_ms
        if last is not None and 0 <= now - last < SWEEP_INTERVAL_MS:
            return
        st.last_stale_sweep_ms = now
    try:
        if visit_svc.close_stale_open(db, now):
            db.commit()
    except Exception:  # noqa: BLE001 - a failed sweep must not break the read; it retries next interval
        db.rollback()
        log.exception("stale OPEN visit sweep failed")


def tracking_state(has_device: bool, hb_ms: Optional[int], hb: Optional[dict[str, Any]], now: int,
                   in_hours: bool = True) -> str:
    if not has_device:
        return "NO_DEVICE"
    if not in_hours:
        # Tracking is off by design outside the work window; STALE / NO_DATA would be misleading.
        return "OUTSIDE_WORK_HOURS"
    if hb_ms is None or hb is None:
        return "NO_DATA"
    if hb.get("location_enabled") is False:
        return "LOCATION_OFF"
    if hb.get("fine_permission") is False or hb.get("background_permission") is False:
        return "PERMISSION_MISSING"
    if hb.get("tracking_active") is False:
        return "NOT_TRACKING"
    if now - hb_ms > STALE_HEARTBEAT_MS:
        return "STALE"
    return "OK"


def _reps_with_open_visit(db: Session) -> set[str]:
    return set(db.scalars(select(Visit.rep_id).where(Visit.status == visit_svc.OPEN,
                                                     Visit.voided_at_ms.is_(None)).distinct()).all())


def _device_dict(d: Device, rep_name: Optional[str], now: int, cfg: dict[str, Any],
                 rep_has_open_visit: bool = False) -> dict[str, Any]:
    tz = d.last_tz_offset_min if d.last_tz_offset_min is not None else cfg["default_tz_offset_min"]
    hb = d.last_heartbeat or {}
    # Same rule as the today board (review r4): while the rep has an open visit, health is judged as in hours.
    in_hours = flags_svc.in_work_hours(now, tz, cfg) or rep_has_open_visit
    return {
        "device_id": d.device_id, "rep_id": d.rep_id, "rep_name": rep_name, "label": d.label,
        "app_version": d.app_version, "created_at_ms": d.created_at_ms, "revoked_at_ms": d.revoked_at_ms,
        "revoked": d.revoked_at_ms is not None, "last_seen_ms": d.last_seen_ms,
        "last_heartbeat_ms": d.last_heartbeat_ms, "last_heartbeat": d.last_heartbeat,
        "last_tz_offset_min": d.last_tz_offset_min, "tz_offset_min": tz,
        "battery_optimization_exempt": hb.get("battery_optimization_exempt"),
        "step_sensor": hb.get("step_sensor"),
        "hotspot_filter_active": hb.get("hotspot_filter_active"),
        "tracking_state": tracking_state(d.revoked_at_ms is None, d.last_heartbeat_ms, d.last_heartbeat, now,
                                         in_hours),
    }


def _timeline_item(eff: dict[str, Any], site: Optional[Site]) -> dict[str, Any]:
    item = dict(eff)
    item["site"] = site_brief(site)
    item["flags"] = flags_svc.visit_flag_types(eff)
    return item


_STATUS_COUNT_KEY = {"CONFIRMED": "confirmed", "UNVERIFIED": "unverified", "LOT_ONLY": "lot_only",
                     "TRACKING_GAP": "tracking_gap", "OPEN": "open", "MANUAL": "manual"}


def _counts(effs: list[dict[str, Any]]) -> dict[str, Any]:
    """Device visits feed visits/inside/lot; manual visits only feed `manual` / `manual_minutes`."""
    c = {"visits": 0, "confirmed": 0, "unverified": 0, "lot_only": 0, "tracking_gap": 0, "open": 0, "manual": 0}
    inside_s = lot_s = manual_s = 0
    for e in effs:
        st = e["status"]
        c[_STATUS_COUNT_KEY[st]] += 1
        if st == visit_svc.MANUAL:
            manual_s += int(e["lot_seconds"] or 0)
            continue
        if scorecard_svc.is_counted_visit(e):
            c["visits"] += 1
        inside_s += int(e["inside_seconds"] or 0)
        lot_s += int(e["lot_seconds"] or 0)
    c["inside_minutes"] = minutes(inside_s)
    c["lot_minutes"] = minutes(lot_s)
    c["manual_minutes"] = minutes(manual_s)
    return c


# ---------------------------------------------------------------- today / day timeline

@router.get("/today")
def today(request: Request, date_: Optional[str] = Query(default=None, alias="date"),
          include_untracked: bool = False, db: Session = Depends(get_db),
          now: int = Depends(now_ms)) -> dict[str, Any]:
    d = _date(date_, "date") if date_ else _today(db, now)
    maybe_close_stale(request, db, now)
    ds = d.isoformat()
    q = select(Rep).where(Rep.active.is_(True))
    if not include_untracked:
        q = q.where(Rep.tracked.is_(True))
    reps = list(db.scalars(q.order_by(Rep.name)).all())
    effs = flags_svc.load_effective_visits(db, ds, ds)
    is_today = d == _today(db, now)
    # On today's board an open visit always shows, even one that started before local midnight (evening events).
    live_open = (visit_svc.effective_views(db, list(db.scalars(select(Visit).where(
        Visit.status == visit_svc.OPEN, Visit.voided_at_ms.is_(None))).all())) if is_today else [])
    sites = flags_svc.site_names(db, {e["site_id"] for e in effs} | {e["site_id"] for e in live_open})
    flags = flags_svc.compute_flags(db, d, d, None, now, include_untracked=include_untracked)
    ctx = flags_svc.RepDayContext(db, [r.rep_id for r in reps], d, d, now)
    out = []
    for rep in reps:
        rep_effs = sorted((e for e in effs if e["rep_id"] == rep.rep_id), key=lambda e: e["lot_arrive_ms"] or 0)
        devs = [x for x in ctx.devices.get(rep.rep_id, []) if x.revoked_at_ms is None]
        latest = max(devs, key=lambda x: x.last_heartbeat_ms or -1, default=None)
        hb_ms = latest.last_heartbeat_ms if latest else None
        hb = latest.last_heartbeat if latest else None
        tz = flags_svc.latest_tz(devs or ctx.devices.get(rep.rep_id, []), ctx.cfg["default_tz_offset_min"])
        in_hours = flags_svc.in_work_hours(now, tz, ctx.cfg)
        open_v = [e for e in rep_effs if e["status"] == visit_svc.OPEN]
        open_v += [e for e in live_open if e["rep_id"] == rep.rep_id and e["visit_id"] not in
                   {x["visit_id"] for x in open_v}]
        cur = max(open_v, key=lambda e: e["lot_arrive_ms"] or 0) if open_v else None
        # Visits have no work-hours cutoff: an open visit is always returned in open_visit (even if it started
        # before local midnight), and while one is open the rep is working, so the device health is judged as in
        # work hours (batch 6): a dead tablet or location turned off shows instead of OUTSIDE_WORK_HOURS.
        state = ("NOT_TRACKED" if not rep.tracked
                 else tracking_state(bool(devs), hb_ms, hb, now, in_hours or cur is not None))
        out.append({
            "rep_id": rep.rep_id,
            "rep_name": rep.name,
            "tracked": bool(rep.tracked),
            "device_health": {
                "device_count": len(devs),
                "last_heartbeat_ms": hb_ms,
                "minutes_since_heartbeat": minutes((now - hb_ms) / 1000) if hb_ms is not None else None,
                "tracking_state": state,
                "tz_offset_min": tz,
                "in_work_hours": in_hours,
                "battery_optimization_exempt": hb.get("battery_optimization_exempt") if hb else None,
                "battery_pct": hb.get("battery_pct") if hb else None,
                "sampling_mode": hb.get("sampling_mode") if hb else None,
                "in_work_window": hb.get("in_work_window") if hb else None,
                "app_version": latest.app_version if latest else None,
            },
            "open_visit": _timeline_item(cur, sites.get(cur["site_id"])) if cur else None,
            "counts": _counts(rep_effs),
            "flag_count": sum(1 for f in flags if f["rep_id"] == rep.rep_id),
        })
    return {"date": ds, "now_ms": now, "reps": out}


@router.get("/reps/{rep_id}/day")
def rep_day(request: Request, rep_id: str, date_: Optional[str] = Query(default=None, alias="date"),
            db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    rep = db.get(Rep, rep_id)
    if rep is None:
        raise HTTPException(status_code=404, detail="rep not found")
    d = _date(date_, "date") if date_ else _today(db, now)
    maybe_close_stale(request, db, now)
    ds = d.isoformat()
    effs = sorted(flags_svc.load_effective_visits(db, ds, ds, rep_id),
                  key=lambda e: (e["lot_arrive_ms"] or 0, e["visit_id"]))
    sites = flags_svc.site_names(db, {e["site_id"] for e in effs})
    ctx = flags_svc.RepDayContext(db, [rep_id], d, d, now)
    day_tz, window = ctx.tz_and_window(rep_id, d)
    gaps: list[dict[str, Any]] = []
    for e in effs:
        for g in e["gap_intervals"]:
            gaps.append({"kind": "TRACKING_GAP", "start_ms": g[0], "end_ms": g[1], "visit_id": e["visit_id"],
                         "tz_offset_min": e["tz_offset_min"]})
    for g in ctx.gaps(rep_id, d):
        gaps.append({"kind": "HEARTBEAT_GAP", "start_ms": g[0], "end_ms": g[1], "visit_id": None,
                     "tz_offset_min": day_tz})
    gaps.sort(key=lambda g: g["start_ms"])
    return {
        "rep_id": rep.rep_id,
        "rep_name": rep.name,
        "rep_active": bool(rep.active),
        "date": ds,
        "tz_offset_min": day_tz,
        "work_window": {"start_ms": window[0], "end_ms": window[1]} if window else None,
        "visits": [_timeline_item(e, sites.get(e["site_id"])) for e in effs],
        "gaps": gaps,
        "totals": _counts(effs),
        "flags": flags_svc.compute_flags(db, d, d, rep_id, now),
    }


# ---------------------------------------------------------------- visits

@router.get("/visits")
def list_visits(request: Request, date_from: Optional[str] = None, date_to: Optional[str] = None,
                rep_id: Optional[str] = None, site_id: Optional[str] = None, status: Optional[str] = None,
                include_voided: bool = False,
                page: int = Query(default=1, ge=1), page_size: int = Query(default=50, ge=1, le=200),
                db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    if status is not None and status not in visit_svc.ALL_STATUSES:
        raise HTTPException(status_code=422, detail=f"status must be one of {visit_svc.ALL_STATUSES}")
    d_from, d_to = _range(db, now, date_from, date_to)
    maybe_close_stale(request, db, now)
    effs = flags_svc.load_effective_visits(db, d_from.isoformat(), d_to.isoformat(), rep_id,
                                           include_voided=include_voided)
    if site_id:
        effs = [e for e in effs if e["site_id"] == site_id]
    if status:
        effs = [e for e in effs if e["status"] == status]
    effs.sort(key=lambda e: (e["lot_arrive_ms"] or 0, e["visit_id"]), reverse=True)
    result = _page(effs, page, page_size)
    sites = flags_svc.site_names(db, {e["site_id"] for e in result["items"]})
    result["items"] = [_timeline_item(e, sites.get(e["site_id"])) for e in result["items"]]
    result["date_from"], result["date_to"] = d_from.isoformat(), d_to.isoformat()
    return result


def _visit_detail(db: Session, v: Visit) -> dict[str, Any]:
    corr = sorted(db.scalars(select(VisitCorrection).where(VisitCorrection.visit_id == v.visit_id)).all(),
                  key=lambda c: c.id)
    eff = visit_svc.effective_view(v, list(corr))
    events = sorted(db.scalars(select(Event).where(Event.visit_id == v.visit_id)).all(),
                    key=lambda e: (e.t_ms, e.event_id))
    transitions, samples, closes, confirms, wifi = [], [], [], [], []
    for e in events:
        base = {"event_id": e.event_id, "t_ms": e.t_ms, "tz_offset_min": e.tz_offset_min,
                "received_at_ms": e.received_at_ms, "site_id": e.site_id}
        if e.type == "TRANSITION":
            transitions.append({**base, **e.payload})
        elif e.type == "TRACK_SAMPLE":
            samples.append({"t_ms": e.t_ms, **e.payload})
        elif e.type == "VISIT_CLOSED":
            closes.append({**base, "payload": e.payload})
        elif e.type == "REP_CONFIRM":
            confirms.append({**base, "note": e.payload.get("note")})
        elif e.type == "WIFI_PROPOSAL":
            wifi.append({**base, "bssids": e.payload.get("bssids", []),
                         "source": e.payload.get("source", "CONFIRMED_VISIT")})
    site_ids = {eff["site_id"], v.detected_site_id} | {c.get("site_id") for c in eff["candidates"]}
    sites = flags_svc.site_names(db, {s for s in site_ids if s})
    hist = db.scalars(select(AuditLog).where(AuditLog.target == f"visit:{v.visit_id}").order_by(AuditLog.id)).all()
    return {
        "history": [{"id": h.id, "username": h.username, "action": h.action, "detail": h.detail,
                     "created_at_ms": h.created_at_ms} for h in hist],
        "visit": _timeline_item(eff, sites.get(eff["site_id"])),
        "device_view": visit_svc.device_view(v),
        "transitions": transitions,
        "track_samples": samples,
        "visit_closed_events": closes,
        "rep_confirms": confirms,
        "wifi_proposals": wifi,
        "corrections": [visit_svc.correction_dict(c) for c in corr],
        "candidate_sites": [site_brief(s) for s in sites.values()],
    }


@router.get("/visits/{visit_id}")
def get_visit(visit_id: str, db: Session = Depends(get_db)) -> dict[str, Any]:
    v = db.get(Visit, visit_id)
    if v is None:
        raise HTTPException(status_code=404, detail="visit not found")
    return _visit_detail(db, v)


# ---------------------------------------------------------------- manual visits (batch 4)

class ManualVisitIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    rep_id: str = Field(min_length=1, max_length=64)
    site_id: str = Field(min_length=1, max_length=128)
    start_ms: int
    end_ms: int
    tz_offset_min: int
    reason: str = Field(min_length=1, max_length=1000)
    override_territory: bool = False


class ManualVisitPatchIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reason: str = Field(min_length=1, max_length=1000)
    site_id: Optional[str] = Field(default=None, max_length=128)
    start_ms: Optional[int] = None
    end_ms: Optional[int] = None
    tz_offset_min: Optional[int] = None
    override_territory: bool = False


class VoidIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reason: str = Field(min_length=1, max_length=1000)


def _manual_error(e: manual_svc.ManualVisitError) -> HTTPException:
    return HTTPException(status_code=e.status, detail=e.detail)


@router.post("/visits/manual", status_code=201)
def create_manual_visit(body: ManualVisitIn, cu: CurrentUser = Depends(require_manager),
                        db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    try:
        v = manual_svc.create_manual_visit(
            db, rep_id=body.rep_id, site_id=body.site_id, start_ms=body.start_ms, end_ms=body.end_ms,
            tz_offset_min=body.tz_offset_min, reason=body.reason, username=cu.username,
            is_admin=cu.role == "admin", override_territory=body.override_territory, now_ms=now)
    except manual_svc.ManualVisitError as e:
        db.rollback()
        raise _manual_error(e)
    db.commit()
    return _visit_detail(db, v)


def _get_visit_or_404(db: Session, visit_id: str) -> Visit:
    v = db.get(Visit, visit_id)
    if v is None:
        raise HTTPException(status_code=404, detail="visit not found")
    return v


@router.patch("/visits/{visit_id}/manual")
def edit_manual_visit(visit_id: str, body: ManualVisitPatchIn, cu: CurrentUser = Depends(require_manager),
                      db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    v = _get_visit_or_404(db, visit_id)
    changes = {k: getattr(body, k) for k in manual_svc.EDITABLE_FIELDS if k in body.model_fields_set}
    try:
        manual_svc.edit_manual_visit(db, v, changes, body.reason, cu.username, cu.role == "admin",
                                     body.override_territory, now)
    except manual_svc.ManualVisitError as e:
        db.rollback()
        raise _manual_error(e)
    db.commit()
    return _visit_detail(db, v)


@router.post("/visits/{visit_id}/void")
def void_manual_visit(visit_id: str, body: VoidIn, cu: CurrentUser = Depends(require_manager),
                      db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    v = _get_visit_or_404(db, visit_id)
    try:
        manual_svc.void_manual_visit(db, v, body.reason, cu.username, now)
    except manual_svc.ManualVisitError as e:
        db.rollback()
        raise _manual_error(e)
    db.commit()
    return _visit_detail(db, v)


class CorrectionIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reason: str = Field(min_length=1, max_length=1000)
    site_id: Any = None
    status: Any = None
    inside_intervals: Any = None


@router.post("/visits/{visit_id}/corrections", status_code=201)
def correct_visit(visit_id: str, body: CorrectionIn, cu: CurrentUser = Depends(require_manager),
                  db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    v = db.get(Visit, visit_id)
    if v is None:
        raise HTTPException(status_code=404, detail="visit not found")
    changes = {f: getattr(body, f) for f in visit_svc.CORRECTABLE_FIELDS if f in body.model_fields_set}
    try:
        rows = visit_svc.apply_correction(db, v, changes, body.reason, cu.username, now)
    except visit_svc.CorrectionError as e:
        db.rollback()
        raise HTTPException(status_code=422, detail=str(e))
    db.commit()
    detail = _visit_detail(db, v)
    detail["created"] = [visit_svc.correction_dict(r) for r in rows]
    return detail


class ConfirmIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    reason: str = Field(min_length=1, max_length=1000)


@router.post("/visits/{visit_id}/confirm-as-recorded", status_code=201)
def confirm_visit_as_recorded(visit_id: str, body: ConfirmIn, cu: CurrentUser = Depends(require_manager),
                              db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    """Review r5 L-4: release a held LONG_VISIT whose recorded times are right, without changing any value.
    Writes a visit_correction row (field `confirmed_as_recorded`) and an audit row."""
    v = db.get(Visit, visit_id)
    if v is None:
        raise HTTPException(status_code=404, detail="visit not found")
    reason = body.reason.strip()
    if not reason:
        raise HTTPException(status_code=422, detail="reason is required")
    eff = visit_svc.effective_view(v, visit_svc.corrections_for(db, [v.visit_id])[v.visit_id])
    if not flags_svc.is_held_long_visit(eff):
        raise HTTPException(status_code=409, detail="visit has no held LONG_VISIT time to confirm")
    row = VisitCorrection(visit_id=v.visit_id, field=visit_svc.CONFIRM_AS_RECORDED, old_value=None, new_value=True,
                          reason=reason, username=cu.username, created_at_ms=now)
    db.add(row)
    v.corrected = True
    audit(db, cu.username, "visit.confirm_as_recorded", f"visit:{v.visit_id}",
          {"reason": reason, "lot_seconds": eff["lot_seconds"], "inside_seconds": eff["inside_seconds"]}, now)
    db.commit()
    detail = _visit_detail(db, v)
    detail["created"] = [visit_svc.correction_dict(row)]
    return detail


# ---------------------------------------------------------------- scorecard / flags

@router.get("/scorecard")
def scorecard(request: Request, date_from: Optional[str] = None, date_to: Optional[str] = None,
              rep_id: Optional[str] = None, include_unvisited: bool = True, db: Session = Depends(get_db),
              now: int = Depends(now_ms)) -> dict[str, Any]:
    d_from, d_to = _range(db, now, date_from, date_to)
    maybe_close_stale(request, db, now)
    return scorecard_svc.compute_scorecard(db, d_from.isoformat(), d_to.isoformat(), rep_id,
                                           request.app.state.orders_source, include_unvisited)


@router.get("/flags")
def flags(request: Request, date_from: Optional[str] = None, date_to: Optional[str] = None,
          rep_id: Optional[str] = None, type_: Optional[str] = Query(default=None, alias="type"),
          include_untracked: bool = False,
          db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    if type_ is not None and type_ not in flags_svc.FLAG_TYPES:
        raise HTTPException(status_code=422, detail=f"type must be one of {flags_svc.FLAG_TYPES}")
    d_from, d_to = _range(db, now, date_from, date_to)
    maybe_close_stale(request, db, now)
    items = flags_svc.compute_flags(db, d_from, d_to, rep_id, now, include_untracked=include_untracked)
    if type_:
        items = [f for f in items if f["type"] == type_]
    counts = {t: 0 for t in flags_svc.FLAG_TYPES}
    for f in items:
        counts[f["type"]] += 1
    return {"date_from": d_from.isoformat(), "date_to": d_to.isoformat(), "rep_id": rep_id, "counts": counts,
            "items": items}


# ---------------------------------------------------------------- sites

def _site_out(s: Site) -> dict[str, Any]:
    d = serialize_site(s)
    d["updated_at_ms"] = s.updated_at_ms
    return d


@router.get("/sites")
def list_sites(q: Optional[str] = Query(default=None, max_length=100), rep_id: Optional[str] = None,
               active: Optional[bool] = None, page: int = Query(default=1, ge=1),
               page_size: int = Query(default=50, ge=1, le=500), db: Session = Depends(get_db)) -> dict[str, Any]:
    stmt = select(Site)
    if q and q.strip():
        term = q.strip()
        stmt = stmt.where(or_(Site.name.icontains(term, autoescape=True),
                              Site.address.icontains(term, autoescape=True),
                              Site.city.icontains(term, autoescape=True),
                              Site.site_id.icontains(term, autoescape=True)))
    if rep_id:
        stmt = stmt.where(Site.rep_id == rep_id)
    if active is not None:
        stmt = stmt.where(Site.active.is_(active))
    total = db.scalar(select(func.count()).select_from(stmt.subquery())) or 0
    rows = db.scalars(stmt.order_by(Site.name, Site.site_id).offset((page - 1) * page_size).limit(page_size)).all()
    # Batch 11: networks learned from tablet use, per site of this page, in one grouped query.
    seeded: dict[str, int] = {}
    if rows:
        seeded = dict(db.execute(
            select(SiteWifiSource.site_id, func.count())
            .where(SiteWifiSource.site_id.in_([s.site_id for s in rows]),
                   SiteWifiSource.source == wifi_svc.SOURCE_TABLET_IN_USE)
            .group_by(SiteWifiSource.site_id)).all())
    items = []
    for s in rows:
        d = _site_out(s)
        # Learning records are deleted whenever a network leaves the list, so this counts listed networks.
        d["wifi_tablet_seeded_count"] = int(seeded.get(s.site_id, 0))
        items.append(d)
    return {"items": items, "page": page, "page_size": page_size, "total": total,
            "sites_version": get_sites_version(db)}


@router.get("/sites/{site_id}")
def get_site(site_id: str, db: Session = Depends(get_db)) -> dict[str, Any]:
    s = db.get(Site, site_id)
    if s is None:
        raise HTTPException(status_code=404, detail="site not found")
    hist = db.scalars(select(AuditLog).where(AuditLog.target == f"site:{site_id}").order_by(AuditLog.id)).all()
    return {"site": _site_out(s), "sites_version": get_sites_version(db),
            "wifi_sources": wifi_svc.wifi_sources(db, s),
            "reassignment": ({"prev_rep_id": s.prev_rep_id, "reassigned_at_ms": s.reassigned_at_ms}
                             if s.reassigned_at_ms is not None else None),
            "owner_history": owner_history(s),
            "wifi_rep_blocks": wifi_svc.rep_blocks(db, s.rep_id),
            "history": [{"id": h.id, "username": h.username, "action": h.action, "detail": h.detail,
                         "created_at_ms": h.created_at_ms} for h in hist]}


@router.delete("/reps/{rep_id}/wifi-blocks/{bssid}")
def unblock_rep_wifi(rep_id: str, bssid: str, cu: CurrentUser = Depends(require_admin),
                     db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    """Admin only (CSRF). Remove a rep-scoped hotspot block; the BSSID may be learned again for that rep."""
    b = wifi_svc.normalize_bssid(bssid)
    if b is None:
        raise HTTPException(status_code=422, detail="bssid must look like aa:bb:cc:dd:ee:ff")
    restored = wifi_svc.unblock_rep(db, rep_id, b, cu.username, now)
    if restored is None:
        raise HTTPException(status_code=404, detail="no such rep Wi-Fi block")
    audit(db, cu.username, "wifi.rep_unblock", f"rep:{rep_id}", {"bssid": b}, now)
    if restored:
        audit(db, cu.username, "wifi.rep_unblock_restore", f"rep:{rep_id}", {"bssid": b, "site_ids": restored}, now)
    db.commit()
    # `restored_site_ids`: the rep's sites that got the BSSID back (may be empty), same list as the audit row.
    return {"rep_id": rep_id, "bssid": b, "unblocked": True, "restored_site_ids": list(restored)}


class SitePatchIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    entrance: Any = None
    footprint: Any = None
    footprint_quality: Any = None
    lot_radius_m: Any = None
    inside_radius_m: Any = None
    active: Any = None
    rep_id: Any = None  # batch 4: reassign the site to another rep's territory
    reason: Optional[str] = Field(default=None, max_length=1000)


@router.patch("/sites/{site_id}")
def update_site(site_id: str, body: SitePatchIn, cu: CurrentUser = Depends(require_manager),
                db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    s = db.get(Site, site_id)
    if s is None:
        raise HTTPException(status_code=404, detail="site not found")
    fields = {k: getattr(body, k) for k in body.model_fields_set if k != "reason"}
    if not fields:
        raise HTTPException(status_code=422, detail="no editable fields supplied")
    old_rep = s.rep_id
    try:
        version = patch_site(db, s, fields, cu.username, now, body.reason)
    except SiteValidationError as e:
        db.rollback()
        raise HTTPException(status_code=422, detail=str(e))
    rep_versions = rep_sites_versions(db, {old_rep, s.rep_id})
    db.commit()
    return {"site": _site_out(s), "sites_version": version, "rep_sites_versions": rep_versions}


# ---------------------------------------------------------------- devices / enroll codes / reps

@router.get("/devices")
def list_devices(rep_id: Optional[str] = None, include_revoked: bool = True, db: Session = Depends(get_db),
                 now: int = Depends(now_ms)) -> dict[str, Any]:
    stmt = select(Device)
    if rep_id:
        stmt = stmt.where(Device.rep_id == rep_id)
    if not include_revoked:
        stmt = stmt.where(Device.revoked_at_ms.is_(None))
    reps = {r.rep_id: r.name for r in db.scalars(select(Rep)).all()}
    rows = db.scalars(stmt.order_by(Device.rep_id, Device.created_at_ms)).all()
    cfg = config_svc.get_config(db)
    open_reps = _reps_with_open_visit(db)
    return {"items": [_device_dict(d, reps.get(d.rep_id), now, cfg, d.rep_id in open_reps) for d in rows]}


@router.post("/devices/{device_id}/revoke")
def revoke_device(device_id: str, cu: CurrentUser = Depends(require_manager), db: Session = Depends(get_db),
                  now: int = Depends(now_ms)) -> dict[str, Any]:
    d = db.get(Device, device_id)
    if d is None:
        raise HTTPException(status_code=404, detail="device not found")
    if d.revoked_at_ms is None:
        d.revoked_at_ms = now
        audit(db, cu.username, "device.revoke", f"device:{device_id}", {"rep_id": d.rep_id}, now)
        db.commit()
    rep = db.get(Rep, d.rep_id)
    return _device_dict(d, rep.name if rep else None, now, config_svc.get_config(db),
                        d.rep_id in _reps_with_open_visit(db))


def _rep_tz_map(db: Session, rep_ids: set[str]) -> dict[str, int]:
    """Latest known tz offset per rep (from its devices' heartbeats), else the configured default."""
    default = config_svc.get_config(db)["default_tz_offset_min"]
    devs: dict[str, list[Device]] = {rid: [] for rid in rep_ids}
    if rep_ids:
        for d in db.scalars(select(Device).where(Device.rep_id.in_(sorted(rep_ids)))).all():
            devs[d.rep_id].append(d)
    return {rid: flags_svc.latest_tz(ds, default) for rid, ds in devs.items()}


def _enroll_out(row: EnrollCode, now: int, tz_map: dict[str, int]) -> dict[str, Any]:
    out = accounts.enroll_code_dict(row, now)
    out["tz_offset_min"] = tz_map[row.rep_id]
    return out


@router.get("/enroll-codes")
def list_enroll_codes(rep_id: Optional[str] = None, db: Session = Depends(get_db),
                      now: int = Depends(now_ms)) -> dict[str, Any]:
    stmt = select(EnrollCode)
    if rep_id:
        stmt = stmt.where(EnrollCode.rep_id == rep_id)
    rows = db.scalars(stmt.order_by(EnrollCode.id.desc())).all()
    tz_map = _rep_tz_map(db, {r.rep_id for r in rows})
    return {"items": [_enroll_out(r, now, tz_map) for r in rows]}


class EnrollCodeIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    rep_id: str = Field(min_length=1, max_length=64)


@router.post("/enroll-codes", status_code=201)
def create_enroll_code(body: EnrollCodeIn, cu: CurrentUser = Depends(require_manager),
                       db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    try:
        code, row = accounts.create_enroll_code(db, body.rep_id, cu.username, now)
    except accounts.Conflict as e:  # untracked rep
        db.rollback()
        raise HTTPException(status_code=409, detail=str(e))
    except accounts.AccountError as e:
        db.rollback()
        raise HTTPException(status_code=422, detail=str(e))
    audit(db, cu.username, "enroll_code.create", f"rep:{body.rep_id}", {"code_id": row.id}, now)
    db.commit()
    out = _enroll_out(row, now, _rep_tz_map(db, {row.rep_id}))
    out["code"] = code
    return out


def _rep_dict(db: Session, r: Rep) -> dict[str, Any]:
    devs = db.scalars(select(Device).where(Device.rep_id == r.rep_id)).all()
    site_count = db.scalar(select(func.count()).select_from(Site).where(Site.rep_id == r.rep_id)) or 0
    return {"rep_id": r.rep_id, "name": r.name, "active": bool(r.active), "tracked": bool(r.tracked),
            "created_at_ms": r.created_at_ms,
            "device_count": len(devs), "active_device_count": sum(1 for d in devs if d.revoked_at_ms is None),
            "site_count": site_count}


@router.get("/reps")
def list_reps(db: Session = Depends(get_db)) -> dict[str, Any]:
    return {"items": [_rep_dict(db, r) for r in db.scalars(select(Rep).order_by(Rep.name)).all()]}


class RepIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    rep_id: str = Field(min_length=1, max_length=64)
    name: str = Field(min_length=1, max_length=200)
    tracked: bool = True


@router.post("/reps", status_code=201)
def create_rep(body: RepIn, cu: CurrentUser = Depends(require_manager), db: Session = Depends(get_db),
               now: int = Depends(now_ms)) -> dict[str, Any]:
    try:
        rep = accounts.create_rep(db, body.rep_id, body.name, now, tracked=body.tracked)
    except accounts.Conflict as e:
        db.rollback()
        raise HTTPException(status_code=409, detail=str(e))
    except accounts.AccountError as e:
        db.rollback()
        raise HTTPException(status_code=422, detail=str(e))
    audit(db, cu.username, "rep.create", f"rep:{rep.rep_id}", {"name": rep.name}, now)
    db.commit()
    return _rep_dict(db, rep)


class RepPatchIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: Optional[str] = Field(default=None, max_length=200)
    active: Optional[bool] = None
    tracked: Optional[bool] = None


@router.patch("/reps/{rep_id}")
def update_rep(rep_id: str, body: RepPatchIn, cu: CurrentUser = Depends(require_manager),
               db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    rep = db.get(Rep, rep_id)
    if rep is None:
        raise HTTPException(status_code=404, detail="rep not found")
    changes: dict[str, Any] = {}
    if "name" in body.model_fields_set:
        name = (body.name or "").strip()
        if not name:
            raise HTTPException(status_code=422, detail="name must not be empty")
        if name != rep.name:
            changes["name"] = {"old": rep.name, "new": name}
            rep.name = name
    if "active" in body.model_fields_set:
        if body.active is None:
            raise HTTPException(status_code=422, detail="active must be true or false")
        if body.active != bool(rep.active):
            changes["active"] = {"old": bool(rep.active), "new": body.active}
            rep.active = body.active
    if "tracked" in body.model_fields_set:
        if body.tracked is None:
            raise HTTPException(status_code=422, detail="tracked must be true or false")
        if body.tracked != bool(rep.tracked):
            changes["tracked"] = {"old": bool(rep.tracked), "new": body.tracked}
            rep.tracked = body.tracked
    if not body.model_fields_set:
        raise HTTPException(status_code=422, detail="nothing to change")
    if changes:
        audit(db, cu.username, "rep.patch", f"rep:{rep.rep_id}", {"changes": changes}, now)
        db.commit()
    return _rep_dict(db, rep)


class PurgeIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    confirm_rep_id: str = Field(min_length=1, max_length=64)
    clear_blacklist_from_rep: bool = False


@router.post("/reps/{rep_id}/purge-tracking")
def purge_tracking(rep_id: str, body: PurgeIn, cu: CurrentUser = Depends(require_admin),
                   db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    """Admin only. Deletes the rep's device-derived tracking data; keeps manual visits, sites and the audit log.
    The body must repeat the rep_id (`confirm_rep_id`) so a mistyped URL cannot wipe the wrong rep."""
    if db.get(Rep, rep_id) is None:
        raise HTTPException(status_code=404, detail="rep not found")
    if body.confirm_rep_id != rep_id:
        raise HTTPException(status_code=422, detail="confirm_rep_id must equal the rep_id in the URL")
    counts = purge_rep_tracking(db, rep_id, cu.username, now,
                                clear_blacklist_from_rep=body.clear_blacklist_from_rep)
    db.commit()
    return {"rep_id": rep_id, "purged_by": cu.username, "purged_at_ms": now, "counts": counts}


# ---------------------------------------------------------------- config

@router.get("/config")
def get_config(db: Session = Depends(get_db)) -> dict[str, Any]:
    return config_svc.manager_config(config_svc.get_config(db))


@router.put("/config")
def put_config(body: dict[str, Any] = Body(...), cu: CurrentUser = Depends(require_manager),
               db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    current = config_svc.get_config(db)
    try:
        new = config_svc.validate_and_merge(current, body)
    except config_svc.ConfigError as e:
        raise HTTPException(status_code=422, detail=str(e))
    config_svc.save_config(db, new)
    audit(db, cu.username, "config.put", "config", {"old": current, "new": new}, now)
    db.commit()
    return config_svc.manager_config(new)


# ---------------------------------------------------------------- users (admin only)

@router.get("/users")
def list_users(cu: CurrentUser = Depends(require_admin), db: Session = Depends(get_db)) -> dict[str, Any]:
    return {"items": [user_dict(u) for u in db.scalars(select(User).order_by(User.username)).all()]}


class UserIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    username: str = Field(min_length=1, max_length=64)
    password: str = Field(min_length=1, max_length=256)
    role: str


@router.post("/users", status_code=201)
def create_user(body: UserIn, cu: CurrentUser = Depends(require_admin), db: Session = Depends(get_db),
                now: int = Depends(now_ms)) -> dict[str, Any]:
    try:
        user = accounts.create_user(db, body.username, body.password, body.role, now)
    except accounts.Conflict as e:
        db.rollback()
        raise HTTPException(status_code=409, detail=str(e))
    except accounts.AccountError as e:
        db.rollback()
        raise HTTPException(status_code=422, detail=str(e))
    audit(db, cu.username, "user.create", f"user:{user.username}", {"role": user.role}, now)
    db.commit()
    return user_dict(user)


class UserPatchIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    role: Optional[str] = None
    active: Optional[bool] = None
    password: Optional[str] = Field(default=None, max_length=256)


@router.patch("/users/{user_id}")
def update_user(user_id: int, body: UserPatchIn, cu: CurrentUser = Depends(require_admin),
                db: Session = Depends(get_db), now: int = Depends(now_ms)) -> dict[str, Any]:
    user = db.get(User, user_id)
    if user is None:
        raise HTTPException(status_code=404, detail="user not found")
    changed: dict[str, Any] = {}
    if body.role is not None:
        if body.role not in ("manager", "admin"):
            raise HTTPException(status_code=422, detail="role must be manager or admin")
        if user.id == cu.user_id and body.role != "admin":
            raise HTTPException(status_code=400, detail="cannot demote yourself")
        changed["role"] = body.role
        user.role = body.role
    if body.active is not None:
        if user.id == cu.user_id and not body.active:
            raise HTTPException(status_code=400, detail="cannot deactivate yourself")
        changed["active"] = body.active
        user.active = body.active
    if body.password is not None:
        try:
            accounts.validate_password(body.password)
        except accounts.AccountError as e:
            raise HTTPException(status_code=422, detail=str(e))
        user.password_hash = hash_password(body.password)
        changed["password"] = "changed"
    if not changed:
        raise HTTPException(status_code=422, detail="nothing to change")
    if "password" in changed or changed.get("active") is False:
        db.execute(delete(UserSession).where(UserSession.user_id == user.id))
    audit(db, cu.username, "user.patch", f"user:{user.username}", changed, now)
    db.commit()
    return user_dict(user)
