"""Geocode the v5 rows that have no coordinates (US Census geocoder first, OSM Nominatim second).

Reads `input/sites_raw_v5_report.json` -> needs_geocode, writes `input/v5_geocodes.json` keyed by site_id.
A result is accepted only when the returned address carries the same house number and the same ZIP
(or, for Nominatim, the same house number and state). Anything else is recorded under `rejected`
in `input/v5_geocode_log.json` and stays without a point. Reruns skip rows already resolved.
"""
import json
import re
import time
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).parent
REPORT = HERE / "input" / "sites_raw_v5_report.json"
OUT = HERE / "input" / "v5_geocodes.json"
LOG = HERE / "input" / "v5_geocode_log.json"
UA = "field-visit-tracker/0.1 (internal; contact jimmy; geocode)"


def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


def clean_street(addr):
    s = str(addr or "").split("|")[0]
    s = re.sub(r"\b(STE|SUITE|UNIT|BLDG|#)\s*[\w-]*.*$", "", s, flags=re.I)
    return re.sub(r"[.,]", " ", s).strip()


def house(addr):
    m = re.match(r"\s*(\d+)", str(addr or ""))
    return m.group(1) if m else ""


def zip5(z):
    m = re.search(r"\d{5}", str(z or ""))
    return m.group(0) if m else ""


def norm(v):
    return re.sub(r"[^a-z0-9]", "", str(v or "").lower())


def census(row):
    one = f"{clean_street(row['address'])}, {row['city']}, {row['state']} {zip5(row['zip'])}"
    url = ("https://geocoding.geo.census.gov/geocoder/locations/onelineaddress?benchmark=Public_AR_Current"
           "&format=json&address=" + urllib.parse.quote(one))
    for m in get(url).get("result", {}).get("addressMatches", []):
        comp = m.get("addressComponents", {})
        matched = m.get("matchedAddress", "")
        if house(matched) == house(row["address"]) and comp.get("zip") == zip5(row["zip"]):
            c = m["coordinates"]
            return {"lat": c["y"], "lon": c["x"], "source": "CENSUS ADDRESS RANGE", "matched_address": matched}, matched
        if house(matched) == house(row["address"]) and comp.get("state") == str(row["state"]).upper()                 and norm(comp.get("city")) == norm(row["city"]):
            # same house number, street match, city and state; only the ZIP in our books differs
            c = m["coordinates"]
            return {"lat": c["y"], "lon": c["x"], "source": "CENSUS ADDRESS RANGE (ZIP differs from books)",
                    "matched_address": matched}, matched
        return None, f"census mismatch: {matched}"
    return None, "census no match"


def nominatim(row):
    q = {"street": clean_street(row["address"]), "city": row["city"], "state": row["state"],
         "postalcode": zip5(row["zip"]), "country": "USA", "format": "jsonv2", "addressdetails": 1, "limit": 1}
    res = get("https://nominatim.openstreetmap.org/search?" + urllib.parse.urlencode(q))
    time.sleep(1.2)
    if not res:
        return None, "nominatim no match"
    r = res[0]
    ad = r.get("address", {})
    if ad.get("house_number") and house(ad["house_number"]) == house(row["address"]) \
            and ad.get("postcode", "")[:5] == zip5(row["zip"]):
        return {"lat": float(r["lat"]), "lon": float(r["lon"]), "source": "OSM NOMINATIM ADDRESS",
                "matched_address": r.get("display_name", "")}, r.get("display_name", "")
    if ad.get("house_number") and house(ad["house_number"]) == house(row["address"])             and norm(row["city"]) in norm(r.get("display_name", "")) and ad.get("ISO3166-2-lvl4", "")[-2:] == str(row["state"]).upper():
        return {"lat": float(r["lat"]), "lon": float(r["lon"]), "source": "OSM NOMINATIM ADDRESS (ZIP differs from books)",
                "matched_address": r.get("display_name", "")}, r.get("display_name", "")
    return None, f"nominatim not address-level: {r.get('display_name', '')[:120]} ({r.get('addresstype')})"


def main():
    rows = json.loads(REPORT.read_text(encoding="utf-8"))["needs_geocode"]
    out = json.loads(OUT.read_text(encoding="utf-8")) if OUT.exists() else {}
    log = {"resolved": {}, "rejected": {}}
    for row in rows:
        sid = row["site_id"]
        if sid in out:
            continue
        if not house(row["address"]) or not zip5(row["zip"]):
            log["rejected"][sid] = {"name": row["name"], "why": ["no house number or ZIP in the source address"]}
            continue
        why = []
        for fn in (census, nominatim):
            try:
                g, note = fn(row)
            except Exception as e:  # network or parse failure: leave the row unresolved
                g, note = None, f"{fn.__name__} error: {e}"
            if g:
                out[sid] = g
                log["resolved"][sid] = {"name": row["name"], "source": g["source"], "matched": note}
                break
            why.append(note)
        else:
            log["rejected"][sid] = {"name": row["name"], "address": row["address"], "city": row["city"],
                                    "state": row["state"], "zip": row["zip"], "why": why}
    OUT.write_text(json.dumps(out, indent=1), encoding="utf-8")
    LOG.write_text(json.dumps(log, indent=1), encoding="utf-8")
    print("resolved total", len(out), "rejected this run", len(log["rejected"]))
    for sid, r in log["rejected"].items():
        print(" -", r["name"], "|", r.get("address"), r.get("city"), r.get("state"), "|", "; ".join(r["why"])[:200])


if __name__ == "__main__":
    main()
