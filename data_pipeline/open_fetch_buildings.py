"""Fetch Overture building outlines around each pin in review/open_v3_pins.json.

Overture buildings merge OSM, Microsoft, Google Open Buildings and Esri, so they cover stores the
MS-only fallback missed. Read-only; resumable; cache in review/open_v3_buildings.json
({i: [{id, src, wkt}]}).

    <venv with duckdb>/python open_fetch_buildings.py [--budget-s 520]
"""
import argparse
import json
import math
import time
from pathlib import Path

import duckdb

HERE = Path(__file__).parent
REV = HERE / "review"
RELEASE = "2026-11-18.0"
HALF_M = 130.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--budget-s", type=float, default=520)
    a = ap.parse_args()
    pins = {k: v for k, v in json.loads((REV / "open_v3_pins.json").read_text(encoding="utf-8")).items() if k[0] != "_"}
    outp = REV / "open_v3_buildings.json"
    out = json.loads(outp.read_text(encoding="utf-8")) if outp.exists() else {}
    con = duckdb.connect()
    con.execute("INSTALL httpfs; LOAD httpfs; INSTALL spatial; LOAD spatial; SET s3_region='us-west-2';")
    t0 = time.time()
    for k, p in pins.items():
        if k in out or time.time() - t0 > a.budget_s:
            continue
        dlat = HALF_M / 111320.0
        dlon = dlat / math.cos(math.radians(p["lat"]))
        t1 = time.time()
        try:
            rows = con.execute(
                f"select id, sources[1].dataset, ST_AsText(geometry) "
                f"from read_parquet('s3://overturemaps-us-west-2/release/{RELEASE}/theme=buildings/type=building/*') "
                f"where bbox.xmax >= {p['lon'] - dlon} and bbox.xmin <= {p['lon'] + dlon} "
                f"and bbox.ymax >= {p['lat'] - dlat} and bbox.ymin <= {p['lat'] + dlat}").fetchall()
        except Exception as e:  # network hiccup: leave for the next run
            print("ERR", k, str(e)[:160], flush=True)
            continue
        out[k] = [{"id": r[0], "src": r[1], "wkt": r[2]} for r in rows]
        outp.write_text(json.dumps(out), encoding="utf-8")
        print(k, len(rows), "buildings", round(time.time() - t1, 1), "s", flush=True)
    print(f"done {len(out)}/{len(pins)}")


if __name__ == "__main__":
    main()
