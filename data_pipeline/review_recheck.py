"""Re-check sheets for pins set by the second-pass lookup or an Overture place point.

Draws the final pin (red P) and final footprint (green) from output_reviewed on imagery.
    <venv with pillow>/python review_recheck.py
"""
import json
import os
from pathlib import Path

from PIL import Image, ImageDraw

import review_render as rr

HERE = Path(__file__).parent
# Default = v4. EC_REVIEW_SET=v5 = the rows added for the all-US list.
CFG = {"v4": ("input/manual_overrides.json", "output_reviewed", "review"),
       "v5": ("input/manual_overrides_v5.json", "output_v5_new_reviewed", "review_v5")}[os.environ.get("EC_REVIEW_SET", "v4")]


def main():
    ov = json.loads((HERE / CFG[0]).read_text(encoding="utf-8"))
    by = {s["site_id"]: s for s in json.loads((HERE / CFG[1] / "sites.json").read_text(encoding="utf-8"))}
    out = HERE / CFG[2] / "recheck"
    out.mkdir(exist_ok=True)
    for sid, o in ov.items():
        if not (o["basis"].startswith(("second_pass", "gmaps")) or o["verdict"].startswith("pl ")):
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
        img = img.crop((left, top, left + 640, top + 640)).resize((1024, 1024), Image.LANCZOS)
        k = 1024 / 640

        def px(lat, lon):
            x, y = rr.world_px(lat, lon)
            return ((x - ox - left) * k, (y - oy - top) * k)

        d = ImageDraw.Draw(img)
        if s["footprint"]:
            d.line([px(la, lo) for la, lo in s["footprint"] + [s["footprint"][0]]], fill=(0, 255, 60), width=5)
        x, y = px(s["lat"], s["lon"])
        d.line((x - 16, y, x + 16, y), fill="red", width=4)
        d.line((x, y - 16, x, y + 16), fill="red", width=4)
        rr.label(d, (512, 24), f"#{o['i']} {s['name']} | {s['address']} | {o.get('matched_name')} | {s['footprint_quality']}"[:90], "white", rr.font(20))
        img.save(out / f"{o['i']:03d}.png")
        print(o["i"], s["name"])


if __name__ == "__main__":
    main()
