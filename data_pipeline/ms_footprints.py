"""Microsoft Global ML Building Footprints as a fallback footprint source.

Pieces (network, clock and sleep are injectable, like the Overpass client):

* Bing/slippy tile maths at zoom 9: lat/lon -> tile XY -> quadkey and back, tile bounds,
  and the tiles a site needs (its own plus neighbours when within 80 m of an edge).
* ``parse_index`` / ``urls_for_quadkey`` for ``dataset-links.csv``.
* ``MsDownloader``: streaming GET (urllib) to ``<dest>.part`` then atomic rename; retries
  with backoff. A ``.part`` file is never a cache hit.
* ``scan_tile``: streams one ``.csv.gz`` line by line and keeps only polygons whose bbox is
  within 80 m of a site in that tile. Memory stays flat regardless of tile size.
* ``run_fallback``: index -> tiles -> scan -> ``footprints.select_footprint`` (the same
  selection rules as OSM). Source recorded as ``msft:<quadkey>``. Licence: ODbL.
"""
from __future__ import annotations

import csv
import gzip
import hashlib
import http.client
import io
import json
import math
import os
import time
import urllib.error
import urllib.request
import zlib
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Iterable, Sequence

import footprints as fp

INDEX_URL = ("https://minedbuildings.z5.web.core.windows.net/global-buildings/"
             "dataset-links.csv")
USER_AGENT = "field-visit-tracker/0.1 (internal; contact jimmy; msft-footprints)"
PREFERRED_LOCATION = "UnitedStates"
LEVEL = 9
EDGE_MARGIN_M = 80.0
SCAN_MARGIN_M = 80.0
MAX_MERCATOR_LAT = 85.05112878
M_PER_DEG_LAT = math.pi * fp.EARTH_RADIUS_M / 180.0
RETRY_STATUSES = frozenset({429, 500, 502, 503, 504})


class MsFetchError(Exception):
    """Index or tile could not be obtained (or is unusable)."""


# --------------------------------------------------------------------------- tile maths

def latlon_to_tile_xy(lat: float, lon: float, level: int = LEVEL) -> tuple[int, int]:
    """Web-Mercator tile containing the point (floor convention, same as mercantile.tile)."""
    lat = min(max(float(lat), -MAX_MERCATOR_LAT), MAX_MERCATOR_LAT)
    lon = min(max(float(lon), -180.0), 180.0)
    n = 1 << level
    x = (lon + 180.0) / 360.0
    s = math.sin(math.radians(lat))
    y = 0.5 - math.log((1 + s) / (1 - s)) / (4 * math.pi)
    tx = min(n - 1, max(0, int(math.floor(x * n))))
    ty = min(n - 1, max(0, int(math.floor(y * n))))
    return tx, ty


def tile_xy_to_quadkey(tx: int, ty: int, level: int = LEVEL) -> str:
    digits = []
    for i in range(level, 0, -1):
        mask = 1 << (i - 1)
        d = 0
        if tx & mask:
            d += 1
        if ty & mask:
            d += 2
        digits.append(str(d))
    return "".join(digits)


def quadkey_to_tile_xy(quadkey: str) -> tuple[int, int, int]:
    tx = ty = 0
    level = len(quadkey)
    for i, ch in enumerate(quadkey):
        mask = 1 << (level - i - 1)
        if ch == "1":
            tx |= mask
        elif ch == "2":
            ty |= mask
        elif ch == "3":
            tx |= mask
            ty |= mask
        elif ch != "0":
            raise ValueError(f"invalid quadkey digit {ch!r} in {quadkey!r}")
    return tx, ty, level


def latlon_to_quadkey(lat: float, lon: float, level: int = LEVEL) -> str:
    return tile_xy_to_quadkey(*latlon_to_tile_xy(lat, lon, level), level)


def tile_bounds(tx: int, ty: int, level: int = LEVEL) -> tuple[float, float, float, float]:
    """(south, west, north, east) in degrees."""
    n = 1 << level

    def lat_of(yt: float) -> float:
        return math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * yt / n))))

    return lat_of(ty + 1), tx / n * 360.0 - 180.0, lat_of(ty), (tx + 1) / n * 360.0 - 180.0


def tiles_for_site(lat: float, lon: float, margin_m: float = EDGE_MARGIN_M,
                   level: int = LEVEL) -> list[str]:
    """Own tile first, then neighbours whose edge is within ``margin_m`` (incl. diagonals)."""
    tx, ty = latlon_to_tile_xy(lat, lon, level)
    south, west, north, east = tile_bounds(tx, ty, level)
    m_lon = M_PER_DEG_LAT * math.cos(math.radians(lat))
    dxs, dys = [0], [0]
    if (lon - west) * m_lon < margin_m:
        dxs.append(-1)
    if (east - lon) * m_lon < margin_m:
        dxs.append(1)
    if (north - lat) * M_PER_DEG_LAT < margin_m:
        dys.append(-1)          # tile y grows southwards
    if (lat - south) * M_PER_DEG_LAT < margin_m:
        dys.append(1)
    n = 1 << level
    out = []
    for dy in dys:
        for dx in dxs:
            x, y = tx + dx, ty + dy
            if 0 <= x < n and 0 <= y < n:
                qk = tile_xy_to_quadkey(x, y, level)
                if qk not in out:
                    out.append(qk)
    return out


# --------------------------------------------------------------------------- index

def normalize_quadkey(raw: str, level: int = LEVEL) -> str | None:
    """Quadkeys may be stored as integers (leading zeros lost: every US key starts with 0)."""
    s = (raw or "").strip()
    if s.endswith(".0"):
        s = s[:-2]
    if not s or len(s) > level or any(ch not in "0123" for ch in s):
        return None
    return s.zfill(level)


@dataclass
class IndexRow:
    location: str
    url: str


def parse_index(lines: Iterable[str]) -> dict[str, list[IndexRow]]:
    reader = csv.DictReader(lines)
    fields = set(reader.fieldnames or [])
    if not {"Location", "QuadKey", "Url"} <= fields:
        raise MsFetchError(f"unexpected index header: {reader.fieldnames}")
    index: dict[str, list[IndexRow]] = defaultdict(list)
    for row in reader:
        qk = normalize_quadkey(row.get("QuadKey") or "")
        url = (row.get("Url") or "").strip()
        if qk is None or not url:
            continue
        index[qk].append(IndexRow((row.get("Location") or "").strip(), url))
    return dict(index)


def load_index(path: str | os.PathLike) -> dict[str, list[IndexRow]]:
    with open(path, encoding="utf-8-sig", newline="") as f:
        return parse_index(f)


def urls_for_quadkey(index: dict[str, list[IndexRow]], quadkey: str) -> list[str]:
    """Every UnitedStates row for the quadkey; if there is none, every row. De-duplicated."""
    rows = index.get(quadkey, [])
    preferred = [r for r in rows if r.location == PREFERRED_LOCATION]
    out: list[str] = []
    for r in preferred or rows:
        if r.url not in out:
            out.append(r.url)
    return out


# --------------------------------------------------------------------------- download + cache

def urllib_stream_transport(url: str, headers: dict, timeout: float):
    """GET returning (status, headers, readable). The caller closes the readable."""
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        resp = urllib.request.urlopen(req, timeout=timeout)
        return resp.status, dict(resp.headers.items()), resp
    except urllib.error.HTTPError as exc:
        hdrs = dict(exc.headers.items()) if exc.headers is not None else {}
        try:
            exc.close()
        except Exception:  # noqa: BLE001
            pass
        return exc.code, hdrs, io.BytesIO(b"")


def _unlink(path: Path) -> None:
    try:
        path.unlink()
    except FileNotFoundError:
        pass


class MsDownloader:
    """``download(url, dest) -> bytes``. Streams to ``dest.part``; renames only when complete."""

    def __init__(self, user_agent: str = USER_AGENT, timeout_s: float = 120.0,
                 min_interval_s: float = 0.5, retries: int = 4, backoff_base_s: float = 3.0,
                 backoff_max_s: float = 120.0, chunk_size: int = 1 << 20, transport=None,
                 clock: Callable[[], float] = time.monotonic,
                 sleep: Callable[[float], None] = time.sleep):
        self.user_agent = user_agent
        self.timeout_s = timeout_s
        self.min_interval_s = min_interval_s
        self.retries = max(1, int(retries))
        self.backoff_base_s = backoff_base_s
        self.backoff_max_s = backoff_max_s
        self.chunk_size = chunk_size
        self.transport = transport or urllib_stream_transport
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
        retry_after = fp._header(headers, "Retry-After")
        if retry_after:
            try:
                delay = max(delay, min(self.backoff_max_s, float(retry_after)))
            except ValueError:
                pass
        return delay

    def _stream_to(self, body, part: Path) -> int:
        written = 0
        with open(part, "wb") as out:
            while True:
                chunk = body.read(self.chunk_size)
                if not chunk:
                    break
                out.write(chunk)
                written += len(chunk)
        return written

    def download(self, url: str, dest: str | os.PathLike) -> int:
        dest = Path(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        part = dest.with_name(dest.name + ".part")
        headers = {"User-Agent": self.user_agent, "Accept": "*/*"}
        errors: list[str] = []
        for attempt in range(self.retries):
            last_attempt = attempt + 1 >= self.retries
            self._throttle()
            self.request_count += 1
            retry_headers = None
            body = None
            try:
                status, resp_headers, body = self.transport(url, headers, self.timeout_s)
                if status == 200:
                    written = self._stream_to(body, part)
                    expected = fp._header(resp_headers, "Content-Length")
                    if expected is not None and expected.strip().isdigit() \
                            and int(expected) != written:
                        raise OSError(f"incomplete body: {written} of {expected} bytes")
                    os.replace(part, dest)
                    return written
                errors.append(f"{url}: HTTP {status}")
                if status not in RETRY_STATUSES:
                    break  # 403/404 etc: retrying will not help
                retry_headers = resp_headers
            except (OSError, http.client.HTTPException, ValueError) as exc:
                errors.append(f"{url}: {type(exc).__name__}: {exc}")
                _unlink(part)
            finally:
                if body is not None:
                    try:
                        body.close()
                    except Exception:  # noqa: BLE001
                        pass
            if not last_attempt:
                self.sleep(self._backoff_s(attempt, retry_headers))
        _unlink(part)
        raise MsFetchError("; ".join(errors[-4:]) or f"download failed: {url}")


class MsCache:
    """``cache_ms/index/dataset-links.csv`` and ``cache_ms/tiles/<qk>_<sha>.csv.gz``."""

    def __init__(self, root: str | os.PathLike):
        self.root = Path(root)
        self.index_path = self.root / "index" / "dataset-links.csv"
        self.tiles_dir = self.root / "tiles"

    def tile_path(self, quadkey: str, url: str) -> Path:
        digest = hashlib.sha1(url.encode("utf-8")).hexdigest()[:16]
        return self.tiles_dir / f"{quadkey}_{digest}.csv.gz"

    @staticmethod
    def is_cached(path: Path) -> bool:
        # Only the final name counts; "<name>.part" is an interrupted download.
        return path.is_file() and not path.name.endswith(".part")


# --------------------------------------------------------------------------- streaming scan

@dataclass
class MsBuilding(fp.Building):
    quadkey: str = ""
    feature_ref: str = ""     # "<part>#<line>[.<polygon>]" inside the tile

    @property
    def source(self) -> str:
        return f"msft:{self.quadkey}"

    @property
    def identity(self) -> str:
        return f"msft:{self.quadkey}/{self.feature_ref}"


def _outer_rings(line: str) -> list[list[tuple[float, float]]] | None:
    """Outer rings (lon, lat) of a Feature / bare Polygon|MultiPolygon line, or None."""
    try:
        obj = json.loads(line)
    except ValueError:
        return None
    if not isinstance(obj, dict):
        return None
    geom = obj.get("geometry") if obj.get("type") == "Feature" else obj
    if not isinstance(geom, dict):
        return None
    coords = geom.get("coordinates")
    if geom.get("type") == "Polygon":
        polys = [coords]
    elif geom.get("type") == "MultiPolygon":
        polys = coords
    else:
        return None
    if not isinstance(polys, list) or not polys:
        return None
    rings = []
    try:
        for poly in polys:
            ring = [(float(pt[0]), float(pt[1])) for pt in poly[0]]
            if len(ring) < 3 or not all(math.isfinite(a) and math.isfinite(b) for a, b in ring):
                return None
            rings.append(ring)
    except (TypeError, ValueError, IndexError, KeyError):
        return None
    return rings


def scan_tile(path: str | os.PathLike, sites: Sequence[tuple[str, float, float]],
              quadkey: str, part: int = 0, stats: dict | None = None,
              margin_m: float = SCAN_MARGIN_M) -> dict[str, list[MsBuilding]]:
    """Stream a tile; return {site_id: [buildings whose bbox is within margin_m]}.

    Only the matching polygons are retained, so memory does not grow with tile size.
    """
    stats = stats if stats is not None else {}
    stats.setdefault("lines_scanned", 0)
    stats.setdefault("lines_skipped_unparsable", 0)
    prepared = []
    for sid, lat, lon in sites:
        dlat = margin_m / M_PER_DEG_LAT
        dlon = margin_m / (M_PER_DEG_LAT * max(1e-6, math.cos(math.radians(lat))))
        prepared.append((sid, float(lat), float(lon), dlat, dlon))
    found: dict[str, list[MsBuilding]] = {sid: [] for sid, *_ in prepared}
    if not prepared:
        return found
    g_minlat = min(p[1] - p[3] for p in prepared)
    g_maxlat = max(p[1] + p[3] for p in prepared)
    g_minlon = min(p[2] - p[4] for p in prepared)
    g_maxlon = max(p[2] + p[4] for p in prepared)

    with gzip.open(path, "rt", encoding="utf-8", errors="replace", newline="") as f:
        for line_no, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            stats["lines_scanned"] += 1
            rings = _outer_rings(line)
            if rings is None:
                stats["lines_skipped_unparsable"] += 1
                continue
            for k, ring in enumerate(rings):
                lons = [p[0] for p in ring]
                lats = [p[1] for p in ring]
                minlon, maxlon, minlat, maxlat = min(lons), max(lons), min(lats), max(lats)
                if maxlat < g_minlat or minlat > g_maxlat or maxlon < g_minlon or minlon > g_maxlon:
                    continue
                building = None
                for sid, lat, lon, dlat, dlon in prepared:
                    if (minlat - dlat <= lat <= maxlat + dlat
                            and minlon - dlon <= lon <= maxlon + dlon):
                        if building is None:
                            latlon = [(la, lo) for lo, la in ring]
                            if latlon[0] != latlon[-1]:
                                latlon.append(latlon[0])
                            ref = f"{part}#{line_no}" + (f".{k}" if len(rings) > 1 else "")
                            building = MsBuilding("msft", line_no, {}, latlon,
                                                  quadkey=quadkey, feature_ref=ref)
                        found[sid].append(building)
    return found


# --------------------------------------------------------------------------- fallback driver

def _new_stats(sites_tried: int) -> dict:
    return {"sites_tried": sites_tried, "sites_matched": 0, "index": None,
            "quadkeys_needed": 0, "quadkeys_not_in_index": 0,
            "tiles_needed": 0, "tiles_cached": 0, "tiles_fetched": 0, "tiles_failed": 0,
            "lines_scanned": 0, "lines_skipped_unparsable": 0}


def run_fallback(rows: Sequence[dict], cache: MsCache, downloader, *, offline: bool,
                 log: Callable[[str], None] = lambda m: None):
    """Try MS footprints for ``rows`` (raw site dicts).

    Returns (selections {site_id: Selection}, errors {site_id: {"reason", "error"}}, stats).
    A site gets a Selection only when every tile it needs was available; otherwise it is
    listed in errors (reasons: ms_offline_cache_miss, ms_index_unavailable,
    ms_tile_unavailable, ms_no_coverage). "tiles" in stats count downloadable part files.
    """
    stats = _new_stats(len(rows))
    selections: dict[str, fp.Selection] = {}
    errors: dict[str, dict] = {}
    if not rows:
        return selections, errors, stats

    def fail_all(reason: str, msg: str):
        for r in rows:
            errors[str(r["site_id"])] = {"reason": reason, "error": msg}
        return selections, errors, stats

    # 1. index
    if MsCache.is_cached(cache.index_path):
        stats["index"] = "cache"
    elif offline:
        stats["index"] = "missing"
        return fail_all("ms_offline_cache_miss", "offline: MS index not cached")
    else:
        try:
            downloader.download(INDEX_URL, cache.index_path)
            stats["index"] = "fetched"
        except MsFetchError as exc:
            stats["index"] = "failed"
            return fail_all("ms_index_unavailable", str(exc))
    try:
        index = load_index(cache.index_path)
    except (OSError, ValueError, MsFetchError) as exc:
        stats["index"] = "unusable"
        _unlink(cache.index_path)   # force a fresh download next run
        return fail_all("ms_index_unavailable", f"unusable cached index: {exc}")

    # 2. which tiles
    site_tiles: dict[str, list[str]] = {}
    for r in rows:
        site_tiles[str(r["site_id"])] = tiles_for_site(float(r["lat"]), float(r["lon"]))
    needed = sorted({qk for qks in site_tiles.values() for qk in qks})
    stats["quadkeys_needed"] = len(needed)
    tile_problem: dict[str, tuple[str, str]] = {}
    candidates: dict[str, list[MsBuilding]] = defaultdict(list)

    # 3. download (or cache) + scan each tile once for all its sites
    for i, qk in enumerate(needed, 1):
        urls = urls_for_quadkey(index, qk)
        if not urls:
            stats["quadkeys_not_in_index"] += 1
            tile_problem[qk] = ("ms_no_coverage", f"quadkey {qk} not in MS index")
            continue
        members = [(str(r["site_id"]), float(r["lat"]), float(r["lon"]))
                   for r in rows if qk in site_tiles[str(r["site_id"])]]
        for part, url in enumerate(urls):
            stats["tiles_needed"] += 1
            path = cache.tile_path(qk, url)
            if MsCache.is_cached(path):
                stats["tiles_cached"] += 1
            elif offline:
                stats["tiles_failed"] += 1
                tile_problem[qk] = ("ms_offline_cache_miss", f"offline: MS tile {qk} not cached")
                continue
            else:
                try:
                    size = downloader.download(url, path)
                    stats["tiles_fetched"] += 1
                    log(f"[ms {i}/{len(needed)}] downloaded {qk} part {part} ({size} bytes)")
                except MsFetchError as exc:
                    stats["tiles_failed"] += 1
                    tile_problem[qk] = ("ms_tile_unavailable", str(exc))
                    continue
            try:
                found = scan_tile(path, members, qk, part, stats)
            except (OSError, EOFError, zlib.error) as exc:
                stats["tiles_failed"] += 1
                tile_problem[qk] = ("ms_tile_unavailable", f"corrupt tile {path.name}: {exc}")
                _unlink(path)       # refetch next run
                continue
            for sid, blds in found.items():
                candidates[sid].extend(blds)

    # 4. select with the shared rules
    for r in rows:
        sid = str(r["site_id"])
        tiles = site_tiles[sid]
        own = tiles[0]
        problems = [tile_problem[qk] for qk in tiles
                    if qk in tile_problem and tile_problem[qk][0] != "ms_no_coverage"]
        if problems:
            errors[sid] = {"reason": problems[0][0], "error": problems[0][1]}
            continue
        if own in tile_problem:            # own tile has no MS data at all
            errors[sid] = {"reason": "ms_no_coverage", "error": tile_problem[own][1]}
            continue
        sel = fp.select_footprint(float(r["lat"]), float(r["lon"]), candidates.get(sid, []),
                                  r.get("address"))
        selections[sid] = sel
        if sel.footprint:
            stats["sites_matched"] += 1
    log(f"ms fallback: {stats['sites_matched']}/{stats['sites_tried']} matched, "
        f"tiles cached {stats['tiles_cached']}, fetched {stats['tiles_fetched']}, "
        f"failed {stats['tiles_failed']}")
    return selections, errors, stats
