"""Stage 2 of the satellite review: render one evidence sheet per site in review/candidates.json.

Each sheet = Esri World Imagery (zoom 19) centred on the current pin, with
  P (red)    current pin            O (blue)  original geocode
  yellow     Microsoft building outlines, numbered nearest-first
  green      the building the pipeline currently uses
  cyan a-h   nearest Overture places (names listed under the image)
Network: imagery tiles + Overture places (cached under review/). No output is modified.

    <venv with duckdb+pillow>/python review_render.py [--only N,N] [--budget-s 520]
"""
import argparse
import io
import json
import math
import os
import re
import time
import urllib.request
from pathlib import Path

import duckdb
from PIL import Image, ImageDraw, ImageFont

HERE = Path(__file__).parent
REV = HERE / {"v4": "review", "v5": "review_v5"}[os.environ.get("EC_REVIEW_SET", "v4")]
Z = 19
RELEASE = "2026-11-18.0"
TILE = "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
SCALE = 4 / 3  # 768 -> 1024


def world_px(lat, lon):
    n = 256 * 2 ** Z
    x = (lon + 180) / 360 * n
    y = (1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * n
    return x, y


def tile(x, y):
    p = REV / "tiles" / f"{Z}_{x}_{y}.jpg"
    if not p.exists():
        p.parent.mkdir(parents=True, exist_ok=True)
        req = urllib.request.Request(TILE.format(z=Z, x=x, y=y), headers={"User-Agent": "field-visit-tracker/0.1 (internal review)"})
        p.write_bytes(urllib.request.urlopen(req, timeout=30).read())
        time.sleep(0.05)
    return Image.open(io.BytesIO(p.read_bytes())).convert("RGB")


def font(sz):
    try:
        return ImageFont.truetype("arialbd.ttf", sz)
    except OSError:
        return ImageFont.load_default()


def label(d, xy, text, fill, f):
    x, y = xy
    for dx in (-2, 0, 2):
        for dy in (-2, 0, 2):
            d.text((x + dx, y + dy), text, font=f, fill="black", anchor="mm")
    d.text((x, y), text, font=f, fill=fill, anchor="mm")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    ap.add_argument("--budget-s", type=float, default=520)
    a = ap.parse_args()
    cands = json.loads((REV / "candidates.json").read_text(encoding="utf-8"))
    cands.sort(key=lambda s: ("ABCO".index(s["tier"]) if s["tier"] else 4, s["rep_id"], s["name"]))
    pc_path = REV / "places.json"
    pc = json.loads(pc_path.read_text(encoding="utf-8")) if pc_path.exists() else {}
    only = {int(x) for x in a.only.split(",") if x}
    con = None
    (REV / "img").mkdir(parents=True, exist_ok=True)
    t0 = time.time()
    index = []
    for i, s in enumerate(cands, 1):
        slug = re.sub(r"[^a-z0-9]+", "-", s["name"].lower()).strip("-")[:30]
        out = REV / "img" / f"{i:03d}_{s['tier']}_{s['rep_id']}_{slug}.png"
        index.append({"i": i, "site_id": s["site_id"], "img": out.name})
        if (only and i not in only) or (out.exists() and not only):
            continue
        if time.time() - t0 > a.budget_s:
            continue
        if s["site_id"] not in pc:
            if con is None:
                con = duckdb.connect()
                con.execute("INSTALL httpfs; LOAD httpfs; SET s3_region='us-west-2';")
            dlat = 0.0011
            dlon = dlat / math.cos(math.radians(s["lat"]))
            rows = con.execute(
                f"select names.primary, addresses[1].freeform, bbox.xmin, bbox.ymin, basic_category "
                f"from read_parquet('s3://overturemaps-us-west-2/release/{RELEASE}/theme=places/type=place/*') "
                f"where bbox.xmin between {s['lon'] - dlon} and {s['lon'] + dlon} "
                f"and bbox.ymin between {s['lat'] - dlat} and {s['lat'] + dlat}").fetchall()
            pc[s["site_id"]] = [list(r) for r in rows]
            pc_path.write_text(json.dumps(pc), encoding="utf-8")
        cx, cy = world_px(s["lat"], s["lon"])
        tx, ty = int(cx // 256), int(cy // 256)
        img = Image.new("RGB", (768, 768))
        try:
            for dx in (-1, 0, 1):
                for dy in (-1, 0, 1):
                    img.paste(tile(tx + dx, ty + dy), ((dx + 1) * 256, (dy + 1) * 256))
        except Exception as e:
            print("tile err", i, s["name"], str(e)[:120], flush=True)
            continue
        ox, oy = (tx - 1) * 256, (ty - 1) * 256
        # re-centre on the pin
        left, top = cx - ox - 320, cy - oy - 320
        img = img.crop((int(left), int(top), int(left) + 640, int(top) + 640)).resize((1024, 1024), Image.LANCZOS)
        k = 1024 / 640

        def px(lat, lon):
            x, y = world_px(lat, lon)
            return ((x - ox - int(left)) * k, (y - oy - int(top)) * k)

        d = ImageDraw.Draw(img)
        f1, f2 = font(26), font(20)
        for c in s["candidates"]:
            d.line([px(la, lo) for la, lo in c["ring"]], fill=(255, 230, 0), width=3)
        if s["chosen"]:
            ring = s["chosen"] + [s["chosen"][0]]
            d.line([px(la, lo) for la, lo in ring], fill=(0, 255, 60), width=5)
        for c in s["candidates"]:
            label(d, px(*c["inner"]), str(c["n"]), (255, 230, 0), f1)
        places = sorted(pc[s["site_id"]], key=lambda r: (r[3] - s["lat"]) ** 2 + ((r[2] - s["lon"]) * math.cos(math.radians(s["lat"]))) ** 2)
        legend = []
        for j, r in enumerate(places[:10]):
            x, y = px(r[3], r[2])
            if not (0 <= x <= 1024 and 0 <= y <= 1024):
                continue
            ch = "abcdefghij"[j]
            d.ellipse((x - 6, y - 6, x + 6, y + 6), fill=(0, 255, 255), outline="black")
            label(d, (x + 16, y - 14), ch, (0, 255, 255), f2)
            legend.append(f"{ch}: {r[0]} | {r[1] or ''} | {r[4] or ''}")
        x, y = px(s["orig_lat"], s["orig_lon"])
        if 0 <= x <= 1024 and 0 <= y <= 1024:
            d.ellipse((x - 9, y - 9, x + 9, y + 9), outline=(60, 140, 255), width=4)
            label(d, (x, y - 24), "O", (60, 140, 255), f1)
        x, y = px(s["lat"], s["lon"])
        d.line((x - 16, y, x + 16, y), fill="red", width=4)
        d.line((x, y - 16, x, y + 16), fill="red", width=4)
        label(d, (x + 22, y + 22), "P", "red", f1)
        mpp = 156543.03392 * math.cos(math.radians(s["lat"])) / 2 ** Z / k
        d.line((30, 1000, 30 + 25 / mpp, 1000), fill="white", width=5)
        label(d, (30 + 12.5 / mpp, 980), "25 m", "white", f2)
        r = s["resolve"]
        head = [f"#{i} [{s['tier']}] {s['name']} | {s['address']} {s['city']} {s['state']} | {s['rep_id']} | {s['class']}",
                f"pin source: {r.get('method')} {r.get('why') or ''} -> {r.get('matched_name') or ''} | {r.get('matched_address') or ''} | moved {r.get('moved_m')} m",
                "buildings (n: dist m / area m2): " + ", ".join(f"{c['n']}: {c['dist_m']}/{c['area_m2']}" for c in s["candidates"][:12])]
        lines = head + legend
        sheet = Image.new("RGB", (1024, 1024 + 24 * len(lines) + 10), "white")
        sheet.paste(img, (0, 0))
        ds = ImageDraw.Draw(sheet)
        f3 = font(17)
        for n, ln in enumerate(lines):
            ds.text((8, 1030 + 24 * n), ln[:125], font=f3, fill="black")
        sheet.save(out)
    (REV / "index.json").write_text(json.dumps(index, indent=1), encoding="utf-8")
    done = sum((REV / "img" / x["img"]).exists() for x in index)
    print(f"rendered {done}/{len(index)}")


if __name__ == "__main__":
    main()
