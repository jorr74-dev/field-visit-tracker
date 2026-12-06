"""Refill the Overpass cache for pins the review moved.

Why: the OSM cache is keyed by the exact pin (5 dp). review_apply.py moves reviewed pins a few
metres (or hundreds), so an --offline rebuild misses the cache for them and silently falls back
to the coarser Microsoft building (e.g. THE HUMIDOR Granada Hills: OSM UNIT 590 m2 became an
MS BUILDING of 1124 m2). This fetches only sites that HAD an OSM response at the old pin and
have none at the new pin, so the offline rebuild sees the same source it saw before the review.

    backend/.venv python review_refetch_moved.py [--dry-run]
"""
import json
import sys
from pathlib import Path

import footprints as fp

HERE = Path(__file__).parent


def main():
    dry = "--dry-run" in sys.argv
    old = {str(r["site_id"]): r for r in json.loads((HERE / "input" / "sites_raw_resolved.json").read_text(encoding="utf-8"))}
    new = json.loads((HERE / "input" / "sites_raw_reviewed.json").read_text(encoding="utf-8"))
    cache = fp.OverpassCache(HERE / "cache")
    r_m = fp.QUERY_RADIUS_M
    todo = []
    for r in new:
        o = old.get(str(r["site_id"]))
        if o is None or r.get("no_footprint"):
            continue
        if cache.get(float(o["lat"]), float(o["lon"]), r_m) is None:
            continue  # never had OSM data; out of scope here
        if cache.get(float(r["lat"]), float(r["lon"]), r_m) is None:
            todo.append(r)
    print(f"moved pins that lost their cached OSM response: {len(todo)}")
    for r in todo:
        print("  ", r.get("rep_id"), r.get("name"))
    if dry or not todo:
        return 0
    client = fp.OverpassClient()
    batches = fp.batch_sites(todo)
    failed = 0
    for i, batch in enumerate(batches, 1):
        pts = [(float(r["lat"]), float(r["lon"])) for r in batch]
        query = fp.build_query(pts, r_m)
        try:
            raw_text, data = client.fetch(query)
        except (fp.FetchError, OSError, ValueError) as exc:
            failed += len(batch)
            print(f"[{i}/{len(batches)}] FAILED {len(batch)} site(s): {exc}")
            continue
        cache.put(pts, r_m, query, raw_text)
        print(f"[{i}/{len(batches)}] ok {len(batch)} site(s), {len(data.get('elements', []))} elements")
    print(f"failed sites: {failed}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
