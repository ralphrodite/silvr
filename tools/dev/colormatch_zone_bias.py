"""How much of ColorMatch's S/M/H split is the measurement itself?

ColorMatch.compare (app/src/main/java/app/silvr/film/ColorMatch.kt) puts each pixel in a zone by
the viewfinder's L* alone and averages log2(Ydevelop / Yviewfinder). Choosing pixels by one image's
value biases the other image's ratio wherever the two disagree pixel by pixel (noise, grain,
sharpness): up in "shadows", down in "highlights". This script ports the per-pixel metric (aligned
pairs, so no shift search) and its 5x5 luma SSIM, and measures that bias on synthetic pairs that
share one tone curve, plus a pair with a real +1 EV shadow lift that the metric must still find.

Run: python -I tools/colormatch_zone_bias.py   (numpy; about a minute)
Finding (2026-11-20): at the SSIM of the indoor RAW HDR shot (0.78) the bias is under 0.1 EV, so
the shot's +0.98 EV shadow lift is in the images, not in the metric. See docs/backlog.md Now #2.
"""
import numpy as np

W, H = 96, 128
MX, MY = max(3, round(W * 0.05)), max(3, round(H * 0.05))


def srgb_encode(lin):
    lin = np.clip(lin, 0, 1)
    return np.where(lin <= 0.0031308, lin * 12.92, 1.055 * lin ** (1 / 2.4) - 0.055)


def srgb_decode(v):
    return np.where(v <= 0.04045, v / 12.92, ((v + 0.055) / 1.055) ** 2.4)


def lab_l(y):
    eps, kappa = 216 / 24389, 24389 / 27
    return 116 * np.where(y > eps, np.cbrt(y), (kappa * y + 16) / 116) - 16


def to8(lin):
    return np.clip(np.round(srgb_encode(lin) * 255), 0, 255)


def box5(a):
    p = np.pad(a, 2, mode="edge")
    return sum(p[dy:dy + a.shape[0], dx:dx + a.shape[1]] for dy in range(5) for dx in range(5)) / 25


def zones(v8, d8, zone_by="vf", smooth=False, est="log"):
    """S/M/H exposure differences. Defaults are ColorMatch today: zones by the viewfinder's own L*,
    mean of per-pixel log ratios. zone_by="mean" zones by both images' mean L*; smooth=True zones
    by 5x5-averaged light; est="ratio" takes log2 of the zone's mean Yd over its mean Yv."""
    yv_all, yd_all = srgb_decode(v8 / 255), srgb_decode(d8 / 255)
    cv = lab_l(box5(yv_all)) if smooth else lab_l(yv_all)
    cd = lab_l(box5(yd_all)) if smooth else lab_l(yd_all)
    zl_all = cv if zone_by == "vf" else (cv + cd) / 2
    sl = (slice(MY, H - MY), slice(MX, W - MX))
    v, d, yv, yd, zl = v8[sl], d8[sl], yv_all[sl], yd_all[sl], zl_all[sl]
    keep = (v >= 9) & (v <= 249) & (d >= 9) & (d <= 249)
    out = {}
    for name, m in (("S", zl < 35), ("M", (zl >= 35) & (zl <= 70)), ("H", zl > 70)):
        mm = m & keep
        if not mm.any():
            out[name] = float("nan")
        elif est == "log":
            out[name] = float(np.log2((yd[mm] + 1e-4) / (yv[mm] + 1e-4)).mean())
        else:
            out[name] = float(np.log2(yd[mm].mean() / yv[mm].mean()))
    return out


def ssim(v8, d8):
    c1, c2 = (0.01 * 255) ** 2, (0.03 * 255) ** 2
    tot, n = 0.0, 0
    for cy in range(MY + 2, H - MY - 2):
        for cx in range(MX + 2, W - MX - 2):
            a, b = v8[cy - 2:cy + 3, cx - 2:cx + 3], d8[cy - 2:cy + 3, cx - 2:cx + 3]
            mua, mub = a.mean(), b.mean()
            cov = ((a - mua) * (b - mub)).mean()
            tot += ((2 * mua * mub + c1) * (2 * cov + c2)) / ((mua * mua + mub * mub + c1) * (a.var() + b.var() + c2))
            n += 1
    return tot / n


def scene(rng):
    """Linear light, grey 0.18, spanning about -4..+2.5 stops: falloff, objects with edges, texture."""
    yy, xx = np.mgrid[0:H, 0:W]
    stops = -0.8 + 2.6 * np.sin(xx / 23.0) * np.cos(yy / 31.0) + 1.0 * (yy / H - 0.5)
    for _ in range(12):
        x, y, w, h = rng.integers(0, W), rng.integers(0, H), rng.integers(6, 30), rng.integers(6, 30)
        stops[y:y + h, x:x + w] += rng.uniform(-2.5, 2.5)
    stops += 0.35 * rng.standard_normal((H, W))
    return 0.18 * 2.0 ** stops


def blur(img, s):
    k = np.arange(-3, 4)
    g = np.exp(-(k ** 2) / (2 * s * s))
    g /= g.sum()
    img = np.apply_along_axis(lambda r: np.convolve(r, g, mode="same"), 1, img)
    return np.apply_along_axis(lambda c: np.convolve(c, g, mode="same"), 0, img)


VARIANTS = [
    ("today: viewfinder L*, mean log ratio", dict()),
    ("both images' mean L*, mean log ratio", dict(zone_by="mean")),
    ("5x5 viewfinder L*, ratio of means", dict(smooth=True, est="ratio")),
]


def report(title, pairs):
    print(f"{title}  (SSIM {np.mean([ssim(v, d) for v, d in pairs]):.3f})")
    for label, kw in VARIANTS:
        r = [zones(v, d, **kw) for v, d in pairs]
        s, m, h = (np.nanmean([x[k] for x in r]) for k in "SMH")
        print(f"   {label:38s} S {s:+.2f}  M {m:+.2f}  H {h:+.2f}")


def main():
    rng = np.random.default_rng(7)
    print("Same tone curve, each image with its own blur and multiplicative noise:")
    for noise in (0.0, 0.15, 0.25, 0.35):
        pairs = []
        for _ in range(6):
            lin = scene(rng)
            pairs.append((to8(blur(lin, 0.6) * np.exp(noise * rng.standard_normal(lin.shape))),
                          to8(blur(lin, 0.9) * np.exp(noise * rng.standard_normal(lin.shape)))))
        report(f" noise {noise:.2f}", pairs)

    print("\nSame tone curve, a noisy develop (additive, shadows relatively noisier) against a cleaner viewfinder:")
    for k in (0.5, 1.0, 1.5):
        pairs = []
        for _ in range(6):
            lin = scene(rng)
            v, d = blur(lin, 0.8), blur(lin, 0.5)
            v = v + 0.2 * k * np.sqrt(v * 0.02 + 0.0004) * rng.standard_normal(lin.shape)
            d = d + k * np.sqrt(d * 0.02 + 0.0004) * rng.standard_normal(lin.shape)
            pairs.append((to8(np.maximum(v, 0)), to8(np.maximum(d, 0))))
        report(f" k {k:.1f}", pairs)

    print("\nA real +1 EV lift below L* 35 must still show:")
    pairs = []
    for _ in range(6):
        lin = scene(rng)
        base = blur(lin, 0.6)
        lifted = blur(lin, 0.9) * np.where(lab_l(base) < 35, 2.0, 1.0)
        pairs.append((to8(base * np.exp(0.15 * rng.standard_normal(lin.shape))),
                      to8(lifted * np.exp(0.15 * rng.standard_normal(lin.shape)))))
    report(" noise 0.15", pairs)


if __name__ == "__main__":
    main()
