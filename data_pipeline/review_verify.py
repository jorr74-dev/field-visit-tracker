"""Verify the reviewed build: every override landed where the review intended, and nothing regressed.

    backend/.venv python review_verify.py
"""
import collections as C
import json
import math
import os
import sys
from pathlib import Path

from shapely.geometry import Point, Polygon

from review_candidates import classify

HERE = Path(__file__).parent
K = 111320.0
# Default = the first (v4) pass. EC_REVIEW_SET=v5 = the rows added for the all-US list.
SETS = {
    "v4": {"out": "output_reviewed", "prev": "output_resolved", "ov": "input/manual_overrides.json", "rev": "review"},
    "v5": {"out": "output_v5_new_reviewed", "prev": "output_v5_new_resolved", "ov": "input/manual_overrides_v5.json",
           "rev": "review_v5"},
}
CFG = SETS[os.environ.get("EC_REVIEW_SET", "v4")]


def poly(ring, lat, lon):
    c = math.cos(math.radians(lat))
    p = Polygon([((lo - lon) * K * c, (la - lat) * K) for la, lo in ring])
    return p if p.is_valid else p.buffer(0)


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else CFG["out"]
    new = json.loads((HERE / out / "sites.json").read_text(encoding="utf-8"))
    qa = json.loads((HERE / out / "qa_report.json").read_text(encoding="utf-8"))
    prev = json.loads((HERE / CFG["prev"] / "sites.json").read_text(encoding="utf-8"))
    pqa = json.loads((HERE / CFG["prev"] / "qa_report.json").read_text(encoding="utf-8"))
    ov = json.loads((HERE / CFG["ov"]).read_text(encoding="utf-8"))
    cands = {s["site_id"]: s for s in json.loads((HERE / CFG["rev"] / "candidates.json").read_text(encoding="utf-8"))}
    a, b = classify(prev, pqa), classify(new, qa)
    by = {s["site_id"]: s for s in new}
    print("before review", dict(C.Counter(a.values())))
    print("after review ", dict(C.Counter(b.values())))
    for r in sorted({s["rep_id"] for s in new}):
        c = C.Counter(b[s["site_id"]] for s in new if s["rep_id"] == r)
        print(f"  {r:14s} {sum(c.values()):3d}", dict(c))
    print("tier", sorted(C.Counter((s["tier"] or "-", b[s["site_id"]]) for s in new).items()))
    reg = [(by[k]["name"], a[k], b[k]) for k in b if a[k] == "CONTAINS" and b[k] != "CONTAINS" and not ov.get(k, {}).get("no_footprint")]
    print("regressions (was CONTAINS, not now, not a deliberate no_footprint):", reg)
    bad = []
    for sid, o in ov.items():
        s, c = by[sid], cands[sid]
        v = o["verdict"]
        want = None
        if "verdict_original" in o or o.get("unresolved"):
            continue
        if v == "ok":
            want = c["chosen"]
        elif v[0] == "b" and v[1:].isdigit():
            want = next(x for x in c["candidates"] if x["n"] == int(v[1:]))["ring"]
        if o.get("no_footprint"):
            if s["footprint"]:
                bad.append((o["i"], o["name"], "no_footprint but has footprint"))
            continue
        if want is None:
            continue
        if not s["footprint"]:
            bad.append((o["i"], o["name"], "no footprint after override"))
            continue
        got, exp = poly(s["footprint"], s["lat"], s["lon"]), poly(want, s["lat"], s["lon"])
        iou = got.intersection(exp).area / max(1e-9, got.union(exp).area)
        if b[sid] != "CONTAINS" or iou < 0.6:
            bad.append((o["i"], o["name"], b[sid], f"iou {iou:.2f}"))
    print("override mismatches:", len(bad))
    for x in bad:
        print("  ", x)
    print("--- second-pass / place-point overrides (need eyes):")
    for sid, o in ov.items():
        if o["basis"].startswith(("second_pass", "gmaps")) or o["verdict"].startswith("pl "):
            s = by[sid]
            print(f"  #{o['i']} [{o['tier']}] {o['name']} ({o['rep_id']}) -> {b[sid]} | {o.get('matched_name')} | {o.get('matched_address')}")
    print("--- still open (NONE/DOUBT) and not a deliberate no_footprint:")
    for s in new:
        o = ov.get(s["site_id"], {})
        if b[s["site_id"]] in ("NONE", "DOUBT") and not o.get("no_footprint"):
            print(f"  [{s['tier']}] {s['name']} ({s['rep_id']}) {b[s['site_id']]} #{o.get('i')} {'UNRESOLVED' if o.get('unresolved') else o.get('basis')}")


if __name__ == "__main__":
    main()
