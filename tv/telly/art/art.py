"""telly's launcher icon and banner, drawn here, into src/main/res/.

    uv run --with pillow python tv/telly/art/art.py

A warm old-TV set (rounded screen, two rabbit-ear antennas) in telly's accent colour, on
the grey of Fire TV's app tiles so the square icon doesn't show as a square. The banner adds the name in Ember, read from homehub's copy
(/usr/local/share/ember); the font itself never goes in the repo.
"""

from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

RES = Path(__file__).resolve().parent.parent / "src/main/res"
GROUND = (21, 21, 26)
TILE = (90, 90, 90)  # Fire TV's app-tile grey
ACCENT = (255, 164, 59)
SCREEN = (44, 40, 46)
EMBER = Path("/usr/local/share/ember/ember-display-700.ttf")
SCALE = 4  # drawn large, then scaled down, for smooth edges


def tv(draw: ImageDraw.ImageDraw, cx: float, cy: float, size: float) -> None:
    """The set, centred on (cx, cy), ``size`` wide."""
    w, h = size, size * 0.72
    left, top = cx - w / 2, cy - h / 2 + size * 0.08
    stroke = size * 0.07
    for dx in (-1, 1):  # rabbit ears
        draw.line([(cx, top), (cx + dx * w * 0.24, top - h * 0.36)], fill=ACCENT,
                  width=round(stroke * 0.8))
    draw.ellipse([cx - stroke, top - stroke * 0.9, cx + stroke, top + stroke * 0.9], fill=ACCENT)
    draw.rounded_rectangle([left, top, left + w, top + h], radius=size * 0.16, fill=ACCENT)
    inset = stroke * 1.2
    draw.rounded_rectangle([left + inset, top + inset, left + w * 0.76, top + h - inset],
                           radius=size * 0.1, fill=SCREEN)
    for i in range(2):  # the knobs
        ky = top + h * (0.32 + i * 0.34)
        kx = left + w * 0.88
        r = size * 0.045
        draw.ellipse([kx - r, ky - r, kx + r, ky + r], fill=GROUND)


def icon(px: int) -> Image.Image:
    big = Image.new("RGB", (px * SCALE, px * SCALE), TILE)
    tv(ImageDraw.Draw(big), px * SCALE / 2, px * SCALE / 2, px * SCALE * 0.62)
    return big.resize((px, px), Image.LANCZOS)


def banner(w: int, h: int) -> Image.Image:
    big = Image.new("RGB", (w * SCALE, h * SCALE), TILE)
    draw = ImageDraw.Draw(big)
    tv(draw, w * SCALE * 0.27, h * SCALE * 0.5, h * SCALE * 0.62)
    font = ImageFont.truetype(str(EMBER), round(h * SCALE * 0.3))
    draw.text((w * SCALE * 0.47, h * SCALE * 0.5), "telly", font=font, fill=ACCENT, anchor="lm")
    return big.resize((w, h), Image.LANCZOS)


if __name__ == "__main__":
    for folder, px in (("mipmap-xhdpi", 96), ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)):
        (RES / folder).mkdir(parents=True, exist_ok=True)
        icon(px).save(RES / folder / "ic_telly.png", optimize=True)
    for folder, scale in (("drawable-xhdpi", 1), ("drawable-xxxhdpi", 2)):
        (RES / folder).mkdir(parents=True, exist_ok=True)
        banner(320 * scale, 180 * scale).save(RES / folder / "banner.png", optimize=True)
    print("drawn into", RES)
