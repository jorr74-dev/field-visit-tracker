"""Evidence sheets for the rows in review/open_v3_pins.json (the Nov 23 pass).

Each sheet = Esri World Imagery (zoom 19) centred on the new pin, with
  P (red)      the new pin (Google place/address point)
  yellow n     Overture building outlines, numbered nearest-first (green = contains the pin)
  grey grid    every 128 px, labelled, so a missing building can be traced in sheet pixels
Writes review/open_img/<i>.png, review/open_v3_candidates.json (rings per number) and
review/open_v3_sheetmeta.json (pixel -> lat/lon transform for traces). Nothing else is modified.

    <venv with pillow>/python open_render.py [--only N,N] [--zoom 19]
"""
import argparse
import json
import math
import re
from pathlib import Path

from PIL import Image, ImageDraw

import review_render as rr

HERE = Path(__file__).parent
REV = HERE / "review"
K = 111320.0


def rings_of(wkt):
    """Outer ring(s) of a POLYGON / MULTIPOLYGON WKT as [(lat, lon), ...]."""
    out = []
    body = wkt[wkt.index("("):]
    polys = re.findall(r"\(\(([^()]*)\)(?:,\s*\([^()]*\))*\)", body) if wkt.startswith("MULTI") else [re.search(r"\(\(?([^()]*)\)", body).group(1)]
    for p in polys:
        pts = []
        for pair in p.split(","):
            x, y = pair.split()[:2]
            pts.append((float(y), float(x)))
        if len(pts) >= 4:
            out.append(pts[:-1] if pts[0] == pts[-1] else pts)
    return out


def xy(ring, lat, lon):
    c = math.cos(math.radians(lat))
    return [((lo - lon) * K * c, (la - lat) * K) for la, lo in ring]


def area(pts):
    return abs(sum(pts[i][0] * pts[(i + 1) % len(pts)][1] - pts[(i + 1) % len(pts)][0] * pts[i][1] for i in range(len(pts)))) / 2


def contains(pts):
    inside = False
    for i in range(len(pts)):
        (x1, y1), (x2, y2) = pts[i], pts[(i + 1) % len(pts)]
        if (y1 > 0) != (y2 > 0) and 0 < (x2 - x1) * (0 - y1) / (y2 - y1) + x1:
            inside = not inside
    return inside


def edge_dist(pts):
    best = 1e9
    for i in range(len(pts)):
        (x1, y1), (x2, y2) = pts[i], pts[(i + 1) % len(pts)]
        dx, dy = x2 - x1, y2 - y1
        t = 0 if dx == dy == 0 else max(0, min(1, -(x1 * dx + y1 * dy) / (dx * dx + dy * dy)))
        best = min(best, math.hypot(x1 + t * dx, y1 + t * dy))
    return best


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    ap.add_argument("--zoom", type=int, default=19)
    a = ap.parse_args()
    rr.Z = a.zoom
    suffix = "" if a.zoom == 19 else f"_z{a.zoom}"
    pins = {k: v for k, v in json.loads((REV / "open_v3_pins.json").read_text(encoding="utf-8")).items() if k[0] != "_"}
    rows = {str(r["i"]): r for r in json.loads((REV / "open_v3.json").read_text(encoding="utf-8"))}
    blds = json.loads((REV / "open_v3_buildings.json").read_text(encoding="utf-8"))
    cpath, mpath = REV / "open_v3_candidates.json", REV / "open_v3_sheetmeta.json"
    cands = json.loads(cpath.read_text(encoding="utf-8")) if cpath.exists() else {}
    meta = json.loads(mpath.read_text(encoding="utf-8")) if mpath.exists() else {}
    only = {x for x in a.only.split(",") if x}
    (REV / "open_img").mkdir(exist_ok=True)
    for k, p in pins.items():
        if (only and k not in only) or k not in blds:
            continue
        lat, lon = p["lat"], p["lon"]
        cl = []
        for b in blds[k]:
            for ring in rings_of(b["wkt"]):
                pts = xy(ring, lat, lon)
                inside = contains(pts)
                cl.append({"id": b["id"], "src": b["src"], "ring": [[round(la, 7), round(lo, 7)] for la, lo in ring],
                           "contains": inside, "dist_m": 0.0 if inside else round(edge_dist(pts), 1), "area_m2": round(area(pts))})
        cl.sort(key=lambda c: (c["dist_m"], c["area_m2"]))
        for n, c in enumerate(cl, 1):
            c["n"] = n
        cands[k] = cl
        cx, cy = rr.world_px(lat, lon)
        tx, ty = int(cx // 256), int(cy // 256)
        img = Image.new("RGB", (768, 768))
        try:
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    img.paste(rr.tile(tx + dx, ty + dy), ((dx + 1) * 256, (dy + 1) * 256))
        except Exception as e:
            print("tile err", k, str(e)[:120], flush=True)
            continue
        ox, oy = (tx - 1) * 256, (ty - 1) * 256
        left, top = int(cx - ox - 320), int(cy - oy - 320)
        img = img.crop((left, top, left + 640, top + 640)).resize((1024, 1024), Image.LANCZOS)
        kk = 1024 / 640
        meta[k + suffix] = {"z": a.zoom, "ox": ox, "oy": oy, "left": left, "top": top, "k": kk}

        def px(la, lo):
            x, y = rr.world_px(la, lo)
            return ((x - ox - left) * kk, (y - oy - top) * kk)

        d = ImageDraw.Draw(img)
        f1, f2, f3 = rr.font(24), rr.font(15), rr.font(17)
        for g in range(128, 1024, 128):
            d.line((g, 0, g, 1024), fill=(170, 170, 170), width=1)
            d.line((0, g, 1024, g), fill=(170, 170, 170), width=1)
            rr.label(d, (g, 10), str(g), (220, 220, 220), f2)
            rr.label(d, (16, g), str(g), (220, 220, 220), f2)
        for c in cl:
            pts = [px(la, lo) for la, lo in c["ring"]]
            d.line(pts + [pts[0]], fill=(0, 255, 60) if c["contains"] else (255, 230, 0), width=4 if c["contains"] else 3)
        for c in cl[:14]:
            pts = [px(la, lo) for la, lo in c["ring"]]
            mx, my = sum(q[0] for q in pts) / len(pts), sum(q[1] for q in pts) / len(pts)
            if 0 <= mx <= 1024 and 0 <= my <= 1024:
                rr.label(d, (mx, my), str(c["n"]), (255, 230, 0), f1)
        x, y = px(lat, lon)
        d.line((x - 16, y, x + 16, y), fill="red", width=4)
        d.line((x, y - 16, x, y + 16), fill="red", width=4)
        mpp = 156543.03392 * math.cos(math.radians(lat)) / 2 ** a.zoom / kk
        d.line((30, 1000, 30 + 25 / mpp, 1000), fill="white", width=5)
        rr.label(d, (30 + 12.5 / mpp, 980), "25 m", "white", f2)
        r = rows[k]
        lines = [f"#{k} [{r['tier']}] {r['name']} | {r['addr']} | {r['rep']} | was {r['cls']}",
                 f"pin: {p['basis']} -> {p.get('matched_name') or ''} | {p.get('matched_address') or ''}",
                 "bldgs n: dist/area: " + ", ".join(f"{c['n']}: {c['dist_m']}/{c['area_m2']}" for c in cl[:10])]
        sheet = Image.new("RGB", (1024, 1024 + 24 * len(lines) + 8), "white")
        sheet.paste(img, (0, 0))
        ds = ImageDraw.Draw(sheet)
        for n, ln in enumerate(lines):
            ds.text((8, 1028 + 24 * n), ln[:128], font=f3, fill="black")
        sheet.save(REV / "open_img" / f"{int(k):03d}{suffix}.png")
        print(k, len(cl), "bldgs; contains:", [c["n"] for c in cl if c["contains"]], flush=True)
    cpath.write_text(json.dumps(cands), encoding="utf-8")
    mpath.write_text(json.dumps(meta), encoding="utf-8")


if __name__ == "__main__":
    main()
