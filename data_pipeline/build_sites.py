#!/usr/bin/env python3
"""Build contract-shaped output/sites.json (+ output/qa_report.json) from input/sites_raw.json.

    python build_sites.py [--limit N] [--rep jimmy] [--refresh] [--offline] [--ms-fallback]

Footprints come from OpenStreetMap via Overpass (see footprints.py). Raw Overpass
responses are cached under cache/; reruns only fetch sites that have no cached
response (i.e. new sites and sites whose fetch failed last time). --offline never
touches the network. With --ms-fallback, sites still without a footprint after the OSM
pass are tried against Microsoft Global ML Building Footprints (ms_footprints.py,
cached under cache_ms/); OSM results are never replaced. The run fails (exit 2, nothing
written) if the self-check finds a key outside the contract Site shape or anything that
looks financial.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

import footprints as fp
import ms_footprints as ms

HERE = Path(__file__).resolve().parent

# docs/CONTRACT.md section 1, in contract order.
SITE_KEYS = (
    "site_id", "name", "address", "city", "state", "zip", "tier", "rep_id",
    "lat", "lon", "entrance", "footprint", "footprint_quality", "footprint_source",
    "lot_radius_m", "inside_radius_m", "wifi", "active",
)
QUALITIES = ("UNIT", "BUILDING", "NONE")
FORBIDDEN_RE = re.compile(r"sales|cents|pace|revenue|\$", re.IGNORECASE)
OFFLINE_MISS = "offline: no cached Overpass response"


# --------------------------------------------------------------------------- args / input

def parse_args(argv: list[str] | None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description=__doc__.strip().splitlines()[0])
    p.add_argument("--limit", type=int, default=None, help="only the first N sites (by site_id)")
    p.add_argument("--rep", default=None, help="only sites with this rep_id")
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--refresh", action="store_true", help="ignore the cache and refetch")
    mode.add_argument("--offline", action="store_true", help="never use the network; cache only")
    p.add_argument("--input", default=str(HERE / "input" / "sites_raw.json"))
    p.add_argument("--out-dir", default=str(HERE / "output"))
    p.add_argument("--cache-dir", default=str(HERE / "cache"))
    p.add_argument("--ms-fallback", action="store_true",
                   help="try Microsoft building footprints for sites still NONE after OSM")
    p.add_argument("--ms-cache-dir", default=str(HERE / "cache_ms"))
    p.add_argument("--reviewed-pins", default=None,
                   help="manual_overrides.json from review_apply.py. For a pin a reviewer placed inside a "
                        "building, an OSM polygon that is only NEAR the pin loses to an MS polygon that "
                        "CONTAINS it (needs --ms-fallback). Unreviewed sites keep OSM-first.")
    return p.parse_args(argv)


def load_raw(path: str) -> list[dict]:
    with open(path, encoding="utf-8-sig") as f:
        rows = json.load(f)
    if not isinstance(rows, list):
        raise SystemExit(f"{path}: expected a JSON array")
    return rows


def load_reviewed_pins(path: str | None) -> set[str]:
    """Site ids whose pin a reviewer set (override has a position and is not marked unresolved)."""
    if not path:
        return set()
    ov = json.loads(Path(path).read_text(encoding="utf-8"))
    return {sid for sid, o in ov.items() if "lat" in o and not o.get("unresolved")}


def manual_selection(raw: dict) -> fp.Selection:
    """Selection for a row that carries a reviewer-supplied outline (``manual_footprint``).

    The review found the store's real building in neither OSM nor the MS fallback (or both picked a
    neighbour), so the row names the outline itself: an Overture building (``overture:<id>``) or a
    trace over imagery (``traced:<key>``). It is used as given: no nearest-neighbour search, no
    large-building rejection. Rows tracing the same building share one source string, so they are
    still reported as shared.
    """
    ring = [(float(la), float(lo)) for la, lo in raw["manual_footprint"]]
    if len(ring) >= 2 and ring[0] == ring[-1]:
        ring = ring[:-1]
    source = str(raw.get("manual_footprint_source") or "")
    if len(ring) < 3 or not source.startswith(("overture:", "traced:")):
        raise SystemExit(f"{raw.get('site_id')}: manual_footprint needs >= 3 points and an "
                         f"overture:/traced: manual_footprint_source")
    lat, lon = float(raw["lat"]), float(raw["lon"])
    proj = fp.LocalProjection(lat, lon)
    poly = fp.Polygon([proj.to_xy(la, lo) for la, lo in ring])
    if not poly.is_valid or poly.area <= 0:
        raise SystemExit(f"{raw.get('site_id')}: manual_footprint is not a simple polygon")
    simple = fp.simplify_polygon(poly)
    footprint = []
    for x, y in list(simple.exterior.coords)[:-1]:
        la, lo = proj.to_latlon(x, y)
        footprint.append([round(la, fp.COORD_DECIMALS), round(lo, fp.COORD_DECIMALS)])
    final = fp.Polygon([proj.to_xy(la, lo) for la, lo in footprint])
    origin = fp.Point(0.0, 0.0)
    inside = final.covers(origin)
    return fp.Selection(quality=fp.classify_quality(poly.area, {}, raw.get("address")),
                        footprint=footprint, source=source,
                        method="contains" if inside else "nearest", area_m2=round(poly.area, 1),
                        distance_m=0.0 if inside else round(final.exterior.distance(origin), 2),
                        identity=source, other_candidates_within_25m=0)


def select_rows(rows: list[dict], rep: str | None, limit: int | None) -> list[dict]:
    rows = sorted(rows, key=lambda r: str(r["site_id"]))
    if rep:
        rows = [r for r in rows if str(r.get("rep_id")) == rep]
    if limit is not None:
        rows = rows[:max(0, limit)]
    return rows


# --------------------------------------------------------------------------- fetching

def fetch_responses(rows: list[dict], cache: fp.OverpassCache, fetcher, *, refresh: bool,
                    offline: bool, log: Callable[[str], None]):
    """Returns ({site_id: overpass_json}, {site_id: error}, stats)."""
    radius = fp.QUERY_RADIUS_M
    responses: dict[str, dict] = {}
    errors: dict[str, str] = {}
    stats = {"cache_hits": 0, "batches_fetched": 0, "batches_failed": 0}
    pending = []
    for r in rows:
        sid = str(r["site_id"])
        if not refresh:
            data = cache.get(float(r["lat"]), float(r["lon"]), radius)
            if data is not None:  # cache hit: no HTTP, no sleep
                responses[sid] = data
                stats["cache_hits"] += 1
                continue
        if offline:
            errors[sid] = OFFLINE_MISS
            continue
        pending.append(r)

    batches = fp.batch_sites(pending)
    for i, batch in enumerate(batches, 1):
        pts = [(float(r["lat"]), float(r["lon"])) for r in batch]
        query = fp.build_query(pts, radius)
        try:
            raw_text, data = fetcher.fetch(query)
        except (fp.FetchError, OSError, ValueError) as exc:
            stats["batches_failed"] += 1
            for r in batch:
                errors[str(r["site_id"])] = f"{type(exc).__name__}: {exc}"
            log(f"[{i}/{len(batches)}] FAILED {len(batch)} site(s): {exc}")
            continue
        cache.put(pts, radius, query, raw_text)
        stats["batches_fetched"] += 1
        for r in batch:
            responses[str(r["site_id"])] = data
        log(f"[{i}/{len(batches)}] ok {len(batch)} site(s), {len(data.get('elements', []))} elements")
    stats["batches_total"] = len(batches)
    return responses, errors, stats


# --------------------------------------------------------------------------- site assembly

def _str_or_none(v):
    return None if v is None else str(v)


def make_site(raw: dict, sel: fp.Selection) -> dict:
    footprint = sel.footprint if sel.footprint else None
    return {
        "site_id": str(raw["site_id"]),
        "name": _str_or_none(raw.get("name")),
        "address": _str_or_none(raw.get("address")),
        "city": _str_or_none(raw.get("city")),
        "state": _str_or_none(raw.get("state")),
        "zip": _str_or_none(raw.get("zip")),
        "tier": _str_or_none(raw.get("tier")),
        "rep_id": _str_or_none(raw.get("rep_id")),
        "lat": round(float(raw["lat"]), fp.COORD_DECIMALS),
        "lon": round(float(raw["lon"]), fp.COORD_DECIMALS),
        "entrance": None,
        "footprint": footprint,
        "footprint_quality": sel.quality if footprint else "NONE",
        "footprint_source": sel.source if footprint else None,
        "lot_radius_m": fp.lot_radius_m(footprint),
        "inside_radius_m": fp.INSIDE_RADIUS_M,
        "wifi": [],
        "active": True,
    }


def apply_shared_downgrade(sites: list[dict], shared: list[dict]) -> list[str]:
    """A building chosen by several sites is a shared (strip-mall) building, never a UNIT."""
    shared_ids = {sid for g in shared for sid in g["site_ids"]}
    downgraded = []
    for s in sites:
        if s["site_id"] in shared_ids and s["footprint_quality"] == "UNIT":
            s["footprint_quality"] = "BUILDING"
            downgraded.append(s["site_id"])
    return downgraded


def _walk_strings(obj, path=""):
    if isinstance(obj, dict):
        for k, v in obj.items():
            p = f"{path}.{k}" if path else str(k)
            yield p, "key", str(k)
            yield from _walk_strings(v, p)
    elif isinstance(obj, (list, tuple)):
        for i, v in enumerate(obj):
            yield from _walk_strings(v, f"{path}[{i}]")
    elif isinstance(obj, str):
        yield path, "value", obj


def self_check(sites: list) -> list[str]:
    """Problems that must fail the run: non-contract keys, financial-looking keys/values."""
    allowed = set(SITE_KEYS)
    problems: list[str] = []
    for i, s in enumerate(sites):
        if not isinstance(s, dict):
            problems.append(f"#{i}: not an object")
            continue
        sid = s.get("site_id", f"#{i}")
        extra = sorted(set(s) - allowed)
        missing = sorted(allowed - set(s))
        if extra:
            problems.append(f"{sid}: keys outside the contract Site shape: {extra}")
        if missing:
            problems.append(f"{sid}: missing contract keys: {missing}")
        if s.get("footprint_quality") not in QUALITIES:
            problems.append(f"{sid}: bad footprint_quality {s.get('footprint_quality')!r}")
        for path, kind, text in _walk_strings(s):
            if FORBIDDEN_RE.search(text):
                problems.append(f"{sid}: forbidden pattern in {kind} {path}: {text!r}")
    return problems


# --------------------------------------------------------------------------- QA report

SOURCE_KINDS = ("osm", "msft", "none")
REVIEWED_KIND = "reviewed"   # reviewer-supplied outline; reported only when a run has one


def source_kind(site: dict) -> str:
    src = site.get("footprint_source") or ""
    if site.get("footprint") and src.startswith("osm:"):
        return "osm"
    if site.get("footprint") and src.startswith("msft:"):
        return "msft"
    if site.get("footprint") and src.startswith(("overture:", "traced:")):
        return REVIEWED_KIND
    return "none"


def build_qa(sites: list[dict], selections: dict, errors: dict, shared: list[dict],
             downgraded: list[str], stats: dict, args: argparse.Namespace,
             osm_selections: dict | None = None, ms_selections: dict | None = None,
             ms_errors: dict | None = None, ms_stats: dict | None = None) -> dict:
    """``selections`` are final; ``osm_selections`` the OSM pass (same as final without MS)."""
    osm_selections = osm_selections if osm_selections is not None else selections
    ms_selections = ms_selections or {}
    ms_errors = ms_errors or {}
    ms_enabled = bool(getattr(args, "ms_fallback", False))
    counts = {q: 0 for q in QUALITIES}
    by_rep: dict[str, dict] = defaultdict(lambda: {q: 0 for q in QUALITIES})
    kinds = SOURCE_KINDS + ((REVIEWED_KIND,) if any(source_kind(s) == REVIEWED_KIND for s in sites) else ())
    src_counts = {k: 0 for k in kinds}
    src_by_rep: dict[str, dict] = defaultdict(lambda: {k: 0 for k in kinds})
    no_fp, rejected, far, nearest, fetch_errors = [], [], [], [], []
    nearest_detail, ms_error_list = [], []
    for s in sites:
        sid, q = s["site_id"], s["footprint_quality"]
        sel: fp.Selection = selections[sid]
        osm_sel: fp.Selection = osm_selections.get(sid, sel)
        ms_sel: fp.Selection | None = ms_selections.get(sid)
        counts[q] += 1
        by_rep[str(s["rep_id"])][q] += 1
        kind = source_kind(s)
        src_counts[kind] += 1
        src_by_rep[str(s["rep_id"])][kind] += 1
        if s["footprint"] is None:
            if sid in errors:
                reason = "offline_cache_miss" if errors[sid] == OFFLINE_MISS else "fetch_error"
            elif sel.rejected:
                reason = sel.rejected
            else:
                reason = "no_building_within_25m"
            entry = {"site_id": sid, "name": s["name"], "rep_id": s["rep_id"], "reason": reason}
            if ms_enabled:
                if sid in ms_errors:
                    entry["ms_reason"] = ms_errors[sid]["reason"]
                elif ms_sel is not None and ms_sel.rejected:
                    entry["ms_reason"] = ms_sel.rejected
                else:
                    entry["ms_reason"] = "no_building_within_25m"
            no_fp.append(entry)
        # "osm" holds the rejected building's source id (osm:... or msft:<quadkey>).
        if osm_sel.rejected:
            rejected.append({"site_id": sid, "name": s["name"], "osm": osm_sel.rejected_source,
                             "area_m2": osm_sel.rejected_area_m2})
        if ms_sel is not None and ms_sel.rejected:
            rejected.append({"site_id": sid, "name": s["name"], "osm": ms_sel.rejected_source,
                             "area_m2": ms_sel.rejected_area_m2})
        if s["footprint"] is not None and sel.method == "nearest":
            nearest_detail.append({
                "site_id": sid, "name": s["name"], "rep_id": s["rep_id"],
                "distance_m": sel.distance_m, "area_m2": sel.area_m2,
                "footprint_source": s["footprint_source"],
                "other_candidates_within_25m": sel.other_candidates_within_25m,
            })
        if sid in ms_errors:
            ms_error_list.append({"site_id": sid, "name": s["name"], "rep_id": s["rep_id"],
                                  **ms_errors[sid]})
        if s["footprint"] is not None and sel.distance_m is not None and sel.distance_m > fp.NEAR_EDGE_M:
            far.append({"site_id": sid, "name": s["name"], "osm": s["footprint_source"],
                        "distance_m": sel.distance_m})
        if s["footprint"] is not None and sel.method == "nearest":
            nearest.append({"site_id": sid, "name": s["name"], "osm": s["footprint_source"],
                            "distance_m": sel.distance_m})
        if sid in errors:
            fetch_errors.append({"site_id": sid, "name": s["name"], "rep_id": s["rep_id"],
                                 "error": errors[sid]})
    nearest_detail.sort(key=lambda d: (-(d["distance_m"] or 0.0), d["site_id"]))
    return {
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "options": {"limit": args.limit, "rep": args.rep, "refresh": args.refresh,
                    "offline": args.offline, "ms_fallback": ms_enabled},
        "site_count": len(sites),
        "counts": counts,
        "counts_by_rep": {k: by_rep[k] for k in sorted(by_rep)},
        "no_footprint": no_fp,
        "rejected_large_building": rejected,
        "shared_buildings": shared,
        "unit_downgraded_shared": downgraded,
        "geocode_far_from_footprint": far,
        "matched_by_nearest": nearest,
        "fetch_errors": fetch_errors,
        "fetch_stats": stats,
        "counts_by_source": {"overall": src_counts,
                             "by_rep": {k: src_by_rep[k] for k in sorted(src_by_rep)}},
        "matched_by_nearest_detail": nearest_detail,
        "ms_stats": ms_stats if ms_enabled else None,
        "ms_errors": ms_error_list,
    }


def write_json(path: Path, obj) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(obj, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
    tmp.replace(path)


# --------------------------------------------------------------------------- main

def main(argv: list[str] | None = None, fetcher=None,
         log: Callable[[str], None] | None = None, ms_downloader=None) -> int:
    args = parse_args(argv)
    log = log or (lambda m: print(m, file=sys.stderr))
    rows = select_rows(load_raw(args.input), args.rep, args.limit)
    cache = fp.OverpassCache(args.cache_dir)
    if fetcher is None and not args.offline:
        fetcher = fp.OverpassClient()

    responses, errors, stats = fetch_responses(rows, cache, fetcher, refresh=args.refresh,
                                               offline=args.offline, log=log)

    sites: list[dict] = []
    selections: dict[str, fp.Selection] = {}
    parsed: dict[int, list] = {}
    for r in rows:
        sid = str(r["site_id"])
        data = responses.get(sid)
        if r.get("manual_footprint"):
            sel = manual_selection(r)
        elif data is None or r.get("no_footprint"):
            # no_footprint: manual review found the real building is missing from both sources,
            # so the nearest polygon would be a neighbour. Keep the pin, use the radius fallback.
            sel = fp.Selection()
        else:
            key = id(data)
            if key not in parsed:
                parsed[key] = fp.parse_buildings(data)
            sel = fp.select_footprint(float(r["lat"]), float(r["lon"]), parsed[key], r.get("address"))
        selections[sid] = sel
        sites.append(make_site(r, sel))

    osm_selections = dict(selections)
    ms_selections: dict[str, fp.Selection] = {}
    ms_errors: dict[str, dict] = {}
    ms_stats = None
    identities = None
    if args.ms_fallback:
        # Every site still without a footprint (no building, rejected, or OSM fetch failure).
        need = [r for r in rows if not selections[str(r["site_id"])].footprint and not r.get("no_footprint")
                and not r.get("manual_footprint")]
        # Reviewed pins sit inside the intended building. If OSM lacks that building it returns the
        # nearest neighbour instead; let MS answer too and keep OSM only if MS does not contain the pin.
        reviewed = load_reviewed_pins(args.reviewed_pins)
        contested = {str(r["site_id"]) for r in rows
                     if str(r["site_id"]) in reviewed and not r.get("no_footprint")
                     and not r.get("manual_footprint")
                     and selections[str(r["site_id"])].footprint
                     and selections[str(r["site_id"])].method != "contains"}
        need += [r for r in rows if str(r["site_id"]) in contested]
        if ms_downloader is None and not args.offline:
            ms_downloader = ms.MsDownloader()
        ms_selections, ms_errors, ms_stats = ms.run_fallback(
            need, ms.MsCache(args.ms_cache_dir), ms_downloader, offline=args.offline, log=log)
        for i, r in enumerate(rows):
            sid = str(r["site_id"])
            msel = ms_selections.get(sid)
            if msel is not None and msel.footprint and (
                    not osm_selections[sid].footprint or (sid in contested and msel.method == "contains")):
                selections[sid] = msel
                sites[i] = make_site(r, msel)
        identities = {sid: sel.identity for sid, sel in selections.items() if sel.identity}

    shared = fp.find_shared_buildings(sites, identities)
    downgraded = apply_shared_downgrade(sites, shared)

    problems = self_check(sites)
    if problems:
        log(f"SELF-CHECK FAILED ({len(problems)} problem(s)); nothing written:")
        for p in problems[:25]:
            log(f"  {p}")
        return 2

    qa = build_qa(sites, selections, errors, shared, downgraded, stats, args,
                  osm_selections=osm_selections, ms_selections=ms_selections,
                  ms_errors=ms_errors, ms_stats=ms_stats)
    out_dir = Path(args.out_dir)
    write_json(out_dir / "sites.json", sites)
    write_json(out_dir / "qa_report.json", qa)
    log(f"wrote {len(sites)} sites to {out_dir / 'sites.json'}; quality {qa['counts']}; "
        f"cache hits {stats['cache_hits']}, batches fetched {stats['batches_fetched']}, "
        f"failed {stats['batches_failed']}, fetch errors {len(qa['fetch_errors'])}")
    if args.ms_fallback:
        log(f"sources {qa['counts_by_source']['overall']}; ms errors {len(qa['ms_errors'])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
