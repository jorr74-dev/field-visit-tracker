"""Resolve a storefront-level point for sites whose geocode is not inside a building.

Why: national-book geocodes sit on the street centreline, so build_sites.py finds no building
within 25 m (NONE) or grabs a neighbour (nearest). This stage looks up each such site in
Overture Maps (places by name, then address points by house number + street) and writes
`input/sites_raw_resolved.json` with corrected lat/lon, plus `input/resolve_report.json`.

Read-only against existing outputs. Sites whose geocode already falls inside a building are
left untouched. Nothing is invented: no match -> original point kept and listed as UNRESOLVED.

Run (resumable; cache in cache_overture/resolve_cache.json):
    <venv with duckdb+rapidfuzz>/python resolve_points.py [--budget-s 540] [--finalize]
"""
import argparse
import json
import math
import re
import sys
import time
from pathlib import Path

import duckdb
from rapidfuzz import fuzz

HERE = Path(__file__).parent
RELEASE = "2026-11-18.0"
BASE = f"s3://overturemaps-us-west-2/release/{RELEASE}"
CACHE = HERE / "cache_overture" / "resolve_cache.json"
BOX_DEG = 0.01           # ~1.1 km north-south
MAX_MOVE_M = 1200.0
REVIEW_MOVE_M = 400.0

DROP = set("""N S E W NE NW SE SW NORTH SOUTH EAST WEST ST STREET AVE AVENUE AV BLVD BOULEVARD RD ROAD DR DRIVE
HWY HIGHWAY LN LANE PKWY PARKWAY TPK TPKE TURNPIKE PIKE CT COURT PL PLACE WAY CIR CIRCLE TRL TRAIL SQ SQUARE
ROUTE RT RTE STATE US""".split())
NAME_NOISE = set("THE INC LLC CO COMPANY LTD AND OF".split())


def dist_m(lat1, lon1, lat2, lon2):
    k = 111320.0
    return math.hypot((lat2 - lat1) * k, (lon2 - lon1) * k * math.cos(math.radians(lat1)))


def norm_name(s):
    s = re.sub(r"\([^)]*\)", " ", str(s or "").upper())
    s = re.sub(r"[^A-Z0-9 ]", "", s.replace("&", " AND "))
    return " ".join(t for t in s.split() if t not in NAME_NOISE)


def street_core(s):
    s = re.sub(r"[.,']", "", str(s or "").upper())
    s = re.split(r"\b(?:SUITE|STE|UNIT|BLDG|SPACE|SPC)\b|#", s)[0]
    toks = [t for t in re.sub(r"[^A-Z0-9 ]", " ", s).split() if t not in DROP]
    return " ".join(toks)


def site_number_street(site):
    """House number + street from the (possibly multi-part) address; city can hold it too."""
    parts = [p.strip() for p in re.split(r"\|", str(site.get("address") or ""))]
    parts.append(str(site.get("city") or ""))
    for p in parts:
        m = re.match(r"^(\d+)[A-Z]?\s+(.+)$", p.strip(), re.I)
        if m:
            return m.group(1), street_core(m.group(2))
    return None, None


def pick_place(site, rows):
    """rows: (name, freeform_address, lon, lat, confidence). Return (row, score, why) or None."""
    num, street = site_number_street(site)
    sn = norm_name(site["name"])
    best = None
    for name, addr, lon, lat, conf in rows:
        if not name or lon is None:
            continue
        d = dist_m(site["lat"], site["lon"], lat, lon)
        if d > MAX_MOVE_M:
            continue
        ns = fuzz.token_set_ratio(sn, norm_name(name))
        am = re.match(r"^\s*(\d+)", str(addr or ""))
        num_ok = bool(num and am and am.group(1) == num)
        street_ok = bool(street and addr and fuzz.token_set_ratio(street, street_core(re.sub(r"^\s*\d+\s*", "", addr))) >= 85)
        if ns >= 88 and (num_ok or not am or not num):
            why = "name+number" if num_ok else "name"
        elif ns >= 88 and d <= 250:
            why = "name(near, number differs)"
        elif ns >= 70 and num_ok and street_ok:
            why = "number+street+partial name"
        else:
            continue
        rank = (ns + (15 if num_ok else 0), -d)
        if best is None or rank > best[0]:
            best = (rank, (name, addr, lon, lat, conf), ns, why, d)
    return best


def pick_address(site, rows):
    """rows: (number, street, lon, lat). Nearest row with equal number and matching street."""
    num, street = site_number_street(site)
    if not num or not street:
        return None
    best = None
    for n, st, lon, lat in rows:
        if str(n or "").strip().upper().rstrip("ABCDEFGH") != num or lon is None:
            continue
        if fuzz.token_set_ratio(street, street_core(st)) < 85:
            continue
        d = dist_m(site["lat"], site["lon"], lat, lon)
        if d > MAX_MOVE_M:
            continue
        if best is None or d < best[0]:
            best = (d, (n, st, lon, lat))
    return best


def needs_resolve(sites, qa):
    near = {x["site_id"] for x in qa["matched_by_nearest_detail"]}
    return [s for s in sites if s["footprint_quality"] == "NONE" or s["site_id"] in near]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--budget-s", type=float, default=540)
    ap.add_argument("--finalize", action="store_true", help="write sites_raw_resolved.json + report from cache")
    ap.add_argument("--built-dir", default="output_ms", help="build whose NONE / nearest rows need a point")
    ap.add_argument("--raw", default="input/sites_raw.json")
    ap.add_argument("--out-raw", default="input/sites_raw_resolved.json")
    ap.add_argument("--out-report", default="input/resolve_report.json")
    a = ap.parse_args()
    built = json.loads((HERE / a.built_dir / "sites.json").read_text(encoding="utf-8"))
    qa = json.loads((HERE / a.built_dir / "qa_report.json").read_text(encoding="utf-8"))
    todo = needs_resolve(built, qa)
    CACHE.parent.mkdir(exist_ok=True)
    cache = json.loads(CACHE.read_text(encoding="utf-8")) if CACHE.exists() else {}

    if not a.finalize:
        con = duckdb.connect()
        con.execute("INSTALL httpfs; LOAD httpfs; SET s3_region='us-west-2';")
        t0 = time.time()
        for s in todo:
            if s["site_id"] in cache:
                continue
            if time.time() - t0 > a.budget_s:
                break
            box = (f"bbox.xmin between {s['lon'] - BOX_DEG / math.cos(math.radians(s['lat']))} and "
                   f"{s['lon'] + BOX_DEG / math.cos(math.radians(s['lat']))} and "
                   f"bbox.ymin between {s['lat'] - BOX_DEG} and {s['lat'] + BOX_DEG}")
            rec = {"method": "UNRESOLVED"}
            try:
                rows = con.execute(
                    f"select names.primary, addresses[1].freeform, bbox.xmin, bbox.ymin, confidence "
                    f"from read_parquet('{BASE}/theme=places/type=place/*') where {box}").fetchall()
                p = pick_place(s, rows)
                if p:
                    _, r, ns, why, d = p
                    rec = {"method": "PLACE", "lat": r[3], "lon": r[2], "matched_name": r[0], "matched_address": r[1],
                           "name_score": round(ns), "why": why, "moved_m": round(d, 1), "confidence": r[4]}
                else:
                    rows = con.execute(
                        f"select number, street, bbox.xmin, bbox.ymin "
                        f"from read_parquet('{BASE}/theme=addresses/type=address/*') where {box}").fetchall()
                    q = pick_address(s, rows)
                    if q:
                        d, r = q
                        rec = {"method": "ADDRESS", "lat": r[3], "lon": r[2], "matched_address": f"{r[0]} {r[1]}",
                               "moved_m": round(d, 1)}
            except Exception as e:  # network: do not cache, retry next run
                print("ERR", s["site_id"], str(e)[:200], flush=True)
                continue
            cache[s["site_id"]] = rec
            CACHE.write_text(json.dumps(cache, indent=1), encoding="utf-8")
        done = sum(1 for s in todo if s["site_id"] in cache)
        print(f"resolved-pass: {done}/{len(todo)} cached, elapsed {time.time() - t0:.0f}s")
        return 0 if done == len(todo) else 3

    raw = json.loads((HERE / a.raw).read_text(encoding="utf-8"))
    by = {s["site_id"]: s for s in built}
    rows, out = [], []
    for r in raw:
        r = dict(r)
        c = cache.get(r["site_id"])
        if c and c["method"] != "UNRESOLVED":
            rows.append({"site_id": r["site_id"], "name": r["name"], "rep_id": r["rep_id"], "tier": r["tier"],
                         "old_quality": by[r["site_id"]]["footprint_quality"], **c,
                         "review": c["moved_m"] > REVIEW_MOVE_M})
            r["lat"], r["lon"] = float(c["lat"]), float(c["lon"])
        elif c:
            rows.append({"site_id": r["site_id"], "name": r["name"], "rep_id": r["rep_id"], "tier": r["tier"],
                         "old_quality": by[r["site_id"]]["footprint_quality"], "method": "UNRESOLVED"})
        out.append(r)
    (HERE / a.out_raw).write_text(json.dumps(out, indent=1), encoding="utf-8")
    counts = {}
    for x in rows:
        counts[x["method"]] = counts.get(x["method"], 0) + 1
    (HERE / a.out_report).write_text(
        json.dumps({"release": RELEASE, "needed": len(todo), "counts": counts, "sites": rows}, indent=1), encoding="utf-8")
    print("finalized", counts, "of", len(todo))
    return 0


if __name__ == "__main__":
    sys.exit(main())
