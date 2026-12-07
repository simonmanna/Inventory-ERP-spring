"""Download the product photos from Open Food Facts by barcode into images/<code>.jpg (600x600, white square).

Run once on a machine with internet access; the images are committed, so run.py needs no network. Open Food Facts
images are licensed CC BY-SA 3.0; images/CREDITS.md lists the source page of each.
Usage: python3 fetch_images.py [--force]
"""
import io
import json
import os
import sys
import time
import urllib.request

from PIL import Image, ImageChops, ImageOps

import data as D

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "images")
UA = {"User-Agent": "erp-demo-seeder/1.0"}
SIZE, BOX = 600, 540


def get(url):
    for attempt in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r:
                return r.read()
        except Exception:  # noqa: BLE001 - network hiccups: retry, then give up on this image
            time.sleep(3 * (attempt + 1))
    return None


def square(raw):
    img = ImageOps.exif_transpose(Image.open(io.BytesIO(raw))).convert("RGB")
    # trim a near-white studio background so a small bottle fills the tile
    diff = ImageChops.difference(img, Image.new("RGB", img.size, "white")).convert("L").point(lambda v: 255 if v > 40 else 0)
    box = diff.getbbox()
    if box and (box[2] - box[0]) * (box[3] - box[1]) < 0.9 * img.width * img.height:
        pad = int(0.04 * max(box[2] - box[0], box[3] - box[1]))
        img = img.crop((max(0, box[0] - pad), max(0, box[1] - pad), min(img.width, box[2] + pad),
                        min(img.height, box[3] + pad)))
    img.thumbnail((BOX, BOX), Image.LANCZOS)
    canvas = Image.new("RGB", (SIZE, SIZE), "white")
    canvas.paste(img, ((SIZE - img.width) // 2, (SIZE - img.height) // 2))
    out = io.BytesIO()
    canvas.save(out, "JPEG", quality=86, optimize=True)
    return out.getvalue()


def main():
    force = "--force" in sys.argv
    os.makedirs(OUT, exist_ok=True)
    wanted = [(p[0], p[1], D.IMAGE_FROM.get(p[0], p[3])) for p in D.P] + [(c, n, sizes[1][1]) for c, n, _, _, sizes in D.SIZED]
    credits = ["# Product photo credits", "",
               "Photos from [Open Food Facts](https://world.openfoodfacts.org), licensed "
               "[CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/). Resized and padded to a white "
               "600 x 600 square. Brand names and labels belong to their owners; used here only to show the products "
               "a demo shop sells.", "", "| File | Product | Source |", "|---|---|---|"]
    missing = []
    for code, name, barcode in wanted:
        path = os.path.join(OUT, code + ".jpg")
        src = f"https://world.openfoodfacts.org/product/{barcode}"
        credits.append(f"| {code}.jpg | {name} | [{barcode}]({src}) |")
        if os.path.exists(path) and not force:
            continue
        meta = get(f"https://world.openfoodfacts.org/api/v2/product/{barcode}.json?fields=image_front_url")
        url = meta and (json.loads(meta).get("product") or {}).get("image_front_url")
        raw = url and (get(url.replace(".400.jpg", ".full.jpg")) or get(url))
        if not raw:
            missing.append(code)
            continue
        with open(path, "wb") as f:
            f.write(square(raw))
        print("saved", code, flush=True)
        time.sleep(0.5)
    with open(os.path.join(OUT, "CREDITS.md"), "w") as f:
        f.write("\n".join(credits) + "\n")
    if missing:
        raise SystemExit(f"No photo for {missing}")


if __name__ == "__main__":
    main()
