"""Diagnostic: nearest MS building distance for sites still NONE (is the geocode off, or is there no building?)."""
import json, math, collections
from pathlib import Path
from shapely.geometry import Polygon, Point
import ms_footprints as m
s = [x for x in json.load(open('output_ms/sites.json')) if x['footprint_quality'] == 'NONE']
idx = m.load_index('cache_ms/index/dataset-links.csv'); cache = m.MsCache('cache_ms')
by = collections.defaultdict(list)
for x in s: by[m.latlon_to_quadkey(x['lat'], x['lon'])].append(x)
out = []
for qk, xs in by.items():
    res = collections.defaultdict(list)
    for i, u in enumerate(m.urls_for_quadkey(idx, qk)):
        p = cache.tile_path(qk, u)
        if not p.is_file(): continue
        for sid, bl in m.scan_tile(p, [(x['site_id'], x['lat'], x['lon']) for x in xs], qk, i, margin_m=300).items(): res[sid] += bl
    for x in xs:
        k = 111320.0; c = math.cos(math.radians(x['lat'])); best = None
        for b in res.get(x['site_id'], []):
            poly = Polygon([((lo - x['lon']) * k * c, (la - x['lat']) * k) for la, lo in b.ring])
            d = poly.distance(Point(0, 0))
            if best is None or d < best[0]: best = (d, poly.area)
        out.append({'site_id': x['site_id'], 'name': x['name'], 'rep': x['rep_id'], 'nearest_m': None if best is None else round(best[0], 1), 'area_m2': None if best is None else round(best[1]), 'n_within_300': len(res.get(x['site_id'], []))})
json.dump(out, open('output_ms/diag_none.json', 'w'), indent=1)
bins = collections.Counter()
for o in out:
    d = o['nearest_m']
    bins['none<300' if d is None else '25-50' if d < 50 else '50-100' if d < 100 else '100-200' if d < 200 else '200+'] += 1
print(len(out), dict(bins))
