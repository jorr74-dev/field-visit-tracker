"""Device event batch ingest (contract section 3 + section 4 server rules).

Every event is validated individually; a rejected event never fails the batch. Idempotent on
event_id. Payloads are normalised to the contract keys before storage (unknown keys dropped, so
e.g. a HEARTBEAT can never smuggle coordinates into storage).
"""
from __future__ import annotations

import math
import re
from typing import Any, Optional

from sqlalchemy import select
from sqlalchemy.orm import Session

from ..models import Device, Event, Rep, Site, Visit
from ..settings import Settings
from . import visits as visit_svc
from . import wifi as wifi_svc
from .common import haversine_m
from .sites import owner_history, site_anchor

EVENT_TYPES = ("TRANSITION", "VISIT_CLOSED", "TRACK_SAMPLE", "WIFI_PROPOSAL", "REP_CONFIRM", "HEARTBEAT", "HEALTH")
VISIT_TYPES = ("TRANSITION", "VISIT_CLOSED", "TRACK_SAMPLE", "WIFI_PROPOSAL", "REP_CONFIRM")
REBUILD_TYPES = ("TRANSITION", "VISIT_CLOSED", "TRACK_SAMPLE", "REP_CONFIRM")
TRANSITION_KINDS = ("LOT_ARRIVE", "INSIDE_ENTER", "INSIDE_EXIT", "LOT_DEPART", "GAP_START", "GAP_END")
HEALTH_KINDS = ("MOCK_LOCATION", "LOCATION_DISABLED", "PERMISSION_REVOKED", "SERVICE_RESTARTED", "BOOT", "START_REFUSED", "KEY_LOST")
# Contract v3: the engine adds "tablet_use" when tablet use out of the vehicle reached tabletUseMinS.
SIGNALS = ("geo", "wifi", "gnss", "tablet_use")
SAMPLING_MODES = ("FAR", "NEAR", "INSIDE")
COORD_KEYS = ("lat", "lon", "lng", "latitude", "longitude", "location", "coords", "accuracy_m")

ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:\-]{0,63}$")
SITE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.:\-]{0,127}$")

MAX_CANDIDATES = 20
MAX_INTERVALS = 100
MAX_BSSIDS = 50
# Sanity cap only (batch 4): a swept visit's late VISIT_CLOSED over a weekend can legitimately span > 24 h.
# Anything over 16 h is accepted but raises the LONG_VISIT review flag.
MAX_VISIT_SPAN_MS = 72 * 3_600_000
MAX_VISIT_SPAN_S = MAX_VISIT_SPAN_MS // 1000
DETECTED_AT_TOLERANCE_MS = 24 * 3_600_000
INTERVAL_TOLERANCE_MS = 5 * 60_000
TRACK_SAMPLE_MAX_DIST_M = 1000.0
MANUAL_OWNER = "\x00manual"  # sentinel in the owner cache; never a valid rep_id
# A previous site owner's events are accepted only if received within this long after the reassignment.
REASSIGN_GRACE_MS = 7 * 86_400_000


class Rejected(Exception):
    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class BatchError(Exception):
    def __init__(self, status: int, detail: str) -> None:
        super().__init__(detail)
        self.status = status
        self.detail = detail


# ---------------------------------------------------------------- primitive validators

def _int(v: Any, name: str, lo: Optional[int] = None, hi: Optional[int] = None, nullable: bool = False) -> Optional[int]:
    if v is None:
        if nullable:
            return None
        raise Rejected(f"{name} is required")
    if isinstance(v, float) and math.isfinite(v) and v.is_integer():
        v = int(v)
    if isinstance(v, bool) or not isinstance(v, int):
        raise Rejected(f"{name} must be an integer")
    if lo is not None and v < lo:
        raise Rejected(f"{name} below minimum {lo}")
    if hi is not None and v > hi:
        raise Rejected(f"{name} above maximum {hi}")
    return v


def _num(v: Any, name: str, lo: float, hi: float, nullable: bool = False) -> Optional[float]:
    if v is None:
        if nullable:
            return None
        raise Rejected(f"{name} is required")
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v):
        raise Rejected(f"{name} must be a finite number")
    if not (lo <= v <= hi):
        raise Rejected(f"{name} out of range [{lo}, {hi}]")
    return float(v)


def _bool(v: Any, name: str, nullable: bool = True) -> Optional[bool]:
    if v is None and nullable:
        return None
    if not isinstance(v, bool):
        raise Rejected(f"{name} must be a boolean")
    return v


def _str(v: Any, name: str, maxlen: int, nullable: bool = True) -> Optional[str]:
    if v is None:
        if nullable:
            return None
        raise Rejected(f"{name} is required")
    if not isinstance(v, str):
        raise Rejected(f"{name} must be a string")
    if len(v) > maxlen:
        raise Rejected(f"{name} longer than {maxlen}")
    return v


def _id(v: Any, name: str, regex: re.Pattern = ID_RE) -> str:
    if not isinstance(v, str) or not regex.match(v):
        raise Rejected(f"{name} missing or malformed")
    return v


def _candidates(v: Any) -> list[dict[str, Any]]:
    if v is None:
        return []
    if not isinstance(v, list) or len(v) > MAX_CANDIDATES:
        raise Rejected(f"candidates must be a list of at most {MAX_CANDIDATES}")
    out = []
    for c in v:
        if not isinstance(c, dict):
            raise Rejected("candidate must be an object")
        out.append({
            "site_id": _id(c.get("site_id"), "candidate.site_id", SITE_ID_RE),
            "score": _num(c.get("score"), "candidate.score", 0.0, 1.0),
            "distance_m": _num(c.get("distance_m"), "candidate.distance_m", 0.0, 100_000.0),
        })
    return out


# ---------------------------------------------------------------- payload validators

def _p_transition(p: dict[str, Any], t_ms: int) -> dict[str, Any]:
    kind = p.get("kind")
    if kind not in TRANSITION_KINDS:
        raise Rejected("payload.kind invalid")
    detected = _int(p.get("detected_at_ms"), "payload.detected_at_ms", nullable=True)
    if detected is not None and abs(detected - t_ms) > DETECTED_AT_TOLERANCE_MS:
        raise Rejected("payload.detected_at_ms too far from t_ms")
    return {"kind": kind, "detected_at_ms": detected,
            "score": _num(p.get("score"), "payload.score", 0.0, 1.0, nullable=True),
            "candidates": _candidates(p.get("candidates"))}


def _p_visit_closed(p: dict[str, Any], window: tuple[int, int]) -> dict[str, Any]:
    arrive = _int(p.get("lot_arrive_ms"), "payload.lot_arrive_ms", window[0], window[1])
    depart = _int(p.get("lot_depart_ms"), "payload.lot_depart_ms", window[0], window[1])
    if depart < arrive:
        raise Rejected("payload.lot_depart_ms before lot_arrive_ms")
    if depart - arrive > MAX_VISIT_SPAN_MS:
        raise Rejected("visit longer than 72 h")
    ivs = p.get("inside_intervals")
    if ivs is None:
        ivs = []
    if not isinstance(ivs, list) or len(ivs) > MAX_INTERVALS:
        raise Rejected(f"payload.inside_intervals must be a list of at most {MAX_INTERVALS}")
    intervals = []
    for iv in ivs:
        if not isinstance(iv, (list, tuple)) or len(iv) != 2:
            raise Rejected("inside interval must be [start_ms, end_ms]")
        s = _int(iv[0], "interval start")
        e = _int(iv[1], "interval end")
        if e < s:
            raise Rejected("inside interval end before start")
        if s < arrive - INTERVAL_TOLERANCE_MS or e > depart + INTERVAL_TOLERANCE_MS:
            raise Rejected("inside interval outside the lot window")
        intervals.append([s, e])
    status = p.get("status")
    if status not in visit_svc.CLOSED_STATUSES:
        raise Rejected("payload.status invalid")
    signals = p.get("signals_used") or []
    if not isinstance(signals, list) or any(s not in SIGNALS for s in signals):
        raise Rejected("payload.signals_used invalid")
    ambiguous = p.get("ambiguous", False)
    if not isinstance(ambiguous, bool):
        raise Rejected("payload.ambiguous must be a boolean")
    return {
        "lot_arrive_ms": arrive,
        "lot_depart_ms": depart,
        "inside_intervals": intervals,
        "inside_seconds": _int(p.get("inside_seconds"), "payload.inside_seconds", 0, MAX_VISIT_SPAN_S),
        "lot_seconds": _int(p.get("lot_seconds"), "payload.lot_seconds", 0, MAX_VISIT_SPAN_S),
        "status": status,
        "confidence": _num(p.get("confidence"), "payload.confidence", 0.0, 1.0, nullable=True),
        "signals_used": list(dict.fromkeys(signals)),
        "ambiguous": ambiguous,
        "candidates": _candidates(p.get("candidates")),
        "gap_seconds": _int(p.get("gap_seconds") or 0, "payload.gap_seconds", 0, MAX_VISIT_SPAN_S),
    }


def _p_track_sample(p: dict[str, Any]) -> dict[str, Any]:
    return {
        "lat": _num(p.get("lat"), "payload.lat", -90.0, 90.0),
        "lon": _num(p.get("lon"), "payload.lon", -180.0, 180.0),
        "accuracy_m": _num(p.get("accuracy_m"), "payload.accuracy_m", 0.0, 10_000.0),
        "speed_mps": _num(p.get("speed_mps"), "payload.speed_mps", 0.0, 120.0, nullable=True),
        "score": _num(p.get("score"), "payload.score", 0.0, 1.0),
        "state": _str(p.get("state"), "payload.state", 32),
    }


def _p_wifi(p: dict[str, Any]) -> dict[str, Any]:
    b = p.get("bssids")
    if not isinstance(b, list) or not b or len(b) > MAX_BSSIDS:
        raise Rejected(f"payload.bssids must be a non-empty list of at most {MAX_BSSIDS}")
    out = []
    for x in b:
        nb = wifi_svc.normalize_bssid(x) if isinstance(x, str) else None
        if nb is None:
            raise Rejected("payload.bssids contains a malformed BSSID")
        out.append(nb)
    source = p.get("source")
    if source is None:
        source = wifi_svc.SOURCE_CONFIRMED_VISIT
    elif source not in wifi_svc.PROPOSAL_SOURCES:
        raise Rejected(f"payload.source must be one of {wifi_svc.PROPOSAL_SOURCES}")
    return {"bssids": list(dict.fromkeys(out)), "source": source}


def _p_rep_confirm(p: dict[str, Any]) -> dict[str, Any]:
    return {"note": _str(p.get("note"), "payload.note", 500)}


def _p_heartbeat(p: dict[str, Any]) -> dict[str, Any]:
    for k in COORD_KEYS:
        if k in p:
            raise Rejected("HEARTBEAT must not carry coordinates")
    mode = p.get("sampling_mode")
    if mode is not None and mode not in SAMPLING_MODES:
        raise Rejected("payload.sampling_mode invalid")
    return {
        "battery_pct": _int(p.get("battery_pct"), "payload.battery_pct", 0, 100, nullable=True),
        "location_enabled": _bool(p.get("location_enabled"), "payload.location_enabled"),
        "fine_permission": _bool(p.get("fine_permission"), "payload.fine_permission"),
        "background_permission": _bool(p.get("background_permission"), "payload.background_permission"),
        "battery_optimization_exempt": _bool(p.get("battery_optimization_exempt"),
                                             "payload.battery_optimization_exempt"),
        "tracking_active": _bool(p.get("tracking_active"), "payload.tracking_active"),
        "in_work_window": _bool(p.get("in_work_window"), "payload.in_work_window"),
        "sampling_mode": mode,
        "app_version": _str(p.get("app_version"), "payload.app_version", 32),
        "queue_depth": _int(p.get("queue_depth"), "payload.queue_depth", 0, 10_000_000, nullable=True),
        # Batch 8 (optional): device has a step sensor; the app's car/MiFi hotspot filter is active.
        "step_sensor": _bool(p.get("step_sensor"), "payload.step_sensor"),
        "hotspot_filter_active": _bool(p.get("hotspot_filter_active"), "payload.hotspot_filter_active"),
    }


def _p_health(p: dict[str, Any]) -> dict[str, Any]:
    kind = p.get("kind")
    if kind not in HEALTH_KINDS:
        raise Rejected("payload.kind invalid")
    return {"kind": kind, "detail": _str(p.get("detail"), "payload.detail", 500)}


def validate_event(raw: Any, now_ms: int, settings: Settings) -> dict[str, Any]:
    """Return a normalised event dict or raise Rejected."""
    if not isinstance(raw, dict):
        raise Rejected("event must be an object")
    event_id = _id(raw.get("event_id"), "event_id")
    etype = raw.get("type")
    if etype not in EVENT_TYPES:
        raise Rejected("type invalid")
    lo = now_ms - settings.t_ms_max_past_days * 86_400_000
    hi = now_ms + settings.t_ms_max_future_s * 1000
    t_ms = _int(raw.get("t_ms"), "t_ms")
    if not (lo <= t_ms <= hi):
        raise Rejected("t_ms outside the accepted window")
    tz = _int(raw.get("tz_offset_min"), "tz_offset_min", -840, 840)
    payload = raw.get("payload")
    if not isinstance(payload, dict):
        raise Rejected("payload must be an object")

    visit_id = raw.get("visit_id")
    site_id = raw.get("site_id")
    if etype in VISIT_TYPES:
        visit_id = _id(visit_id, "visit_id")
        site_id = _id(site_id, "site_id", SITE_ID_RE)
    elif etype == "HEARTBEAT":
        if visit_id is not None or site_id is not None:
            raise Rejected("HEARTBEAT must not carry visit_id/site_id")
    else:  # HEALTH: optional association
        visit_id = _id(visit_id, "visit_id") if visit_id is not None else None
        site_id = _id(site_id, "site_id", SITE_ID_RE) if site_id is not None else None

    if etype == "TRANSITION":
        norm = _p_transition(payload, t_ms)
    elif etype == "VISIT_CLOSED":
        norm = _p_visit_closed(payload, (lo - MAX_VISIT_SPAN_MS, hi))
    elif etype == "TRACK_SAMPLE":
        norm = _p_track_sample(payload)
    elif etype == "WIFI_PROPOSAL":
        norm = _p_wifi(payload)
    elif etype == "REP_CONFIRM":
        norm = _p_rep_confirm(payload)
    elif etype == "HEARTBEAT":
        norm = _p_heartbeat(payload)
    else:
        norm = _p_health(payload)
    return {"event_id": event_id, "type": etype, "t_ms": t_ms, "tz_offset_min": tz,
            "visit_id": visit_id, "site_id": site_id, "payload": norm}


# ---------------------------------------------------------------- batch

def ingest_batch(db: Session, device: Device, body: Any, now_ms: int, settings: Settings) -> dict[str, Any]:
    if not isinstance(body, dict):
        raise BatchError(422, "batch must be a JSON object")
    events = body.get("events")
    if not isinstance(events, list):
        raise BatchError(422, "events must be a list")
    if len(events) > settings.max_batch_events:
        raise BatchError(413, f"batch has more than {settings.max_batch_events} events")
    batch_id = body.get("batch_id")
    if batch_id is not None and (not isinstance(batch_id, str) or len(batch_id) > 128):
        raise BatchError(422, "batch_id must be a string <= 128 chars")

    accepted = duplicates = 0
    rejected: list[dict[str, Any]] = []
    seen: set[str] = set()
    site_cache: dict[str, Optional[Site]] = {}
    visit_owner: dict[str, Optional[str]] = {}
    to_rebuild: set[str] = set()

    def reject(eid: Any, reason: str) -> None:
        rejected.append({"event_id": eid if isinstance(eid, str) else None, "reason": reason})

    # Purge vs a batch already in flight (review r3): the device was authenticated in an earlier transaction.
    # Take a shared lock on the rep row (purge takes an exclusive one; ignored on SQLite, whose writers are
    # serialised anyway) and re-check the device inside this transaction.
    rep = db.scalar(select(Rep).where(Rep.rep_id == device.rep_id).with_for_update(read=True))
    live = db.execute(select(Device.revoked_at_ms).where(Device.device_id == device.device_id)).first()
    if rep is None or live is None or live[0] is not None:
        raise BatchError(401, "device no longer enrolled")
    if not rep.tracked:
        # Batch 4: untracked reps (managers). Nothing is stored; the device config tells the app to stop.
        for raw in events:
            reject(raw.get("event_id") if isinstance(raw, dict) else None, "rep not tracked")
        return {"accepted": 0, "duplicates": 0, "rejected": rejected}

    def site_of(sid: str) -> Optional[Site]:
        if sid not in site_cache:
            site_cache[sid] = db.get(Site, sid)
        return site_cache[sid]

    visit_sites: dict[str, set[str]] = {}

    def sites_of_visit(vid: str) -> set[str]:
        """Sites this visit already has device events for (stored or accepted earlier in this batch)."""
        if vid not in visit_sites:
            visit_sites[vid] = set(db.scalars(select(Event.site_id).where(
                Event.visit_id == vid, Event.type.in_(VISIT_TYPES)).distinct()).all())
        return visit_sites[vid]

    def grace_until(site: Site) -> Optional[int]:
        """If this rep previously owned the site (one of the last 3 owners) and the batch is received within
        7 days of the site moving away from it, the instant it moved away; else None (review r4 L-3)."""
        if site.rep_id == device.rep_id:
            return None
        for h in owner_history(site):  # newest first: this rep's most recent ownership counts
            if h.get("rep_id") == device.rep_id:
                at = h.get("reassigned_at_ms")
                if isinstance(at, int) and not isinstance(at, bool) and now_ms - at <= REASSIGN_GRACE_MS:
                    return at
                return None
        return None

    # Visits of this rep that started at a site before it was reassigned away (whole visit queued offline):
    # every event of such a visit is accepted, including a VISIT_CLOSED timed after the reassignment.
    early_visits: set[str] = set()
    for raw in events:
        if not isinstance(raw, dict):
            continue
        rv, rs, rt = raw.get("visit_id"), raw.get("site_id"), raw.get("t_ms")
        if isinstance(rv, str) and isinstance(rs, str) and isinstance(rt, int) and not isinstance(rt, bool):
            s = site_of(rs)
            at = grace_until(s) if s is not None else None
            if at is not None and rt < at:
                early_visits.add(rv)

    def territory_ok(site: Site, ev: dict[str, Any]) -> bool:
        if site.rep_id == device.rep_id:
            return True
        at = grace_until(site)
        if at is None:
            return False  # never ours, history too old, or the 7-day grace is over
        vid = ev["visit_id"]
        if ev["type"] in VISIT_TYPES and vid is not None:
            # H-1 (a): a visit this rep already has at this site may be finished after the site moved away.
            if owner_rep_of(vid) == device.rep_id and site.site_id in sites_of_visit(vid):
                return True
        # H-1 (b): the previous owner's events from before the reassignment (or of a visit begun then).
        return ev["t_ms"] < at or (vid is not None and vid in early_visits)

    def owner_rep_of(vid: str) -> Optional[str]:
        """Visits belong to the rep, not the device: a re-enrolled tablet (new device_id, same rep) must be
        able to finish a visit its previous enrolment started. The caller is an authenticated, non-revoked
        device, so "any non-revoked device of the same rep" reduces to comparing rep_id. Manual visits are
        owned by nobody on the device side (MANUAL_OWNER)."""
        if vid not in visit_owner:
            v = db.get(Visit, vid)
            if v is not None:
                visit_owner[vid] = MANUAL_OWNER if v.source == "manual" else v.rep_id
            else:
                visit_owner[vid] = db.scalar(
                    select(Event.rep_id).where(Event.visit_id == vid, Event.type.in_(VISIT_TYPES)).limit(1))
        return visit_owner[vid]

    for raw in events:
        eid = raw.get("event_id") if isinstance(raw, dict) else None
        # Duplicate check first, so a re-sent old event is a duplicate even if now outside the t_ms window.
        if isinstance(eid, str) and ID_RE.match(eid):
            if eid in seen:
                duplicates += 1
                continue
            existing = db.get(Event, eid)
            if existing is not None:
                # Same rep (e.g. the outbox of a re-enrolled tablet re-sending) -> harmless duplicate.
                if existing.device_id == device.device_id or existing.rep_id == device.rep_id:
                    duplicates += 1
                else:
                    reject(eid, "event_id already used by another rep's device")
                continue
        try:
            ev = validate_event(raw, now_ms, settings)
            vid = ev["visit_id"]
            if vid is not None and ev["type"] in VISIT_TYPES:
                owner_rep = owner_rep_of(vid)
                if owner_rep == MANUAL_OWNER:
                    raise Rejected("visit_id belongs to a manual visit")
                if owner_rep is not None and owner_rep != device.rep_id:
                    raise Rejected("visit_id belongs to another rep")
            if ev["site_id"] is not None and ev["type"] != "HEALTH":
                site = site_of(ev["site_id"])
                if site is None:
                    raise Rejected("unknown site_id")
                if not territory_ok(site, ev):
                    # Batch 4: a rep only has (and may only report on) its own territory.
                    raise Rejected("site outside this rep's territory")
            if ev["type"] == "TRACK_SAMPLE":
                site = site_of(ev["site_id"])
                a = site_anchor(site)
                limit = max(TRACK_SAMPLE_MAX_DIST_M, 3 * float(site.lot_radius_m or 0))
                if haversine_m(a[0], a[1], ev["payload"]["lat"], ev["payload"]["lon"]) > limit:
                    raise Rejected("TRACK_SAMPLE too far from site (samples are only stored near accounts)")
        except Rejected as r:
            reject(eid, r.reason)
            continue

        db.add(Event(event_id=ev["event_id"], device_id=device.device_id, rep_id=device.rep_id, batch_id=batch_id,
                     type=ev["type"], t_ms=ev["t_ms"], tz_offset_min=ev["tz_offset_min"], visit_id=ev["visit_id"],
                     site_id=ev["site_id"], payload=ev["payload"], received_at_ms=now_ms))
        seen.add(ev["event_id"])
        accepted += 1
        if vid is not None and ev["type"] in VISIT_TYPES:
            visit_owner[vid] = device.rep_id
            sites_of_visit(vid).add(ev["site_id"])

        if ev["type"] in REBUILD_TYPES:
            to_rebuild.add(vid)
        elif ev["type"] == "WIFI_PROPOSAL":
            db.flush()
            wifi_svc.process_proposal(db, site_id=ev["site_id"], visit_id=vid, device_id=device.device_id,
                                      t_ms=ev["t_ms"], bssids=ev["payload"]["bssids"], now_ms=now_ms,
                                      source=ev["payload"]["source"], rep_id=device.rep_id)
        elif ev["type"] == "HEARTBEAT":
            if device.last_heartbeat_ms is None or ev["t_ms"] >= device.last_heartbeat_ms:
                device.last_heartbeat_ms = ev["t_ms"]
                device.last_heartbeat = ev["payload"]
                device.last_tz_offset_min = ev["tz_offset_min"]
                if ev["payload"].get("app_version"):
                    device.app_version = ev["payload"]["app_version"]

    db.flush()
    for vid in sorted(to_rebuild):
        visit_svc.rebuild_visit(db, vid, now_ms)
    return {"accepted": accepted, "duplicates": duplicates, "rejected": rejected}
