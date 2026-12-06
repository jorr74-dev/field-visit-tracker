"""Read-side review flags (contract section 4). Never stored, never penalties.

type                              severity  rule
LOT_ONLY                          medium    effective status LOT_ONLY with lot stop >= 5 min
SHORT_VISIT                       low       effective status CONFIRMED with inside < 10 min
UNVERIFIED                        medium    effective status UNVERIFIED (awaiting review)
MOCK_LOCATION                     high      HEALTH MOCK_LOCATION events (one per rep per local day, with count)
TRACKING_UNAVAILABLE              high      no heartbeat for > 30 min inside the work window on a work day (one per
                                            gap), or heartbeats / HEALTH reporting location off or location
                                            permission missing inside the work window (one per rep/day/reason)
ACTIVITY_PERMISSION_MISSING       low       HEALTH PERMISSION_REVOKED whose detail names activity recognition
                                            (location still works, so this is NOT tracking-unavailable)
BATTERY_OPTIMIZATION_NOT_EXEMPT   medium    a device's latest heartbeat of the day reports
                                            battery_optimization_exempt=false (tracking may not auto-start)
AUTO_CLOSED_NO_ENTRY              medium    visit auto-closed by the stale-OPEN sweep with zero inside time
                                            (effective TRACKING_GAP); not counted as a visit in the scorecard
LONG_VISIT                        medium    closed device visit with lot time over 16 h (accepted up to 72 h;
                                            usually a missed departure, e.g. a visit swept over a weekend) not yet
                                            confirmed by a manager correction; its inside time is held out of the
                                            scorecard totals (held_long_visit_hours) until then
START_REFUSED / KEY_LOST HEALTH   high      raised as TRACKING_UNAVAILABLE inside the work window

Nothing here depends on the hour of a visit: evening events (dinners to 22:00+) are ordinary visits.
Device/health flags (everything except the visit flags) are only computed for active, tracked reps. Untracked
reps (managers) are left out entirely unless asked for (rep_id given, or include_untracked). Manual and voided
visits raise no flags.
"""
from __future__ import annotations

from collections import defaultdict
from datetime import date, timedelta
from typing import Any, Optional

from sqlalchemy import select
from sqlalchemy.orm import Session

from ..models import Device, Event, Rep, Site, Visit
from . import visits as visit_svc
from .common import date_range, event_window_ms, local_date_of, local_midnight_ms, minutes
from .config import get_config, hhmm_to_min

LOT_ONLY_MIN_S = 300
SHORT_VISIT_MAX_S = 600
HEARTBEAT_GAP_MS = 30 * 60_000
LONG_VISIT_MIN_S = 16 * 3600
FLAG_TYPES = ("LOT_ONLY", "SHORT_VISIT", "TRACKING_UNAVAILABLE", "MOCK_LOCATION", "UNVERIFIED",
              "ACTIVITY_PERMISSION_MISSING", "BATTERY_OPTIMIZATION_NOT_EXEMPT", "AUTO_CLOSED_NO_ENTRY", "LONG_VISIT")
VISIT_FLAG_TYPES = ("LOT_ONLY", "SHORT_VISIT", "UNVERIFIED", "AUTO_CLOSED_NO_ENTRY", "LONG_VISIT")
SEVERITY = {
    "LOT_ONLY": "medium", "SHORT_VISIT": "low", "UNVERIFIED": "medium", "MOCK_LOCATION": "high",
    "TRACKING_UNAVAILABLE": "high", "ACTIVITY_PERMISSION_MISSING": "low", "BATTERY_OPTIMIZATION_NOT_EXEMPT": "medium",
    "AUTO_CLOSED_NO_ENTRY": "medium", "LONG_VISIT": "medium",
}


def is_held_long_visit(eff: dict[str, Any]) -> bool:
    """Closed device visit with lot time over 16 h that no manager correction has confirmed yet: flagged
    LONG_VISIT, and its inside time is held out of scorecard totals (batch 6, review r3 M-5)."""
    # Review r4 L-2: only a correction of status or inside intervals is a judgement on the time; a site-only
    # correction does not release the held inside time.
    confirmed = {"status", "inside_intervals", visit_svc.CONFIRM_AS_RECORDED} & set(eff.get("corrected_fields") or [])
    return (eff["status"] not in (visit_svc.OPEN, visit_svc.MANUAL) and (eff["lot_seconds"] or 0) > LONG_VISIT_MIN_S
            and not confirmed)


def is_auto_closed_no_entry(eff: dict[str, Any]) -> bool:
    """Server-swept visit (tablet went silent) that never recorded inside time; effective values, so a
    manager correction of status or intervals resolves it."""
    return bool(eff.get("auto_closed")) and eff["status"] == visit_svc.TRACKING_GAP \
        and int(eff["inside_seconds"] or 0) == 0


def is_activity_permission(detail: Optional[str]) -> bool:
    """PERMISSION_REVOKED detail naming activity recognition (e.g. "ACTIVITY_RECOGNITION",
    "android.permission.ACTIVITY_RECOGNITION", "activity recognition")."""
    return bool(detail) and "activity" in detail.lower()  # type: ignore[union-attr]


def visit_flag_types(eff: dict[str, Any]) -> list[str]:
    out = []
    if eff["status"] == visit_svc.LOT_ONLY and (eff["lot_seconds"] or 0) >= LOT_ONLY_MIN_S:
        out.append("LOT_ONLY")
    if eff["status"] == visit_svc.CONFIRMED and (eff["inside_seconds"] or 0) < SHORT_VISIT_MAX_S:
        out.append("SHORT_VISIT")
    if eff["status"] == visit_svc.UNVERIFIED:
        out.append("UNVERIFIED")
    if is_auto_closed_no_entry(eff):
        out.append("AUTO_CLOSED_NO_ENTRY")
    if is_held_long_visit(eff):
        out.append("LONG_VISIT")
    return out


def _flag(ftype: str, rep_id: str, day: str, tz_offset_min: int, *, visit_id: Optional[str] = None,
          site_id: Optional[str] = None, site_name: Optional[str] = None, device_id: Optional[str] = None,
          start_ms: Optional[int] = None, end_ms: Optional[int] = None, mins: Optional[float] = None,
          count: int = 1, detail: str = "", key: str = "") -> dict[str, Any]:
    return {
        "flag_id": f"{ftype}:{rep_id}:{day}:{key or visit_id or start_ms}",
        "type": ftype, "severity": SEVERITY[ftype], "rep_id": rep_id, "date": day,
        "tz_offset_min": tz_offset_min, "visit_id": visit_id, "site_id": site_id, "site_name": site_name,
        "device_id": device_id, "start_ms": start_ms, "end_ms": end_ms, "minutes": mins, "count": count,
        "detail": detail,
    }


def load_effective_visits(db: Session, d_from: str, d_to: str, rep_id: Optional[str] = None,
                          include_voided: bool = False) -> list[dict[str, Any]]:
    q = select(Visit).where(Visit.local_date >= d_from, Visit.local_date <= d_to)
    if rep_id:
        q = q.where(Visit.rep_id == rep_id)
    if not include_voided:
        q = q.where(Visit.voided_at_ms.is_(None))
    rows = list(db.scalars(q).all())
    return visit_svc.effective_views(db, rows)


def site_names(db: Session, site_ids: set[str]) -> dict[str, Site]:
    out: dict[str, Site] = {}
    ids = sorted(s for s in site_ids if s)
    for i in range(0, len(ids), 500):
        for s in db.scalars(select(Site).where(Site.site_id.in_(ids[i:i + 500]))).all():
            out[s.site_id] = s
    return out


def latest_tz(devices: list[Device], fallback: int) -> int:
    """Latest known tz offset for a rep/device set (from heartbeats), else the configured default."""
    for d in sorted(devices, key=lambda d: d.last_heartbeat_ms or 0, reverse=True):
        if d.last_tz_offset_min is not None:
            return d.last_tz_offset_min
    return fallback


def rep_tz(day_events: list[Event], devices: list[Device], fallback: int) -> int:
    if day_events:
        return day_events[0].tz_offset_min
    return latest_tz(devices, fallback)


def work_window(day: date, tz: int, cfg: dict[str, Any]) -> Optional[tuple[int, int]]:
    """The work window that STARTS on local date `day` (None on a non-work day). A window whose end is not
    after its start crosses midnight (e.g. 07:00-01:00) and ends on the next local date."""
    if day.isoweekday() not in cfg["work_days"]:
        return None
    mid = local_midnight_ms(day, tz)
    start_min, end_min = hhmm_to_min(cfg["work_start"]), hhmm_to_min(cfg["work_end"])
    if end_min <= start_min:
        end_min += 24 * 60
    return mid + start_min * 60_000, mid + end_min * 60_000


def in_work_hours(now_ms: int, tz: int, cfg: dict[str, Any]) -> bool:
    """Inside today's window, or inside yesterday's window if that one crosses midnight."""
    today = date.fromisoformat(local_date_of(now_ms, tz))
    for d in (today, today - timedelta(days=1)):
        w = work_window(d, tz, cfg)
        if w is not None and w[0] <= now_ms < w[1]:
            return True
    return False


def heartbeat_gaps(window: Optional[tuple[int, int]], hb_times: list[int], devices: list[Device],
                   now_ms: int) -> list[list[int]]:
    """Gaps > 30 min without heartbeat, inside the work window, while the rep had an enrolled device."""
    if window is None:
        return []
    ws, we = window
    devs = [d for d in devices if d.created_at_ms < we and (d.revoked_at_ms is None or d.revoked_at_ms > ws)]
    if not devs:
        return []
    start = max(ws, min(d.created_at_ms for d in devs))
    if any(d.revoked_at_ms is None for d in devs):
        end = min(we, now_ms)
    else:
        end = min(we, now_ms, max(d.revoked_at_ms for d in devs))  # type: ignore[type-var]
    if end <= start:
        return []
    points = [start] + sorted(t for t in hb_times if start < t < end) + [end]
    return [[a, b] for a, b in zip(points, points[1:]) if b - a > HEARTBEAT_GAP_MS]


class RepDayContext:
    """Heartbeat / health facts for a set of reps over a local-date range.

    Events are loaded once and bucketed by (rep_id, local date) once, so each rep-day lookup is O(1)
    instead of a rescan of the rep's whole event list."""

    def __init__(self, db: Session, rep_ids: list[str], d_from: date, d_to: date, now_ms: int) -> None:
        self.cfg = get_config(db)
        self.now_ms = now_ms
        self.buckets: dict[tuple[str, str], list[Event]] = defaultdict(list)
        self.devices: dict[str, list[Device]] = defaultdict(list)
        self._windows: dict[tuple[str, str], tuple[int, Optional[tuple[int, int]]]] = {}
        if not rep_ids:
            return
        lo, hi = event_window_ms(d_from, d_to)
        q = (select(Event)
             .where(Event.rep_id.in_(rep_ids), Event.type.in_(("HEARTBEAT", "HEALTH")),
                    Event.t_ms >= lo, Event.t_ms <= hi)
             .order_by(Event.t_ms, Event.event_id))
        for e in db.scalars(q).all():
            self.buckets[(e.rep_id, local_date_of(e.t_ms, e.tz_offset_min))].append(e)
        for d in db.scalars(select(Device).where(Device.rep_id.in_(rep_ids))).all():
            self.devices[d.rep_id].append(d)

    def day_events(self, rep_id: str, day: str) -> list[Event]:
        return self.buckets.get((rep_id, day), [])

    def tz_and_window(self, rep_id: str, day: date) -> tuple[int, Optional[tuple[int, int]]]:
        k = (rep_id, day.isoformat())
        if k not in self._windows:
            tz = rep_tz(self.day_events(rep_id, k[1]), self.devices.get(rep_id, []), self.cfg["default_tz_offset_min"])
            self._windows[k] = (tz, work_window(day, tz, self.cfg))
        return self._windows[k]

    def tz(self, rep_id: str, day: date) -> int:
        return self.tz_and_window(rep_id, day)[0]

    def window(self, rep_id: str, day: date) -> Optional[tuple[int, int]]:
        return self.tz_and_window(rep_id, day)[1]

    def window_events(self, rep_id: str, day: date) -> list[Event]:
        """Events that can fall inside the window starting on `day`: that day's bucket, plus the next day's
        bucket when the window crosses midnight (the events are filtered by the window bounds by callers)."""
        evs = list(self.day_events(rep_id, day.isoformat()))
        w = self.window(rep_id, day)
        if w is not None and w[1] > local_midnight_ms(day + timedelta(days=1), self.tz(rep_id, day)):
            evs += [e for e in self.day_events(rep_id, (day + timedelta(days=1)).isoformat()) if e.t_ms < w[1]]
        return evs

    def gaps(self, rep_id: str, day: date) -> list[list[int]]:
        hb = [e.t_ms for e in self.window_events(rep_id, day) if e.type == "HEARTBEAT"]
        return heartbeat_gaps(self.window(rep_id, day), hb, self.devices.get(rep_id, []), self.now_ms)


def _health_flags(ctx: RepDayContext, rep_id: str, day: date) -> list[dict[str, Any]]:
    ds = day.isoformat()
    evs = ctx.day_events(rep_id, ds)
    tz, window = ctx.tz_and_window(rep_id, day)
    out: list[dict[str, Any]] = []
    mock = [e for e in evs if e.type == "HEALTH" and e.payload.get("kind") == "MOCK_LOCATION"]
    if mock:
        out.append(_flag("MOCK_LOCATION", rep_id, ds, tz, start_ms=mock[0].t_ms, end_ms=mock[-1].t_ms,
                         count=len(mock), detail=f"mock location reported {len(mock)} time(s)", key="mock"))
    for g in ctx.gaps(rep_id, day):
        out.append(_flag("TRACKING_UNAVAILABLE", rep_id, ds, tz, start_ms=g[0], end_ms=g[1],
                         mins=minutes((g[1] - g[0]) / 1000), detail="no heartbeat for more than 30 min in work window",
                         key=f"gap:{g[0]}"))
    if window is not None:
        ws, we = window
        loc_off: list[Event] = []
        perm: list[Event] = []
        activity: list[Event] = []
        refused: list[Event] = []
        key_lost: list[Event] = []
        for e in ctx.window_events(rep_id, day):
            if not ws <= e.t_ms <= we:
                continue
            p = e.payload
            if e.type == "HEARTBEAT":
                if p.get("location_enabled") is False:
                    loc_off.append(e)
                if p.get("fine_permission") is False or p.get("background_permission") is False:
                    perm.append(e)
            elif e.type == "HEALTH":
                if p.get("kind") == "LOCATION_DISABLED":
                    loc_off.append(e)
                elif p.get("kind") == "PERMISSION_REVOKED":
                    (activity if is_activity_permission(p.get("detail")) else perm).append(e)
                elif p.get("kind") == "START_REFUSED":
                    refused.append(e)
                elif p.get("kind") == "KEY_LOST":
                    key_lost.append(e)
        if refused:
            out.append(_flag("TRACKING_UNAVAILABLE", rep_id, ds, tz, start_ms=refused[0].t_ms,
                             end_ms=refused[-1].t_ms, count=len(refused),
                             detail="Android refused to start tracking (START_REFUSED)", key="start_refused"))
        if key_lost:
            out.append(_flag("TRACKING_UNAVAILABLE", rep_id, ds, tz, start_ms=key_lost[0].t_ms,
                             end_ms=key_lost[-1].t_ms, count=len(key_lost),
                             detail="device key lost; the tablet must be re-enrolled (KEY_LOST)", key="key_lost"))
        if loc_off:
            out.append(_flag("TRACKING_UNAVAILABLE", rep_id, ds, tz, start_ms=loc_off[0].t_ms,
                             end_ms=loc_off[-1].t_ms, count=len(loc_off), detail="device reported location off",
                             key="location_off"))
        if perm:
            out.append(_flag("TRACKING_UNAVAILABLE", rep_id, ds, tz, start_ms=perm[0].t_ms, end_ms=perm[-1].t_ms,
                             count=len(perm), detail="device reported location permission missing",
                             key="permission_missing"))
        if activity:
            out.append(_flag("ACTIVITY_PERMISSION_MISSING", rep_id, ds, tz, start_ms=activity[0].t_ms,
                             end_ms=activity[-1].t_ms, count=len(activity),
                             detail="activity recognition permission missing (location still works; motion "
                                    "detection degraded)", key="activity_permission"))
    # Latest heartbeat of the day per device.
    latest: dict[str, Event] = {}
    for e in evs:
        if e.type == "HEARTBEAT":
            latest[e.device_id] = e  # evs is time-ordered
    for device_id, e in sorted(latest.items()):
        if e.payload.get("battery_optimization_exempt") is False:
            out.append(_flag("BATTERY_OPTIMIZATION_NOT_EXEMPT", rep_id, ds, tz, device_id=device_id,
                             start_ms=e.t_ms, end_ms=e.t_ms,
                             detail="battery optimisation not disabled for the app; tracking may not auto-start",
                             key=f"battery:{device_id}"))
    return out


def compute_flags(db: Session, d_from: date, d_to: date, rep_id: Optional[str], now_ms: int,
                  include_untracked: bool = False) -> list[dict[str, Any]]:
    q = select(Rep)
    if rep_id:
        q = q.where(Rep.rep_id == rep_id)
    reps = list(db.scalars(q).all())
    # An explicitly requested rep is always shown; otherwise untracked reps (managers) are omitted by default.
    visible = {r.rep_id for r in reps if r.tracked or include_untracked or rep_id}
    device_rep_ids = [r.rep_id for r in reps if r.active and r.tracked]
    effs = [e for e in load_effective_visits(db, d_from.isoformat(), d_to.isoformat(), rep_id)
            if e["rep_id"] in visible]
    sites = site_names(db, {e["site_id"] for e in effs})
    flags: list[dict[str, Any]] = []
    for eff in effs:
        site = sites.get(eff["site_id"])
        for ftype in visit_flag_types(eff):
            if ftype == "LOT_ONLY":
                mins, detail = minutes(eff["lot_seconds"]), "stopped on the lot, never detected inside"
            elif ftype == "SHORT_VISIT":
                mins, detail = minutes(eff["inside_seconds"]), "confirmed visit with under 10 min inside"
            elif ftype == "AUTO_CLOSED_NO_ENTRY":
                mins, detail = minutes(eff["lot_seconds"]), \
                    "tablet went silent before the visit closed; no inside time recorded (not counted as a visit)"
            elif ftype == "LONG_VISIT":
                mins, detail = minutes(eff["lot_seconds"]), \
                    "on the property for over 16 h; check for a missed departure (accepted, review only)"
            else:
                mins, detail = minutes(eff["inside_seconds"]), "visit awaiting review"
            flags.append(_flag(ftype, eff["rep_id"], eff["local_date"], eff["tz_offset_min"],
                               visit_id=eff["visit_id"], site_id=eff["site_id"],
                               site_name=site.name if site else None, device_id=eff["device_id"],
                               start_ms=eff["lot_arrive_ms"], end_ms=eff["lot_depart_ms"], mins=mins,
                               detail=detail))
    ctx = RepDayContext(db, device_rep_ids, d_from, d_to, now_ms)
    for rid in device_rep_ids:
        for day in date_range(d_from, d_to):
            flags.extend(_health_flags(ctx, rid, day))
    flags.sort(key=lambda f: (f["date"], f["rep_id"], f["start_ms"] or 0, f["type"]))
    return flags
