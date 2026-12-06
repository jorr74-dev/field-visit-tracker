"""Build the full US rep-safe raw site list (v5): every domestic store, lapsed included.

Universe = national live ledger (`national_sales_database/analysis/live_accounts.csv`, International
excluded) UNION the Management Command Center current generation (domestic books, every tier,
plus `historical_accounts`) UNION the reviewed v4 list (so no reviewed row is lost).

Read-only against both sources. Output carries NO financial fields: identity, address, tier label
(A/B/C from the live ledger, O for MCC NO SALES, null for lapsed), owning book and geocode.
Coordinates only come from an existing reviewed row or an MCC geocode; a ledger store with neither
is written to `needs_geocode` in the report, never given an invented point.
"""
import csv
import hashlib
import json
import math
import re
import sys
from pathlib import Path

HERE = Path(__file__).parent
LIVE = Path("C:/Users/jimmy/national_sales_database/analysis/live_accounts.csv")
MCC = Path("C:/Users/jimmy/management_command_center/data")
V4 = HERE / "input" / "sites_raw_reviewed_v4.json"
OUT = HERE / "input" / "sites_raw_v5.json"
NEW = HERE / "input" / "sites_raw_v5_new.json"  # rows not in v4: the only ones that need outlines built
REPORT = HERE / "input" / "sites_raw_v5_report.json"
GEOCODED = HERE / "input" / "v5_geocodes.json"  # optional: {site_id: {lat, lon, source, matched_address}}

BOOKS = ["jimmy", "sam", "nick", "southeast", "south-central", "northeast", "house", "unassigned"]
TERRITORY_TO_REP = {
    "Jimmy": "jimmy", "Sam": "sam", "Nick Florida": "nick", "Northeast": "northeast",
    "Southeast": "southeast", "South-Central": "south-central", "House commercial": "house",
    "Other/Unassigned": "unassigned", "": "unassigned",
}
ALLOWED_KEYS = {"site_id", "name", "address", "city", "state", "zip", "tier", "rep_id", "lat", "lon",
                "geocode_status"}
US_STATES = set("AL AK AZ AR CA CO CT DE FL GA HI ID IL IN IA KS KY LA ME MD MA MI MN MS MO MT NE NV NH NJ NM "
                "NY NC ND OH OK OR PA RI SC SD TN TX UT VT VA WA WV WI WY DC".split())

# Business exclusion rules (people, do-not-call accounts) are operator data, not source.
# They load from input/exclusions.local.json, which is never committed:
#   [{"reason": "...", "name": "<regex>", "address": "<regex>", "city": "<regex>", "state": "AZ"}, ...]
# A rule matches when every field it names matches. No file means no exclusions.
def _load_exclusions():
    path = Path(__file__).parent / "input" / "exclusions.local.json"
    if not path.exists():
        return []
    return json.loads(path.read_text(encoding="utf-8"))


EXCLUSIONS = _load_exclusions()


def excluded(name, addr, city, state):
    name, addr, city, state = (str(v or "") for v in (name, addr, city, state))
    for rule in EXCLUSIONS:
        if rule.get("state") and rule["state"].upper() != state.upper():
            continue
        if all(re.search(rule[k], v, re.I) for k, v in (("name", name), ("address", addr), ("city", city))
               if rule.get(k)):
            return rule.get("reason", "excluded")
    return None


def norm(s):
    return re.sub(r"[^a-z0-9]", "", str(s or "").lower())


def zip5(z):
    m = re.search(r"\d{5}", str(z or ""))
    return m.group(0) if m else ""


def house(addr):
    """Leading house number of the street line; tolerates 'SUITE 1A  1 B' style prefixes badly on purpose."""
    m = re.match(r"\s*(\d+)", str(addr or ""))
    return m.group(1) if m else ""


def street_word(addr):
    """First alphabetic street word after the house number (direction letters skipped)."""
    s = re.sub(r"^\s*\d+[\s-]*", "", str(addr or "").upper())
    for w in re.findall(r"[A-Z0-9]+", s):
        if w in {"N", "S", "E", "W", "NE", "NW", "SE", "SW", "NORTH", "SOUTH", "EAST", "WEST"}:
            continue
        return w[:4]
    return ""


def addr_key(addr, z):
    h, z5 = house(addr), zip5(z)
    return (h, z5) if h and z5 else None


def load_mcc():
    """Current-generation domestic MCC rows with a geocode, first book in BOOKS order wins."""
    gen = MCC / "generations" / (MCC / "CURRENT").read_text().strip()
    rows = []
    for book in BOOKS:
        f = gen / f"{book}.json"
        if not f.exists():
            continue
        d = json.loads(f.read_text(encoding="utf-8"))
        for field in ("accounts", "historical_accounts"):
            for a in d.get(field, []):
                rows.append((book, field, a))
    return gen.name, rows


def main():
    report = {"sources": {}, "kept": 0, "by_origin": {}, "by_rep": {}, "by_tier": {}, "dropped": [],
              "needs_geocode": [], "notes": []}
    v4 = json.loads(V4.read_text(encoding="utf-8"))
    gen_name, mcc = load_mcc()
    live = list(csv.DictReader(open(LIVE, encoding="utf-8-sig")))
    geocoded = json.loads(GEOCODED.read_text(encoding="utf-8")) if GEOCODED.exists() else {}
    report["sources"] = {"v4_rows": len(v4), "mcc_generation": gen_name, "mcc_rows": len(mcc),
                         "live_rows": len(live), "v5_geocodes": len(geocoded),
                         "live_sha256": hashlib.sha256(LIVE.read_bytes()).hexdigest()}

    sites, by_id, by_addr, by_name = [], {}, {}, {}

    def index(site):
        by_id[site["site_id"]] = site
        k = addr_key(site["address"], site["zip"])
        if k:
            by_addr.setdefault(k, []).append(site)
        by_name.setdefault((norm(site["name"]), zip5(site["zip"])), []).append(site)

    def find(name, addr, z):
        k = addr_key(addr, z)
        if k and k in by_addr:
            cands = by_addr[k]
            sw = street_word(addr)
            same = [c for c in cands if street_word(c["address"]) == sw] or \
                   [c for c in cands if norm(c["name"])[:8] == norm(name)[:8]]
            if same:
                return same[0]
        hit = by_name.get((norm(name), zip5(z)))
        return hit[0] if hit else None

    def coords(sid, lat, lon, status):
        if lat is not None and lon is not None:
            return {"lat": float(lat), "lon": float(lon), "geocode_status": status}
        g = geocoded.get(sid)
        if g:
            return {"lat": float(g["lat"]), "lon": float(g["lon"]), "geocode_status": g.get("source")}
        return {"lat": None, "lon": None, "geocode_status": None}

    def add(site, origin):
        site["_origin"] = origin
        sites.append(site)
        index(site)

    # 1. reviewed v4 rows, untouched (ids, pins and owners as reviewed)
    for s in v4:
        add(dict(s), "v4")  # whole row: reviewed outlines (manual_footprint*, no_footprint) ride along

    # 2. MCC rows not already present
    for book, field, a in mcc:
        name, addr, city, state, z = (a.get(k) for k in ("name", "address", "city", "state", "zip"))
        why = excluded(name, addr, city, state)
        if not why and a["id"] in by_id:
            continue
        if not why and find(name, addr, z):
            continue
        if not why and str(state or "").upper() not in US_STATES:
            why = f"not a US state: {state!r}"
        if why:
            report["dropped"].append({"origin": f"mcc:{book}", "id": a.get("id"), "name": name, "why": why})
            continue
        tier = {"A": "A", "B": "B", "C": "C", "NO SALES": "O"}.get(str(a.get("tier")))
        add({"site_id": a["id"], "name": name, "address": addr, "city": city, "state": state, "zip": z,
             "tier": tier, "rep_id": book, **coords(a["id"], a.get("latitude"), a.get("longitude"),
                                                     a.get("geocode_status"))}, f"mcc:{field}")

    # 3. live ledger: refresh tier labels on matches, add what is still missing
    matched_live = 0
    for r in live:
        terr = r["management_territory"]
        if terr == "International":
            continue
        name, addr, city, state, z = r["display_name"], r["street1"], r["city"], r["state"], r["zip"]
        hit = find(name, addr, z)
        live_tier = r["live_tier"] if r["live_tier"] in ("A", "B", "C") else None
        if hit:
            matched_live += 1
            if live_tier:
                hit["tier"] = live_tier  # the live ledger is the newer label source
            continue
        why = excluded(name, addr, city, state)
        if not why and state.upper() not in US_STATES:
            why = f"not a US state: {state!r}"
        if why:
            report["dropped"].append({"origin": "live", "id": r["store_key"], "name": name, "why": why})
            continue
        rep = TERRITORY_TO_REP.get(terr, "unassigned")
        sid = "live_" + hashlib.sha256(r["store_key"].encode("utf-8")).hexdigest()[:20]
        add({"site_id": sid, "name": name, "address": addr, "city": city, "state": state, "zip": z,
             "tier": live_tier, "rep_id": rep, **coords(sid, None, None, None)}, "live")
    report["live_domestic_rows"] = sum(1 for r in live if r["management_territory"] != "International")
    report["live_matched_to_existing"] = matched_live

    for s in [s for s in sites if s["lat"] is None]:
        report["needs_geocode"].append({k: s.get(k) for k in ("site_id", "name", "address", "city", "state", "zip",
                                                               "rep_id", "tier", "_origin")})
    sites = [s for s in sites if s["lat"] is not None]

    # 4. a NEW row that sits on top of an earlier row with the same house number is the same store under a
    #    mistyped ZIP; keep the earlier (reviewed) row. Pairs that were both in v4 are left as reviewed.
    def near(a, b):
        dy = (a["lat"] - b["lat"]) * 111320
        dx = (a["lon"] - b["lon"]) * 111320 * math.cos(math.radians(a["lat"]))
        return math.hypot(dx, dy)

    kept = []
    for s in sites:
        twin = None
        if s["_origin"] != "v4" and house(s["address"]):
            for k in kept:
                if abs(k["lat"] - s["lat"]) < 0.0005 and house(k["address"]) == house(s["address"])                         and near(k, s) <= 40 and (street_word(k["address"]) == street_word(s["address"])
                                                  or norm(k["name"])[:7] == norm(s["name"])[:7]):
                    twin = k
                    break
        if twin:
            report["dropped"].append({"origin": s["_origin"], "id": s["site_id"], "name": s["name"],
                                      "why": f"same store as {twin['site_id']} ({twin['name']}), ZIP differs"})
            if s.get("tier") in ("A", "B", "C"):
                twin["tier"] = s["tier"]
            continue
        kept.append(s)
    sites = kept
    ids = [s["site_id"] for s in sites]
    assert len(ids) == len(set(ids)), "duplicate site_id"
    for s in sites:
        o = s.pop("_origin")
        report["by_origin"][o] = report["by_origin"].get(o, 0) + 1
        report["by_rep"][s["rep_id"]] = report["by_rep"].get(s["rep_id"], 0) + 1
        report["by_tier"][str(s["tier"])] = report["by_tier"].get(str(s["tier"]), 0) + 1
        assert set(s) <= ALLOWED_KEYS | {"manual_footprint", "manual_footprint_source", "no_footprint"}, s
    blob = json.dumps(sites)
    assert not re.search(r"cents|sales_|pace|\$|invoice|booked", blob), "financial field leaked"
    report["kept"] = len(sites)
    OUT.write_text(json.dumps(sites, indent=1), encoding="utf-8")
    v4_ids = {s["site_id"] for s in v4}
    NEW.write_text(json.dumps([s for s in sites if s["site_id"] not in v4_ids], indent=1), encoding="utf-8")
    REPORT.write_text(json.dumps(report, indent=1), encoding="utf-8")
    print(json.dumps({k: report[k] for k in ("sources", "kept", "by_origin", "by_rep", "by_tier",
                                              "live_domestic_rows", "live_matched_to_existing")}, indent=1))
    print("dropped", len(report["dropped"]), "needs_geocode", len(report["needs_geocode"]))


if __name__ == "__main__":
    sys.exit(main())
