"""Build the rep-safe raw site list from Management Command Center snapshots.

Read-only against management_command_center/data. Output carries NO financial fields:
only identity, address, tier label and geocode. Run by Orion (orchestrator), not by workers.
"""
import json
import re
import sys
from pathlib import Path

SRC = Path("C:/Users/jimmy/management_command_center/data")
OUT = Path(__file__).parent / "input" / "sites_raw.json"

# Rep-specific books win over regional/national files on duplicates.
ORDER = ["jimmy", "john", "sam", "nick", "southeast", "south-central", "northeast", "house", "unassigned"]
SKIP_FILES = {"international"}  # no field visits
TIER_MAP = {"A": "A", "B": "B", "C": "C", "NO SALES": "O"}
ALLOWED_KEYS = {"site_id", "name", "address", "city", "state", "zip", "tier", "rep_id", "lat", "lon", "geocode_status"}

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


def excluded(a):
    name, addr, city, state = (str(a.get(k) or "") for k in ("name", "address", "city", "state"))
    for rule in EXCLUSIONS:
        if rule.get("state") and rule["state"].upper() != state.upper():
            continue
        if all(re.search(rule[k], v, re.I) for k, v in (("name", name), ("address", addr), ("city", city))
               if rule.get(k)):
            return rule.get("reason", "excluded")
    return None


def norm(s):
    return re.sub(r"[^a-z0-9]", "", str(s or "").lower())


def main():
    sites, seen, report = [], {}, {"kept": 0, "by_file": {}, "dropped": []}
    for rep in ORDER:
        f = SRC / f"{rep}.json"
        if not f.exists() or rep in SKIP_FILES:
            continue
        kept = 0
        for a in json.loads(f.read_text(encoding="utf-8")).get("accounts", []):
            tier = TIER_MAP.get(str(a.get("tier")))
            why = None
            if tier is None:
                why = f"tier {a.get('tier')}"
            elif a.get("latitude") is None or a.get("longitude") is None:
                why = "no geocode"
            else:
                why = excluded(a)
            key = (norm(a.get("name")), norm(a.get("zip"))[:5], norm(a.get("address"))[:12])
            if not why and key in seen:
                why = f"duplicate of {seen[key]}"
            if why:
                report["dropped"].append({"file": rep, "id": a.get("id"), "name": a.get("name"), "why": why})
                continue
            seen[key] = a["id"]
            sites.append({
                "site_id": a["id"], "name": a.get("name"), "address": a.get("address"),
                "city": a.get("city"), "state": a.get("state"), "zip": a.get("zip"),
                "tier": tier, "rep_id": rep, "lat": float(a["latitude"]), "lon": float(a["longitude"]),
                "geocode_status": a.get("geocode_status"),
            })
            kept += 1
        report["by_file"][rep] = kept
    for s in sites:
        assert set(s) <= ALLOWED_KEYS, s
    blob = json.dumps(sites)
    assert not re.search(r"cents|sales_|pace|\$", blob), "financial field leaked"
    report["kept"] = len(sites)
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(sites, indent=1), encoding="utf-8")
    (OUT.parent / "sites_raw_report.json").write_text(json.dumps(report, indent=1), encoding="utf-8")
    drops = {}
    for d in report["dropped"]:
        k = d["why"].split(" of ")[0]
        drops[k] = drops.get(k, 0) + 1
    print("kept", len(sites), report["by_file"], "dropped", drops)


if __name__ == "__main__":
    sys.exit(main())
