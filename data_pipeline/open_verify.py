"""Verify output_reviewed_v4 (the Nov 23 pass over the 44 rows v3 left open).

Checks, all recomputed from the written artifact:
  1. same 540 site ids as v3; every row NOT in the pass is byte-identical to v3
  2. every pass row landed as decided (outline source, pin, pin inside/near its outline)
  3. geometry classes for all 540, per rep and per tier
  4. what is still weak, by name

    backend/.venv python open_verify.py
"""
import collections as C
import json
import math
import sys
from pathlib import Path

from shapely.geometry import Point, Polygon

from review_candidates import classify

HERE = Path(__file__).parent
K = 111320.0


def poly(ring, lat, lon):
    c = math.cos(math.radians(lat))
    p = Polygon([((lo - lon) * K * c, (la - lat) * K) for la, lo in ring])
    return p if p.is_valid else p.buffer(0)


def main():
    out = "output_reviewed_v4"
    new = json.loads((HERE / out / "sites.json").read_text(encoding="utf-8"))
    qa = json.loads((HERE / out / "qa_report.json").read_text(encoding="utf-8"))
    old = json.loads((HERE / "output_reviewed_v3" / "sites.json").read_text(encoding="utf-8"))
    oqa = json.loads((HERE / "output_reviewed_v3" / "qa_report.json").read_text(encoding="utf-8"))
    ov = json.loads((HERE / "input" / "manual_overrides_v4.json").read_text(encoding="utf-8"))
    passed = {sid for sid, o in ov.items() if o.get("pass") == "2026-11-23"}
    by, oby = {s["site_id"]: s for s in new}, {s["site_id"]: s for s in old}
    fail = []
    if set(by) != set(oby) or len(new) != 540:
        fail.append(f"site id set changed: {len(new)} vs {len(old)}")
    changed = [sid for sid in by if sid not in passed and by[sid] != oby[sid]]
    print(f"sites {len(new)}; pass rows {len(passed)}; rows outside the pass that changed vs v3: {len(changed)}")
    for sid in changed:
        diff = [k for k in by[sid] if by[sid][k] != oby[sid][k]]
        print("   CHANGED", by[sid]["name"], by[sid]["rep_id"], diff)
    if changed:
        fail.append("rows outside the pass changed")
    a, b = classify(old, oqa), classify(new, qa)

    def label(s):
        k = b[s["site_id"]]
        o = ov.get(s["site_id"], {})
        if k == "NONE":
            return "PIN_ONLY" if o.get("no_footprint") else "NONE"
        return k

    cls = {s["site_id"]: label(s) for s in new}
    print("v3", dict(C.Counter(a.values())))
    print("v4", dict(C.Counter(cls.values())))
    for r in sorted({s["rep_id"] for s in new}):
        c = C.Counter(cls[s["site_id"]] for s in new if s["rep_id"] == r)
        print(f"  {r:14s} {sum(c.values()):3d}", dict(sorted(c.items())))
    print("tier", sorted(C.Counter((s["tier"], cls[s["site_id"]]) for s in new).items()))
    print("sources", qa["counts_by_source"]["overall"], "quality", qa["counts"])
    bad = []
    for sid in passed:
        o, s = ov[sid], by[sid]
        if o["verdict"] == "keep":
            if s != oby[sid]:
                bad.append((o["i"], o["name"], "keep row differs from v3"))
            continue
        if abs(s["lat"] - o["lat"]) > 1e-6 or abs(s["lon"] - o["lon"]) > 1e-6:
            bad.append((o["i"], o["name"], "pin not applied"))
        if o.get("no_footprint"):
            if s["footprint"]:
                bad.append((o["i"], o["name"], "no_footprint but has footprint"))
            continue
        if s["footprint_source"] != o.get("outline_source"):
            bad.append((o["i"], o["name"], f"source {s['footprint_source']} != {o.get('outline_source')}"))
            continue
        d = poly(s["footprint"], s["lat"], s["lon"]).distance(Point(0, 0))
        if d > 10:   # NEAR_OK band; an address point on the drive can sit this far from its building
            bad.append((o["i"], o["name"], f"pin {d:.1f} m outside its outline"))
    print("pass rows not as decided:", len(bad))
    for x in sorted(bad):
        print("  ", x)
    if bad:
        fail.append("pass rows not as decided")
    reg = [(by[k]["name"], a[k], cls[k]) for k in by if a[k] == "CONTAINS" and cls[k] != "CONTAINS" and k not in passed]
    print("regressions outside the pass:", reg)
    print("--- not CONTAINS/NEAR_OK after v4:")
    for s in new:
        if cls[s["site_id"]] not in ("CONTAINS", "NEAR_OK"):
            o = ov.get(s["site_id"], {})
            print(f"  [{s['tier']}] {s['name']} ({s['rep_id']}) {cls[s['site_id']]} #{o.get('i')} {o.get('note', '')[:110]}")
    print("--- pass rows by confidence / flags:")
    for conf in ("low", "medium"):
        for sid in passed:
            o = ov[sid]
            if o["confidence"] == conf:
                flags = ",".join(f for f in ("act_differs", "call_first", "closed_flag") if o.get(f))
                print(f"  {conf:6s} #{o['i']} [{o['tier']}] {o['name']} ({o['rep_id']}) {cls[sid]} {o.get('basis')} {flags}")
    shared = [g for g in qa["shared_buildings"] if any(x in passed for x in g["site_ids"])]
    print("shared buildings touching the pass:", [(g["names"], g.get("building") or g["osm"]) for g in shared])
    print("RESULT", "FAIL " + "; ".join(fail) if fail else "PASS")
    return 1 if fail else 0


if __name__ == "__main__":
    sys.exit(main())
