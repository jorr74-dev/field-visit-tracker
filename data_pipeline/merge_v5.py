"""Merge the reviewed v4 build with the outlines built for the v5 additions -> output_v5/sites.json.

- The 540 v4 sites are copied from `output_reviewed_v4/sites.json` byte-for-byte in geometry; only the
  `tier` label is refreshed from `input/sites_raw_v5.json` (live ledger).
- The new sites come from `output_v5_new_reviewed/sites.json` (build_sites.py on sites_raw_v5_new_reviewed.json,
  with --reviewed-pins input/manual_overrides_v5.json).
- Self-check: ids unique, every raw v5 row present, v4 geometry unchanged, no financial words.
Writes `output_v5/qa_report.json` with the geometry classes of the NEW rows (pin inside outline,
outline within 25 m, none) and the geocode source of each, so the review knows where to look first.
"""
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).parent
NEW_DIR = "output_v5_new_reviewed"  # build of the new rows after resolve_points + imagery review
GEOM = ("lat", "lon", "footprint", "footprint_quality", "footprint_source", "lot_radius_m", "inside_radius_m",
        "entrance", "wifi", "active")


def inside(pt, ring):
    y, x = pt
    hit = False
    for i in range(len(ring)):
        y1, x1 = ring[i]
        y2, x2 = ring[(i + 1) % len(ring)]
        if (y1 > y) != (y2 > y) and x < (x2 - x1) * (y - y1) / (y2 - y1) + x1:
            hit = not hit
    return hit


def main():
    raw = {s["site_id"]: s for s in json.loads((HERE / "input" / "sites_raw_v5.json").read_text(encoding="utf-8"))}
    v4 = json.loads((HERE / "output_reviewed_v4" / "sites.json").read_text(encoding="utf-8"))
    new = json.loads((HERE / NEW_DIR / "sites.json").read_text(encoding="utf-8"))
    out, tier_changes = [], []
    for s in v4:
        if s["site_id"] not in raw:
            raise SystemExit(f"v4 site missing from raw v5: {s['site_id']}")
        t = dict(s)
        if t.get("tier") != raw[s["site_id"]].get("tier"):
            tier_changes.append({"site_id": s["site_id"], "from": t.get("tier"), "to": raw[s["site_id"]].get("tier")})
            t["tier"] = raw[s["site_id"]].get("tier")
        assert all(t.get(k) == s.get(k) for k in GEOM)
        out.append(t)
    v4_ids = {s["site_id"] for s in v4}
    classes = {"pin_inside_outline": [], "outline_within_25m": [], "no_outline": []}
    for s in new:
        assert s["site_id"] not in v4_ids, s["site_id"]
        out.append(s)
        fp = s.get("footprint")
        cls = "no_outline" if not fp else ("pin_inside_outline" if inside((s["lat"], s["lon"]), fp)
                                           else "outline_within_25m")
        classes[cls].append({"site_id": s["site_id"], "name": s["name"], "rep_id": s["rep_id"],
                             "geocode_status": raw[s["site_id"]].get("geocode_status"),
                             "footprint_source": s.get("footprint_source"),
                             "footprint_quality": s.get("footprint_quality")})
    # Territory for rows the books left unassigned (input/territory_assign_v5.json): rep_id only.
    assign = json.loads((HERE / "input" / "territory_assign_v5.json").read_text(encoding="utf-8"))["assign"]
    by_id = {s["site_id"]: s for s in out}
    for sid, a in assign.items():
        assert by_id[sid]["rep_id"] == "unassigned", (sid, by_id[sid]["rep_id"])
        by_id[sid]["rep_id"] = a["rep_id"]
    moved = 0
    for mv in json.loads((HERE / "input" / "territory_assign_v5.json").read_text(encoding="utf-8")).get("rep_moves", []):
        for s in out:
            if s["rep_id"] == mv["from"]:
                s["rep_id"] = mv["to"]
                moved += 1
    # Rows left out on purpose (input/exclude_v5.json): closed stores, house/brand accounts.
    excl = json.loads((HERE / "input" / "exclude_v5.json").read_text(encoding="utf-8"))["exclude"]
    assert set(excl) <= {s["site_id"] for s in out}, "excluded id not in the list"
    out = [s for s in out if s["site_id"] not in excl]
    for k in classes:
        classes[k] = [r for r in classes[k] if r["site_id"] not in excl]
    out.sort(key=lambda s: s["site_id"])
    ids = [s["site_id"] for s in out]
    assert len(ids) == len(set(ids)), "duplicate site_id"
    missing = sorted(set(raw) - set(ids) - set(excl))
    assert not re.search(r"cents|sales_|pace|\$|invoice|booked", json.dumps(out)), "financial field leaked"
    d = HERE / "output_v5"
    d.mkdir(exist_ok=True)
    (d / "sites.json").write_text(json.dumps(out, indent=1), encoding="utf-8")
    by_rep = {}
    for s in out:
        by_rep[s["rep_id"]] = by_rep.get(s["rep_id"], 0) + 1
    qa = {"total": len(out), "from_v4": len(v4) - sum(1 for s in v4 if s["site_id"] in excl),
          "new": len(new) - sum(1 for s in new if s["site_id"] in excl), "raw_rows_without_a_built_site": missing,
          "by_rep": by_rep, "territory_assigned": len(assign), "rep_moved": moved, "excluded": sorted(excl), "v4_tier_label_changes": tier_changes,
          "new_classes": {k: len(v) for k, v in classes.items()}, "new_rows": classes}
    (d / "qa_report.json").write_text(json.dumps(qa, indent=1), encoding="utf-8")
    print(json.dumps({k: qa[k] for k in ("total", "from_v4", "new", "by_rep", "new_classes")}, indent=1))
    print("v4 tier label changes", len(tier_changes), "| raw rows without a built site", len(missing))
    return 2 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
