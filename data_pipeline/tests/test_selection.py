"""Footprint selection, relation parsing, simplification, quality and lot radius."""
import pytest
from shapely.geometry import Polygon

import footprints as fp
from geo_helpers import (SITE_LAT, SITE_LON, dense_rect, footprint_from_xy, geom, overpass,
                         proj, rect, star, way)


def select(elements, address="100 MAIN ST"):
    buildings = fp.parse_buildings(overpass(*elements))
    return fp.select_footprint(SITE_LAT, SITE_LON, buildings, address)


def area_of(footprint):
    p = proj()
    return Polygon([p.to_xy(la, lo) for la, lo in footprint]).area


# --------------------------------------------------------------------------- choice rules

def test_containing_building_is_chosen():
    p = proj()
    sel = select([way(1, p, rect(-10, -10, 10, 10)), way(2, p, rect(12, -5, 20, 5))])
    assert sel.method == "contains"
    assert sel.source == "osm:way/1"
    assert sel.distance_m == 0.0
    assert sel.quality == "UNIT"
    assert len(sel.footprint) == 4
    assert area_of(sel.footprint) == pytest.approx(400, abs=1)


def test_smallest_containing_building_wins():
    p = proj()
    sel = select([way(1, p, rect(-50, -30, 50, 30)), way(2, p, rect(-5, -5, 5, 5))])
    assert sel.source == "osm:way/2"
    assert sel.method == "contains"


def test_nearest_building_edge_within_25m():
    p = proj()
    sel = select([way(1, p, rect(15, -10, 35, 10)), way(2, p, rect(-60, -10, -30, 10))])
    assert sel.method == "nearest"
    assert sel.source == "osm:way/1"
    assert sel.distance_m == pytest.approx(15, abs=0.05)
    assert sel.quality == "UNIT"  # 400 m2


def test_nearest_prefers_closest_edge():
    p = proj()
    sel = select([way(1, p, rect(20, -10, 40, 10)), way(2, p, rect(-30, -10, -8, 10))])
    assert sel.source == "osm:way/2"
    assert sel.distance_m == pytest.approx(8, abs=0.05)


def test_nothing_within_25m_gives_none():
    p = proj()
    sel = select([way(1, p, rect(26, -10, 50, 10)), way(2, p, rect(-10, 30, 10, 50))])
    assert sel.quality == "NONE"
    assert sel.footprint is None and sel.source is None and sel.rejected is None


def test_empty_response_gives_none():
    assert select([]).quality == "NONE"


def test_non_buildings_and_unclosed_ways_are_ignored():
    p = proj()
    unclosed = way(3, p, rect(-10, -10, 10, 10))
    unclosed["geometry"] = unclosed["geometry"][:-1]
    elements = [
        way(1, p, rect(-10, -10, 10, 10), {"building": "no"}),
        way(2, p, rect(-10, -10, 10, 10), {"building": "roof"}),
        unclosed,
        {"type": "node", "id": 9, "lat": SITE_LAT, "lon": SITE_LON, "tags": {"building": "yes"}},
    ]
    assert fp.parse_buildings(overpass(*elements)) == []
    assert select(elements).quality == "NONE"


def test_duplicate_elements_parsed_once():
    p = proj()
    w = way(1, p, rect(-10, -10, 10, 10))
    assert len(fp.parse_buildings(overpass(w, w))) == 1


# --------------------------------------------------------------------------- relations

def test_relation_uses_outer_ring_of_largest_outer_member():
    p = proj()
    rel = {
        "type": "relation", "id": 77,
        "tags": {"type": "multipolygon", "building": "retail"},
        "members": [
            {"type": "way", "ref": 1, "role": "outer", "geometry": geom(p, rect(40, 40, 44, 44))},
            # the big outer ring is split across two open ways that must be stitched
            {"type": "way", "ref": 2, "role": "outer",
             "geometry": geom(p, [(-15, -15), (15, -15), (15, 15)], close=False)},
            {"type": "way", "ref": 3, "role": "outer",
             "geometry": geom(p, [(15, 15), (-15, 15), (-15, -15)], close=False)},
            {"type": "way", "ref": 4, "role": "inner", "geometry": geom(p, rect(5, 5, 8, 8))},
            {"type": "node", "ref": 5, "role": "entrance", "lat": SITE_LAT, "lon": SITE_LON},
        ],
    }
    buildings = fp.parse_buildings(overpass(rel))
    assert [b.source for b in buildings] == ["osm:relation/77"]
    sel = fp.select_footprint(SITE_LAT, SITE_LON, buildings, "1 MAIN ST")
    assert sel.source == "osm:relation/77"
    assert sel.method == "contains"
    assert area_of(sel.footprint) == pytest.approx(900, abs=2)
    assert sel.quality == "BUILDING"


def test_relation_without_outer_geometry_is_skipped():
    rel = {"type": "relation", "id": 78, "tags": {"building": "yes"},
           "members": [{"type": "way", "ref": 1, "role": "inner", "geometry": []}]}
    assert fp.parse_buildings(overpass(rel)) == []


# --------------------------------------------------------------------------- large buildings

def test_large_building_is_rejected():
    p = proj()
    sel = select([way(1, p, rect(-150, -120, 150, 130))])  # 75,000 m2 mall
    assert sel.quality == "NONE"
    assert sel.footprint is None and sel.source is None
    assert sel.rejected == "rejected_large_building"
    assert sel.rejected_source == "osm:way/1"
    assert sel.rejected_area_m2 == pytest.approx(75_000, rel=1e-3)


def test_building_under_limit_is_kept():
    p = proj()
    sel = select([way(1, p, rect(-100, -100, 100, 100))])  # 40,000 m2
    assert sel.quality == "BUILDING"
    assert sel.rejected is None


def test_store_inside_mall_beats_mall():
    p = proj()
    sel = select([way(1, p, rect(-150, -120, 150, 130)), way(2, p, rect(-8, -8, 8, 8))])
    assert sel.source == "osm:way/2"
    assert sel.rejected is None


# --------------------------------------------------------------------------- simplification

def test_simplification_caps_vertices_and_rounds():
    p = proj()
    sel = select([way(1, p, star(n=120))])
    assert sel.source == "osm:way/1"
    assert 3 <= len(sel.footprint) <= 40
    for lat, lon in sel.footprint:
        assert round(lat, 7) == lat and round(lon, 7) == lon
    assert sel.quality == "BUILDING"


def test_simplification_drops_collinear_points():
    p = proj()
    sel = select([way(1, p, dense_rect(-20, -10, 20, 10, per_edge=50))])
    assert len(sel.footprint) == 4
    assert area_of(sel.footprint) == pytest.approx(800, abs=1)


def test_simplify_polygon_direct_cap():
    poly = Polygon(star(n=400, r_out=50, r_in=40))
    out = fp.simplify_polygon(poly, max_vertices=40, tolerance_m=0.5)
    assert 3 <= len(out.exterior.coords) - 1 <= 40
    assert out.is_valid and out.area > 0


# --------------------------------------------------------------------------- UNIT vs BUILDING

def test_small_building_is_unit():
    p = proj()
    assert select([way(1, p, rect(-12, -12, 12, 12))]).quality == "UNIT"   # 576 m2


def test_big_untagged_building_is_building():
    p = proj()
    assert select([way(1, p, rect(-20, -20, 20, 20))]).quality == "BUILDING"  # 1600 m2


def test_tagged_single_shop_matching_address_is_unit():
    p = proj()
    tags = {"building": "retail", "shop": "tobacco", "addr:housenumber": "9375"}
    sel = select([way(1, p, rect(-20, -20, 20, 20), tags)], address="9375 E EXAMPLE BLVD. #175")
    assert sel.quality == "UNIT"


@pytest.mark.parametrize("tags", [
    {"building": "retail", "shop": "tobacco", "addr:housenumber": "9375;9377"},
    {"building": "retail", "shop": "tobacco", "addr:housenumber": "9375-9399"},
    {"building": "retail", "shop": "tobacco", "addr:housenumber": "9400"},
    {"building": "retail", "shop": "tobacco"},
    {"building": "retail", "addr:housenumber": "9375"},
])
def test_shop_unit_rule_needs_shop_and_one_matching_address(tags):
    p = proj()
    sel = select([way(1, p, rect(-20, -20, 20, 20), tags)], address="9375 E EXAMPLE BLVD. #175")
    assert sel.quality == "BUILDING"


def test_classify_quality_direct():
    assert fp.classify_quality(None, {}, "1 A ST") == "NONE"
    assert fp.classify_quality(599.9, {}, "1 A ST") == "UNIT"
    assert fp.classify_quality(600.0, {}, "1 A ST") == "BUILDING"


# --------------------------------------------------------------------------- lot radius

@pytest.mark.parametrize("xy, expected", [
    (rect(-5, -5, 5, 5), 80),          # 7.1 + 60 = 67 -> clamped up to 80
    (rect(-30, -20, 30, 20), 95),      # 36.1 + 60 = 96.1 -> 95
    (rect(-32, -20, 32, 20), 100),     # 37.7 + 60 = 97.7 -> 100
    (rect(-200, -10, 200, 10), 200),   # 200.2 + 60 -> clamped down to 200
])
def test_lot_radius_clamp_and_round(xy, expected):
    assert fp.lot_radius_m(footprint_from_xy(proj(), xy)) == expected


def test_lot_radius_default_without_footprint():
    assert fp.lot_radius_m(None) == 120
    assert fp.lot_radius_m([]) == 120


def test_lot_radius_uses_footprint_centroid_not_geocode():
    # footprint 100 m east of the geocode: radius depends only on the footprint itself
    assert fp.lot_radius_m(footprint_from_xy(proj(), rect(90, -5, 110, 5))) == 80


# --------------------------------------------------------------------------- shared buildings

def test_find_shared_buildings():
    sites = [
        {"site_id": "a", "name": "A", "footprint": [[0, 0]] * 3, "footprint_source": "osm:way/1"},
        {"site_id": "b", "name": "B", "footprint": [[0, 0]] * 3, "footprint_source": "osm:way/1"},
        {"site_id": "c", "name": "C", "footprint": [[0, 0]] * 3, "footprint_source": "osm:way/2"},
        {"site_id": "d", "name": "D", "footprint": None, "footprint_source": None},
        {"site_id": "e", "name": "E", "footprint": None, "footprint_source": None},
    ]
    assert fp.find_shared_buildings(sites) == [
        {"osm": "osm:way/1", "site_ids": ["a", "b"], "names": ["A", "B"]}]
