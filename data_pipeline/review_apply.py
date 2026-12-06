"""Turn satellite-review verdicts into pin overrides and write the reviewed raw site list.

Inputs : review/candidates.json, review/verdicts.txt, review/places.json, review/second_pass.json,
         review/extra_overrides.json (optional hand entries), input/sites_raw_resolved.json
Outputs: input/manual_overrides.json  (audit trail: every reviewed site, what was decided, why)
         input/sites_raw_reviewed.json (sites_raw_resolved + overrides; feed to build_sites.py)

Verdicts (review/verdicts.txt, "i|verdict|note"):
  ok      current building is right  -> pin moved just inside that building
  bN      building N is right        -> pin moved just inside building N
  pl X    Overture place X is right  -> pin moved to that place point
  nofp    pin right, building absent -> pin kept, no_footprint (radius fallback, no neighbour grab)
  ?       not decidable from imagery -> second_pass match if any, else left unchanged and listed
"""
import json
import math
import os
from pathlib import Path

from shapely.geometry import Point, Polygon
from shapely.ops import nearest_points

HERE = Path(__file__).parent
# Default = the first (v4) pass. EC_REVIEW_SET=v5 = the rows added for the all-US list.
SETS = {
    "v4": {"rev": "review", "raw": "input/sites_raw_resolved.json", "ov": "input/manual_overrides.json",
           "out": "input/sites_raw_reviewed.json"},
    "v5": {"rev": "review_v5", "raw": "input/sites_raw_v5_new_resolved.json",
           "ov": "input/manual_overrides_v5.json", "out": "input/sites_raw_v5_new_reviewed.json"},
}
CFG = SETS[os.environ.get("EC_REVIEW_SET", "v4")]
REV = HERE / CFG["rev"]
K = 111320.0
INSET_M = 2.5


def inside_point(ring, lat, lon):
    """Point inside the polygon closest to (lat, lon), INSET_M in from the edge."""
    c = math.cos(math.radians(lat))
    poly = Polygon([((lo - lon) * K * c, (la - lat) * K) for la, lo in ring])
    if not poly.is_valid:
        poly = poly.buffer(0)
    o = Point(0, 0)
    if poly.contains(o):
        return lat, lon, 0.0
    inner = poly.buffer(-INSET_M)
    target = inner if not inner.is_empty else poly.representative_point()
    p = nearest_points(o, target)[1]
    if not poly.contains(p):
        p = poly.representative_point()
    return round(lat + p.y / K, 7), round(lon + p.x / (K * c), 7), round(o.distance(p), 1)


def main():
    cands = json.loads((REV / "candidates.json").read_text(encoding="utf-8"))
    cands.sort(key=lambda s: ("ABCO".index(s["tier"]) if s["tier"] else 4, s["rep_id"], s["name"]))
    places = json.loads((REV / "places.json").read_text(encoding="utf-8"))
    second = json.loads((REV / "second_pass.json").read_text(encoding="utf-8")) if (REV / "second_pass.json").exists() else {}
    extra_p = REV / "extra_overrides.json"
    extra = json.loads(extra_p.read_text(encoding="utf-8")) if extra_p.exists() else {}
    verdicts = {}
    for line in (REV / "verdicts.txt").read_text(encoding="utf-8").splitlines():
        if line[:1].isdigit():
            i, v, note = line.split("|", 2)
            verdicts[int(i)] = (v.strip(), note.strip())
    ov = {}
    for i, s in enumerate(cands, 1):
        v, note = verdicts[i]
        rec = {"i": i, "name": s["name"], "rep_id": s["rep_id"], "tier": s["tier"], "verdict": v, "note": note,
               "confidence": "medium" if "medium" in note else "high", "basis": "satellite_review"}
        if s["site_id"] in extra:
            rec.update(extra[s["site_id"]])
            rec["verdict_original"] = v
        elif v == "ok":
            if not s["chosen"]:
                raise SystemExit(f"#{i} ok but no chosen footprint")
            rec["lat"], rec["lon"], rec["moved_m"] = inside_point(s["chosen"], s["lat"], s["lon"])
        elif v[0] == "b" and v[1:].isdigit():
            c = next(c for c in s["candidates"] if c["n"] == int(v[1:]))
            rec["lat"], rec["lon"], rec["moved_m"] = inside_point(c["ring"], s["lat"], s["lon"])
        elif v.startswith("pl "):
            srt = sorted(places[s["site_id"]], key=lambda r: (r[3] - s["lat"]) ** 2 + ((r[2] - s["lon"]) * math.cos(math.radians(s["lat"]))) ** 2)
            r = srt["abcdefghij".index(v[3])]
            rec.update(lat=round(r[3], 7), lon=round(r[2], 7), matched_name=r[0], matched_address=r[1])
        elif v == "nofp":
            rec.update(lat=s["lat"], lon=s["lon"], no_footprint=True)
        elif v == "?":
            m = (second.get(s["site_id"]) or {}).get("match")
            if m:
                rec.update(lat=round(m["lat"], 7), lon=round(m["lon"], 7), basis="second_pass_" + m["method"].lower(),
                           matched_name=m.get("matched_name"), matched_address=m.get("matched_address"), needs_recheck=True)
            else:
                rec["unresolved"] = True
        else:
            raise SystemExit(f"#{i}: bad verdict {v!r}")
        ov[s["site_id"]] = rec
    (HERE / CFG["ov"]).write_text(json.dumps(ov, indent=1), encoding="utf-8")
    raw = json.loads((HERE / CFG["raw"]).read_text(encoding="utf-8"))
    n = 0
    for r in raw:
        o = ov.get(r["site_id"])
        if o and "lat" in o:
            r["lat"], r["lon"] = float(o["lat"]), float(o["lon"])
            if o.get("no_footprint"):
                r["no_footprint"] = True
            n += 1
    (HERE / CFG["out"]).write_text(json.dumps(raw, indent=1), encoding="utf-8")
    import collections
    print("reviewed", len(ov), "applied", n, dict(collections.Counter(
        "unresolved" if o.get("unresolved") else "no_footprint" if o.get("no_footprint") else o["basis"] for o in ov.values())))


if __name__ == "__main__":
    main()
