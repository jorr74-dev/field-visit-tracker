"""Wi-Fi fingerprint learning (contract section 4 + batch 4 "tablet in use").

- A proposal has a `source`: "CONFIRMED_VISIT" (default) or "TABLET_IN_USE" (rep had the tablet unlocked and in
  use inside the store, out of the vehicle).
- CONFIRMED_VISIT: a BSSID is promoted into site.wifi once proposed on >= 2 distinct visits for that site.
- TABLET_IN_USE: promoted on the first proposal, unless the same rep's devices have proposed that BSSID at another
  site more than 150 m away, or at 3+ other sites: then it is the rep's own hotspot and is blocked for that rep's
  territory (wifi_rep_blacklist; batch 6, narrowed in batches 8 and 11). Plaza neighbours are not enough. Two
  ordinary CONFIRMED_VISIT proposals at nearby sites are not affected. Admins can list and unblock entries; an
  unblock restores the BSSID where the stored reports justify it and only fresh evidence can re-block it.
- A BSSID proposed for two sites more than 300 m apart (any source) is blacklisted and removed everywhere.
- Locally-administered BSSIDs (bit 0x02 of the first octet) are ignored.
- How each learned BSSID was learned is kept in site_wifi_source (exposed in the manager site detail).
- Promotion / removal bumps the global and the owning rep's sites version.
"""
from __future__ import annotations

import itertools
import re
from typing import Any, Iterable, Optional

from sqlalchemy import delete, func, select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from ..models import Device, Site, SiteWifiSource, WifiBlacklist, WifiProposal, WifiRepAllow, WifiRepBlacklist
from .common import audit, haversine_m
from .sites import bump_sites_version, site_anchor

BSSID_RE = re.compile(r"^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
PROMOTE_MIN_VISITS = 2
BLACKLIST_DISTANCE_M = 300.0
SOURCE_CONFIRMED_VISIT = "CONFIRMED_VISIT"
SOURCE_TABLET_IN_USE = "TABLET_IN_USE"
PROPOSAL_SOURCES = (SOURCE_CONFIRMED_VISIT, SOURCE_TABLET_IN_USE)
SOURCE_IMPORTED = "IMPORTED"  # reported for site.wifi entries with no learning record (came from the import)


def normalize_bssid(value: str) -> Optional[str]:
    v = value.strip().lower().replace("-", ":")
    return v if BSSID_RE.match(v) else None


def is_locally_administered(bssid: str) -> bool:
    return bool(int(bssid[0:2], 16) & 0x02)


def _sites_far_apart(sites: list[Site]) -> bool:
    anchors = [site_anchor(s) for s in sites]
    for a, b in itertools.combinations(anchors, 2):
        if haversine_m(a[0], a[1], b[0], b[1]) > BLACKLIST_DISTANCE_M:
            return True
    return False


def _proposal_exists(db: Session, site_id: str, visit_id: str, bssid: str) -> bool:
    return db.scalar(select(WifiProposal.id).where(
        WifiProposal.site_id == site_id, WifiProposal.visit_id == visit_id, WifiProposal.bssid == bssid)) is not None


def _insert_ignoring_duplicate(db: Session, row: Any) -> bool:
    """Insert inside a SAVEPOINT. A concurrent writer that inserted the same unique key between our
    existence check and this insert raises IntegrityError; that only rolls back the savepoint (the row we
    wanted exists either way), so it can never surface as a 500. Returns True if this call inserted."""
    try:
        with db.begin_nested():
            db.add(row)
            db.flush()
        return True
    except IntegrityError:
        return False


def _insert_proposal(db: Session, row: WifiProposal) -> bool:
    return _insert_ignoring_duplicate(db, row)


def _blacklist(db: Session, bssid: str, site_ids: list[str], now_ms: int) -> set[Optional[str]]:
    """Blacklist and remove everywhere. Returns the reps whose territory changed."""
    if db.get(WifiBlacklist, bssid) is None:
        _insert_ignoring_duplicate(db, WifiBlacklist(
            bssid=bssid, reason=f"proposed for sites > {int(BLACKLIST_DISTANCE_M)} m apart: "
            + ",".join(sorted(site_ids))[:250], created_at_ms=now_ms))
    reps: set[Optional[str]] = set()
    for site in db.scalars(select(Site)).all():
        if site.wifi and bssid in site.wifi:
            site.wifi = [b for b in site.wifi if b != bssid]
            site.updated_at_ms = now_ms
            reps.add(site.rep_id)
    db.execute(delete(SiteWifiSource).where(SiteWifiSource.bssid == bssid))
    return reps


def learned_source(db: Session, site_id: str, bssid: str) -> Optional[str]:
    """The source that (still) justifies the BSSID for this site, or None if nothing does any more."""
    if db.scalar(select(WifiProposal.id).where(
            WifiProposal.site_id == site_id, WifiProposal.bssid == bssid,
            WifiProposal.source == SOURCE_TABLET_IN_USE).limit(1)) is not None:
        return SOURCE_TABLET_IN_USE
    n_visits = db.scalar(select(func.count(WifiProposal.visit_id.distinct())).where(
        WifiProposal.site_id == site_id, WifiProposal.bssid == bssid)) or 0
    return SOURCE_CONFIRMED_VISIT if n_visits >= PROMOTE_MIN_VISITS else None


def _record_source(db: Session, site_id: str, bssid: str, source: str, now_ms: int) -> None:
    row = db.get(SiteWifiSource, (site_id, bssid))
    if row is None:
        _insert_ignoring_duplicate(db, SiteWifiSource(site_id=site_id, bssid=bssid, source=source,
                                                      learned_at_ms=now_ms))


HOTSPOT_OTHER_SITE_MIN_M = 150.0  # an adjacent unit's AP is legitimately strong next door (review r4 M-C)
HOTSPOT_OTHER_SITES_MIN = 3        # all within 150 m: needs 3+ other sites (review r5 L-3; was 2)


def _rep_proposed_elsewhere(db: Session, rep_id: str, bssid: str, site_id: str,
                            only_source: Optional[str] = None) -> bool:
    """Has any device of this rep proposed the BSSID at a different site (any distance)?"""
    q = select(WifiProposal.id).where(
        WifiProposal.bssid == bssid, WifiProposal.site_id != site_id,
        WifiProposal.device_id.in_(select(Device.device_id).where(Device.rep_id == rep_id)))
    if only_source is not None:
        q = q.where(WifiProposal.source == only_source)
    return db.scalar(q.limit(1)) is not None


def _looks_like_rep_hotspot(db: Session, rep_id: str, bssid: str, site_id: str, source: str) -> bool:
    """Batch 6 M-4, narrowed in batches 8 and 11 (reviews r4 M-C, r5 L-3). A TABLET_IN_USE seed (now, or earlier
    at another site) that the same rep also reports elsewhere is the rep's own hotspot only if one of those other
    sites is more than 150 m away, or there are 3 or more other sites. Accounts clustered in one plaza are not
    enough. After an admin unblock (WifiRepAllow) only reports received after the unblock count (r5 M-1)."""
    allow = db.get(WifiRepAllow, (rep_id, bssid))
    since = allow.allowed_at_ms if allow is not None else None
    rep_devices = select(Device.device_id).where(Device.rep_id == rep_id)

    def elsewhere(q: Any) -> Any:
        q = q.where(WifiProposal.bssid == bssid, WifiProposal.site_id != site_id,
                    WifiProposal.device_id.in_(rep_devices))
        return q.where(WifiProposal.received_at_ms >= since) if since is not None else q

    others = list(db.scalars(elsewhere(select(WifiProposal.site_id)).distinct()).all())
    if not others:
        return False
    if source != SOURCE_TABLET_IN_USE and db.scalar(
            elsewhere(select(WifiProposal.id)).where(WifiProposal.source == SOURCE_TABLET_IN_USE).limit(1)) is None:
        return False
    if len(others) >= HOTSPOT_OTHER_SITES_MIN:
        return True
    here = db.get(Site, site_id)
    if here is None:
        return False
    a = site_anchor(here)
    for sid in others:
        other = db.get(Site, sid)
        if other is not None:
            b = site_anchor(other)
            if haversine_m(a[0], a[1], b[0], b[1]) > HOTSPOT_OTHER_SITE_MIN_M:
                return True
    return False


def rep_blocks(db: Session, rep_id: Optional[str]) -> list[dict[str, Any]]:
    """Rep-scoped (hotspot) blacklist entries of one rep's territory, for the manager site detail."""
    if not rep_id:
        return []
    rows = db.scalars(select(WifiRepBlacklist).where(WifiRepBlacklist.rep_id == rep_id)
                      .order_by(WifiRepBlacklist.bssid)).all()
    return [{"rep_id": r.rep_id, "bssid": r.bssid, "reason": r.reason, "created_at_ms": r.created_at_ms}
            for r in rows]


def unblock_rep(db: Session, rep_id: str, bssid: str, username: str = "admin",
                now_ms: int = 0) -> Optional[list[str]]:
    """Admin action (review r5 M-1): remove a rep-scoped hotspot block, store an allow marker so the evidence
    that caused the block cannot re-block it, and put the BSSID back on every site of the rep where the stored
    reports still justify it (`learned_source`). Returns the restored site ids, or None if there was no block."""
    res = db.execute(delete(WifiRepBlacklist).where(WifiRepBlacklist.rep_id == rep_id,
                                                    WifiRepBlacklist.bssid == bssid)
                     .execution_options(synchronize_session=False))
    if not res.rowcount:
        return None
    allow = db.get(WifiRepAllow, (rep_id, bssid))
    if allow is None:
        db.add(WifiRepAllow(rep_id=rep_id, bssid=bssid, allowed_at_ms=now_ms, allowed_by=username))
    else:
        allow.allowed_at_ms, allow.allowed_by = now_ms, username
    db.flush()
    restored: list[str] = []
    if db.get(WifiBlacklist, bssid) is None:
        site_ids = set(db.scalars(select(WifiProposal.site_id).where(WifiProposal.bssid == bssid)).all())
        for site in db.scalars(select(Site).where(Site.rep_id == rep_id).order_by(Site.site_id)).all():
            if site.site_id not in site_ids or bssid in (site.wifi or []):
                continue
            why = learned_source(db, site.site_id, bssid)
            if why is not None:
                site.wifi = sorted(set(site.wifi or []) | {bssid})
                site.updated_at_ms = now_ms
                _record_source(db, site.site_id, bssid, why, now_ms)
                restored.append(site.site_id)
    if restored:
        bump_sites_version(db, {rep_id})
    db.flush()
    return restored


def _rep_blacklist(db: Session, rep_id: str, bssid: str, now_ms: int) -> set[Optional[str]]:
    """Block a BSSID for one rep's territory (the rep's own hotspot) and remove it from those sites."""
    if db.get(WifiRepBlacklist, (rep_id, bssid)) is None:
        _insert_ignoring_duplicate(db, WifiRepBlacklist(
            rep_id=rep_id, bssid=bssid, created_at_ms=now_ms,
            reason="TABLET_IN_USE seed also proposed by the same rep at another site (own hotspot)"))
    reps: set[Optional[str]] = set()
    for site in db.scalars(select(Site).where(Site.rep_id == rep_id)).all():
        if site.wifi and bssid in site.wifi:
            site.wifi = [b for b in site.wifi if b != bssid]
            site.updated_at_ms = now_ms
            reps.add(rep_id)
        db.execute(delete(SiteWifiSource).where(SiteWifiSource.site_id == site.site_id,
                                                SiteWifiSource.bssid == bssid))
    return reps


def process_proposal(db: Session, *, site_id: str, visit_id: str, device_id: str, t_ms: int,
                     bssids: Iterable[str], now_ms: int, source: str = SOURCE_CONFIRMED_VISIT,
                     rep_id: Optional[str] = None) -> dict[str, Any]:
    promoted: list[str] = []
    blacklisted: list[str] = []
    hotspots: list[str] = []
    ignored: list[str] = []
    reps_changed: set[Optional[str]] = set()
    target = db.get(Site, site_id)
    territory_rep = target.rep_id if target is not None else None
    for raw in dict.fromkeys(bssids):  # de-duplicate, keep order
        b = normalize_bssid(raw)
        if b is None or is_locally_administered(b):
            ignored.append(raw)
            continue
        if db.get(WifiBlacklist, b) is not None:
            ignored.append(b)
            continue
        if territory_rep and db.get(WifiRepBlacklist, (territory_rep, b)) is not None:
            ignored.append(b)  # this rep's own hotspot: never learned in its territory
            continue
        if not _proposal_exists(db, site_id, visit_id, b):
            _insert_proposal(db, WifiProposal(site_id=site_id, visit_id=visit_id, bssid=b, device_id=device_id,
                                              t_ms=t_ms, source=source, received_at_ms=now_ms))
        elif source == SOURCE_TABLET_IN_USE:
            row = db.scalar(select(WifiProposal).where(
                WifiProposal.site_id == site_id, WifiProposal.visit_id == visit_id, WifiProposal.bssid == b))
            if row is not None:
                row.source = SOURCE_TABLET_IN_USE  # the stronger evidence wins for this visit
                db.flush()
        site_ids = list(db.scalars(select(WifiProposal.site_id).where(WifiProposal.bssid == b).distinct()).all())
        if len(site_ids) > 1:
            sites = [s for s in (db.get(Site, sid) for sid in site_ids) if s is not None]
            if _sites_far_apart(sites):
                reps_changed |= _blacklist(db, b, site_ids, now_ms)
                blacklisted.append(b)
                continue
        if rep_id and _looks_like_rep_hotspot(db, rep_id, b, site_id, source):
            # Review r3 M-4 / r4 M-C / r5 L-3: a TABLET_IN_USE seed the same rep also reports at a store > 150 m
            # away, or at 3+ other stores, is the rep's own car / MiFi / phone hotspot: block it for the territory.
            allow = db.get(WifiRepAllow, (rep_id, b))
            if allow is not None:
                # Fresh evidence received after an admin unblock meets the rule again (r5 M-1): drop the marker.
                db.delete(allow)
                audit(db, "system", "wifi.rep_reblock", f"rep:{rep_id}",
                      {"bssid": b, "site_id": site_id, "unblocked_at_ms": allow.allowed_at_ms}, now_ms)
            reps_changed |= _rep_blacklist(db, rep_id, b, now_ms)
            hotspots.append(b)
            continue
        why = learned_source(db, site_id, b)
        if why is not None:
            site = db.get(Site, site_id)
            if site is not None and b not in (site.wifi or []):
                site.wifi = sorted(set(site.wifi or []) | {b})
                site.updated_at_ms = now_ms
                _record_source(db, site_id, b, why, now_ms)
                promoted.append(b)
                reps_changed.add(site.rep_id)
    version = bump_sites_version(db, reps_changed) if (promoted or reps_changed) else None
    return {"promoted": promoted, "blacklisted": blacklisted, "hotspots": hotspots, "ignored": ignored,
            "sites_version": version}


def reevaluate_learned(db: Session, now_ms: int,
                       extra_pairs: Iterable[tuple[str, str]] = ()) -> dict[str, Any]:
    """After proposals were deleted (rep purge): drop learned BSSIDs no longer justified by any remaining
    proposal. Candidates are every learning record plus `extra_pairs` (the (site, bssid) pairs of the deleted
    proposals), so BSSIDs learned before site_wifi_source existed are covered too (review r3 M-1).
    BSSIDs recorded as IMPORTED are never touched. Returns removed count and reps."""
    recs = {(r.site_id, r.bssid): r for r in db.scalars(select(SiteWifiSource)).all()}
    removed = 0
    reps: set[Optional[str]] = set()
    for site_id, bssid in sorted(set(recs) | set(extra_pairs)):
        rec = recs.get((site_id, bssid))
        if rec is not None and rec.source == SOURCE_IMPORTED:
            continue
        why = learned_source(db, site_id, bssid)
        if why is not None:
            if rec is not None and why != rec.source:
                rec.source = why
            continue
        site = db.get(Site, site_id)
        if site is not None and site.wifi and bssid in site.wifi:
            site.wifi = [b for b in site.wifi if b != bssid]
            site.updated_at_ms = now_ms
            reps.add(site.rep_id)
            removed += 1
        if rec is not None:
            db.delete(rec)
    db.flush()
    return {"removed": removed, "reps": reps}


def clear_blacklist_from(db: Session, rep_id: str, bssids: Iterable[str]) -> int:
    """Purge option: drop blacklist entries that only the purged rep's data caused. Call after the rep's
    proposals were deleted. A global entry is cleared only when NO proposal for the BSSID remains: any remaining
    proposal comes from another rep, so the 300 m rule involved another rep and the entry is kept (review r4
    L-4; proposals are no longer stored once a BSSID is blacklisted, so remaining evidence can't be re-judged).
    Every rep-scoped (hotspot) entry of the purged rep is cleared. Returns the number cleared."""
    cleared = 0
    for b in sorted(set(bssids)):
        if db.get(WifiBlacklist, b) is None:
            continue
        remaining = db.scalar(select(WifiProposal.id).where(WifiProposal.bssid == b).limit(1))
        if remaining is None:
            db.execute(delete(WifiBlacklist).where(WifiBlacklist.bssid == b))
            cleared += 1
    cleared += db.execute(delete(WifiRepBlacklist).where(WifiRepBlacklist.rep_id == rep_id)
                          .execution_options(synchronize_session=False)).rowcount or 0
    db.flush()
    return cleared


def backfill_wifi_sources(db: Session) -> int:
    """Create records for fingerprint BSSIDs that have none (databases from before batch 6; idempotent).
    A BSSID the proposals justify is recorded as learned (TABLET_IN_USE / CONFIRMED_VISIT); any other must have
    come from the site import and is recorded as IMPORTED, so a later purge never strips it (review r4 M-B).
    A justified BSSID that the import also supplied becomes IMPORTED again on the next import that lists it.
    Returns the number of records created."""
    created = 0
    for site in db.scalars(select(Site)).all():
        if not site.wifi:
            continue
        have = set(db.scalars(select(SiteWifiSource.bssid).where(SiteWifiSource.site_id == site.site_id)).all())
        for b in site.wifi:
            if b in have:
                continue
            why = learned_source(db, site.site_id, b)
            if why is None:
                db.add(SiteWifiSource(site_id=site.site_id, bssid=b, source=SOURCE_IMPORTED, learned_at_ms=0))
            else:
                last = db.scalar(select(func.max(WifiProposal.t_ms)).where(
                    WifiProposal.site_id == site.site_id, WifiProposal.bssid == b)) or 0
                db.add(SiteWifiSource(site_id=site.site_id, bssid=b, source=why, learned_at_ms=int(last)))
            created += 1
    db.flush()
    return created


def wifi_sources(db: Session, site: Site) -> list[dict[str, Any]]:
    """Per BSSID in site.wifi: how it got there (IMPORTED when it came from the site import or has no record)."""
    recs = {r.bssid: r for r in db.scalars(select(SiteWifiSource).where(SiteWifiSource.site_id == site.site_id))}
    out = []
    for b in site.wifi or []:
        r = recs.get(b)
        learned = r is not None and r.source != SOURCE_IMPORTED
        out.append({"bssid": b, "source": r.source if learned else SOURCE_IMPORTED,
                    "learned_at_ms": r.learned_at_ms if learned else None})
    return out
