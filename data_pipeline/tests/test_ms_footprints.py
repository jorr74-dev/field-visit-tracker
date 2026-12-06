"""Microsoft footprints: tile maths, index parsing, downloader, cache, streaming scan."""
import gzip
import io
import json
import math
import tracemalloc
import types

import pytest

import ms_footprints as ms
from footprints import LocalProjection
from geo_helpers import rect

# --------------------------------------------------------------------------- tile maths


def expected_tile(lat, lon, z):
    """Slippy-map tile definition (OSM wiki form, independent of the module's formula)."""
    n = 2 ** z
    x = int(math.floor((lon + 180.0) / 360.0 * n))
    lat_r = math.radians(lat)
    y = int(math.floor((1.0 - math.log(math.tan(lat_r) + 1.0 / math.cos(lat_r)) / math.pi) / 2.0 * n))
    return x, y


def expected_quadkey(x, y, z):
    """Quadkey digit i = 2*bit(y) + bit(x), most significant bit first."""
    return "".join(str(((y >> i) & 1) * 2 + ((x >> i) & 1)) for i in range(z - 1, -1, -1))


POINTS = [(47.6062, -122.3321), (33.58121, -111.87885), (40.7128, -74.0060),
          (25.7617, -80.1918), (61.2181, -149.9003), (-33.8688, 151.2093), (51.5074, -0.1278)]


@pytest.mark.parametrize("lat, lon", POINTS)
def test_tile_xy_and_quadkey_match_definition(lat, lon):
    tx, ty = expected_tile(lat, lon, 9)
    assert ms.latlon_to_tile_xy(lat, lon, 9) == (tx, ty)
    assert ms.latlon_to_quadkey(lat, lon, 9) == expected_quadkey(tx, ty, 9)
    s, w, n, e = ms.tile_bounds(tx, ty, 9)
    assert s <= lat < n and w <= lon < e


def test_seattle_quadkey_derived_from_tile_xy():
    # Seattle: x = 57.6679/360*512 = 82.02 -> 82 (0b001010010),
    # y = (0.5 - ln((1+sin)/(1-sin))/(4*pi))*512 = 178.79 -> 178 (0b010110010)
    # digits 2*ybit + xbit, MSB first: 0 2 1 2 3 0 0 3 0
    assert ms.latlon_to_tile_xy(47.6062, -122.3321) == (82, 178)
    assert ms.latlon_to_quadkey(47.6062, -122.3321) == "021230030"


def test_level_one_quadrants():
    assert ms.latlon_to_quadkey(45, -90, 1) == "0"
    assert ms.latlon_to_quadkey(45, 90, 1) == "1"
    assert ms.latlon_to_quadkey(-45, -90, 1) == "2"
    assert ms.latlon_to_quadkey(-45, 90, 1) == "3"


def test_round_trip_tile_xy_quadkey_tile_xy():
    pairs = [(0, 0), (511, 511), (82, 178), (1, 510), (510, 1)]
    pairs += [(x, y) for x in range(0, 512, 37) for y in range(0, 512, 41)]
    for x, y in pairs:
        qk = ms.tile_xy_to_quadkey(x, y, 9)
        assert len(qk) == 9 and set(qk) <= set("0123")
        assert qk == expected_quadkey(x, y, 9)
        assert ms.quadkey_to_tile_xy(qk) == (x, y, 9)


def test_invalid_quadkey_digit():
    with pytest.raises(ValueError):
        ms.quadkey_to_tile_xy("0214")


# --------------------------------------------------------------------------- neighbour tiles

def test_tiles_for_site_edge_logic():
    qk = lambda x, y: ms.tile_xy_to_quadkey(x, y, 9)  # noqa: E731
    s, w, n, e = ms.tile_bounds(82, 178, 9)
    mid_lat, mid_lon = (s + n) / 2, (w + e) / 2
    m_lat = ms.M_PER_DEG_LAT

    def m_lon(lat):
        return m_lat * math.cos(math.radians(lat))

    own = qk(82, 178)
    assert ms.tiles_for_site(mid_lat, mid_lon) == [own]
    assert ms.tiles_for_site(mid_lat, w + 30 / m_lon(mid_lat)) == [own, qk(81, 178)]
    assert ms.tiles_for_site(mid_lat, e - 30 / m_lon(mid_lat)) == [own, qk(83, 178)]
    assert ms.tiles_for_site(n - 30 / m_lat, mid_lon) == [own, qk(82, 177)]
    assert ms.tiles_for_site(s + 30 / m_lat, mid_lon) == [own, qk(82, 179)]
    corner = ms.tiles_for_site(n - 30 / m_lat, e - 30 / m_lon(n))
    assert corner[0] == own
    assert set(corner) == {own, qk(83, 178), qk(82, 177), qk(83, 177)}
    # 100 m from an edge is outside the 80 m margin
    assert ms.tiles_for_site(mid_lat, w + 100 / m_lon(mid_lat)) == [own]


# --------------------------------------------------------------------------- index

INDEX_CSV = """Location,QuadKey,Url,Size,UploadDate
Abyei,122320113,https://x.test/RegionName=Abyei/quadkey=122320113/part-0.csv.gz,74.7KB,2026-02-23
UnitedStates,21230030,https://x.test/us/21230030/part-0.csv.gz,12MB,2026-02-23
Canada,21230030,https://x.test/ca/21230030/part-0.csv.gz,1MB,2026-02-23
UnitedStates,021230030,https://x.test/us/21230030/part-1.csv.gz,9MB,2026-02-23
UnitedStates,21230030,https://x.test/us/21230030/part-0.csv.gz,12MB,2026-02-23
Mexico,23010203,https://x.test/mx/a.csv.gz,1MB,2026-02-23
Guatemala,23010203,https://x.test/gt/b.csv.gz,1MB,2026-02-23
Nowhere,notaquadkey,https://x.test/bad.csv.gz,1MB,2026-02-23
Nowhere,1234567890,https://x.test/toolong.csv.gz,1MB,2026-02-23
Nowhere,21230031,,1MB,2026-02-23
"""


def test_parse_index_duplicates_and_united_states_preference():
    index = ms.parse_index(io.StringIO(INDEX_CSV))
    assert set(index) == {"122320113", "021230030", "023010203"}
    # integer-style quadkeys are zero-padded; US rows win; duplicates collapse; order kept
    assert ms.urls_for_quadkey(index, "021230030") == [
        "https://x.test/us/21230030/part-0.csv.gz", "https://x.test/us/21230030/part-1.csv.gz"]
    # no UnitedStates row: every row for the quadkey
    assert ms.urls_for_quadkey(index, "023010203") == [
        "https://x.test/mx/a.csv.gz", "https://x.test/gt/b.csv.gz"]
    assert ms.urls_for_quadkey(index, "122320113") == [
        "https://x.test/RegionName=Abyei/quadkey=122320113/part-0.csv.gz"]
    assert ms.urls_for_quadkey(index, "000000000") == []


def test_parse_index_rejects_unexpected_header():
    with pytest.raises(ms.MsFetchError):
        ms.parse_index(io.StringIO("a,b,c\n1,2,3\n"))


def test_load_index_from_file_with_bom(tmp_path):
    p = tmp_path / "dataset-links.csv"
    p.write_text(INDEX_CSV, encoding="utf-8-sig")
    assert "021230030" in ms.load_index(p)


def test_normalize_quadkey():
    assert ms.normalize_quadkey("21230030") == "021230030"
    assert ms.normalize_quadkey(" 021230030 ") == "021230030"
    assert ms.normalize_quadkey("21230030.0") == "021230030"
    assert ms.normalize_quadkey("0214") is None
    assert ms.normalize_quadkey("") is None


# --------------------------------------------------------------------------- downloader

class FakeClock:
    def __init__(self):
        self.t = 1000.0
        self.sleeps = []

    def now(self):
        return self.t

    def sleep(self, s):
        self.sleeps.append(round(s, 6))
        self.t += s


class Body:
    def __init__(self, data, fail_after=None):
        self.data, self.fail_after, self.pos, self.closed = data, fail_after, 0, False

    def read(self, n):
        if self.fail_after is not None and self.pos >= self.fail_after:
            raise ConnectionResetError("connection reset by peer")
        end = len(self.data) if self.fail_after is None else self.fail_after
        chunk = self.data[self.pos:min(end, self.pos + n)]
        self.pos += len(chunk)
        return chunk

    def close(self):
        self.closed = True


class Transport:
    def __init__(self, responses):
        self.responses, self.calls = list(responses), []

    def __call__(self, url, headers, timeout):
        self.calls.append({"url": url, "headers": dict(headers), "timeout": timeout})
        r = self.responses.pop(0)
        if isinstance(r, BaseException):
            raise r
        return r


DATA = gzip.compress(b'{"type":"Feature"}\n' * 50)


def downloader(transport, clock, **kw):
    return ms.MsDownloader(transport=transport, clock=clock.now, sleep=clock.sleep,
                           chunk_size=16, **kw)


def test_download_streams_to_part_then_renames(tmp_path):
    clock, body = FakeClock(), Body(DATA)
    t = Transport([(200, {"Content-Length": str(len(DATA))}, body)])
    dest = tmp_path / "tiles" / "q.csv.gz"
    assert downloader(t, clock).download("https://x.test/q", dest) == len(DATA)
    assert dest.read_bytes() == DATA
    assert not (tmp_path / "tiles" / "q.csv.gz.part").exists()
    assert body.closed
    assert "field-visit-tracker" in t.calls[0]["headers"]["User-Agent"]
    assert clock.sleeps == []


def test_interrupted_download_retries_and_never_leaves_partial(tmp_path):
    clock = FakeClock()
    t = Transport([(200, {}, Body(DATA, fail_after=20)), (200, {}, Body(DATA))])
    dest = tmp_path / "q.csv.gz"
    downloader(t, clock).download("https://x.test/q", dest)
    assert dest.read_bytes() == DATA
    assert clock.sleeps == [3.0]
    assert not (tmp_path / "q.csv.gz.part").exists()


def test_download_failure_leaves_no_cache_file(tmp_path):
    clock = FakeClock()
    t = Transport([(200, {}, Body(DATA, fail_after=20)), (200, {}, Body(DATA, fail_after=20))])
    dest = tmp_path / "q.csv.gz"
    with pytest.raises(ms.MsFetchError):
        downloader(t, clock, retries=2).download("https://x.test/q", dest)
    assert not dest.exists() and not (tmp_path / "q.csv.gz.part").exists()
    assert clock.sleeps == [3.0]


def test_content_length_mismatch_is_not_cached(tmp_path):
    clock = FakeClock()
    t = Transport([(200, {"Content-Length": str(len(DATA) + 100)}, Body(DATA))])
    dest = tmp_path / "q.csv.gz"
    with pytest.raises(ms.MsFetchError) as exc:
        downloader(t, clock, retries=1).download("https://x.test/q", dest)
    assert "incomplete" in str(exc.value)
    assert not dest.exists()


def test_404_is_not_retried(tmp_path):
    clock = FakeClock()
    t = Transport([(404, {}, Body(b""))])
    with pytest.raises(ms.MsFetchError):
        downloader(t, clock).download("https://x.test/q", tmp_path / "q")
    assert len(t.calls) == 1 and clock.sleeps == []


def test_429_backoff_honours_retry_after(tmp_path):
    clock = FakeClock()
    t = Transport([(429, {"Retry-After": "10"}, Body(b"")), OSError("timed out"), (200, {}, Body(DATA))])
    downloader(t, clock).download("https://x.test/q", tmp_path / "q")
    assert clock.sleeps == [10.0, 6.0]   # max(3, Retry-After 10), then 3*2**1


def test_partial_file_is_never_a_cache_hit(tmp_path):
    cache = ms.MsCache(tmp_path)
    path = cache.tile_path("021230030", "https://x.test/us/part-0.csv.gz")
    path.parent.mkdir(parents=True)
    part = path.with_name(path.name + ".part")
    part.write_bytes(DATA[:10])
    assert not ms.MsCache.is_cached(path)
    assert not ms.MsCache.is_cached(part)
    path.write_bytes(DATA)
    assert ms.MsCache.is_cached(path)


# --------------------------------------------------------------------------- streaming scan

SITE = (33.6, -111.9)
SITE2_XY = (1000.0, 0.0)


def ring(p, xy):
    pts = list(xy) + [xy[0]]
    return [[lo, la] for la, lo in (p.to_latlon(x, y) for x, y in pts)]


def feature(p, xy):
    return json.dumps({"type": "Feature", "properties": {"height": -1, "confidence": 0.9},
                       "geometry": {"type": "Polygon", "coordinates": [ring(p, xy)]}})


def write_gz(path, lines):
    with gzip.open(path, "wt", encoding="utf-8") as f:
        for line in lines:
            f.write(line + "\n")


def scan_lines():
    p = LocalProjection(*SITE)
    return [
        feature(p, rect(-10, -10, 10, 10)),                                  # 1 keep: contains site
        feature(p, rect(50, -5, 70, 5)),                                     # 2 keep: bbox 50 m away
        feature(p, rect(200, 200, 220, 220)),                                # 3 drop: far
        "not json at all",                                                   # 4 unparsable
        json.dumps([1, 2, 3]),                                               # 5 unparsable
        json.dumps({"type": "Feature",
                    "geometry": {"type": "LineString", "coordinates": [[0, 0], [1, 1]]}}),  # 6
        "",                                                                  # 7 blank: not counted
        json.dumps({"type": "Feature", "geometry": {"type": "MultiPolygon", "coordinates": [
            [ring(p, rect(-30, 20, -20, 30))], [ring(p, rect(500, 500, 510, 510))]]}}),   # 8 keep .0
        json.dumps({"type": "Polygon", "coordinates": [ring(p, rect(20, 20, 30, 30))]}),  # 9 keep
        json.dumps({"type": "Feature", "geometry": {"type": "Polygon", "coordinates": "bad"}}),  # 10
        feature(p, rect(990, -10, 1010, 10)),                                # 11 keep for site 2
    ]


def test_scan_keeps_only_nearby_polygons(tmp_path):
    path = tmp_path / "t.csv.gz"
    write_gz(path, scan_lines())
    site2 = LocalProjection(*SITE).to_latlon(*SITE2_XY)
    stats = {}
    found = ms.scan_tile(path, [("s1", *SITE), ("s2", *site2)], "023012301", part=0, stats=stats)
    assert sorted(b.feature_ref for b in found["s1"]) == ["0#1", "0#2", "0#8.0", "0#9"]
    assert [b.feature_ref for b in found["s2"]] == ["0#11"]
    assert stats == {"lines_scanned": 10, "lines_skipped_unparsable": 4}
    b = found["s1"][0]
    assert b.source == "msft:023012301"
    assert b.identity == "msft:023012301/0#1"
    assert b.tags == {}
    assert b.ring[0] == b.ring[-1] and len(b.ring) == 5


def test_scan_streams_line_by_line_with_flat_memory(monkeypatch):
    p = LocalProjection(*SITE)
    far = feature(p, rect(5000, 5000, 5020, 5020))
    near = feature(p, rect(-10, -10, 10, 10))
    n_far = 20_000

    def lines():
        for _ in range(n_far):
            yield far + "\n"
        yield near + "\n"

    class IterOnly:
        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

        def __iter__(self):
            return lines()

        def read(self, *a):
            raise AssertionError("whole-tile read")

        readlines = read

    monkeypatch.setattr(ms, "gzip", types.SimpleNamespace(open=lambda *a, **k: IterOnly()))
    stats = {}
    tracemalloc.start()
    try:
        found = ms.scan_tile("ignored.csv.gz", [("s1", *SITE)], "023012301", stats=stats)
        _, peak = tracemalloc.get_traced_memory()
    finally:
        tracemalloc.stop()
    assert stats["lines_scanned"] == n_far + 1
    assert len(found["s1"]) == 1
    assert peak < 5 * 1024 * 1024
