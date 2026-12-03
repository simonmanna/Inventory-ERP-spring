"""Draws the product pictures DEMO has no photo for (blocks, pavers, ready-mix, sand, transport) and copies the granite
and aggregate photos from ../granite/images. Pillow only. Output: images/<name>.jpg (800 x 800)."""
import os
import random
import shutil

from PIL import Image, ImageDraw, ImageFilter, ImageFont

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "images")
SRC = os.path.join(HERE, "..", "granite", "images")
S = 800

# product image name -> photo in ../granite/images (MENA's own photos, used for the DEMO granite catalogue)
PHOTOS = {"royal-red": "16", "dragon-fire": "1", "viscount-white": "3", "gray-wave": "10", "spotted-green": "2",
          "spotted-black-brown": "8", "spotted-green-black": "4", "skirting": "13", "aggregate": "6",
          "cutting": "5", "molding": "9"}


def font(size):
    for f in ("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", "/usr/share/fonts/dejavu/DejaVuSans-Bold.ttf"):
        if os.path.exists(f):
            return ImageFont.truetype(f, size)
    return ImageFont.load_default()


def canvas(top=(226, 232, 240), bottom=(203, 213, 225)):
    im = Image.new("RGB", (S, S))
    d = ImageDraw.Draw(im)
    for y in range(S):
        t = y / S
        d.line([(0, y), (S, y)], fill=tuple(int(a + (b - a) * t) for a, b in zip(top, bottom)))
    return im, d


def caption(d, text, sub=None):
    d.rectangle([0, S - 120, S, S], fill=(15, 23, 42))
    d.text((40, S - 105), text, font=font(44), fill="white")
    if sub:
        d.text((40, S - 50), sub, font=font(26), fill=(148, 163, 184))


def speckle(im, box, n, rng, base=(150, 150, 150), spread=30):
    d = ImageDraw.Draw(im)
    x0, y0, x1, y1 = box
    for _ in range(n):
        x, y = rng.randint(x0, x1), rng.randint(y0, y1)
        c = max(0, min(255, base[0] + rng.randint(-spread, spread)))
        d.point((x, y), fill=(c, c, c - 4))


def block(hollow, label):
    """Isometric concrete block, 450 x 225 face; hollow ones show two cores on top."""
    rng = random.Random(label)
    im, d = canvas()
    ox, oy, w, h, dep = 140, 330, 430, 230, 200  # front face origin and sizes; depth drawn at 30 degrees
    dx, dy = int(dep * 0.87), int(dep * 0.5)
    front = [(ox, oy), (ox + w, oy), (ox + w, oy + h), (ox, oy + h)]
    top = [(ox, oy), (ox + dx, oy - dy), (ox + w + dx, oy - dy), (ox + w, oy)]
    side = [(ox + w, oy), (ox + w + dx, oy - dy), (ox + w + dx, oy + h - dy), (ox + w, oy + h)]
    d.polygon([(p[0] + 18, p[1] + 26) for p in front + side[2:]], fill=(148, 163, 184))  # shadow
    d.polygon(front, fill=(160, 160, 155))
    d.polygon(top, fill=(190, 190, 185))
    d.polygon(side, fill=(128, 128, 124))
    if hollow:
        for i in range(2):
            cx = ox + dx * 0.5 + w * (0.27 + 0.46 * i)
            cy = oy - dy * 0.5
            rw, rh = w * 0.15, dy * 0.32
            core = [(cx - rw, cy), (cx - rw + rh * 0.9, cy - rh), (cx + rw + rh * 0.9, cy - rh), (cx + rw, cy)]
            d.polygon([(p[0], p[1] + rh * 0.5) for p in core], fill=(70, 70, 68))
    speckle(im, (ox, oy - dy, ox + w + dx, oy + h), 9000, rng)
    im = im.filter(ImageFilter.SMOOTH)
    d = ImageDraw.Draw(im)
    caption(d, label, "Concrete block - sold per piece or per m² of wall")
    return im


def pavers(label):
    rng = random.Random(label)
    im, d = canvas((214, 211, 209), (168, 162, 158))
    colours = [(120, 120, 118), (150, 72, 60), (95, 95, 93)]
    pw, ph = 90, 45
    for r in range(-2, 16):
        for c in range(-2, 12):
            x = c * pw + (pw // 2 if r % 2 else 0)
            y = r * ph
            col = rng.choice(colours)
            d.rectangle([x + 3, y + 3, x + pw - 3, y + ph - 3], fill=col)
            d.line([(x + 3, y + ph - 3), (x + pw - 3, y + ph - 3)], fill=(60, 60, 60), width=2)
    speckle(im, (0, 0, S, S - 120), 15000, rng, (130, 130, 130), 40)
    caption(d, label, "Interlocking pavers - sold per m² or per piece")
    return im


def heap(label, colour, sub):
    rng = random.Random(label)
    im, d = canvas((191, 219, 254), (226, 232, 240))
    d.rectangle([0, 520, S, S], fill=(161, 161, 150))
    pts = [(60, 640)] + [(60 + i * 34, 640 - int(330 * (1 - ((i - 10) / 10) ** 2))) for i in range(1, 20)] + [(740, 640)]
    d.polygon(pts, fill=colour)
    for _ in range(26000):
        x, y = rng.randint(60, 740), rng.randint(300, 640)
        if d.im.getpixel((x, y)) == colour:
            k = rng.randint(-26, 26)
            d.point((x, y), fill=tuple(max(0, min(255, c + k)) for c in colour))
    caption(d, label, sub)
    return im


def mixer(label):
    im, d = canvas((191, 219, 254), (241, 245, 249))
    d.rectangle([0, 600, S, S], fill=(120, 113, 108))
    d.rounded_rectangle([90, 420, 700, 540], 16, fill=(30, 64, 175))          # chassis
    d.rounded_rectangle([540, 300, 700, 470], 18, fill=(37, 99, 235))         # cab
    d.rectangle([565, 325, 680, 390], fill=(191, 219, 254))                   # window
    d.ellipse([110, 250, 520, 470], fill=(226, 232, 240), outline=(100, 116, 139), width=6)  # drum
    for i in range(5):
        d.arc([110 + i * 40, 250, 520 - i * 10, 470], 200, 340, fill=(234, 88, 12), width=10)
    for x in (170, 330, 600):
        d.ellipse([x - 50, 500, x + 50, 600], fill=(30, 30, 30))
        d.ellipse([x - 22, 528, x + 22, 572], fill=(148, 163, 184))
    caption(d, label, "Delivered by truck mixer - measured in m²")
    return im


def truck(label):
    im, d = canvas((191, 219, 254), (241, 245, 249))
    d.rectangle([0, 600, S, S], fill=(120, 113, 108))
    d.polygon([(90, 300), (520, 300), (500, 500), (110, 500)], fill=(234, 179, 8))   # tipper body
    d.polygon([(130, 300), (480, 300), (430, 250), (180, 250)], fill=(120, 120, 118))  # load
    d.rounded_rectangle([530, 330, 710, 500], 18, fill=(220, 38, 38))                 # cab
    d.rectangle([560, 355, 690, 420], fill=(191, 219, 254))
    d.rectangle([90, 500, 710, 530], fill=(40, 40, 40))
    for x in (170, 300, 620):
        d.ellipse([x - 52, 500, x + 52, 604], fill=(30, 30, 30))
        d.ellipse([x - 22, 530, x + 22, 574], fill=(148, 163, 184))
    caption(d, label, "Delivery per truck trip, priced by zone")
    return im


def main():
    os.makedirs(OUT, exist_ok=True)
    for name, src in PHOTOS.items():
        shutil.copyfile(os.path.join(SRC, f"{src}.jpg"), os.path.join(OUT, f"{name}.jpg"))
    drawn = {"hollow-block": block(True, "Hollow Block"), "solid-block": block(False, "Solid Block"),
             "pavement": pavers("Pavement"), "ready-mix": mixer("Ready-Mix Concrete"),
             "white-sand": heap("White Sand", (236, 226, 198), "Washed white sand - per tonne or m³"),
             "transport": truck("Transport")}
    for name, im in drawn.items():
        im.save(os.path.join(OUT, f"{name}.jpg"), quality=88)
    print("images:", sorted(os.listdir(OUT)))


if __name__ == "__main__":
    main()
