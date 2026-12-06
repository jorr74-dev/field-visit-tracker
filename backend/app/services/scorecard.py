"""Per-site scorecard over a local-date range, using effective (corrected) visits.

Definitions (documented in API.md):
- visit_count            closed visits whose effective status is CONFIRMED, UNVERIFIED or TRACKING_GAP, except
                         auto-closed visits with zero inside time (see auto_closed_no_entry_count)
- confirmed_visit_count  effective status CONFIRMED
- lot_only_count         effective status LOT_ONLY (any duration)
- auto_closed_no_entry_count  visits the stale-OPEN sweep closed with no inside time (tablet died after
                         LOT_ARRIVE); they are review items (flag AUTO_CLOSED_NO_ENTRY), not visits
- held_long_visit_count / held_long_visit_hours  LONG_VISIT visits (> 16 h, not yet confirmed by a manager
                         correction): still counted in visit_count, but their inside time is held here instead of
                         in total_inside_hours / avg_inside_minutes (batch 6)
- total_inside_hours     sum of inside_seconds over closed, non-held visits / 3600 (2 dp)
- avg_inside_minutes     total inside seconds / (visit_count - held_long_visit_count) / 60 (1 dp); null when 0
- last_visit_date        latest local_date among visit_count visits; null if none
- open_visit_count       visits still OPEN (excluded from every figure above)
- manual_visit_count / manual_hours  manager-entered MANUAL visits (not voided), their own columns only: never in
                         visit_count, confirmed_visit_count, total_inside_hours, avg or last_visit_date
No sales fields while the orders source is not connected.
"""
from __future__ import annotations

from typing import Any, Optional

from sqlalchemy import select
from sqlalchemy.orm import Session

from ..models import Site
from ..orders import OrdersSource
from . import visits as visit_svc
from .flags import is_auto_closed_no_entry, is_held_long_visit, load_effective_visits, site_names

COUNTED = (visit_svc.CONFIRMED, visit_svc.UNVERIFIED, visit_svc.TRACKING_GAP)


def is_counted_visit(eff: dict[str, Any]) -> bool:
    return eff["status"] in COUNTED and not is_auto_closed_no_entry(eff)


def _empty(site: Optional[Site], site_id: str) -> dict[str, Any]:
    return {
        "site_id": site_id,
        "name": site.name if site else None,
        "tier": site.tier if site else None,
        "address": site.address if site else None,
        "city": site.city if site else None,
        "rep_id": site.rep_id if site else None,
        "active": bool(site.active) if site else None,
        "visit_count": 0,
        "confirmed_visit_count": 0,
        "lot_only_count": 0,
        "auto_closed_no_entry_count": 0,
        "open_visit_count": 0,
        "manual_visit_count": 0,
        "manual_hours": 0.0,
        "held_long_visit_count": 0,
        "held_long_visit_hours": 0.0,
        "total_inside_hours": 0.0,
        "avg_inside_minutes": None,
        "last_visit_date": None,
        "_inside_s": 0,
        "_manual_s": 0,
        "_held_s": 0,
        "_avg_n": 0,
    }


COUNT_KEYS = ("visit_count", "confirmed_visit_count", "lot_only_count", "auto_closed_no_entry_count",
              "open_visit_count", "manual_visit_count", "held_long_visit_count")


def compute_scorecard(db: Session, d_from: str, d_to: str, rep_id: Optional[str], orders: OrdersSource,
                      include_unvisited: bool = True) -> dict[str, Any]:
    effs = load_effective_visits(db, d_from, d_to, rep_id)
    site_ids = {e["site_id"] for e in effs}
    base_sites: list[Site] = []
    if include_unvisited:
        q = select(Site).where(Site.active.is_(True))
        if rep_id:
            q = q.where(Site.rep_id == rep_id)
        base_sites = list(db.scalars(q).all())
    sites = site_names(db, site_ids)
    for s in base_sites:
        sites[s.site_id] = s

    rows: dict[str, dict[str, Any]] = {}
    for s in base_sites:
        rows[s.site_id] = _empty(s, s.site_id)
    for e in effs:
        r = rows.setdefault(e["site_id"], _empty(sites.get(e["site_id"]), e["site_id"]))
        st = e["status"]
        if st == visit_svc.OPEN:
            r["open_visit_count"] += 1
            continue
        if e.get("source") == visit_svc.SOURCE_MANUAL:
            # Own columns only: never in visit_count / confirmed / inside hours / last_visit_date.
            r["manual_visit_count"] += 1
            r["_manual_s"] += int(e["lot_seconds"] or 0)
            continue
        held = is_held_long_visit(e)
        if held:
            r["held_long_visit_count"] += 1
            r["_held_s"] += int(e["inside_seconds"] or 0)
        else:
            r["_inside_s"] += int(e["inside_seconds"] or 0)
        if st == visit_svc.LOT_ONLY:
            r["lot_only_count"] += 1
        if is_auto_closed_no_entry(e):
            r["auto_closed_no_entry_count"] += 1
        if is_counted_visit(e):
            r["visit_count"] += 1
            if not held:
                r["_avg_n"] += 1
            if r["last_visit_date"] is None or e["local_date"] > r["last_visit_date"]:
                r["last_visit_date"] = e["local_date"]
        if st == visit_svc.CONFIRMED:
            r["confirmed_visit_count"] += 1

    totals: dict[str, Any] = {k: 0 for k in COUNT_KEYS}
    totals.update({"total_inside_hours": 0.0, "manual_hours": 0.0, "held_long_visit_hours": 0.0,
                   "sites_listed": len(rows), "sites_visited": 0})
    total_inside_s = total_manual_s = total_held_s = 0
    out = []
    for r in rows.values():
        ins = r.pop("_inside_s")
        man = r.pop("_manual_s")
        held = r.pop("_held_s")
        avg_n = r.pop("_avg_n")
        r["manual_hours"] = round(man / 3600.0, 2)
        r["held_long_visit_hours"] = round(held / 3600.0, 2)
        total_manual_s += man
        total_held_s += held
        r["total_inside_hours"] = round(ins / 3600.0, 2)
        r["avg_inside_minutes"] = round(ins / avg_n / 60.0, 1) if avg_n else None
        total_inside_s += ins
        for k in COUNT_KEYS:
            totals[k] += r[k]
        if r["visit_count"]:
            totals["sites_visited"] += 1
        out.append(r)
    totals["total_inside_hours"] = round(total_inside_s / 3600.0, 2)
    totals["manual_hours"] = round(total_manual_s / 3600.0, 2)
    totals["held_long_visit_hours"] = round(total_held_s / 3600.0, 2)
    out.sort(key=lambda r: (-r["visit_count"], r["name"] or "", r["site_id"]))
    status = orders.status()
    return {
        "date_from": d_from,
        "date_to": d_to,
        "rep_id": rep_id,
        "orders_connected": bool(orders.connected),
        "orders_status": status["message"],
        "totals": totals,
        "sites": out,
    }
