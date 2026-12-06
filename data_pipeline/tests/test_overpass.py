"""Query building, batching, the HTTP client (fake transport + fake clock) and the disk cache."""
import json
import urllib.error

import pytest

import footprints as fp
from geo_helpers import SITE_LAT, SITE_LON, proj

OK_BODY = json.dumps({"version": 0.6, "elements": []}).encode("utf-8")


class FakeClock:
    def __init__(self):
        self.t = 1000.0
        self.sleeps = []

    def now(self):
        return self.t

    def sleep(self, seconds):
        self.sleeps.append(round(seconds, 6))
        self.t += seconds


class FakeTransport:
    def __init__(self, responses):
        self.responses = list(responses)
        self.calls = []

    def __call__(self, url, body, headers, timeout):
        self.calls.append({"url": url, "body": body, "headers": dict(headers), "timeout": timeout})
        r = self.responses.pop(0)
        if isinstance(r, BaseException):
            raise r
        return r


def make_client(transport, clock, **kw):
    kw.setdefault("backoff_base_s", 2.0)
    return fp.OverpassClient(urls=("https://a.example/api", "https://b.example/api"),
                             transport=transport, clock=clock.now, sleep=clock.sleep, **kw)


# --------------------------------------------------------------------------- query + batching

def test_build_query_shape_and_dedupe():
    q = fp.build_query([(33.5, -111.9), (33.5000001, -111.9), (33.6, -111.8)], 60)
    assert q.startswith("[out:json]")
    assert q.count('way["building"](around:60,') == 2
    assert q.count('relation["building"](around:60,') == 2
    assert 'way["building"](around:60,33.500000,-111.900000);' in q
    assert 'relation["building"](around:60,33.600000,-111.800000);' in q
    assert q.strip().endswith("out geom;")


def site(sid, x, y):
    lat, lon = proj().to_latlon(x, y)
    return {"site_id": sid, "lat": lat, "lon": lon}


def ids(batches):
    return [[s["site_id"] for s in b] for b in batches]


def test_batch_sites_links_neighbours_within_150m():
    sites = [site("d", 1000, 0), site("c", 200, 0), site("a", 0, 0), site("b", 100, 0),
             site("e", 0, 160)]
    # a-b 100 m, b-c 100 m (chain), e is 160 m from a and > 150 m from b -> alone
    assert ids(fp.batch_sites(sites)) == [["a", "b", "c"], ["d"], ["e"]]


def test_batch_sites_chunks_large_clusters():
    sites = [site(f"s{k}", k, 0) for k in range(5)]
    assert ids(fp.batch_sites(sites, max_batch=2)) == [["s0", "s1"], ["s2", "s3"], ["s4"]]


def test_batch_sites_empty():
    assert fp.batch_sites([]) == []


# --------------------------------------------------------------------------- client: retry / backoff / throttle

def test_retry_on_429_then_504_then_success():
    clock = FakeClock()
    transport = FakeTransport([(429, {}, b""), (504, {}, b""), (200, {}, OK_BODY)])
    client = make_client(transport, clock)
    text, data = client.fetch("[out:json];out;")
    assert data == {"version": 0.6, "elements": []}
    assert json.loads(text) == data
    assert [c["url"] for c in transport.calls] == ["https://a.example/api"] * 3
    assert clock.sleeps == [2.0, 4.0]          # exponential backoff; throttle already satisfied
    hdrs = transport.calls[0]["headers"]
    assert hdrs["User-Agent"] == "field-visit-tracker/0.1 (internal; contact jimmy)"
    assert transport.calls[0]["body"].startswith(b"data=")
    assert transport.calls[0]["timeout"] == client.timeout_s


def test_retry_after_header_is_honoured():
    clock = FakeClock()
    transport = FakeTransport([(429, {"retry-after": "7"}, b""), (200, {}, OK_BODY)])
    make_client(transport, clock).fetch("q")
    assert clock.sleeps == [7.0]


def test_exhausted_retries_fall_back_to_next_mirror():
    clock = FakeClock()
    transport = FakeTransport([(429, {}, b""), (429, {}, b""), (200, {}, OK_BODY)])
    make_client(transport, clock, retries_per_mirror=2).fetch("q")
    assert [c["url"] for c in transport.calls] == [
        "https://a.example/api", "https://a.example/api", "https://b.example/api"]
    # backoff after the first 429, no backoff after the last one, then the 1.1 s throttle
    assert clock.sleeps == [2.0, 1.1]


def test_network_error_moves_to_next_mirror():
    clock = FakeClock()
    transport = FakeTransport([urllib.error.URLError("connection refused"), (200, {}, OK_BODY)])
    make_client(transport, clock).fetch("q")
    assert [c["url"] for c in transport.calls] == ["https://a.example/api", "https://b.example/api"]
    assert clock.sleeps == [1.1]


def test_overpass_runtime_error_remark_is_retried_not_returned():
    clock = FakeClock()
    bad = json.dumps({"elements": [], "remark": "runtime error: Query timed out in \"query\""})
    transport = FakeTransport([(200, {}, bad.encode()), (200, {}, OK_BODY)])
    text, data = make_client(transport, clock).fetch("q")
    assert "remark" not in data
    assert clock.sleeps == [2.0]


def test_invalid_json_moves_to_next_mirror():
    clock = FakeClock()
    transport = FakeTransport([(200, {}, b"<html>busy</html>"), (200, {}, OK_BODY)])
    make_client(transport, clock).fetch("q")
    assert [c["url"] for c in transport.calls][-1] == "https://b.example/api"


def test_all_mirrors_failing_raises_fetch_error():
    clock = FakeClock()
    transport = FakeTransport([(429, {}, b""), (500, {}, b"")])
    with pytest.raises(fp.FetchError) as exc:
        make_client(transport, clock, retries_per_mirror=1).fetch("q")
    assert "HTTP 429" in str(exc.value) and "HTTP 500" in str(exc.value)


def test_requests_are_spaced_at_least_1_1s():
    clock = FakeClock()
    transport = FakeTransport([(200, {}, OK_BODY), (200, {}, OK_BODY), (200, {}, OK_BODY)])
    client = make_client(transport, clock)
    client.fetch("q1")
    client.fetch("q2")
    clock.t += 5.0  # enough time passed on its own: no extra sleep
    client.fetch("q3")
    assert clock.sleeps == [1.1]
    assert client.request_count == 3


def test_backoff_is_capped():
    clock = FakeClock()
    client = make_client(FakeTransport([]), clock, backoff_base_s=50, backoff_max_s=60)
    assert client._backoff_s(0, {}) == 50
    assert client._backoff_s(3, {}) == 60
    assert client._backoff_s(0, {"Retry-After": "600"}) == 60


# --------------------------------------------------------------------------- cache

def test_cache_roundtrip_keyed_by_rounded_coords_and_radius(tmp_path):
    cache = fp.OverpassCache(tmp_path / "cache")
    raw = json.dumps({"elements": [{"type": "way", "id": 1}]})
    pts = [(SITE_LAT, SITE_LON), (SITE_LAT + 0.001, SITE_LON)]
    name = cache.put(pts, 60, "query", raw)
    assert (tmp_path / "cache" / "responses" / name).read_text(encoding="utf-8") == raw
    fresh = fp.OverpassCache(tmp_path / "cache")
    assert fresh.get(SITE_LAT, SITE_LON, 60)["elements"][0]["id"] == 1
    assert fresh.get(SITE_LAT + 0.001, SITE_LON, 60) is not None
    assert fresh.get(SITE_LAT + 1e-7, SITE_LON, 60) is not None      # same 5-decimal key
    assert fresh.get(SITE_LAT, SITE_LON, 100) is None                # other radius
    assert fresh.get(SITE_LAT + 0.01, SITE_LON, 60) is None          # other place


def test_cache_corrupt_pointer_is_a_miss(tmp_path):
    cache = fp.OverpassCache(tmp_path)
    cache.put([(SITE_LAT, SITE_LON)], 60, "q", json.dumps({"elements": []}))
    ptr = tmp_path / "points" / (fp.OverpassCache.point_key(SITE_LAT, SITE_LON, 60) + ".json")
    ptr.write_text("{not json", encoding="utf-8")
    assert fp.OverpassCache(tmp_path).get(SITE_LAT, SITE_LON, 60) is None
