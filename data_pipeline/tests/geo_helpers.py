"""Synthetic Overpass JSON builders: buildings are described in metres around a site."""
import math

from footprints import LocalProjection

SITE_LAT, SITE_LON = 33.58121, -111.87885


def proj(lat=SITE_LAT, lon=SITE_LON):
    return LocalProjection(lat, lon)


def rect(x0, y0, x1, y1):
    return [(x0, y0), (x1, y0), (x1, y1), (x0, y1)]


def dense_rect(x0, y0, x1, y1, per_edge=50):
    """Rectangle starting at a corner with many collinear points on every edge."""
    corners = rect(x0, y0, x1, y1) + [(x0, y0)]
    pts = []
    for (ax, ay), (bx, by) in zip(corners, corners[1:]):
        for k in range(per_edge):
            t = k / per_edge
            pts.append((ax + (bx - ax) * t, ay + (by - ay) * t))
    return pts


def star(n=120, r_out=30.0, r_in=24.0):
    return [((r_out if k % 2 == 0 else r_in) * math.cos(2 * math.pi * k / n),
             (r_out if k % 2 == 0 else r_in) * math.sin(2 * math.pi * k / n)) for k in range(n)]


def geom(p, xy_points, close=True):
    pts = list(xy_points)
    if close and pts[0] != pts[-1]:
        pts.append(pts[0])
    return [{"lat": la, "lon": lo} for la, lo in (p.to_latlon(x, y) for x, y in pts)]


def way(oid, p, xy_points, tags=None):
    t = {"building": "yes"}
    t.update(tags or {})
    g = geom(p, xy_points)
    nodes = [oid * 1000 + k for k in range(len(g) - 1)] + [oid * 1000]
    return {"type": "way", "id": oid, "nodes": nodes, "geometry": g, "tags": t}


def overpass(*elements):
    return {"version": 0.6, "generator": "synthetic test fixture", "elements": list(elements)}


def footprint_from_xy(p, xy_points):
    return [[round(la, 7), round(lo, 7)] for la, lo in (p.to_latlon(x, y) for x, y in xy_points)]
