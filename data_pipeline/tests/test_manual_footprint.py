"""build_sites with reviewer-supplied outlines (``manual_footprint``)."""
import json

import pytest

import build_sites
from geo_helpers import proj
from test_build_sites import ExplodingFetcher, FakeFetcher, raw_row

A = (33.58121, -111.87885)          # inside OSM strip mall way/1001 (fixture)
E = (33.6, -111.9)                  # no OSM building anywhere near


def ring(center, x0, y0, x1, y1):
    from footprints import LocalProjection
    p = LocalProjection(*center)
    return [list(p.to_latlon(x, y)) for x, y in ((x0, y0), (x1, y0), (x1, y1), (x0, y1))]


def run(tmp_path, rows, *extra, fetcher=None):
    inp = tmp_path / "raw.json"
    inp.write_text(json.dumps(rows), encoding="utf-8")
    rc = build_sites.main(["--input", str(inp), "--out-dir", str(tmp_path / "out"),
                           "--cache-dir", str(tmp_path / "cache"),
                           "--ms-cache-dir", str(tmp_path / "cache_ms"), *extra],
                          fetcher=fetcher, log=lambda m: None)
    sites = json.loads((tmp_path / "out" / "sites.json").read_text(encoding="utf-8")) if rc == 0 else []
    qa = json.loads((tmp_path / "out" / "qa_report.json").read_text(encoding="utf-8")) if rc == 0 else {}
    return rc, {s["site_id"]: s for s in sites}, qa


def test_manual_outline_is_used_as_given_and_beats_osm(tmp_path):
    rows = [raw_row("t_a", "PLAZA SMOKES", *A), raw_row("t_e", "LONELY SHOP", *E, rep="john")]
    rows[0].update(manual_footprint=ring(A, -6, -4, 6, 4), manual_footprint_source="overture:abc")
    rows[1].update(manual_footprint=ring(E, -30, -10, 30, 10), manual_footprint_source="traced:esri/lonely")
    rc, by, qa = run(tmp_path, rows, fetcher=FakeFetcher())
    assert rc == 0
    a, e = by["t_a"], by["t_e"]
    assert a["footprint_source"] == "overture:abc" and a["footprint_quality"] == "UNIT"      # 96 m2
    assert e["footprint_source"] == "traced:esri/lonely" and e["footprint_quality"] == "BUILDING"  # 1200 m2
    assert len(a["footprint"]) == 4 and len(e["footprint"]) == 4
    assert tuple(a) == build_sites.SITE_KEYS            # no extra keys leak into the contract shape
    assert qa["counts"] == {"UNIT": 1, "BUILDING": 1, "NONE": 0}
    assert qa["counts_by_source"]["overall"] == {"osm": 0, "msft": 0, "reviewed": 2, "none": 0}
    assert qa["no_footprint"] == [] and qa["matched_by_nearest_detail"] == []


def test_manual_outline_works_offline_with_no_cache(tmp_path):
    rows = [raw_row("t_e", "LONELY SHOP", *E)]
    rows[0].update(manual_footprint=ring(E, -5, -5, 5, 5), manual_footprint_source="traced:esri/x")
    rc, by, qa = run(tmp_path, rows, "--offline", fetcher=ExplodingFetcher())
    assert rc == 0 and by["t_e"]["footprint_quality"] == "UNIT"
    assert qa["no_footprint"] == []


def test_two_rows_on_one_traced_building_are_reported_shared(tmp_path):
    r = ring(E, -20, -10, 20, 10)
    rows = [raw_row("t_1", "SHOP ONE", *E), raw_row("t_2", "SHOP TWO", E[0], E[1] + 0.00005)]
    for x in rows:
        x.update(manual_footprint=r, manual_footprint_source="traced:esri/shared")
    rc, by, qa = run(tmp_path, rows, "--offline", fetcher=ExplodingFetcher())
    assert rc == 0
    assert [g["site_ids"] for g in qa["shared_buildings"]] == [["t_1", "t_2"]]


def test_pin_outside_its_manual_outline_is_reported_nearest(tmp_path):
    rows = [raw_row("t_e", "LONELY SHOP", *E)]
    rows[0].update(manual_footprint=ring(E, 10, -5, 30, 5), manual_footprint_source="overture:far")
    rc, by, qa = run(tmp_path, rows, "--offline", fetcher=ExplodingFetcher())
    assert rc == 0
    assert [d["site_id"] for d in qa["matched_by_nearest_detail"]] == ["t_e"]
    assert qa["matched_by_nearest_detail"][0]["distance_m"] == pytest.approx(10, abs=0.2)


@pytest.mark.parametrize("bad", [
    {"manual_footprint": [[33.6, -111.9], [33.6001, -111.9]], "manual_footprint_source": "overture:x"},
    {"manual_footprint": [[33.6, -111.9], [33.6001, -111.9], [33.6001, -111.9001]], "manual_footprint_source": "osm:way/1"},
    {"manual_footprint": [[33.6, -111.9], [33.6001, -111.9], [33.6001, -111.9001]]},
])
def test_bad_manual_outline_stops_the_run(tmp_path, bad):
    rows = [raw_row("t_e", "LONELY SHOP", *E)]
    rows[0].update(bad)
    with pytest.raises(SystemExit):
        run(tmp_path, rows, "--offline", fetcher=ExplodingFetcher())
