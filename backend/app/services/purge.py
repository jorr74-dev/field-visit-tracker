"""Purge one rep's tracking data (batch 4), e.g. test data recorded on the manager's own tablet.

Deleted: device-derived visits (+ their corrections), every device event of the rep (transitions, closes,
track samples, Wi-Fi proposals, REP_CONFIRMs, heartbeats and health = all flag inputs), Wi-Fi proposal rows
from the rep's devices (learned BSSIDs no longer justified by any remaining proposal are un-learned), the rep's
devices and enroll codes.
Kept: the rep itself, manual visits, sites (and imported Wi-Fi), the Wi-Fi blacklist (unless
clear_blacklist_from_rep), and the audit log, which gets one `rep.purge_tracking` row recording who purged what
counts when. Learned BSSIDs are un-learned when no remaining proposal justifies them, whether or not they have a
learning record (batch 6), so Wi-Fi learned before site_wifi_source existed is covered.
"""
from __future__ import annotations

from typing import Any

from sqlalchemy import delete, func, or_, select
from sqlalchemy.orm import Session

from ..models import Device, EnrollCode, Event, Rep, Visit, VisitCorrection, WifiProposal
from . import visits as visit_svc
from .common import audit
from .sites import bump_sites_version
from .wifi import clear_blacklist_from, reevaluate_learned

_NO_SYNC = {"synchronize_session": False}


def _count(db: Session, stmt: Any) -> int:
    return int(db.scalar(select(func.count()).select_from(stmt.subquery())) or 0)


def purge_rep_tracking(db: Session, rep_id: str, username: str, now_ms: int,
                       clear_blacklist_from_rep: bool = False) -> dict[str, Any]:
    # Exclusive lock on the rep row: a batch already in flight takes a shared lock on it and re-checks its
    # device inside its own transaction (ingest), so it cannot write after this purge (no-op on SQLite,
    # whose writers are serialised anyway).
    rep = db.scalar(select(Rep).where(Rep.rep_id == rep_id).with_for_update())
    if rep is None:
        raise LookupError("rep not found")
    device_ids = select(Device.device_id).where(Device.rep_id == rep_id)
    device_visits = select(Visit.visit_id).where(Visit.rep_id == rep_id, Visit.source != visit_svc.SOURCE_MANUAL)
    deleted_proposals = or_(WifiProposal.device_id.in_(device_ids), WifiProposal.visit_id.in_(device_visits))
    # (site, bssid) pairs whose learning may have rested on this rep's proposals, including Wi-Fi learned
    # before site_wifi_source existed (review r3 M-1).
    pairs = {(s, b) for s, b in db.execute(
        select(WifiProposal.site_id, WifiProposal.bssid).where(deleted_proposals).distinct()).all()}
    counts: dict[str, Any] = {
        "track_samples": _count(db, select(Event.event_id).where(Event.rep_id == rep_id,
                                                                 Event.type == "TRACK_SAMPLE")),
        "heartbeats": _count(db, select(Event.event_id).where(Event.rep_id == rep_id, Event.type == "HEARTBEAT")),
        "manual_visits_kept": _count(db, select(Visit.visit_id).where(
            Visit.rep_id == rep_id, Visit.source == visit_svc.SOURCE_MANUAL)),
    }
    counts["visit_corrections"] = db.execute(
        delete(VisitCorrection).where(VisitCorrection.visit_id.in_(device_visits))
        .execution_options(**_NO_SYNC)).rowcount or 0
    counts["wifi_proposals"] = db.execute(
        delete(WifiProposal).where(deleted_proposals).execution_options(**_NO_SYNC)).rowcount or 0
    counts["visits"] = db.execute(
        delete(Visit).where(Visit.rep_id == rep_id, Visit.source != visit_svc.SOURCE_MANUAL)
        .execution_options(**_NO_SYNC)).rowcount or 0
    counts["events"] = db.execute(
        delete(Event).where(Event.rep_id == rep_id).execution_options(**_NO_SYNC)).rowcount or 0
    counts["enroll_codes"] = db.execute(
        delete(EnrollCode).where(EnrollCode.rep_id == rep_id).execution_options(**_NO_SYNC)).rowcount or 0
    counts["devices"] = db.execute(
        delete(Device).where(Device.rep_id == rep_id).execution_options(**_NO_SYNC)).rowcount or 0
    db.expire_all()
    wifi = reevaluate_learned(db, now_ms, extra_pairs=pairs)
    counts["wifi_bssids_unlearned"] = wifi["removed"]
    if wifi["reps"]:
        bump_sites_version(db, wifi["reps"])
    counts["blacklist_cleared"] = (clear_blacklist_from(db, rep_id, {b for _, b in pairs})
                                   if clear_blacklist_from_rep else 0)
    audit(db, username, "rep.purge_tracking", f"rep:{rep_id}",
          {"counts": counts, "purged_at_ms": now_ms, "clear_blacklist_from_rep": bool(clear_blacklist_from_rep)},
          now_ms)
    db.flush()
    return counts
