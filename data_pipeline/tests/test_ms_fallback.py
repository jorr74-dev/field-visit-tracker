"""build_sites --ms-fallback end to end, with fake Overpass fetcher and fake MS downloader."""
import gzip
import json
from pathlib import Path

import pytest

import build_sites
import ms_footprints as ms
from footprints import LocalProjection
from geo_helpers import proj, rect
from test_build_sites import ExplodingFetcher, FakeFetcher, raw_row

A = (33.58121, -111.87885)          # inside OSM strip mall way/1001 (fixture)
H = proj().to_latlon(37.5, -55)     # 10 m south of OSM pad way/1002 -> OSM nearest
E = (33.6, -111.9)                  # no OSM; MS polygon contains it (300 m2 -> UNIT)
G = (33.59, -111.91)                # no OSM; MS nearest edge 15 m (1000 m2), other at 22 m
F = (33.61, -111.92)                # no OSM; MS polygon 30 m away -> stays NONE

ROWS = [
    raw_row("t_a", "PLAZA SMOKES", *A),
    raw_row("t_e", "EAST SHOP", *E, rep="john"),
    raw_row("t_f", "FAR SHOP", *F, rep="john"),
    raw_row("t_g", "GAP SHOP", *G),
    raw_row("t_h", "HARBOR SHOP", *H),
]
QK = ms.latlon_to_quadkey(*A)
US_URL = f"https://x.test/global-buildings.geojsonl/RegionName=UnitedStates/quadkey={QK}/part-0.csv.gz"
CA_URL = f"https://x.test/global-buildings.geojsonl/RegionName=Canada/quadkey={QK}/part-0.csv.gz"
# QuadKey written integer-style (leading zero dropped), plus a non-US row that must be ignored.
INDEX = (f"Location,QuadKey,Url,Size,UploadDate\n"
         f"UnitedStates,{int(QK)},{US_URL},1KB,2026-02-23\n"
         f"Canada,{QK},{CA_URL},1KB,2026-02-23\n").encode("utf-8")


def ms_feature(site, xy):
    p = LocalProjection(*site)
    pts = list(xy) + [xy[0]]
    ring = [[lo, la] for la, lo in (p.to_latlon(x, y) for x, y in pts)]
    return json.dumps({"type": "Feature", "properties": {"height": -1.0, "confidence": 0.9},
                       "geometry": {"type": "Polygon", "coordinates": [ring]}})


MS_LINES = [
    ms_feature(A, rect(-5, -5, 5, 5)),            # would contain t_a: must NOT replace OSM
    ms_feature(E, rect(-10, -10, 5, 10)),         # contains t_e, 300 m2
    ms_feature(E, rect(200, 200, 220, 220)),      # far from everyone
    "garbage line",
    ms_feature(G, rect(15, -20, 55, 5)),          # t_g nearest, edge 15 m, 1000 m2
    ms_feature(G, rect(-40, -10, -22, 10)),       # t_g other candidate, edge 22 m
    ms_feature(F, rect(30, 30, 40, 40)),          # 30+ m from t_f
]
TILE = gzip.compress(("\n".join(MS_LINES) + "\n").encode("utf-8"))


class FakeDownloader:
    def __init__(self, files=None):
        self.files = dict(files if files is not None else {ms.INDEX_URL: INDEX, US_URL: TILE})
        self.calls = []

    def download(self, url, dest):
        self.calls.append(url)
        if url not in self.files:
            raise ms.MsFetchError(f"{url}: HTTP 404")
        dest = Path(dest)
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(self.files[url])
        return len(self.files[url])


class ExplodingDownloader:
    def download(self, url, dest):
        raise AssertionError("no MS download expected")


def run(tmp_path, *extra, rows=ROWS, fetcher=None, downloader=None):
    inp = tmp_path / "sites_raw.json"
    inp.write_text(json.dumps(rows), encoding="utf-8")
    argv = ["--input", str(inp), "--out-dir", str(tmp_path / "out"),
            "--cache-dir", str(tmp_path / "cache"), "--ms-cache-dir", str(tmp_path / "cache_ms"),
            *extra]
    return build_sites.main(argv, fetcher=fetcher, log=lambda m: None, ms_downloader=downloader)


def outputs(tmp_path):
    text = (tmp_path / "out" / "sites.json").read_text(encoding="utf-8")
    sites = json.loads(text)
    qa = json.loads((tmp_path / "out" / "qa_report.json").read_text(encoding="utf-8"))
    return {s["site_id"]: s for s in sites}, text, qa


def test_fixture_sites_share_one_tile_without_neighbours():
    for r in ROWS:
        assert ms.tiles_for_site(r["lat"], r["lon"]) == [QK]
    assert QK.startswith("0") and len(QK) == 9


def test_without_flag_nothing_changes_and_ms_untouched(tmp_path):
    assert run(tmp_path, fetcher=FakeFetcher(), downloader=ExplodingDownloader()) == 0
    by_id, _, qa = outputs(tmp_path)
    assert not (tmp_path / "cache_ms").exists()
    assert {k: v["footprint_quality"] for k, v in by_id.items()} == {
        "t_a": "BUILDING", "t_e": "NONE", "t_f": "NONE", "t_g": "NONE", "t_h": "UNIT"}
    assert qa["ms_stats"] is None and qa["ms_errors"] == []
    assert qa["options"]["ms_fallback"] is False
    assert all("ms_reason" not in e for e in qa["no_footprint"])
    assert qa["counts_by_source"]["overall"] == {"osm": 2, "msft": 0, "none": 3}


def test_ms_fallback_fills_none_sites_only(tmp_path):
    assert run(tmp_path, fetcher=FakeFetcher()) == 0             # baseline, no flag
    base, _, _ = outputs(tmp_path)
    dl = FakeDownloader()
    assert run(tmp_path, "--ms-fallback", fetcher=ExplodingFetcher(), downloader=dl) == 0
    by_id, _, qa = outputs(tmp_path)

    # OSM results untouched, byte for byte per site
    assert by_id["t_a"] == base["t_a"] and by_id["t_h"] == base["t_h"]
    assert by_id["t_a"]["footprint_source"] == "osm:way/1001"
    assert dl.calls == [ms.INDEX_URL, US_URL]                   # Canada row ignored

    e, g, f = by_id["t_e"], by_id["t_g"], by_id["t_f"]
    assert e["footprint_source"] == f"msft:{QK}" and e["footprint_quality"] == "UNIT"
    assert e["lot_radius_m"] == 80
    assert g["footprint_source"] == f"msft:{QK}" and g["footprint_quality"] == "BUILDING"
    assert f["footprint_quality"] == "NONE" and f["footprint_source"] is None
    for s in by_id.values():
        assert tuple(s) == build_sites.SITE_KEYS

    assert qa["options"]["ms_fallback"] is True
    assert qa["counts"] == {"UNIT": 2, "BUILDING": 2, "NONE": 1}
    assert qa["counts_by_source"] == {
        "overall": {"osm": 2, "msft": 2, "none": 1},
        "by_rep": {"jimmy": {"osm": 2, "msft": 1, "none": 0},
                   "john": {"osm": 0, "msft": 1, "none": 1}}}
    # two MS sites in the same tile but different polygons are NOT a shared building
    assert qa["shared_buildings"] == []
    assert qa["no_footprint"] == [{"site_id": "t_f", "name": "FAR SHOP", "rep_id": "john",
                                   "reason": "no_building_within_25m",
                                   "ms_reason": "no_building_within_25m"}]
    assert qa["ms_errors"] == []

    detail = qa["matched_by_nearest_detail"]
    assert [d["site_id"] for d in detail] == ["t_g", "t_h"]      # distance descending
    dg, dh = detail
    assert dg["distance_m"] == pytest.approx(15, abs=0.1)
    assert dg["area_m2"] == pytest.approx(1000, rel=1e-2)
    assert dg["footprint_source"] == f"msft:{QK}"
    assert dg["other_candidates_within_25m"] == 1
    assert dg["rep_id"] == "jimmy" and dg["name"] == "GAP SHOP"
    assert dh["distance_m"] == pytest.approx(10, abs=0.1)
    assert dh["footprint_source"] == "osm:way/1002"
    assert dh["other_candidates_within_25m"] == 0
    assert {d["site_id"] for d in qa["matched_by_nearest"]} == {"t_g", "t_h"}   # old field kept

    st = qa["ms_stats"]
    assert st["sites_tried"] == 3 and st["sites_matched"] == 2
    assert st["index"] == "fetched"
    assert (st["tiles_needed"], st["tiles_cached"], st["tiles_fetched"], st["tiles_failed"]) == (1, 0, 1, 0)
    assert st["lines_scanned"] == 7 and st["lines_skipped_unparsable"] == 1


def test_ms_cache_reused_without_downloads(tmp_path):
    assert run(tmp_path, "--ms-fallback", fetcher=FakeFetcher(), downloader=FakeDownloader()) == 0
    _, first, _ = outputs(tmp_path)
    assert run(tmp_path, "--ms-fallback", fetcher=ExplodingFetcher(),
               downloader=ExplodingDownloader()) == 0
    _, second, qa = outputs(tmp_path)
    assert second == first
    assert qa["ms_stats"]["index"] == "cache"
    assert (qa["ms_stats"]["tiles_cached"], qa["ms_stats"]["tiles_fetched"]) == (1, 0)


def test_osm_fetch_failure_is_tried_against_ms(tmp_path):
    fetcher = FakeFetcher(fail_if="33.600000,-111.900000")     # t_e's Overpass batch fails
    assert run(tmp_path, "--ms-fallback", fetcher=fetcher, downloader=FakeDownloader()) == 0
    by_id, _, qa = outputs(tmp_path)
    assert by_id["t_e"]["footprint_source"] == f"msft:{QK}"
    assert [r["site_id"] for r in qa["fetch_errors"]] == ["t_e"]   # still reported for OSM retry
    assert "t_e" not in [r["site_id"] for r in qa["no_footprint"]]


def test_partial_tile_download_is_refetched(tmp_path):
    cache = ms.MsCache(tmp_path / "cache_ms")
    cache.index_path.parent.mkdir(parents=True)
    cache.index_path.write_bytes(INDEX)
    tile = cache.tile_path(QK, US_URL)
    tile.parent.mkdir(parents=True)
    tile.with_name(tile.name + ".part").write_bytes(TILE[:20])
    dl = FakeDownloader()
    assert run(tmp_path, "--ms-fallback", fetcher=FakeFetcher(), downloader=dl) == 0
    assert dl.calls == [US_URL]
    _, _, qa = outputs(tmp_path)
    assert qa["ms_stats"]["index"] == "cache" and qa["ms_stats"]["tiles_fetched"] == 1
    assert qa["counts_by_source"]["overall"]["msft"] == 2


def test_failed_tile_leaves_sites_none_and_listed(tmp_path):
    dl = FakeDownloader(files={ms.INDEX_URL: INDEX})            # tile 404s
    assert run(tmp_path, "--ms-fallback", fetcher=FakeFetcher(), downloader=dl) == 0
    by_id, _, qa = outputs(tmp_path)
    assert by_id["t_e"]["footprint_quality"] == "NONE"
    assert {e["site_id"]: e["reason"] for e in qa["ms_errors"]} == {
        "t_e": "ms_tile_unavailable", "t_f": "ms_tile_unavailable", "t_g": "ms_tile_unavailable"}
    assert qa["ms_stats"]["tiles_failed"] == 1
    # a rerun with a working downloader fetches only the missing tile
    dl2 = FakeDownloader()
    assert run(tmp_path, "--ms-fallback", fetcher=ExplodingFetcher(), downloader=dl2) == 0
    assert dl2.calls == [US_URL]


def test_offline_with_empty_ms_cache(tmp_path):
    assert run(tmp_path, "--offline", "--ms-fallback", fetcher=ExplodingFetcher(),
               downloader=ExplodingDownloader()) == 0
    by_id, _, qa = outputs(tmp_path)
    assert all(s["footprint_quality"] == "NONE" for s in by_id.values())
    assert sorted(e["site_id"] for e in qa["ms_errors"]) == sorted(by_id)
    assert {e["reason"] for e in qa["ms_errors"]} == {"ms_offline_cache_miss"}
    assert {e["ms_reason"] for e in qa["no_footprint"]} == {"ms_offline_cache_miss"}
    assert qa["ms_stats"]["index"] == "missing"
    assert not (tmp_path / "cache_ms").exists()


def test_offline_with_index_but_no_tile(tmp_path):
    cache = ms.MsCache(tmp_path / "cache_ms")
    cache.index_path.parent.mkdir(parents=True)
    cache.index_path.write_bytes(INDEX)
    assert run(tmp_path, "--offline", "--ms-fallback", downloader=ExplodingDownloader()) == 0
    _, _, qa = outputs(tmp_path)
    assert {e["reason"] for e in qa["ms_errors"]} == {"ms_offline_cache_miss"}
    assert qa["ms_stats"]["tiles_failed"] == 1 and qa["ms_stats"]["tiles_fetched"] == 0


def test_shared_ms_polygon_is_detected_and_downgraded(tmp_path):
    left = LocalProjection(*E).to_latlon(-5, 0)
    right = LocalProjection(*E).to_latlon(3, 0)
    rows = [raw_row("m1", "LEFT", *left), raw_row("m2", "RIGHT", *right),
            raw_row("m3", "GAP", *G)]
    assert run(tmp_path, "--ms-fallback", rows=rows, fetcher=FakeFetcher(),
               downloader=FakeDownloader()) == 0
    by_id, _, qa = outputs(tmp_path)
    assert by_id["m1"]["footprint_quality"] == by_id["m2"]["footprint_quality"] == "BUILDING"
    assert len(qa["shared_buildings"]) == 1
    group = qa["shared_buildings"][0]
    assert group["site_ids"] == ["m1", "m2"]
    assert group["osm"] == f"msft:{QK}" and group["building"].startswith(f"msft:{QK}/0#")
    assert qa["unit_downgraded_shared"] == ["m1", "m2"]


def test_self_check_still_guards_ms_output(tmp_path):
    rows = [raw_row("bad1", "SALES DEPOT", *E)]
    assert run(tmp_path, "--ms-fallback", rows=rows, fetcher=FakeFetcher(),
               downloader=FakeDownloader()) == 2
    assert not (tmp_path / "out" / "sites.json").exists()


# --- reviewed pins (Nov 23): OSM "nearest" loses to an MS polygon that contains a reviewer-placed pin

def _reviewed_run(tmp_path, reviewed_ids):
    tile = gzip.compress(("\n".join(MS_LINES + [ms_feature(H, rect(-6, -6, 6, 6))]) + "\n").encode("utf-8"))
    dl = FakeDownloader({ms.INDEX_URL: INDEX, US_URL: tile})
    extra = ["--ms-fallback"]
    if reviewed_ids is not None:
        ov = tmp_path / "manual_overrides.json"
        ov.write_text(json.dumps({sid: {"lat": 0.0, "lon": 0.0} for sid in reviewed_ids}
                                 | {"t_g": {"unresolved": True}}), encoding="utf-8")
        extra += ["--reviewed-pins", str(ov)]
    assert run(tmp_path, *extra, fetcher=FakeFetcher(), downloader=dl) == 0
    return outputs(tmp_path)[0]


def test_unreviewed_pin_keeps_osm_nearest_even_when_ms_contains_it(tmp_path):
    by_id = _reviewed_run(tmp_path, None)
    assert by_id["t_h"]["footprint_source"] == "osm:way/1002"
    by_id = _reviewed_run(tmp_path, ["t_e"])                 # t_h not in the reviewed set
    assert by_id["t_h"]["footprint_source"] == "osm:way/1002"


def test_reviewed_pin_takes_ms_polygon_that_contains_it_over_osm_nearest(tmp_path):
    by_id = _reviewed_run(tmp_path, ["t_h", "t_a"])
    assert by_id["t_h"]["footprint_source"] == f"msft:{QK}"
    # OSM already contains t_a: reviewed or not, OSM stays
    assert by_id["t_a"]["footprint_source"] == "osm:way/1001"
