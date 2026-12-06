"""Re-check sheets for the Nov 23 pass rows, drawn from the BUILT output (output_reviewed_v4).

Red cross = final pin, green = final footprint as written to sites.json, orange circle = 25 m
inside radius for rows with no outline. One PNG per row in review/open_recheck/, plus montages.

    <venv with pillow>/python open_recheck.py [--only i,i]
"""
import argparse
import json
import math
from pathlib import Path

from PIL import Image, ImageDraw

import review_render as rr

HERE = Path(__file__).parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    a = ap.parse_args()
    only = {x for x in a.only.split(",") if x}
    ov = json.loads((HERE / "input" / "manual_overrides_v4.json").read_text(encoding="utf-8"))
    by = {s["site_id"]: s for s in json.loads((HERE / "output_reviewed_v4" / "sites.json").read_text(encoding="utf-8"))}
    out = HERE / "review" / "open_recheck"
    out.mkdir(exist_ok=True)
    tiles = []
    for sid, o in sorted(ov.items(), key=lambda kv: kv[1]["i"]):
        if o.get("pass") != "2026-11-23" or (only and str(o["i"]) not in only):
            continue
        s = by[sid]
        cx, cy = rr.world_px(s["lat"], s["lon"])
        tx, ty = int(cx // 256), int(cy // 256)
        img = Image.new("RGB", (768, 768))
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                img.paste(rr.tile(tx + dx, ty + dy), ((dx + 1) * 256, (dy + 1) * 256))
        ox, oy = (tx - 1) * 256, (ty - 1) * 256
        left, top = int(cx - ox - 320), int(cy - oy - 320)
        img = img.crop((left, top, left + 640, top + 640))
        k = 1.0

        def px(lat, lon):
            x, y = rr.world_px(lat, lon)
            return ((x - ox - left) * k, (y - oy - top) * k)

        d = ImageDraw.Draw(img)
        x, y = px(s["lat"], s["lon"])
        if s["footprint"]:
            d.line([px(la, lo) for la, lo in s["footprint"] + [s["footprint"][0]]], fill=(0, 255, 60), width=4)
        else:
            mpp = 156543.03392 * math.cos(math.radians(s["lat"])) / 2 ** rr.Z
            r = s["inside_radius_m"] / mpp
            d.ellipse((x - r, y - r, x + r, y + r), outline=(255, 150, 0), width=4)
        d.line((x - 12, y, x + 12, y), fill="red", width=3)
        d.line((x, y - 12, x, y + 12), fill="red", width=3)
        rr.label(d, (320, 16), f"#{o['i']} {s['name']}"[:46], "white", rr.font(20))
        rr.label(d, (320, 622), f"{o['verdict']} | {s['footprint_quality']} | {(s['footprint_source'] or 'radius')[:28]}", "white", rr.font(17))
        img.save(out / f"{o['i']:03d}.png")
        tiles.append((o["i"], img))
    for n in range(0, len(tiles), 9):
        sheet = Image.new("RGB", (1920, 1920))
        for j, (_, im) in enumerate(tiles[n:n + 9]):
            sheet.paste(im, ((j % 3) * 640, (j // 3) * 640))
        sheet.save(out / f"montage_{n // 9 + 1}.png")
    print("rendered", len(tiles), "montages", math.ceil(len(tiles) / 9))


if __name__ == "__main__":
    main()
