"""Download the Microsoft building tiles an offline build reported as missing.

Reads <out-dir>/qa_report.json ms_errors (reason ms_offline_cache_miss) and runs the MS
fallback online for just those sites, which fills cache_ms. OSM is not touched.

    python prefetch_ms_tiles.py --input input/sites_raw_resolved.json --out-dir output_resolved
"""
import argparse
import json
import sys
from pathlib import Path

import ms_footprints as ms

HERE = Path(__file__).parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--input", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--ms-cache-dir", default=str(HERE / "cache_ms"))
    a = ap.parse_args()
    qa = json.loads((Path(a.out_dir) / "qa_report.json").read_text(encoding="utf-8"))
    want = {e["site_id"] for e in qa.get("ms_errors", []) if e["reason"] == "ms_offline_cache_miss"}
    rows = [r for r in json.loads(Path(a.input).read_text(encoding="utf-8")) if r["site_id"] in want]
    _, errors, stats = ms.run_fallback(rows, ms.MsCache(a.ms_cache_dir), ms.MsDownloader(), offline=False,
                                       log=lambda m: print(m, flush=True))
    print("prefetch", {k: stats[k] for k in ("sites_tried", "sites_matched", "tiles_fetched", "tiles_failed")},
          "errors", len(errors))
    return 0


if __name__ == "__main__":
    sys.exit(main())
