"""Apply the Nov 23 pass (review/open_v3_pins.json + review/open_v3_verdicts.json) to the reviewed inputs.

Verdicts ({i: {...}}):
  {"v": "ovt", "n": N}            Overture building N on the sheet is the store's building
  {"v": "trace", "px": [[x,y]..], "key": "slug"}   outline traced over imagery in sheet pixels
  {"v": "nofp"}                   pin confirmed, no usable outline -> radius fallback at the pin
  {"v": "keep"}                   v3 row already right; left byte-identical, audit trail only
plus optional "confidence" (high|medium|low) and "note".

Outputs (v3 files are left as they are):
  input/manual_overrides_v4.json   audit trail = v3 trail with these rows replaced
  input/sites_raw_reviewed_v4.json feed to build_sites.py
"""
import json
from pathlib import Path


HERE = Path(__file__).parent
REV = HERE / "review"


def px_to_latlon(m, x, y):
    wx, wy = x / m["k"] + m["left"] + m["ox"], y / m["k"] + m["top"] + m["oy"]
    n = 256 * 2 ** m["z"]
    import math
    lon = wx / n * 360 - 180
    lat = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * wy / n))))
    return [round(lat, 7), round(lon, 7)]


def main():
    pins = {k: v for k, v in json.loads((REV / "open_v3_pins.json").read_text(encoding="utf-8")).items() if k[0] != "_"}
    verd = json.loads((REV / "open_v3_verdicts.json").read_text(encoding="utf-8"))
    cands = json.loads((REV / "open_v3_candidates.json").read_text(encoding="utf-8"))
    meta = json.loads((REV / "open_v3_sheetmeta.json").read_text(encoding="utf-8"))
    rows = {str(r["i"]): r for r in json.loads((REV / "open_v3.json").read_text(encoding="utf-8"))}
    ov = json.loads((HERE / "input" / "manual_overrides.json").read_text(encoding="utf-8"))
    raw = json.loads((HERE / "input" / "sites_raw_reviewed.json").read_text(encoding="utf-8"))
    by_raw = {r["site_id"]: r for r in raw}
    missing = sorted(set(pins) - set(verd), key=int)
    if missing:
        raise SystemExit(f"no verdict for: {missing}")
    work = [(k, rows[k]["sid"], None) for k in pins]
    # Sister rows: the same store carried in a second rep's book gets the same pin and verdict.
    work += [(k, sid, 1000 + int(k)) for k in pins for sid in pins[k].get("also_site_ids", [])]
    for k, sid, new_i in work:
        p, v = pins[k], verd[k]
        r0 = by_raw[sid]
        old = ov.get(sid) or {"i": new_i, "name": r0["name"], "rep_id": r0["rep_id"], "tier": r0["tier"]}
        if v["v"] == "keep":
            # v3 already holds the right building (same outline as the Overture one); leave the row
            # byte-identical so a sister row in another book keeps sharing it. Audit trail only.
            ov[sid] = {**old, "pass": "2026-11-23", "confirmed": True, "confidence": v.get("confidence", "high"),
                       "note": "; ".join(x for x in (v.get("note"), p.get("note")) if x),
                       "confirmed_basis": p["basis"], "matched_name": p.get("matched_name"),
                       "matched_address": p.get("matched_address"), "verdict": "keep",
                       "previous": {x: old.get(x) for x in ("verdict", "note", "basis") if old.get(x) is not None}}
            ov[sid].pop("needs_recheck", None)
            continue
        rec = {"i": old["i"], "name": old["name"], "rep_id": old["rep_id"], "tier": old["tier"],
               "verdict": v["v"] + (f" {v['n']}" if v["v"] == "ovt" else ""),
               "note": "; ".join(x for x in (v.get("note"), p.get("note")) if x),
               "confidence": v.get("confidence", "high"), "basis": p["basis"],
               "lat": p["lat"], "lon": p["lon"], "pass": "2026-11-23",
               "previous": {x: old.get(x) for x in ("verdict", "note", "basis", "lat", "lon") if old.get(x) is not None}}
        for x in ("matched_name", "matched_address", "act_differs", "call_first", "closed_flag"):
            if p.get(x):
                rec[x] = p[x]
        r = r0
        r["lat"], r["lon"] = p["lat"], p["lon"]
        r.pop("no_footprint", None)
        if v["v"] == "ovt":
            c = next(c for c in cands[k] if c["n"] == v["n"])
            r["manual_footprint"], r["manual_footprint_source"] = c["ring"], f"overture:{c['id']}"
            rec["outline_source"] = r["manual_footprint_source"]
        elif v["v"] == "trace":
            ring = [px_to_latlon(meta[v.get("sheet_key", k)], x, y) for x, y in v["px"]]
            r["manual_footprint"], r["manual_footprint_source"] = ring, f"traced:esri/{v['key']}"
            rec["outline_source"] = r["manual_footprint_source"]
        elif v["v"] == "nofp":
            r["no_footprint"] = True
            rec["no_footprint"] = True
        else:
            raise SystemExit(f"#{k}: bad verdict {v!r}")
        ov[sid] = rec
    (HERE / "input" / "manual_overrides_v4.json").write_text(json.dumps(ov, indent=1), encoding="utf-8")
    (HERE / "input" / "sites_raw_reviewed_v4.json").write_text(json.dumps(raw, indent=1), encoding="utf-8")
    import collections
    print("applied", len(work), dict(collections.Counter(verd[k]["v"] for k, _, _ in work)))


if __name__ == "__main__":
    main()
