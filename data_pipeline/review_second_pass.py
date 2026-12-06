"""Second-pass lookup for sites the satellite review could not place ('?' verdicts).

For each, geocode the street address with the US Census geocoder and Nominatim, then retry the
Overture name/address match around each geocoded point (the first pass only searched ~1.1 km
around the original pin, which is useless when that pin is in the wrong place).
Writes review/second_pass.json. Nothing is applied here.

    <venv with duckdb+rapidfuzz>/python review_second_pass.py
"""
import json
import math
import os
import re
import time
import urllib.parse
import urllib.request
from pathlib import Path

import duckdb

import resolve_points as rp

HERE = Path(__file__).parent
# Default = the first (v4) pass. EC_REVIEW_SET=v5 = the rows added for the all-US list (as review_apply.py).
REV = HERE / {"v4": "review", "v5": "review_v5"}[os.environ.get("EC_REVIEW_SET", "v4")]
UA = {"User-Agent": "field-visit-tracker/0.1 (internal; contact jimmy)"}


def get(url):
    req = urllib.request.Request(url, headers=UA)
    return json.loads(urllib.request.urlopen(req, timeout=40).read().decode("utf-8"))


def street_line(s):
    parts = [p.strip() for p in str(s.get("address") or "").split("|")] + [str(s.get("city") or "")]
    for p in parts:
        if re.match(r"^\d+[A-Z-]*\s+\S+", p.strip(), re.I):
            return re.split(r"\b(?:SUITE|STE|UNIT|BLDG|SPACE|SPC|REAR)\b|#", p.strip(), flags=re.I)[0].strip(" ,.")
    return None


def city_of(s):
    c = str(s.get("city") or "")
    c = re.sub(r"^(?:SUITE|STE|UNIT|#)\s*\S+\s+", "", c.strip(), flags=re.I)
    return c if not re.match(r"^\d", c) else re.sub(r"^.*\s(?=[A-Z ]+$)", "", c)


def main():
    cands = json.loads((REV / "candidates.json").read_text(encoding="utf-8"))
    cands.sort(key=lambda s: ("ABCO".index(s["tier"]) if s["tier"] else 4, s["rep_id"], s["name"]))
    want = {int(l.split("|")[0]) for l in (REV / "verdicts.txt").read_text(encoding="utf-8").splitlines()
            if l[:1].isdigit() and l.split("|")[1] == "?"}
    out_p = REV / "second_pass.json"
    out = json.loads(out_p.read_text(encoding="utf-8")) if out_p.exists() else {}
    con = duckdb.connect()
    con.execute("INSTALL httpfs; LOAD httpfs; SET s3_region='us-west-2';")
    for i, s in enumerate(cands, 1):
        if i not in want or s["site_id"] in out:
            continue
        line = street_line(s)
        addr = f"{line}, {city_of(s)}, {s['state']} {str(s.get('zip') or '')[:5]}" if line else None
        rec = {"i": i, "name": s["name"], "query": addr, "geocodes": [], "match": None}
        if addr:
            try:
                j = get("https://geocoding.geo.census.gov/geocoder/locations/onelineaddress?benchmark=Public_AR_Current&format=json&address="
                        + urllib.parse.quote(addr))
                for m in j["result"]["addressMatches"][:1]:
                    rec["geocodes"].append({"src": "census", "lat": m["coordinates"]["y"], "lon": m["coordinates"]["x"],
                                            "label": m["matchedAddress"]})
            except Exception as e:
                rec["census_err"] = str(e)[:120]
            try:
                j = get("https://nominatim.openstreetmap.org/search?format=jsonv2&countrycodes=us&limit=1&q=" + urllib.parse.quote(addr))
                for m in j[:1]:
                    rec["geocodes"].append({"src": "nominatim", "lat": float(m["lat"]), "lon": float(m["lon"]),
                                            "label": m.get("display_name", "")[:120], "type": m.get("type")})
                time.sleep(1.1)
            except Exception as e:
                rec["nominatim_err"] = str(e)[:120]
        for g in rec["geocodes"]:
            g["from_pin_m"] = round(rp.dist_m(s["orig_lat"], s["orig_lon"], g["lat"], g["lon"]))
            if rec["match"]:
                continue
            probe = dict(s, lat=g["lat"], lon=g["lon"])
            d = rp.BOX_DEG
            box = (f"bbox.xmin between {g['lon'] - d / math.cos(math.radians(g['lat']))} and {g['lon'] + d / math.cos(math.radians(g['lat']))} "
                   f"and bbox.ymin between {g['lat'] - d} and {g['lat'] + d}")
            try:
                rows = con.execute(f"select names.primary, addresses[1].freeform, bbox.xmin, bbox.ymin, confidence "
                                   f"from read_parquet('{rp.BASE}/theme=places/type=place/*') where {box}").fetchall()
                p = rp.pick_place(probe, rows)
                if p:
                    _, r, ns, why, dd = p
                    rec["match"] = {"method": "PLACE", "lat": r[3], "lon": r[2], "matched_name": r[0], "matched_address": r[1],
                                    "name_score": round(ns), "why": why, "via": g["src"]}
                else:
                    rows = con.execute(f"select number, street, bbox.xmin, bbox.ymin "
                                       f"from read_parquet('{rp.BASE}/theme=addresses/type=address/*') where {box}").fetchall()
                    q = rp.pick_address(probe, rows)
                    if q:
                        dd, r = q
                        rec["match"] = {"method": "ADDRESS", "lat": r[3], "lon": r[2], "matched_address": f"{r[0]} {r[1]}", "via": g["src"]}
            except Exception as e:
                rec["overture_err"] = str(e)[:120]
        out[s["site_id"]] = rec
        out_p.write_text(json.dumps(out, indent=1), encoding="utf-8")
        print(i, s["name"], "|", addr, "|", [(g["src"], g["from_pin_m"]) for g in rec["geocodes"]], "|",
              rec["match"] and (rec["match"]["method"], rec["match"].get("matched_name"), rec["match"]["matched_address"]), flush=True)


if __name__ == "__main__":
    main()
