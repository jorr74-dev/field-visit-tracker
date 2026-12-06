"""Sites: contract serialisation, version counter, import, manager patch, anchors."""
from __future__ import annotations

import math
from typing import Any, Iterable, Optional

from shapely.geometry import Polygon
from sqlalchemy import select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from ..models import AppState, Rep, RepSitesVersion, Site, SiteWifiSource
from .common import audit

SITES_VERSION_KEY = "sites_version"
FOOTPRINT_QUALITIES = ("UNIT", "BUILDING", "NONE")
TIERS = ("A", "B", "C", "O")
MAX_FOOTPRINT_POINTS = 500
# The engine clamps lot_radius_m to 20..400 (android SiteJson); the server accepts exactly that range so what
# a manager sees is what the tablet uses.
LOT_RADIUS_MIN_M, LOT_RADIUS_MAX_M = 20.0, 400.0
# Same range the tablet engine clamps to (SiteJson.kt INSIDE_RADIUS_MIN_M / MAX_M).
INSIDE_RADIUS_MIN_M, INSIDE_RADIUS_MAX_M = 3.0, 300.0

# Exactly the contract section 1 keys. Nothing else is ever serialised to devices or managers.
SITE_KEYS = (
    "site_id", "name", "address", "city", "state", "zip", "tier", "rep_id", "lat", "lon",
    "entrance", "footprint", "footprint_quality", "footprint_source", "lot_radius_m",
    "inside_radius_m", "wifi", "active",
)


class SiteValidationError(ValueError):
    pass


def serialize_site(site: Site) -> dict[str, Any]:
    return {
        "site_id": site.site_id,
        "name": site.name,
        "address": site.address,
        "city": site.city,
        "state": site.state,
        "zip": site.zip,
        "tier": site.tier,
        "rep_id": site.rep_id,
        "lat": site.lat,
        "lon": site.lon,
        "entrance": site.entrance,
        "footprint": site.footprint,
        "footprint_quality": site.footprint_quality,
        "footprint_source": site.footprint_source,
        "lot_radius_m": site.lot_radius_m,
        "inside_radius_m": site.inside_radius_m,
        "wifi": list(site.wifi or []),
        "active": bool(site.active),
    }


def site_brief(site: Optional[Site]) -> Optional[dict[str, Any]]:
    if site is None:
        return None
    return {
        "site_id": site.site_id, "name": site.name, "tier": site.tier, "address": site.address,
        "city": site.city, "state": site.state, "zip": site.zip, "lat": site.lat, "lon": site.lon,
        "entrance": site.entrance, "footprint": site.footprint,
        "lot_radius_m": site.lot_radius_m, "inside_radius_m": site.inside_radius_m,
    }


# ---------------------------------------------------------------- version

def get_sites_version(db: Session) -> int:
    row = db.get(AppState, SITES_VERSION_KEY)
    return int(row.int_value or 0) if row else 0


def _next_global(db: Session) -> int:
    """Increment and return the global sites counter (row-locked on Postgres)."""
    row = db.scalar(select(AppState).where(AppState.key == SITES_VERSION_KEY).with_for_update())
    if row is None:
        row = AppState(key=SITES_VERSION_KEY, int_value=1)
        db.add(row)
    else:
        row.int_value = int(row.int_value or 0) + 1
    db.flush()
    return int(row.int_value)


def _read_rep_version(db: Session, rep_id: str) -> Optional[int]:
    v = db.scalar(select(RepSitesVersion.version).where(RepSitesVersion.rep_id == rep_id))
    return int(v) if v is not None else None


def _set_rep_version(db: Session, rep_id: str, version: int) -> None:
    """Upsert one rep's version without ever raising on a concurrent first insert."""
    if db.execute(update(RepSitesVersion).where(RepSitesVersion.rep_id == rep_id).values(version=version)
                  .execution_options(synchronize_session=False)).rowcount:
        return
    try:
        with db.begin_nested():
            db.add(RepSitesVersion(rep_id=rep_id, version=version))
            db.flush()
    except IntegrityError:
        db.execute(update(RepSitesVersion).where(RepSitesVersion.rep_id == rep_id).values(version=version)
                   .execution_options(synchronize_session=False))


def bump_sites_version(db: Session, reps: Iterable[Optional[str]] = ()) -> int:
    """Bump the global version (manager views) and give every rep in `reps` (the territories that gained,
    lost or changed a site) its own freshly drawn global value. Every number is handed out exactly once, so a
    version identifies exactly one rep's list (review r3 M-2): a tablet re-enrolled to another rep can never
    hold a number that matches its new rep's version. Returns the latest global version."""
    rep_ids = sorted({r for r in reps if r})
    if not rep_ids:
        return _next_global(db)
    v = 0
    for rep_id in rep_ids:
        v = _next_global(db)
        _set_rep_version(db, rep_id, v)
    db.flush()
    return v


def get_rep_sites_version(db: Session, rep_id: str) -> int:
    """Version for one rep's territory list. On first read the global counter is bumped and its new value is
    assigned, so the number is unique and greater than any (unfiltered, pre-territory) global version a tablet
    may hold. A concurrent first read losing the insert race returns the winner's value. Caller commits."""
    v = _read_rep_version(db, rep_id)
    if v is not None:
        return v
    new = _next_global(db)
    try:
        with db.begin_nested():
            db.add(RepSitesVersion(rep_id=rep_id, version=new))
            db.flush()
        return new
    except IntegrityError:
        won = _read_rep_version(db, rep_id)
        return won if won is not None else new


def rep_sites_versions(db: Session, rep_ids: Iterable[Optional[str]]) -> dict[str, int]:
    return {r: get_rep_sites_version(db, r) for r in sorted({x for x in rep_ids if x})}


# ---------------------------------------------------------------- geometry

def footprint_centroid(footprint: Optional[list]) -> Optional[tuple[float, float]]:
    if not footprint or len(footprint) < 3:
        return None
    try:
        poly = Polygon([(float(p[1]), float(p[0])) for p in footprint])
        c = poly.centroid
        if not poly.is_empty and not c.is_empty and math.isfinite(c.x) and math.isfinite(c.y):
            return (c.y, c.x)
    except Exception:  # noqa: BLE001 - degenerate geometry falls back to vertex mean
        pass
    lats = [float(p[0]) for p in footprint]
    lons = [float(p[1]) for p in footprint]
    return (sum(lats) / len(lats), sum(lons) / len(lons))


def site_anchor(site: Site) -> tuple[float, float]:
    """Contract: entrance if set, else footprint centroid if footprint set, else lat/lon."""
    if site.entrance and "lat" in site.entrance and "lon" in site.entrance:
        return (float(site.entrance["lat"]), float(site.entrance["lon"]))
    c = footprint_centroid(site.footprint)
    if c is not None:
        return c
    return (float(site.lat), float(site.lon))


# ---------------------------------------------------------------- validation

def _num(v: Any, name: str, lo: float, hi: float) -> float:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v):
        raise SiteValidationError(f"{name} must be a number")
    if not (lo <= v <= hi):
        raise SiteValidationError(f"{name} out of range [{lo}, {hi}]")
    return float(v)


def _opt_str(v: Any, name: str, maxlen: int) -> Optional[str]:
    if v is None:
        return None
    if not isinstance(v, str):
        raise SiteValidationError(f"{name} must be a string")
    v = v.strip()
    if len(v) > maxlen:
        raise SiteValidationError(f"{name} too long")
    return v or None


def validate_entrance(v: Any) -> Optional[dict[str, float]]:
    if v is None:
        return None
    if not isinstance(v, dict) or "lat" not in v or "lon" not in v:
        raise SiteValidationError("entrance must be {lat, lon} or null")
    return {"lat": _num(v["lat"], "entrance.lat", -90, 90), "lon": _num(v["lon"], "entrance.lon", -180, 180)}


def validate_footprint(v: Any, strict: bool) -> Optional[list[list[float]]]:
    if v is None:
        return None
    if not isinstance(v, list) or len(v) < 3:
        raise SiteValidationError("footprint must be a list of >= 3 [lat, lon] points or null")
    if len(v) > MAX_FOOTPRINT_POINTS:
        raise SiteValidationError(f"footprint has more than {MAX_FOOTPRINT_POINTS} points")
    pts = []
    for p in v:
        if not isinstance(p, (list, tuple)) or len(p) != 2:
            raise SiteValidationError("footprint points must be [lat, lon]")
        pts.append([_num(p[0], "footprint lat", -90, 90), _num(p[1], "footprint lon", -180, 180)])
    if strict:
        ring = pts[:-1] if pts[0] == pts[-1] else pts
        if len(ring) < 3:
            raise SiteValidationError("footprint needs >= 3 distinct points")
        poly = Polygon([(p[1], p[0]) for p in ring])
        if not poly.is_valid or poly.area <= 0:
            raise SiteValidationError("footprint polygon is not valid (self-intersecting or degenerate)")
    return pts


def _validate_wifi(v: Any) -> list[str]:
    from .wifi import is_locally_administered, normalize_bssid

    if v is None:
        return []
    if not isinstance(v, list):
        raise SiteValidationError("wifi must be a list")
    out: list[str] = []
    for b in v:
        nb = normalize_bssid(b) if isinstance(b, str) else None
        if nb and not is_locally_administered(nb) and nb not in out:
            out.append(nb)
    return sorted(out)


def validate_import_site(raw: Any) -> dict[str, Any]:
    """Whitelist contract keys only; anything else (e.g. financial columns) is dropped."""
    if not isinstance(raw, dict):
        raise SiteValidationError("site must be an object")
    sid = raw.get("site_id")
    if not isinstance(sid, str) or not sid.strip() or len(sid) > 128:
        raise SiteValidationError("site_id required (string <= 128)")
    name = _opt_str(raw.get("name"), "name", 300)
    if not name:
        raise SiteValidationError(f"{sid}: name required")
    tier = raw.get("tier")
    if tier is not None and tier not in TIERS:
        raise SiteValidationError(f"{sid}: tier must be one of {TIERS} or null")
    fq = raw.get("footprint_quality") or "NONE"
    if fq not in FOOTPRINT_QUALITIES:
        raise SiteValidationError(f"{sid}: footprint_quality invalid")
    footprint = validate_footprint(raw.get("footprint"), strict=False)
    lot_r = _num(raw.get("lot_radius_m", 120), "lot_radius_m", LOT_RADIUS_MIN_M, LOT_RADIUS_MAX_M)
    in_r = _num(raw.get("inside_radius_m", 25), "inside_radius_m", INSIDE_RADIUS_MIN_M, INSIDE_RADIUS_MAX_M)
    if in_r >= lot_r:
        raise SiteValidationError(f"{sid}: inside_radius_m must be smaller than lot_radius_m")
    active = raw.get("active", True)
    if not isinstance(active, bool):
        raise SiteValidationError(f"{sid}: active must be boolean")
    return {
        "site_id": sid.strip(),
        "name": name,
        "address": _opt_str(raw.get("address"), "address", 300),
        "city": _opt_str(raw.get("city"), "city", 120),
        "state": _opt_str(raw.get("state"), "state", 16),
        "zip": _opt_str(raw.get("zip"), "zip", 16),
        "tier": tier,
        "rep_id": _opt_str(raw.get("rep_id"), "rep_id", 64),
        "lat": _num(raw.get("lat"), "lat", -90, 90),
        "lon": _num(raw.get("lon"), "lon", -180, 180),
        "entrance": validate_entrance(raw.get("entrance")),
        "footprint": footprint,
        "footprint_quality": fq if footprint else "NONE",
        "footprint_source": _opt_str(raw.get("footprint_source"), "footprint_source", 200) if footprint else None,
        "lot_radius_m": lot_r,
        "inside_radius_m": in_r,
        "wifi": _validate_wifi(raw.get("wifi")),
        "active": active,
    }


OWNER_HISTORY_MAX = 3


def _stamp_reassignment(site: Site, prev_rep_id: Optional[str], now_ms: int) -> None:
    """H-1: remember who owned the site until when, so that owner's in-progress / queued visits still land.
    The last OWNER_HISTORY_MAX previous owners are kept, newest first (review r4 L-3: A -> B -> C).
    Review r5 L-2: the earlier history is read through owner_history(site) *before* the legacy single-owner
    fields are overwritten, so a batch-6 row (prev_rep_id only, no owner_history) keeps its previous owner."""
    earlier = owner_history(site)
    site.prev_rep_id = prev_rep_id
    site.reassigned_at_ms = now_ms
    if prev_rep_id:
        site.owner_history = ([{"rep_id": prev_rep_id, "reassigned_at_ms": now_ms}] + earlier)[:OWNER_HISTORY_MAX]
    elif earlier and not site.owner_history:
        site.owner_history = earlier[:OWNER_HISTORY_MAX]  # keep a batch-6 owner when the site becomes unassigned


def owner_history(site: Site) -> list[dict[str, Any]]:
    """Previous owners newest first; falls back to the single prev_rep_id stamp of batch 6 rows."""
    if site.owner_history:
        return list(site.owner_history)
    if site.prev_rep_id and site.reassigned_at_ms is not None:
        return [{"rep_id": site.prev_rep_id, "reassigned_at_ms": site.reassigned_at_ms}]
    return []


def _record_imported_wifi(db: Session, site_id: str, bssids: list[str], now_ms: int) -> None:
    """Mark BSSIDs that came from the site import: purge never un-learns them. The import is authoritative: a
    BSSID it lists is IMPORTED even if it had been learned from proposals first (review r4 M-B)."""
    if not bssids:
        return
    db.flush()
    recs = {r.bssid: r for r in db.scalars(select(SiteWifiSource).where(SiteWifiSource.site_id == site_id)).all()}
    for b in bssids:
        rec = recs.get(b)
        if rec is None:
            db.add(SiteWifiSource(site_id=site_id, bssid=b, source="IMPORTED", learned_at_ms=now_ms))
        elif rec.source != "IMPORTED":
            rec.source = "IMPORTED"
            rec.learned_at_ms = now_ms


def import_sites(db: Session, raw_sites: list[Any], now_ms: int) -> dict[str, Any]:
    """Upsert pipeline sites. Manager edits survive re-import:
    - a footprint with footprint_source == "manual" is kept;
    - a manager-set entrance is kept unless the import provides one;
    - learned wifi is merged (union), never dropped by an import.
    """
    inserted = updated = unchanged = 0
    errors: list[str] = []
    touched_reps: set[Optional[str]] = set()
    for raw in raw_sites:
        try:
            d = validate_import_site(raw)
        except SiteValidationError as e:
            errors.append(str(e))
            continue
        site = db.get(Site, d["site_id"])
        imported_wifi = list(d["wifi"])
        if site is None:
            db.add(Site(**d, updated_at_ms=now_ms))
            _record_imported_wifi(db, d["site_id"], imported_wifi, now_ms)
            touched_reps.add(d["rep_id"])
            inserted += 1
            continue
        before = serialize_site(site)
        if site.footprint_source == "manual":
            d["footprint"], d["footprint_quality"], d["footprint_source"] = (
                site.footprint, site.footprint_quality, site.footprint_source)
        if d["entrance"] is None and site.entrance is not None:
            d["entrance"] = site.entrance
        d["wifi"] = sorted(set(site.wifi or []) | set(d["wifi"]))
        for k, v in d.items():
            if k != "site_id":
                setattr(site, k, v)
        _record_imported_wifi(db, site.site_id, imported_wifi, now_ms)
        if serialize_site(site) != before:
            site.updated_at_ms = now_ms
            if before["rep_id"] != site.rep_id:
                _stamp_reassignment(site, before["rep_id"], now_ms)
            touched_reps.update({before["rep_id"], site.rep_id})  # old owner loses it / new owner gains it
            updated += 1
        else:
            unchanged += 1
    db.flush()
    version = bump_sites_version(db, touched_reps) if (inserted or updated) else get_sites_version(db)
    return {"inserted": inserted, "updated": updated, "unchanged": unchanged, "errors": errors, "version": version}


def patch_site(db: Session, site: Site, fields: dict[str, Any], username: str, now_ms: int,
               reason: Optional[str] = None) -> int:
    """Apply a manager edit. `fields` holds only keys the client actually sent."""
    before = serialize_site(site)
    new = dict(before)
    if "entrance" in fields:
        new["entrance"] = validate_entrance(fields["entrance"])
    geometry_touched = False
    if "footprint" in fields:
        new["footprint"] = validate_footprint(fields["footprint"], strict=True)
        geometry_touched = True
        if new["footprint"] is None:
            new["footprint_quality"] = "NONE"
        elif new["footprint_quality"] == "NONE" and "footprint_quality" not in fields:
            new["footprint_quality"] = "BUILDING"
    if "footprint_quality" in fields:
        fq = fields["footprint_quality"]
        if fq not in FOOTPRINT_QUALITIES:
            raise SiteValidationError(f"footprint_quality must be one of {FOOTPRINT_QUALITIES}")
        if fq != "NONE" and not new["footprint"]:
            raise SiteValidationError("footprint_quality requires a footprint")
        new["footprint_quality"] = fq
        geometry_touched = True
    if geometry_touched:
        new["footprint_source"] = "manual" if new["footprint"] else None
    if "lot_radius_m" in fields:
        new["lot_radius_m"] = _num(fields["lot_radius_m"], "lot_radius_m", LOT_RADIUS_MIN_M, LOT_RADIUS_MAX_M)
    if "inside_radius_m" in fields:
        new["inside_radius_m"] = _num(fields["inside_radius_m"], "inside_radius_m", INSIDE_RADIUS_MIN_M, INSIDE_RADIUS_MAX_M)
    if new["inside_radius_m"] >= new["lot_radius_m"]:
        raise SiteValidationError("inside_radius_m must be smaller than lot_radius_m")
    if "active" in fields:
        if not isinstance(fields["active"], bool):
            raise SiteValidationError("active must be boolean")
        new["active"] = fields["active"]
    if "rep_id" in fields:
        rid = fields["rep_id"]
        if not isinstance(rid, str) or db.get(Rep, rid) is None:
            raise SiteValidationError("rep_id must reference an existing rep")
        new["rep_id"] = rid

    changed = {k: {"old": before[k], "new": new[k]} for k in new if new[k] != before[k]}
    if not changed:
        return get_sites_version(db)
    for k in changed:
        setattr(site, k, new[k])
    site.updated_at_ms = now_ms
    if "rep_id" in changed:
        _stamp_reassignment(site, before["rep_id"], now_ms)
    # Both territories: the old owner's tablets drop the site, the new owner's tablets receive it.
    version = bump_sites_version(db, {before["rep_id"], new["rep_id"]})
    audit(db, username, "site.patch", f"site:{site.site_id}", {"changes": changed, "reason": reason,
                                                               "sites_version": version}, now_ms)
    return version
