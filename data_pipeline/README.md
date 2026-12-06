# data_pipeline: site footprints

Turns `input/sites_raw.json` (rep-safe rows produced by `build_raw_sites.py`) into
`output/sites.json`: a JSON array of contract Sites (`docs/CONTRACT.md` section 1), sorted
by `site_id`, with building footprints from OpenStreetMap. It also writes `output/qa_report.json`.

| File | Role |
|---|---|
| `footprints.py` | library: Overpass query + batching, HTTP client, disk cache, parsing, selection, lot radius |
| `build_sites.py` | CLI and the final self-check |
| `ms_footprints.py` | Microsoft Global ML Building Footprints fallback (`--ms-fallback`): quadkeys, index, tile download/cache, streaming scan |
| `tests/` | pytest suite with synthetic Overpass JSON (`tests/fixtures/overpass_plaza.json` + in-test builders). It makes no network calls; `conftest.py` blocks urllib. |

## Run

From this directory (git-bash):

```bash
PY=/c/Users/jimmy/field_visit_tracker/backend/.venv/Scripts/python.exe
$PY -m pytest -q                          # tests, offline
$PY build_sites.py --limit 10             # smoke test against live Overpass
$PY build_sites.py                        # all 540 sites (uses cache/, fetches only misses)
$PY build_sites.py --rep jimmy            # one territory
$PY build_sites.py --offline              # never touch the network; cache misses -> NONE
$PY build_sites.py --refresh              # ignore cache, refetch everything
$PY build_sites.py --ms-fallback          # OSM first, then Microsoft footprints for sites still NONE
$PY build_sites.py --rep jimmy --ms-fallback --out-dir output_jimmy_ms
```

Extra options: `--input`, `--out-dir`, `--cache-dir`, `--ms-cache-dir` (defaults: `input/sites_raw.json`,
`output/`, `cache/`, `cache_ms/`).
`--rep` / `--limit` write a *subset* to `output/sites.json`. Run without them for the full file.
Exit code: 0 on success (including runs with fetch errors, which are reported in the QA file); 2 when
the self-check fails, in which case nothing is written.

## Fetching (Overpass)

- Query per site: `way["building"]` and `relation["building"]` with `(around:60,lat,lon)`, `out geom;`.
- Sites within 150 m of each other (single-linkage, so chains are joined) share one query, which can
  hold at most 25 sites.
- HTTP uses only `urllib`. The client sends POST `data=<query>` with User-Agent
  `field-visit-tracker/0.1 (internal; contact jimmy)` and a 90 s timeout. Requests are spaced at least
  1.1 s apart, retries included.
- Mirrors are tried in order: `overpass-api.de`, `overpass.kumi.systems`, `overpass.private.coffee`.
  Each mirror gets up to 3 attempts.
- On 429, 502, 503 or 504, or a 200 response whose Overpass `remark` contains `runtime error`, the
  client backs off exponentially (5 s, 10 s, ... capped at 120 s, honouring `Retry-After`). Network
  errors, other HTTP codes and invalid JSON move straight to the next mirror.
- If every mirror fails, all sites in that batch are emitted with `footprint_quality: "NONE"` and
  listed in `fetch_errors`.

## Cache (`cache/`)

- `responses/resp_<lat>_<lon>_r60_n<points>_<sha>.json` holds the raw Overpass response text,
  exactly as received.
- `points/pt_<lat 5dp>_<lon 5dp>_r60.json` is a pointer from each queried point to the response
  that covers it.
- Lookups are per site, keyed by coordinates rounded to 5 decimals (about 1 m) plus the radius. That
  means `--limit` and `--rep` never cause refetches.
- A cache hit makes no HTTP request and never sleeps.
- Failed fetches are never cached, so a plain rerun retries only new sites and sites that failed
  before.
- Delete `cache/` (or use `--refresh`) to force fresh OSM data.

## Selection rules

All geometry is computed in a local equirectangular metric projection centred on the site's geocode.

1. **Candidates** are OSM ways and relations tagged `building=*`, except `building=no|roof|carport`
   (canopies are not "inside"). Ways must be closed. For a relation, the outer member ways are
   stitched together (polygonize), and the outer ring of the largest resulting polygon is used.
   Inner rings are dropped, because the contract allows only a single outer ring.
2. **(a) Contains:** buildings whose polygon covers the geocode point. If several qualify, the
   smallest wins (a store's own outline beats the plaza around it).
3. **(b) Nearest:** otherwise, the building whose edge is closest, if that edge is within 25 m.
4. **(c) None:** otherwise no footprint is chosen.
5. **Too large:** if the chosen polygon is over 60,000 m², it is rejected. The site gets
   `footprint_quality: "NONE"`, and the QA file records `rejected_large_building` with the OSM id
   and area. The pipeline does not fall back to a different building.
6. **Simplification:** Douglas-Peucker with a 0.5 m tolerance, increased ×1.5 until the ring has at
   most 40 vertices. Coordinates are rounded to 7 decimals. Output is an open ring
   (`[[lat, lon], ...]`, ≥ 3 points).
7. **`footprint_quality`:**
   - `UNIT` if the building is under 600 m², or if the building itself carries a `shop=*` tag and a
     single `addr:housenumber` (no `;` lists or `-` ranges) equal to the leading number of the
     site's address.
   - `BUILDING` otherwise.
   - `NONE` when nothing was chosen.
   - If several of our sites choose the same building, it is a shared (strip-mall) building, and any
     `UNIT` among them is downgraded to `BUILDING`.
8. **`lot_radius_m`:** 120 when there is no footprint. Otherwise
   `clamp(max distance from anchor to footprint vertex + 60, 80, 200)`, rounded to the nearest 5.
   The anchor is the footprint centroid, as the contract specifies.
9. **Fixed fields:** `inside_radius_m` 25, `entrance` null, `wifi` [], `active` true.
   `footprint_source` is `osm:way/<id>` or `osm:relation/<id>`, or null when there is no footprint.

Site fields copied from the input: `site_id, name, address, city, state, zip, tier, rep_id, lat, lon`
(lat/lon rounded to 7 decimals). `geocode_status` and anything else in the input are dropped.

## Microsoft footprint fallback (`--ms-fallback`)

Source: Microsoft Global ML Building Footprints (ODbL). Index:
`https://minedbuildings.z5.web.core.windows.net/global-buildings/dataset-links.csv`.

- Runs after the OSM pass and only for sites whose quality is still `NONE`. That includes sites with
  no building nearby, sites whose only building was rejected as too large, and sites whose OSM fetch
  failed. An OSM footprint is never replaced.
- **Tiles:** a site's tile is the zoom-9 Web-Mercator tile containing it, using the floor
  convention (the same as `mercantile.tile`), named by its Bing quadkey. If the site is within 80 m
  of a tile edge, the neighbouring tile(s) are scanned too, diagonals included.
- **Index rows:** every row whose `Location` is `UnitedStates` is used for the quadkey; if there is
  none, every row for the quadkey is used. QuadKeys written as integers (leading zero lost, which
  happens to every US key) are zero-padded back to 9 digits.
- **Scan:** each `.csv.gz` file is streamed line by line, so memory stays flat. A polygon is kept
  only if its bounding box comes within 80 m of a site in that tile. Lines that are not a JSON
  Feature, or a bare geometry, of type Polygon/MultiPolygon are counted as unparsable and skipped.
  Each MultiPolygon part is a separate candidate.
- **Selection:** the same code and rules as OSM (contains, else nearest edge within 25 m; 60,000 m²
  rejection; simplification; lot radius). There are no tags, so `UNIT` only comes from the area
  rule (< 600 m²) and is downgraded when shared.
- `footprint_source` is `msft:<quadkey>`. Shared-building detection uses the individual polygon
  (`msft:<quadkey>/<part>#<line>`). Sites in the same tile are therefore not "shared" unless they
  chose the same polygon.
- **Failures:** if any tile a site needs is unavailable (download failed, or `--offline` and not
  cached), the site stays `NONE` and is listed in `ms_errors`. A rerun downloads only what is still
  missing.
- `--offline` applies to MS as well: cache only. `--refresh` does **not** refetch MS data.

### `cache_ms/`

- `index/dataset-links.csv` is the index (about 7 MB), downloaded once. Delete it to pick up a newer
  dataset release.
- `tiles/<quadkey>_<sha1(url)[:16]>.csv.gz` holds each part file exactly as downloaded. City tiles
  can be tens of MB.
- Downloads stream to `<name>.part` and are renamed only when complete; the byte count is checked
  against `Content-Length` when the server sends one. A `.part` file is never a cache hit.
- A cached tile that turns out to be corrupt is deleted and listed in `ms_errors`, so the next run
  refetches it.
- The downloader uses `urllib`, User-Agent `field-visit-tracker/0.1 (internal; contact jimmy;
  msft-footprints)`, a 120 s timeout, at least 0.5 s between requests, and up to 4 attempts with
  backoff on 429/5xx and network errors.

## Self-check (fails the run, exit 2)

The run fails if any Site has a key outside the contract key set, is missing a contract key, has an
invalid `footprint_quality`, or has any key or string value matching `sales|cents|pace|revenue|\$`
(case-insensitive, nested objects included). Note: this deliberately also catches innocent store
names such as "VAPE SPACE". If that happens, fix the name upstream or relax the rule on purpose.

## `output/qa_report.json`

| Field | Meaning |
|---|---|
| `generated_at`, `options` | UTC timestamp; CLI flags used |
| `site_count` | Sites written |
| `counts` | `{UNIT, BUILDING, NONE}` overall |
| `counts_by_rep` | Same counts per `rep_id` |
| `no_footprint` | `site_id, name, rep_id, reason`. Reason is one of `no_building_within_25m`, `rejected_large_building`, `fetch_error`, `offline_cache_miss` |
| `rejected_large_building` | `site_id, name, osm, area_m2` for buildings over 60,000 m² |
| `shared_buildings` | `osm, site_ids, names`: several sites on the same OSM building (same-plaza neighbours; expect `UNVERIFIED` visits until Wi-Fi is learned) |
| `unit_downgraded_shared` | Site ids whose `UNIT` became `BUILDING` because the building is shared |
| `geocode_far_from_footprint` | `site_id, name, osm, distance_m` where the geocode is more than 25 m from the final footprint |
| `matched_by_nearest` | `site_id, name, osm, distance_m` for footprints chosen by rule (b), i.e. the geocode is outside the building. Worth a manager glance |
| `fetch_errors` | `site_id, name, rep_id, error`: sites with no usable response this run. A plain rerun retries exactly these |
| `fetch_stats` | `cache_hits, batches_total, batches_fetched, batches_failed` |
| `counts_by_source` | `{"overall": {osm, msft, none}, "by_rep": {rep: {osm, msft, none}}}` |
| `matched_by_nearest_detail` | Every footprint chosen by nearest edge (either source): `site_id, name, rep_id, distance_m, area_m2, footprint_source, other_candidates_within_25m`, sorted by `distance_m` descending. High distance or `other_candidates_within_25m > 0` means doubtful; check it on a map |
| `ms_stats` | `null` without `--ms-fallback`. Otherwise `sites_tried, sites_matched, index` (`cache`, `fetched`, `missing`, `failed` or `unusable`), `quadkeys_needed, quadkeys_not_in_index, tiles_needed, tiles_cached, tiles_fetched, tiles_failed` (tiles = part files), `lines_scanned, lines_skipped_unparsable` |
| `ms_errors` | `site_id, name, rep_id, reason, error` for sites MS could not evaluate. Reason is one of `ms_offline_cache_miss`, `ms_index_unavailable`, `ms_tile_unavailable`, `ms_no_coverage` |

With `--ms-fallback`, each `no_footprint` entry also gets `ms_reason`: either an `ms_errors` reason,
`rejected_large_building` or `no_building_within_25m`. MS rejections also appear in
`rejected_large_building`, whose `osm` field holds the source id (`osm:…` or `msft:…`). The OSM
rejection for a site stays listed even if MS later found a footprint for it.

The QA report is for managers and the orchestrator. It contains names but no financial data, and it
is not served to reps.
