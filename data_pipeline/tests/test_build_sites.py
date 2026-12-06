"""End-to-end CLI tests: fake fetchers only, never the network."""
import json
from pathlib import Path

import pytest

import build_sites
import footprints as fp
from geo_helpers import overpass, proj, rect, way

FIXTURE = Path(__file__).parent / "fixtures" / "overpass_plaza.json"


def raw_row(sid, name, lat, lon, rep="jimmy", address="100 MAIN ST"):
    return {"site_id": sid, "name": name, "address": address, "city": "SCOTTSDALE", "state": "AZ",
            "zip": "85260", "tier": "C", "rep_id": rep, "lat": lat, "lon": lon,
            "geocode_status": "VERIFIED ADDRESS"}


# Positions relative to the fixture (metres from 33.58121, -111.87885):
# a (0,0) and b (20,0) inside strip-mall way/1001 (80x20 m), c (37.5,-37.5) inside pad
# way/1002 (15x15 m), d (0,325) inside 75,000 m2 mall way/1003, e ~2 km away.
ROWS = [
    raw_row("t_e", "LONELY SHOP", 33.6, -111.9, rep="john"),
    raw_row("t_a", "PLAZA SMOKES", 33.58121, -111.87885, address="9375 E EXAMPLE BLVD #175"),
    raw_row("t_b", "PLAZA CIGARS", 33.58121, -111.8786341, address="9375 E EXAMPLE BLVD #180"),
    raw_row("t_c", "PAD TOBACCO", 33.5808728, -111.8784452, rep="john"),
    raw_row("t_d", "MALL KIOSK", 33.5841328, -111.87885),
]


class FakeFetcher:
    """Returns the same recorded-style response for every query; records queries."""

    def __init__(self, text=None, fail_if=None):
        self.text = text if text is not None else FIXTURE.read_text(encoding="utf-8")
        self.fail_if = fail_if
        self.queries = []

    def fetch(self, query):
        self.queries.append(query)
        if self.fail_if and self.fail_if in query:
            raise fp.FetchError("https://a.example/api: HTTP 504")
        return self.text, json.loads(self.text)


class ExplodingFetcher:
    def fetch(self, query):
        raise AssertionError("no fetch expected")


def run(tmp_path, *extra, rows=ROWS, fetcher=None):
    inp = tmp_path / "sites_raw.json"
    inp.write_text(json.dumps(rows), encoding="utf-8")
    argv = ["--input", str(inp), "--out-dir", str(tmp_path / "out"),
            "--cache-dir", str(tmp_path / "cache"), *extra]
    return build_sites.main(argv, fetcher=fetcher, log=lambda m: None)


def outputs(tmp_path):
    sites = json.loads((tmp_path / "out" / "sites.json").read_text(encoding="utf-8"))
    qa = json.loads((tmp_path / "out" / "qa_report.json").read_text(encoding="utf-8"))
    return {s["site_id"]: s for s in sites}, sites, qa


# --------------------------------------------------------------------------- full run

def test_full_run_selection_sharing_and_qa(tmp_path):
    fetcher = FakeFetcher()
    assert run(tmp_path, fetcher=fetcher) == 0
    by_id, sites, qa = outputs(tmp_path)

    assert [s["site_id"] for s in sites] == ["t_a", "t_b", "t_c", "t_d", "t_e"]
    assert len(fetcher.queries) == 3          # {a,b,c} batched (< 150 m apart), d, e
    assert fetcher.queries[0].count('way["building"]') == 3
    for s in sites:
        assert tuple(s) == build_sites.SITE_KEYS
        assert "geocode_status" not in s
        assert s["entrance"] is None and s["wifi"] == [] and s["active"] is True
        assert s["inside_radius_m"] == 25

    a, b, c, d, e = (by_id[k] for k in ("t_a", "t_b", "t_c", "t_d", "t_e"))
    # canopy (building=roof) around a is ignored; strip mall chosen and shared with b
    assert a["footprint_source"] == b["footprint_source"] == "osm:way/1001"
    assert a["footprint_quality"] == b["footprint_quality"] == "BUILDING"
    assert a["lot_radius_m"] == 100            # 41.2 m half-diagonal + 60 -> 100
    assert c["footprint_source"] == "osm:way/1002"
    assert c["footprint_quality"] == "UNIT"    # 225 m2 pad, not shared
    assert c["lot_radius_m"] == 80
    assert d["footprint_quality"] == "NONE" and d["footprint"] is None
    assert d["footprint_source"] is None and d["lot_radius_m"] == 120
    assert e["footprint_quality"] == "NONE" and e["lot_radius_m"] == 120
    for lat, lon in a["footprint"]:
        assert round(lat, 7) == lat and round(lon, 7) == lon

    assert qa["counts"] == {"UNIT": 1, "BUILDING": 2, "NONE": 2}
    assert qa["counts_by_rep"] == {"jimmy": {"UNIT": 0, "BUILDING": 2, "NONE": 1},
                                   "john": {"UNIT": 1, "BUILDING": 0, "NONE": 1}}
    assert qa["shared_buildings"] == [{"osm": "osm:way/1001", "site_ids": ["t_a", "t_b"],
                                       "names": ["PLAZA SMOKES", "PLAZA CIGARS"]}]
    assert [(r["site_id"], r["reason"]) for r in qa["no_footprint"]] == [
        ("t_d", "rejected_large_building"), ("t_e", "no_building_within_25m")]
    assert [(r["site_id"], r["osm"]) for r in qa["rejected_large_building"]] == [("t_d", "osm:way/1003")]
    assert qa["rejected_large_building"][0]["area_m2"] == pytest.approx(75_000, rel=2e-3)
    assert qa["geocode_far_from_footprint"] == []
    assert qa["fetch_errors"] == []
    assert qa["fetch_stats"]["batches_fetched"] == 3


def test_rerun_uses_cache_without_any_fetch(tmp_path):
    assert run(tmp_path, fetcher=FakeFetcher()) == 0
    first = (tmp_path / "out" / "sites.json").read_text(encoding="utf-8")
    assert run(tmp_path, fetcher=ExplodingFetcher()) == 0
    assert (tmp_path / "out" / "sites.json").read_text(encoding="utf-8") == first
    _, _, qa = outputs(tmp_path)
    assert qa["fetch_stats"]["cache_hits"] == 5
    assert qa["fetch_stats"]["batches_total"] == 0


def test_cache_hit_avoids_http_and_sleep(tmp_path):
    """Real OverpassClient with a fake transport + fake clock: second run makes no request, no sleep."""
    text = FIXTURE.read_text(encoding="utf-8").encode("utf-8")
    calls, sleeps, now = [], [], [0.0]

    def transport(url, body, headers, timeout):
        calls.append(url)
        return 200, {}, text

    def sleep(s):
        sleeps.append(s)
        now[0] += s

    client = fp.OverpassClient(transport=transport, clock=lambda: now[0], sleep=sleep)
    assert run(tmp_path, fetcher=client) == 0
    assert len(calls) == 3
    assert [round(s, 6) for s in sleeps] == [1.1, 1.1]
    assert run(tmp_path, fetcher=client) == 0
    assert len(calls) == 3 and len(sleeps) == 2


def test_refresh_ignores_cache(tmp_path):
    assert run(tmp_path, fetcher=FakeFetcher()) == 0
    again = FakeFetcher()
    assert run(tmp_path, "--refresh", fetcher=again) == 0
    assert len(again.queries) == 3


def test_failed_fetch_is_emitted_as_none_and_only_it_is_retried(tmp_path):
    flaky = FakeFetcher(fail_if="33.600000,-111.900000")      # site t_e's batch fails
    assert run(tmp_path, fetcher=flaky) == 0
    by_id, _, qa = outputs(tmp_path)
    assert by_id["t_e"]["footprint_quality"] == "NONE"
    assert [r["site_id"] for r in qa["fetch_errors"]] == ["t_e"]
    assert "HTTP 504" in qa["fetch_errors"][0]["error"]
    assert ("t_e", "fetch_error") in [(r["site_id"], r["reason"]) for r in qa["no_footprint"]]
    assert by_id["t_a"]["footprint_quality"] == "BUILDING"

    retry = FakeFetcher()
    assert run(tmp_path, fetcher=retry) == 0
    assert len(retry.queries) == 1 and "33.600000,-111.900000" in retry.queries[0]
    _, _, qa = outputs(tmp_path)
    assert qa["fetch_errors"] == []


def test_offline_with_empty_cache(tmp_path):
    assert run(tmp_path, "--offline", fetcher=ExplodingFetcher()) == 0
    _, sites, qa = outputs(tmp_path)
    assert len(sites) == 5
    assert all(s["footprint_quality"] == "NONE" and s["footprint"] is None for s in sites)
    assert all(s["lot_radius_m"] == 120 for s in sites)
    assert qa["counts"] == {"UNIT": 0, "BUILDING": 0, "NONE": 5}
    assert {r["reason"] for r in qa["no_footprint"]} == {"offline_cache_miss"}
    assert len(qa["fetch_errors"]) == 5
    assert not (tmp_path / "cache" / "responses").exists()


def test_offline_without_fetcher_never_builds_a_client(tmp_path):
    assert run(tmp_path, "--offline") == 0


def test_rep_and_limit_filters(tmp_path):
    assert run(tmp_path, "--offline", "--rep", "john") == 0
    _, sites, _ = outputs(tmp_path)
    assert [s["site_id"] for s in sites] == ["t_c", "t_e"]
    assert run(tmp_path, "--offline", "--limit", "2") == 0
    _, sites, _ = outputs(tmp_path)
    assert [s["site_id"] for s in sites] == ["t_a", "t_b"]


def test_shared_small_building_is_downgraded_to_building(tmp_path):
    p = proj()
    text = json.dumps(overpass(way(5, p, rect(-10, -10, 10, 10))))   # 400 m2: UNIT if alone
    la1, lo1 = p.to_latlon(-5, 0)
    la2, lo2 = p.to_latlon(5, 0)
    rows = [raw_row("s1", "LEFT UNIT", la1, lo1), raw_row("s2", "RIGHT UNIT", la2, lo2)]
    assert run(tmp_path, rows=rows, fetcher=FakeFetcher(text=text)) == 0
    by_id, _, qa = outputs(tmp_path)
    assert by_id["s1"]["footprint_quality"] == by_id["s2"]["footprint_quality"] == "BUILDING"
    assert qa["unit_downgraded_shared"] == ["s1", "s2"]
    assert qa["shared_buildings"][0]["osm"] == "osm:way/5"


# --------------------------------------------------------------------------- self-check

def clean_site():
    return build_sites.make_site(raw_row("x1", "GOOD SHOP", 33.5, -111.9), fp.Selection())


def test_self_check_accepts_clean_site():
    assert build_sites.self_check([clean_site()]) == []


@pytest.mark.parametrize("mutate", [
    lambda s: s.update({"sales_ytd_cents": 123}),
    lambda s: s.update({"geocode_status": "VERIFIED"}),
    lambda s: s.update({"name": "$5 DEALS"}),
    lambda s: s.update({"name": "Revenue Leader"}),
    lambda s: s.update({"address": "PACE 4 WEEKS"}),
    lambda s: s.update({"entrance": {"lat": 1.0, "lon": 2.0, "cents": 5}}),
    lambda s: s.pop("wifi"),
])
def test_self_check_rejects_financial_or_foreign_keys(mutate):
    s = clean_site()
    mutate(s)
    assert build_sites.self_check([s]) != []


def test_self_check_fails_the_run_and_writes_nothing(tmp_path):
    rows = [raw_row("bad1", "SALES OUTLET", 33.5, -111.9)]
    assert run(tmp_path, "--offline", rows=rows) == 2
    assert not (tmp_path / "out" / "sites.json").exists()
