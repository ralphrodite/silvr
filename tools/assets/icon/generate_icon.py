"""Generate Silvr's adaptive Android launcher icon and preview image.

Usage:
    python -I tools/assets/icon/generate_icon.py app/src/main/res docs/media

Requires Pillow (`pip install pillow`). Writes:
  - mipmap-*dpi/ic_launcher_foreground.png  translucent glass film canister
  - drawable/ic_launcher_background.xml     dark gradient adaptive background
  - drawable/ic_launcher_monochrome.xml     themed monochrome vector layer
  - <docs_dir>/icon.png                     rounded preview icon
"""
import math
import sys
from pathlib import Path
from PIL import Image, ImageChops, ImageDraw, ImageFilter

S = 1024
TOP, BOTTOM = (40, 42, 46), (6, 6, 8)
GLASS, OPACITY, LEADER = (242, 244, 248), 0.34, 0.52
SC, GX, GY = 1.15, 0.535, 0.5325


class Look:
    def __init__(self, bg, glass, opacity, highlight, hairline, shadow):
        self.bg = bg
        self.glass = glass
        self.opacity = opacity
        self.highlight = highlight
        self.hairline = hairline
        self.shadow = shadow


def solid(rgb, s=S):
    return Image.new("RGB", (s, s), rgb)


def paint(base, rgb, mask):
    return Image.composite(solid(rgb, base.size[0]), base, mask)


def scale_mask(mask, factor):
    return mask.point(lambda v: int(min(255, v * factor)))


def shape(fn, s=S, ss=3):
    m = Image.new("L", (s * ss, s * ss), 0)
    fn(ImageDraw.Draw(m), s * ss / S)
    return m.resize((s, s), Image.LANCZOS)


def vgrad(top, bottom, s=S):
    return Image.composite(
        solid(bottom, s),
        solid(top, s),
        Image.linear_gradient("L").resize((s, s), Image.BICUBIC),
    )


def squircle(s=S, n=5.0):
    def fn(d, f):
        w = S * f
        pts = []
        for i in range(720):
            t = 2 * math.pi * i / 720
            c, si = math.cos(t), math.sin(t)
            pts.append((
                w / 2 + math.copysign(abs(c) ** (2 / n), c) * w / 2,
                w / 2 + math.copysign(abs(si) ** (2 / n), si) * w / 2,
            ))
        d.polygon(pts, fill=255)
    return shape(fn, s)


def rounded(mask, r):
    return (
        mask.filter(ImageFilter.GaussianBlur(r))
        .point(lambda v: 255 if v > 127 else 0)
        .filter(ImageFilter.GaussianBlur(1))
    )


def refract(bg, mask, edge=0.04, bend=0.035, s=S):
    h = mask.filter(ImageFilter.GaussianBlur(edge * s)).tobytes()
    mb = mask.tobytes()
    src = bg.tobytes()
    out = bytearray(src)
    x0, y0, x1, y1 = mask.getbbox()
    factor = bend * s * 4 / 255.0
    for y in range(max(1, y0), min(s - 1, y1)):
        row = y * s
        for x in range(max(1, x0), min(s - 1, x1)):
            if mb[row + x] < 6:
                continue
            e = (255 - h[row + x]) / 255.0
            sx = x - (h[row + x + 1] - h[row + x - 1]) * factor * e
            sy = y - (h[row + s + x] - h[row - s + x]) * factor * e
            i = (min(s - 1, max(0, int(sy))) * s + min(s - 1, max(0, int(sx)))) * 3
            o = (row + x) * 3
            out[o:o + 3] = src[i:i + 3]
    return Image.frombytes("RGB", (s, s), bytes(out))


def glass_layer(img, m, look, opacity=None, colour=None):
    a = look.opacity if opacity is None else opacity
    col = look.glass if colour is None else colour
    sh = ImageChops.offset(m.filter(ImageFilter.GaussianBlur(S * 0.018)), 0, int(S * 0.016))
    under = paint(img, (0, 0, 0), scale_mask(ImageChops.subtract(sh, m), look.shadow))
    through = Image.blend(refract(img, m), solid(col), a)
    out = Image.composite(through, under, m)
    top = ImageChops.subtract(m, ImageChops.offset(m, 0, int(S * 0.012))).filter(ImageFilter.GaussianBlur(S * 0.0025))
    out = paint(out, (255, 255, 255), scale_mask(top, look.highlight))
    inner_top = ImageChops.multiply(
        m,
        ImageChops.subtract(m, ImageChops.offset(m, 0, int(S * 0.06))).filter(ImageFilter.GaussianBlur(S * 0.022)),
    )
    out = paint(out, (255, 255, 255), scale_mask(inner_top, 0.20))
    low = ImageChops.subtract(m, ImageChops.offset(m, 0, int(-S * 0.008))).filter(ImageFilter.GaussianBlur(S * 0.003))
    out = paint(out, (255, 255, 255), scale_mask(low, look.highlight * 0.45))
    thick = ImageChops.multiply(
        m,
        ImageChops.subtract(m, ImageChops.offset(m, 0, int(-S * 0.04))).filter(ImageFilter.GaussianBlur(S * 0.02)),
    )
    out = paint(out, (0, 0, 0), scale_mask(thick, 0.12))
    hair = ImageChops.subtract(m, m.filter(ImageFilter.MinFilter(5)))
    return paint(out, look.hairline, scale_mask(hair, 0.30))


def tx(u):
    return S * (0.5 + (u - GX) * SC)


def ty(v):
    return S * (0.5 + (v - GY) * SC)


def rr(u0, v0, u1, v1, r):
    return lambda d, f: d.rounded_rectangle(
        (f * tx(u0), f * ty(v0), f * tx(u1), f * ty(v1)),
        radius=f * S * r * SC,
        fill=255,
    )


def draw_canister(look):
    img = look.bg.copy()

    def lead(d, f):
        rr(0.50, 0.42, 0.66, 0.64, 0.03)(d, f)
        rr(0.56, 0.53, 0.80, 0.64, 0.055)(d, f)

    img = glass_layer(img, rounded(shape(lead), S * 0.012), look, opacity=LEADER)
    img = glass_layer(img, shape(rr(0.385, 0.75, 0.475, 0.81, 0.02)), look, opacity=min(1.0, look.opacity * 1.12))
    body = shape(rr(0.27, 0.33, 0.59, 0.77, 0.07))
    img = glass_layer(img, body, look)
    img = glass_layer(img, shape(rr(0.375, 0.255, 0.485, 0.345, 0.025)), look, opacity=min(1.0, look.opacity * 1.12))
    band = ImageChops.multiply(
        body,
        shape(rr(0.31, 0.37, 0.36, 0.73, 0.025)).filter(ImageFilter.GaussianBlur(S * 0.012)),
    )
    return paint(img, (255, 255, 255), scale_mask(band, 0.18))


def unblend(final, bg):
    f, b = final.tobytes(), bg.tobytes()
    out = bytearray(len(f) // 3 * 4)
    for p in range(len(f) // 3):
        fr, fg, fb = f[3 * p], f[3 * p + 1], f[3 * p + 2]
        br, bgr, bb = b[3 * p], b[3 * p + 1], b[3 * p + 2]
        a = 0.0
        for fv, bv in ((fr, br), (fg, bgr), (fb, bb)):
            if fv > bv:
                a = max(a, (fv - bv) / (255.0 - bv) if bv < 255 else 1.0)
            elif fv < bv:
                a = max(a, (bv - fv) / bv if bv > 0 else 1.0)
        if a < 0.004:
            continue
        o = 4 * p
        out[o] = min(255, max(0, round(br + (fr - br) / a)))
        out[o + 1] = min(255, max(0, round(bgr + (fg - bgr) / a)))
        out[o + 2] = min(255, max(0, round(bb + (fb - bb) / a)))
        out[o + 3] = min(255, round(a * 255))
    return Image.frombytes("RGBA", final.size, bytes(out))


def dp(u, v):
    return 18 + 72 * (0.5 + (u - GX) * SC), 18 + 72 * (0.5 + (v - GY) * SC)


def rr_path(u0, v0, u1, v1, r):
    (x0, y0), (x1, y1) = dp(u0, v0), dp(u1, v1)
    r = 72 * r * SC
    fmt = lambda v: f"{v:.2f}"
    return (
        f"M{fmt(x0 + r)},{fmt(y0)}H{fmt(x1 - r)}A{fmt(r)},{fmt(r)} 0 0 1 {fmt(x1)},{fmt(y0 + r)}V{fmt(y1 - r)}"
        f"A{fmt(r)},{fmt(r)} 0 0 1 {fmt(x1 - r)},{fmt(y1)}H{fmt(x0 + r)}A{fmt(r)},{fmt(r)} 0 0 1 {fmt(x0)},{fmt(y1 - r)}"
        f"V{fmt(y0 + r)}A{fmt(r)},{fmt(r)} 0 0 1 {fmt(x0 + r)},{fmt(y0)}Z"
    )


def main():
    if len(sys.argv) < 3:
        sys.exit("Usage: generate_icon.py <app/src/main/res> <docs/media>")
    res = Path(sys.argv[1])
    docs = Path(sys.argv[2])
    docs.mkdir(parents=True, exist_ok=True)

    look = Look(vgrad(TOP, BOTTOM), GLASS, OPACITY, 1.0, (255, 255, 255), 0.30)
    final = draw_canister(look)
    fg_tile = unblend(final, look.bg)

    layer = Image.new("RGBA", (S * 3 // 2, S * 3 // 2), (0, 0, 0, 0))
    layer.paste(fg_tile, (S // 4, S // 4))
    for name, px in (("mdpi", 108), ("hdpi", 162), ("xhdpi", 216), ("xxhdpi", 324), ("xxxhdpi", 432)):
        out = res / f"mipmap-{name}"
        out.mkdir(parents=True, exist_ok=True)
        layer.resize((px, px), Image.LANCZOS).save(out / "ic_launcher_foreground.png", optimize=True)

    hexc = lambda c: "#FF%02X%02X%02X" % c
    (res / "drawable" / "ic_launcher_background.xml").write_text(
        f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Silvr adaptive icon background: subtle graphite gradient over the visible 72 dp tile. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="54"
                android:startY="18"
                android:endX="54"
                android:endY="90"
                android:startColor="{hexc(TOP)}"
                android:endColor="{hexc(BOTTOM)}" />
        </aapt:attr>
    </path>
</vector>
""",
        encoding="utf-8",
        newline="\n",
    )

    (res / "drawable" / "ic_launcher_monochrome.xml").write_text(
        f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Silvr themed monochrome icon: film canister rendered in layered opacities. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:fillColor="#FFFFFFFF" android:fillAlpha="0.55"
        android:pathData="{rr_path(0.50, 0.42, 0.66, 0.64, 0.03)}{rr_path(0.56, 0.53, 0.80, 0.64, 0.055)}" />
    <path android:fillColor="#FFFFFFFF" android:fillAlpha="0.8"
        android:pathData="{rr_path(0.385, 0.75, 0.475, 0.81, 0.02)}{rr_path(0.375, 0.255, 0.485, 0.345, 0.025)}" />
    <path android:fillColor="#FFFFFFFF"
        android:pathData="{rr_path(0.27, 0.33, 0.59, 0.77, 0.07)}" />
</vector>
""",
        encoding="utf-8",
        newline="\n",
    )

    tile = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    tile.paste(final, (0, 0), squircle())
    tile.save(docs / "icon.png", optimize=True)
    print("ok", fg_tile.getbbox())


if __name__ == "__main__":
    main()
