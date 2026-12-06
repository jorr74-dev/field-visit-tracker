"""Building-footprint library for the Field Visit Tracker data pipeline.

Pieces (all pure / injectable so they can be tested without network):

* Overpass query building and batching of nearby sites.
* ``OverpassClient``: stdlib-only HTTP (urllib) with mirror fallback, User-Agent,
  timeout, >= 1.1 s spacing between requests and backoff on 429/502/503/504.
  Transport, clock and sleep are injectable.
* ``OverpassCache``: raw responses on disk, keyed by rounded coordinates + radius.
* ``parse_buildings``: Overpass ``out geom`` JSON -> ``Building`` rings.
* ``select_footprint``: containing building, else nearest edge within 25 m, in a
  local metric projection around the site; large-building rejection,
  simplification, UNIT/BUILDING classification.
* ``lot_radius_m`` and ``find_shared_buildings``.

Nothing here knows about money; the module only handles geometry and OSM tags.
"""
from __future__ import annotations

import hashlib
import http.client
import json
import math
import os
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Sequence

import shapely
from shapely.geometry import LineString, Point, Polygon
from shapely.ops import polygonize, unary_union

# --------------------------------------------------------------------------- constants

OVERPASS_URLS: tuple[str, ...] = (
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
)
USER_AGENT = "field-visit-tracker/0.1 (internal; contact jimmy)"

QUERY_RADIUS_M = 60
BATCH_LINK_M = 150.0
MAX_BATCH_SITES = 25
OVERPASS_QUERY_TIMEOUT_S = 60

NEAR_EDGE_M = 25.0
MAX_BUILDING_AREA_M2 = 60_000.0
UNIT_MAX_AREA_M2 = 600.0
MAX_VERTICES = 40
SIMPLIFY_TOLERANCE_M = 0.5
COORD_DECIMALS = 7

DEFAULT_LOT_RADIUS_M = 120
INSIDE_RADIUS_M = 25
LOT_RADIUS_MARGIN_M = 60.0
LOT_RADIUS_MIN_M = 80
LOT_RADIUS_MAX_M = 200

# building=* values that are not something a rep walks "inside" of.
EXCLUDED_BUILDING_VALUES = frozenset({"no", "roof", "carport"})
RETRY_STATUSES = frozenset({429, 502, 503, 504})

EARTH_RADIUS_M = 6_371_008.8
REJECTED_LARGE = "rejected_large_building"


# --------------------------------------------------------------------------- geometry helpers

def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * EARTH_RADIUS_M * math.asin(min(1.0, math.sqrt(a)))


class LocalProjection:
    """Equirectangular projection around (lat0, lon0); metres, accurate to mm at < 1 km."""

    def __init__(self, lat0: float, lon0: float):
        self.lat0 = float(lat0)
        self.lon0 = float(lon0)
        self.m_per_deg_lat = math.pi * EARTH_RADIUS_M / 180.0
        self.m_per_deg_lon = self.m_per_deg_lat * math.cos(math.radians(self.lat0))

    def to_xy(self, lat: float, lon: float) -> tuple[float, float]:
        return ((lon - self.lon0) * self.m_per_deg_lon, (lat - self.lat0) * self.m_per_deg_lat)

    def to_latlon(self, x: float, y: float) -> tuple[float, float]:
        return (self.lat0 + y / self.m_per_deg_lat, self.lon0 + x / self.m_per_deg_lon)


def _polygons_of(geom) -> list[Polygon]:
    if geom is None or geom.is_empty:
        return []
    if isinstance(geom, Polygon):
        return [geom]
    if hasattr(geom, "geoms"):
        return [p for g in geom.geoms for p in _polygons_of(g)]
    return []


def _vertex_count(poly: Polygon) -> int:
    return len(poly.exterior.coords) - 1


# --------------------------------------------------------------------------- query + batching

def _point_key(lat: float, lon: float) -> tuple[str, str]:
    return (f"{float(lat):.5f}", f"{float(lon):.5f}")


def unique_points(points: Iterable[Sequence[float]]) -> list[tuple[float, float]]:
    """Drop points that round to the same 5-decimal (~1 m) key, keeping order."""
    seen: set[tuple[str, str]] = set()
    out: list[tuple[float, float]] = []
    for lat, lon in points:
        key = _point_key(lat, lon)
        if key not in seen:
            seen.add(key)
            out.append((float(lat), float(lon)))
    return out


def build_query(points: Iterable[Sequence[float]], radius_m: int = QUERY_RADIUS_M,
                timeout_s: int = OVERPASS_QUERY_TIMEOUT_S) -> str:
    clauses = []
    for lat, lon in unique_points(points):
        around = f"(around:{int(radius_m)},{lat:.6f},{lon:.6f})"
        clauses.append(f'  way["building"]{around};')
        clauses.append(f'  relation["building"]{around};')
    return f"[out:json][timeout:{int(timeout_s)}];\n(\n" + "\n".join(clauses) + "\n);\nout geom;\n"


def batch_sites(sites: Sequence[dict], link_m: float = BATCH_LINK_M,
                max_batch: int = MAX_BATCH_SITES) -> list[list[dict]]:
    """Single-linkage clusters of sites within ``link_m`` of each other, chunked to ``max_batch``.

    Deterministic: sites are ordered by site_id, batches by their first site_id.
    """
    items = sorted(sites, key=lambda s: str(s["site_id"]))
    n = len(items)
    parent = list(range(n))

    def find(i: int) -> int:
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    coords = [(float(s["lat"]), float(s["lon"])) for s in items]
    lat_tol = link_m / 111_000.0 * 1.05
    for i in range(n):
        lat_i, lon_i = coords[i]
        for j in range(i + 1, n):
            lat_j, lon_j = coords[j]
            if abs(lat_i - lat_j) > lat_tol:
                continue
            if haversine_m(lat_i, lon_i, lat_j, lon_j) <= link_m:
                ri, rj = find(i), find(j)
                if ri != rj:
                    parent[max(ri, rj)] = min(ri, rj)

    groups: dict[int, list[dict]] = {}
    for i in range(n):
        groups.setdefault(find(i), []).append(items[i])
    batches: list[list[dict]] = []
    for root in sorted(groups):
        group = groups[root]
        for k in range(0, len(group), max(1, max_batch)):
            batches.append(group[k:k + max_batch])
    return batches


# --------------------------------------------------------------------------- HTTP client

class FetchError(Exception):
    """All mirrors / retries failed for one Overpass query."""


Transport = Callable[[str, bytes, dict, float], tuple]


def urllib_transport(url: str, body: bytes, headers: dict, timeout: float) -> tuple[int, dict, bytes]:
    req = urllib.request.Request(url, data=body, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, dict(resp.headers.items()), resp.read()
    except urllib.error.HTTPError as exc:
        try:
            raw = exc.read()
        except Exception:  # noqa: BLE001 - body of an error page is best effort
            raw = b""
        hdrs = dict(exc.headers.items()) if exc.headers is not None else {}
        return exc.code, hdrs, raw


def _header(headers: dict | None, name: str) -> str | None:
    for k, v in (headers or {}).items():
        if str(k).lower() == name.lower():
            return str(v)
    return None


class OverpassClient:
    """Polite Overpass client. ``fetch(query) -> (raw_text, parsed_json)`` or ``FetchError``.

    Per mirror: up to ``retries_per_mirror`` attempts; 429/502/503/504 and Overpass
    "runtime error" remarks back off exponentially (honouring Retry-After); network
    errors, other HTTP codes and bad JSON move straight to the next mirror. Every
    request (including retries) is spaced at least ``min_interval_s`` from the last.
    """

    def __init__(self, urls: Sequence[str] = OVERPASS_URLS, user_agent: str = USER_AGENT,
                 timeout_s: float = 90.0, min_interval_s: float = 1.1,
                 retries_per_mirror: int = 3, backoff_base_s: float = 5.0,
                 backoff_max_s: float = 120.0, transport: Transport | None = None,
                 clock: Callable[[], float] = time.monotonic,
                 sleep: Callable[[float], None] = time.sleep):
        self.urls = tuple(urls)
        self.user_agent = user_agent
        self.timeout_s = timeout_s
        self.min_interval_s = min_interval_s
        self.retries_per_mirror = max(1, int(retries_per_mirror))
        self.backoff_base_s = backoff_base_s
        self.backoff_max_s = backoff_max_s
        self.transport = transport or urllib_transport
        self.clock = clock
        self.sleep = sleep
        self.request_count = 0
        self._last_request: float | None = None

    def _throttle(self) -> None:
        if self._last_request is not None:
            wait = self._last_request + self.min_interval_s - self.clock()
            if wait > 0:
                self.sleep(wait)
        self._last_request = self.clock()

    def _backoff_s(self, attempt: int, headers: dict | None) -> float:
        delay = min(self.backoff_max_s, self.backoff_base_s * (2 ** attempt))
        retry_after = _header(headers, "Retry-After")
        if retry_after:
            try:
                delay = max(delay, min(self.backoff_max_s, float(retry_after)))
            except ValueError:
                pass
        return delay

    def fetch(self, query: str) -> tuple[str, dict]:
        body = urllib.parse.urlencode({"data": query}).encode("utf-8")
        headers = {
            "User-Agent": self.user_agent,
            "Accept": "application/json",
            "Content-Type": "application/x-www-form-urlencoded; charset=utf-8",
        }
        errors: list[str] = []
        for url in self.urls:
            for attempt in range(self.retries_per_mirror):
                last_attempt = attempt + 1 >= self.retries_per_mirror
                self._throttle()
                self.request_count += 1
                try:
                    status, resp_headers, raw = self.transport(url, body, headers, self.timeout_s)
                except (OSError, http.client.HTTPException, ValueError) as exc:
                    errors.append(f"{url}: {type(exc).__name__}: {exc}")
                    break  # network-level failure: next mirror
                if status == 200:
                    try:
                        text = raw.decode("utf-8")
                        data = json.loads(text)
                    except (UnicodeDecodeError, ValueError) as exc:
                        errors.append(f"{url}: invalid JSON ({exc})")
                        break
                    if not isinstance(data, dict) or not isinstance(data.get("elements"), list):
                        errors.append(f"{url}: response has no elements list")
                        break
                    remark = str(data.get("remark") or "")
                    if "runtime error" in remark.lower():
                        # Overpass timeout / out-of-memory: partial result, never cache it.
                        errors.append(f"{url}: overpass remark: {remark[:200]}")
                        if not last_attempt:
                            self.sleep(self._backoff_s(attempt, None))
                        continue
                    return text, data
                errors.append(f"{url}: HTTP {status}")
                if status in RETRY_STATUSES:
                    if not last_attempt:
                        self.sleep(self._backoff_s(attempt, resp_headers))
                    continue
                break  # other HTTP status: next mirror
        raise FetchError("; ".join(errors[-6:]) or "no Overpass endpoint configured")


# --------------------------------------------------------------------------- cache

def _atomic_write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


class OverpassCache:
    """On-disk cache.

    ``responses/resp_<lat>_<lon>_r<radius>_n<points>_<sha>.json``: the raw Overpass
    response text, exactly as received, one per (batched) query.
    ``points/pt_<lat5>_<lon5>_r<radius>.json``: one pointer per queried point,
    naming the response that covers it. Lookups are per site, so batch composition
    (``--limit``, ``--rep``) does not affect hits. Only successful responses are written.
    """

    def __init__(self, root: str | os.PathLike):
        self.root = Path(root)
        self.points_dir = self.root / "points"
        self.responses_dir = self.root / "responses"
        self._memo: dict[str, dict] = {}

    @staticmethod
    def point_key(lat: float, lon: float, radius_m: int) -> str:
        la, lo = _point_key(lat, lon)
        return f"pt_{la}_{lo}_r{int(radius_m)}"

    def _pointer_path(self, lat: float, lon: float, radius_m: int) -> Path:
        return self.points_dir / (self.point_key(lat, lon, radius_m) + ".json")

    def get(self, lat: float, lon: float, radius_m: int) -> dict | None:
        ptr = self._pointer_path(lat, lon, radius_m)
        if not ptr.is_file():
            return None
        try:
            name = json.loads(ptr.read_text(encoding="utf-8"))["response"]
        except (OSError, ValueError, KeyError, TypeError):
            return None
        if not isinstance(name, str) or "/" in name or "\\" in name:
            return None
        if name in self._memo:
            return self._memo[name]
        try:
            data = json.loads((self.responses_dir / name).read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None
        if not isinstance(data, dict) or not isinstance(data.get("elements"), list):
            return None
        self._memo[name] = data
        return data

    def put(self, points: Iterable[Sequence[float]], radius_m: int, query: str, raw_text: str) -> str:
        pts = unique_points(points)
        if not pts:
            raise ValueError("no points to cache")
        digest = hashlib.sha1(query.encode("utf-8")).hexdigest()[:12]
        la, lo = _point_key(*pts[0])
        name = f"resp_{la}_{lo}_r{int(radius_m)}_n{len(pts)}_{digest}.json"
        _atomic_write(self.responses_dir / name, raw_text)
        self._memo.pop(name, None)
        stamp = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        for lat, lon in pts:
            pointer = {"response": name, "radius_m": int(radius_m), "lat": lat, "lon": lon,
                       "fetched_at": stamp}
            _atomic_write(self._pointer_path(lat, lon, radius_m), json.dumps(pointer))
        return name


# --------------------------------------------------------------------------- parsing

@dataclass
class Building:
    osm_type: str            # "way" | "relation"
    osm_id: int
    tags: dict
    ring: list               # [(lat, lon), ...], closed

    @property
    def source(self) -> str:
        return f"osm:{self.osm_type}/{self.osm_id}"

    @property
    def identity(self) -> str:
        """Unique id of this physical polygon (sources like msft share one ``source`` per tile)."""
        return self.source


def _geometry_lonlat(geometry) -> list[tuple[float, float]]:
    out = []
    for g in geometry or []:
        if not isinstance(g, dict) or g.get("lat") is None or g.get("lon") is None:
            continue
        out.append((float(g["lon"]), float(g["lat"])))
    return out


def _is_building(tags: dict) -> bool:
    value = tags.get("building")
    return value is not None and str(value).strip().lower() not in EXCLUDED_BUILDING_VALUES


def _way_ring(el: dict) -> list[tuple[float, float]] | None:
    coords = _geometry_lonlat(el.get("geometry"))
    if len(coords) < 4 or coords[0] != coords[-1]:
        return None  # unclosed / incomplete building way
    if Polygon(coords).area <= 0:
        return None
    return coords


def _relation_outer_ring(el: dict) -> list[tuple[float, float]] | None:
    """Outer ring of the largest outer member (open member ways are stitched)."""
    lines = []
    for m in el.get("members") or []:
        if not isinstance(m, dict) or m.get("type") != "way":
            continue
        if (m.get("role") or "outer") != "outer":
            continue
        coords = _geometry_lonlat(m.get("geometry"))
        if len(coords) >= 2:
            lines.append(LineString(coords))
    if not lines:
        return None
    merged = unary_union(lines)
    parts = list(merged.geoms) if hasattr(merged, "geoms") else [merged]
    polys = [p for p in polygonize(parts) if isinstance(p, Polygon) and p.area > 0]
    if not polys:
        return None
    # Areas in lon/lat are proportional to metric areas within one relation.
    best = max(polys, key=lambda p: p.area)
    return list(best.exterior.coords)


def parse_buildings(data: dict | None) -> list[Building]:
    buildings: list[Building] = []
    seen: set[tuple[str, int]] = set()
    for el in (data or {}).get("elements") or []:
        if not isinstance(el, dict):
            continue
        typ, oid, tags = el.get("type"), el.get("id"), el.get("tags") or {}
        if typ not in ("way", "relation") or oid is None or not _is_building(tags):
            continue
        key = (typ, int(oid))
        if key in seen:
            continue
        ring = _way_ring(el) if typ == "way" else _relation_outer_ring(el)
        if ring is None:
            continue
        seen.add(key)
        buildings.append(Building(typ, int(oid), dict(tags), [(lat, lon) for lon, lat in ring]))
    return buildings


# --------------------------------------------------------------------------- selection

@dataclass
class Selection:
    quality: str = "NONE"
    footprint: list | None = None          # [[lat, lon], ...] open ring, 7 decimals
    source: str | None = None              # "osm:way/123"
    method: str | None = None              # "contains" | "nearest"
    area_m2: float | None = None           # area of the chosen (unsimplified) building
    distance_m: float | None = None        # geocode -> final footprint, 0 when inside
    rejected: str | None = None            # "rejected_large_building"
    rejected_source: str | None = None
    rejected_area_m2: float | None = None
    identity: str | None = None            # unique polygon id (== source for OSM)
    other_candidates_within_25m: int | None = None  # other buildings with edge <= near_m


def project_building(b: Building, proj: LocalProjection) -> Polygon | None:
    try:
        poly = Polygon([proj.to_xy(lat, lon) for lat, lon in b.ring])
    except (ValueError, TypeError):
        return None
    if not poly.is_valid:
        parts = _polygons_of(shapely.make_valid(poly))
        if not parts:
            return None
        poly = max(parts, key=lambda p: p.area)
    if poly.is_empty or poly.area <= 0:
        return None
    return Polygon(poly.exterior)


def simplify_polygon(poly: Polygon, max_vertices: int = MAX_VERTICES,
                     tolerance_m: float = SIMPLIFY_TOLERANCE_M) -> Polygon:
    """Douglas-Peucker at ``tolerance_m``, growing x1.5 until <= ``max_vertices``."""
    base = Polygon(poly.exterior)
    tol = tolerance_m
    for _ in range(40):
        parts = _polygons_of(base.simplify(tol, preserve_topology=True))
        if parts:
            cand = Polygon(max(parts, key=lambda p: p.area).exterior)
            if cand.area > 0 and 3 <= _vertex_count(cand) <= max_vertices:
                return cand
        tol *= 1.5
    env = shapely.oriented_envelope(base)
    return env if isinstance(env, Polygon) and env.area > 0 else base


def site_housenumber(address: str | None) -> str | None:
    m = re.match(r"\s*(\d+)", address or "")
    if not m:
        return None
    return m.group(1).lstrip("0") or "0"


def is_single_shop_unit(tags: dict, site_address: str | None) -> bool:
    """Building itself tagged as a shop with one house number equal to the site's."""
    shop = str(tags.get("shop", "")).strip().lower()
    if not shop or shop == "no":
        return False
    m = re.fullmatch(r"\s*(\d+)\s*[A-Za-z]?\s*", str(tags.get("addr:housenumber", "")))
    if not m:
        return False  # missing, or a list/range like "9375;9377" / "100-110"
    site_hn = site_housenumber(site_address)
    return site_hn is not None and (m.group(1).lstrip("0") or "0") == site_hn


def classify_quality(area_m2: float | None, tags: dict, site_address: str | None) -> str:
    if area_m2 is None:
        return "NONE"
    if area_m2 < UNIT_MAX_AREA_M2 or is_single_shop_unit(tags, site_address):
        return "UNIT"
    return "BUILDING"


def select_footprint(lat: float, lon: float, buildings: Sequence[Building],
                     site_address: str | None = None, *, near_m: float = NEAR_EDGE_M,
                     max_area_m2: float = MAX_BUILDING_AREA_M2,
                     max_vertices: int = MAX_VERTICES,
                     tolerance_m: float = SIMPLIFY_TOLERANCE_M) -> Selection:
    proj = LocalProjection(lat, lon)
    origin = Point(0.0, 0.0)
    cands = []
    for b in buildings:
        poly = project_building(b, proj)
        if poly is not None:
            cands.append((b, poly))

    chosen = None
    method = None
    containing = [c for c in cands if c[1].covers(origin)]
    if containing:
        # Smallest containing polygon: a store's own outline beats the plaza around it.
        chosen = min(containing, key=lambda c: (c[1].area, c[0].source))
        method = "contains"
    else:
        best = None
        for b, poly in cands:
            d = poly.exterior.distance(origin)
            if d <= near_m:
                key = (d, poly.area, b.source)
                if best is None or key < best[0]:
                    best = (key, b, poly)
        if best is not None:
            chosen = (best[1], best[2])
            method = "nearest"
    if chosen is None:
        return Selection()

    b, poly = chosen
    area = poly.area
    if area > max_area_m2:
        return Selection(method=method, rejected=REJECTED_LARGE, rejected_source=b.source,
                         rejected_area_m2=round(area, 1))

    simple = simplify_polygon(poly, max_vertices, tolerance_m)
    footprint = []
    for x, y in list(simple.exterior.coords)[:-1]:
        la, lo = proj.to_latlon(x, y)
        footprint.append([round(la, COORD_DECIMALS), round(lo, COORD_DECIMALS)])
    final = Polygon([proj.to_xy(la, lo) for la, lo in footprint])
    distance = 0.0 if final.covers(origin) else final.exterior.distance(origin)
    # QA only: how many *other* buildings were also within reach (ambiguity indicator).
    others = sum(1 for _, p in cands
                 if p is not poly and (p.covers(origin) or p.exterior.distance(origin) <= near_m))
    return Selection(quality=classify_quality(area, b.tags, site_address), footprint=footprint,
                     source=b.source, method=method, area_m2=round(area, 1),
                     distance_m=round(distance, 2),
                     identity=getattr(b, "identity", b.source),
                     other_candidates_within_25m=others)


# --------------------------------------------------------------------------- site-level helpers

def lot_radius_m(footprint: Sequence[Sequence[float]] | None,
                 default: int = DEFAULT_LOT_RADIUS_M) -> int:
    """clamp(max dist anchor->vertex + 60, 80, 200) rounded to 5; anchor = footprint centroid."""
    if not footprint or len(footprint) < 3:
        return default
    proj = LocalProjection(footprint[0][0], footprint[0][1])
    pts = [proj.to_xy(la, lo) for la, lo in footprint]
    poly = Polygon(pts)
    if poly.is_valid and poly.area > 0:
        cx, cy = poly.centroid.x, poly.centroid.y
    else:
        cx = sum(p[0] for p in pts) / len(pts)
        cy = sum(p[1] for p in pts) / len(pts)
    dmax = max(math.hypot(x - cx, y - cy) for x, y in pts)
    r = min(max(dmax + LOT_RADIUS_MARGIN_M, LOT_RADIUS_MIN_M), LOT_RADIUS_MAX_M)
    return int(math.floor(r / 5.0 + 0.5) * 5)


def find_shared_buildings(sites: Iterable[dict],
                          identities: dict[str, str] | None = None) -> list[dict]:
    """Groups of sites whose chosen footprint is the same building (same-plaza neighbours).

    By default the building is identified by ``footprint_source`` (unique per OSM way /
    relation). Sources such as ``msft:<quadkey>`` name a whole tile, so callers pass
    ``identities`` (site_id -> unique polygon id); groups keyed by an identity that differs
    from the source carry it as ``"building"``.
    """
    groups: dict[str, list[dict]] = {}
    for s in sites:
        src = s.get("footprint_source")
        if s.get("footprint") and src:
            key = (identities or {}).get(s.get("site_id")) or src
            groups.setdefault(key, []).append(s)
    out = []
    for key, members in sorted(groups.items()):
        if len(members) < 2:
            continue
        entry = {"osm": members[0]["footprint_source"],
                 "site_ids": [m["site_id"] for m in members],
                 "names": [m.get("name") for m in members]}
        if key != entry["osm"]:
            entry["building"] = key
        out.append(entry)
    return out
