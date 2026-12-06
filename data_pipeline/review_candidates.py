"""Stage 1 of the satellite review: gather evidence for every site that still lacks a trusted footprint.

Writes review/candidates.json: per site the current pin, the original (pre-resolve) pin, every
Microsoft building within 130 m (numbered, nearest first) and the building the pipeline chose.
Review set = NONE + nearest-match DOUBT sites + any resolved pin that moved > 400 m.
Read-only against outputs; cache-only (no network).

    backend/.venv python review_candidates.py
"""
import collections
import json
import os
import math
from pathlib import Path

from shapely.geometry import Point, Polygon

import ms_footprints as m

HERE = Path(__file__).parent
# Review set: default = the first (v4) pass. EC_REVIEW_SET=v5 = the rows added for the all-US list.
SETS = {
    "v4": {"out": "review", "built": "output_resolved", "raw": "input/sites_raw.json",
           "report": "input/resolve_report.json"},
    "v5": {"out": "review_v5", "built": "output_v5_new_resolved", "raw": "input/sites_raw_v5_new.json",
           "report": "input/resolve_report_v5.json"},
}
CFG = SETS[os.environ.get("EC_REVIEW_SET", "v4")]
OUT = HERE / CFG["out"]
MARGIN_M = 130


def classify(sites, qa):
    near = {x["site_id"]: x for x in qa["matched_by_nearest_detail"]}
    out = {}
    for x in sites:
        if x["footprint_quality"] == "NONE":
            k = "NONE"
        elif x["site_id"] in near:
            n = near[x["site_id"]]
            k = "DOUBT" if (n["distance_m"] > 10 or n["other_candidates_within_25m"] > 0) else "NEAR_OK"
        else:
            k = "CONTAINS"
        out[x["site_id"]] = k
    return out


def main():
    sites = json.loads((HERE / CFG["built"] / "sites.json").read_text(encoding="utf-8"))
    qa = json.loads((HERE / CFG["built"] / "qa_report.json").read_text(encoding="utf-8"))
    raw0 = {x["site_id"]: x for x in json.loads((HERE / CFG["raw"]).read_text(encoding="utf-8"))}
    rep = {x["site_id"]: x for x in json.loads((HERE / CFG["report"]).read_text(encoding="utf-8"))["sites"]}
    cls = classify(sites, qa)
    todo = [s for s in sites if cls[s["site_id"]] in ("NONE", "DOUBT")
            or rep.get(s["site_id"], {}).get("moved_m", 0) > 400]
    idx = m.load_index(HERE / "cache_ms" / "index" / "dataset-links.csv")
    cache = m.MsCache(HERE / "cache_ms")
    by = collections.defaultdict(list)
    for s in todo:
        for qk in {m.latlon_to_quadkey(s["lat"] + dy, s["lon"] + dx)
                   for dy in (-0.0013, 0, 0.0013) for dx in (-0.0016, 0, 0.0016)}:
            by[qk].append(s)
    found = collections.defaultdict(dict)
    for n, (qk, xs) in enumerate(sorted(by.items())):
        for i, u in enumerate(m.urls_for_quadkey(idx, qk)):
            p = cache.tile_path(qk, u)
            if not p.is_file():
                continue
            res = m.scan_tile(p, [(x["site_id"], x["lat"], x["lon"]) for x in xs], qk, i, margin_m=MARGIN_M)
            for sid, bl in res.items():
                for b in bl:
                    found[sid][(qk, b.feature_ref)] = b.ring
        print(f"tile {n + 1}/{len(by)}", flush=True)
    out = []
    for s in todo:
        k = 111320.0
        c = math.cos(math.radians(s["lat"]))
        cands = []
        for ring in found[s["site_id"]].values():
            poly = Polygon([((lo - s["lon"]) * k * c, (la - s["lat"]) * k) for la, lo in ring])
            if not poly.is_valid or poly.area < 15:
                continue
            d = poly.distance(Point(0, 0))
            if d > MARGIN_M:
                continue
            rp = poly.representative_point()
            cands.append({"dist_m": round(d, 1), "area_m2": round(poly.area),
                          "ring": [[round(la, 7), round(lo, 7)] for la, lo in ring],
                          "inner": [round(s["lat"] + rp.y / k, 7), round(s["lon"] + rp.x / (k * c), 7)]})
        cands.sort(key=lambda x: x["dist_m"])
        for i, cnd in enumerate(cands, 1):
            cnd["n"] = i
        o = raw0[s["site_id"]]
        r = rep.get(s["site_id"], {})
        out.append({"site_id": s["site_id"], "name": s["name"], "address": s["address"], "city": s["city"],
                    "state": s["state"], "zip": s["zip"], "tier": s["tier"], "rep_id": s["rep_id"],
                    "class": cls[s["site_id"]], "lat": s["lat"], "lon": s["lon"],
                    "orig_lat": o["lat"], "orig_lon": o["lon"],
                    "resolve": {kk: r.get(kk) for kk in ("method", "why", "matched_name", "matched_address", "moved_m")},
                    "chosen": s["footprint"], "quality": s["footprint_quality"], "candidates": cands})
    OUT.mkdir(exist_ok=True)
    (OUT / "candidates.json").write_text(json.dumps(out), encoding="utf-8")
    print("review set", len(out), collections.Counter(x["class"] for x in out))


if __name__ == "__main__":
    main()
