"""How much shadow lift comes from sensor noise passing through rawler + the film curve?

Tests two open questions in docs/backlog.md (Now #2, which also carries bug-scan #8 from the removed docs/bug-scan-2026-11-19.md) using
Silvr's baked 33x33x33 negs LUTs (app/src/main/assets/luts/) and the POCO X7 Pro's measured DNG
parameters (10-bit range 959 DN, AsShotNeutral [0.4503, 1.0, 0.7111], ColorMatrix2,
Recipe.RAW_CALIBRATION_EV = +0.7 EV, noise sigma^2 = 3.62*v + 0.2 at ISO 2878).

For uniform dark patches across the shadow zone (L* < 35), compares a noise-free develop
(viewfinder proxy) against a 2D RGGB Bayer sensor patch passing through:
  1. Clamped at black level (rawler correct_blacklevel_cfa today: max(dn - black, 0))
  2. Signed through demosaic + GainMap + WB + cam2rgb (bug-scan #8 fixed; clamped only at filming)

Both paths pass through the real negs 3D LUT at full pixel resolution and are then box-averaged
in sRGB (matching ColorMatch's 96 px downscale of the developed JPEG).

Run: python -I tools/shadow_noise_bias.py   (numpy + Pillow; a few seconds)
Finding (2026-11-26):
  - At ISO 2878 merged (sigma^2 = 1.57*v + 0.09), noise through the film curve lifts the ColorMatch
    shadow zone (L* < 35) by only +0.07..+0.11 EV center (+0.09..+0.20 EV at 2x corner GainMap), so
    it does not explain the +0.98 EV night-stack shadow lift (pointing squarely at the POCO preview
    tone curve).
  - At ISO 12800 single RAW (sigma^2 = 8.0*v + 0.5, +1.7 EV total gain), unmerged noise through the
    convex film toe lifts shadows by +0.35..+0.54 EV center (+0.53..+0.76 EV at 2x corner GainMap)
    with +1..+5 a* magenta shift.
  - Removing rawler's black-level clamp (bug-scan #8) while filming.rs still clamps at log10 changes
    shadow-zone luminance by < 0.01 EV at ISO 2878 and -0.03..+0.05 EV at ISO 12800 (trimming
    high-ISO magenta a* shift by ~0.8-1.7). See docs/backlog.md Now #2.
"""
import json
import math
from pathlib import Path
import numpy as np
from PIL import Image

REPO = Path(__file__).resolve().parent.parent
LUT_DIR = REPO / "app" / "src" / "main" / "assets" / "luts"

# POCO X7 Pro main camera DNG tags (from app/src/test/resources/burst-sample/frame-0.dng)
SENSOR_RANGE = 1023.0 - 64.0
RAW_CAL_GAIN = 2.0 ** 0.7  # Recipe.RAW_CALIBRATION_EV = +0.7 EV
AS_SHOT_NEUTRAL = np.array([0.45030783, 1.0, 0.71111111], dtype=np.float64)
WB_GAINS = 1.0 / AS_SHOT_NEUTRAL  # [2.2207, 1.0, 1.40625]
XYZ2CAM_D65 = np.array(
    [
        [1.5314636, -0.4696045, -0.2150574],
        [-0.4762268, 1.4453278, 0.0066986],
        [-0.0717468, 0.2387238, 0.2329559],
    ],
    dtype=np.float64,
)
SRGB_TO_XYZ_D65 = np.array(
    [
        [0.4124564, 0.3575761, 0.1804375],
        [0.2126729, 0.7151522, 0.0721750],
        [0.0193339, 0.1191920, 0.9503041],
    ],
    dtype=np.float64,
)


def compute_cam2rgb():
    """Matches rawler/spektrafilm-io: pseudo_inverse(normalize(xyz2cam * SRGB_TO_XYZ_D65))."""
    rgb2cam = XYZ2CAM_D65 @ SRGB_TO_XYZ_D65
    rgb2cam = rgb2cam / rgb2cam.sum(axis=1, keepdims=True)
    return np.linalg.inv(rgb2cam)


CAM2RGB = compute_cam2rgb()
# Camera-space neutral response for a unit D65 grey: wb * cam_neutral = [1, 1, 1] -> cam_neutral = 1/wb
# After cam2rgb @ (cam * wb) = [1, 1, 1] because rows of rgb2cam sum to 1 -> rows of cam2rgb sum to 1.


def srgb_encode(x):
    x = np.clip(x, 0.0, 1.0)
    return np.where(x <= 0.0031308, x * 12.92, 1.055 * (x ** (1.0 / 2.4)) - 0.055)


def srgb_decode(v):
    v = np.clip(v, 0.0, 1.0)
    return np.where(v <= 0.04045, v / 12.92, ((v + 0.055) / 1.055) ** 2.4)


def rgb_to_lab(rgb_srgb):
    lin = srgb_decode(rgb_srgb)
    x = 0.4124564 * lin[..., 0] + 0.3575761 * lin[..., 1] + 0.1804375 * lin[..., 2]
    y = 0.2126729 * lin[..., 0] + 0.7151522 * lin[..., 1] + 0.0721750 * lin[..., 2]
    z = 0.0193339 * lin[..., 0] + 0.1191920 * lin[..., 1] + 0.9503041 * lin[..., 2]
    eps, kappa = 216.0 / 24389.0, 24389.0 / 27.0

    def f(t):
        return np.where(t > eps, np.cbrt(t), (kappa * t + 16.0) / 116.0)

    fx, fy, fz = f(x / 0.95047), f(y), f(z / 1.08883)
    L = 116.0 * fy - 16.0
    a = 500.0 * (fx - fy)
    b = 200.0 * (fy - fz)
    return L, a, b, y


def load_lut(stock_id):
    manifest = json.loads((LUT_DIR / "manifest.json").read_text())
    meta = next(m for m in manifest if m["id"] == stock_id)
    n, cols = meta["size"], meta["cols"]
    img = np.asarray(Image.open(LUT_DIR / meta["file"]).convert("RGB"), dtype=np.float64) / 255.0
    lut = np.empty((n, n, n, 3), dtype=np.float64)
    for b in range(n):
        tx, ty = (b % cols) * n, (b // cols) * n
        lut[b] = img[ty : ty + n, tx : tx + n]
    return lut, meta["stopsAboveMidgray"]


def eval_lut(lut, lin_rgb, stops_above=4.0):
    """Evaluates Silvr's 3D film LUT with trilinear interpolation (clamping negatives to 0)."""
    n = lut.shape[0]
    scale = 1.0 / (0.18 * (2.0 ** stops_above))
    c = srgb_encode(np.clip(lin_rgb * scale, 0.0, 1.0)) * (n - 1)
    r, g, b = c[..., 0], c[..., 1], c[..., 2]
    r0 = np.clip(np.floor(r).astype(int), 0, n - 2)
    g0 = np.clip(np.floor(g).astype(int), 0, n - 2)
    b0 = np.clip(np.floor(b).astype(int), 0, n - 2)
    fr, fg, fb = (r - r0)[..., None], (g - g0)[..., None], (b - b0)[..., None]
    c00 = lut[b0, g0, r0] * (1.0 - fr) + lut[b0, g0, r0 + 1] * fr
    c01 = lut[b0, g0 + 1, r0] * (1.0 - fr) + lut[b0, g0 + 1, r0 + 1] * fr
    c10 = lut[b0 + 1, g0, r0] * (1.0 - fr) + lut[b0 + 1, g0, r0 + 1] * fr
    c11 = lut[b0 + 1, g0 + 1, r0] * (1.0 - fr) + lut[b0 + 1, g0 + 1, r0 + 1] * fr
    c0 = c00 * (1.0 - fg) + c01 * fg
    c1 = c10 * (1.0 - fg) + c11 * fg
    return c0 * (1.0 - fb) + c1 * fb


def demosaic_bilinear_rggb(cfa):
    """Fast bilinear RGGB demosaic on interior [1:-1, 1:-1] (sign- and offset-preserving)."""
    h, w = cfa.shape
    rgb = np.empty((h - 2, w - 2, 3), dtype=np.float64)
    # Masks on full image: R=(even,even), G1=(even,odd), G2=(odd,even), B=(odd,odd)
    c = cfa[1:-1, 1:-1]
    n = cfa[0:-2, 1:-1]
    s = cfa[2:, 1:-1]
    w_ = cfa[1:-1, 0:-2]
    e = cfa[1:-1, 2:]
    nw = cfa[0:-2, 0:-2]
    ne = cfa[0:-2, 2:]
    sw = cfa[2:, 0:-2]
    se = cfa[2:, 2:]

    # Interior pixel (y, x) corresponds to sensor (y+1, x+1):
    # y%2==0, x%2==0 -> sensor (odd, odd) = B
    # y%2==0, x%2==1 -> sensor (odd, even) = G2 (H=B, V=R)
    # y%2==1, x%2==0 -> sensor (even, odd) = G1 (H=R, V=B)
    # y%2==1, x%2==1 -> sensor (even, even) = R
    R = np.empty_like(c)
    G = np.empty_like(c)
    B = np.empty_like(c)

    # At B (0,0)
    B[0::2, 0::2] = c[0::2, 0::2]
    G[0::2, 0::2] = 0.25 * (n[0::2, 0::2] + s[0::2, 0::2] + w_[0::2, 0::2] + e[0::2, 0::2])
    R[0::2, 0::2] = 0.25 * (nw[0::2, 0::2] + ne[0::2, 0::2] + sw[0::2, 0::2] + se[0::2, 0::2])
    # At G2 (0,1): H=B, V=R
    G[0::2, 1::2] = c[0::2, 1::2]
    B[0::2, 1::2] = 0.5 * (w_[0::2, 1::2] + e[0::2, 1::2])
    R[0::2, 1::2] = 0.5 * (n[0::2, 1::2] + s[0::2, 1::2])
    # At G1 (1,0): H=R, V=B
    G[1::2, 0::2] = c[1::2, 0::2]
    R[1::2, 0::2] = 0.5 * (w_[1::2, 0::2] + e[1::2, 0::2])
    B[1::2, 0::2] = 0.5 * (n[1::2, 0::2] + s[1::2, 0::2])
    # At R (1,1)
    R[1::2, 1::2] = c[1::2, 1::2]
    G[1::2, 1::2] = 0.25 * (n[1::2, 1::2] + s[1::2, 1::2] + w_[1::2, 1::2] + e[1::2, 1::2])
    B[1::2, 1::2] = 0.25 * (nw[1::2, 1::2] + ne[1::2, 1::2] + sw[1::2, 1::2] + se[1::2, 1::2])

    rgb[..., 0], rgb[..., 1], rgb[..., 2] = R, G, B
    return rgb


def simulate_patch(rng, lut, stops, y_true, slope, floor, gain_map, cal_gain=RAW_CAL_GAIN, patch_size=130):
    """Simulates a 2D RGGB patch through rawler -> demosaic -> GainMap -> WB -> cam2rgb -> LUT."""
    # True sensor DN above black for a neutral D65 patch with film-input luminance y_true
    dn_c = (y_true / (cal_gain * gain_map * WB_GAINS)) * SENSOR_RANGE
    sig_c = np.sqrt(slope * np.maximum(dn_c, 0.0) + floor)

    cfa = np.empty((patch_size, patch_size), dtype=np.float64)
    # RGGB layout
    cfa[0::2, 0::2] = dn_c[0] + rng.standard_normal((patch_size // 2, patch_size // 2)) * sig_c[0]
    cfa[0::2, 1::2] = dn_c[1] + rng.standard_normal((patch_size // 2, patch_size // 2)) * sig_c[1]
    cfa[1::2, 0::2] = dn_c[1] + rng.standard_normal((patch_size // 2, patch_size // 2)) * sig_c[1]
    cfa[1::2, 1::2] = dn_c[2] + rng.standard_normal((patch_size // 2, patch_size // 2)) * sig_c[2]

    out_clean = eval_lut(lut, np.full((1, 3), y_true), stops)[0]
    L_clean, a_clean, b_clean, y_clean = rgb_to_lab(out_clean)

    results = {}
    for mode, raw_cfa in (("clamped_rawler", np.maximum(cfa, 0.0)), ("signed_rawler", cfa)):
        norm = (raw_cfa / SENSOR_RANGE) * gain_map
        cam_rgb = demosaic_bilinear_rggb(norm)
        # WB + cam2rgb + exposure calibration gain
        wb_rgb = cam_rgb * WB_GAINS
        lin_srgb = np.einsum("ij,...j->...i", CAM2RGB, wb_rgb) * cal_gain
        # Full-res pixel through film LUT (eval_lut clamps <0 to 0, matching filming.rs)
        dev_srgb = eval_lut(lut, lin_srgb, stops)
        # Box-average developed sRGB to 96 px (matching ColorMatch downscale)
        mean_srgb = dev_srgb.mean(axis=(0, 1))
        L_d, a_d, b_d, y_d = rgb_to_lab(mean_srgb)
        d_ev = math.log2((float(y_d) + 1e-4) / (float(y_clean) + 1e-4))
        results[mode] = (d_ev, float(a_d - a_clean), float(b_d - b_clean))
    return float(L_clean), float(out_clean.max() * 255.0), dn_c[0], results


def main():
    rng = np.random.default_rng(7)
    cases = [
        # (label, slope, floor, gain_map, cal_gain)
        # POCO ISO 2878 night stack: single frame sigma^2 = 3.62*v + 0.2; 4-frame merged (~2.3 eff frames)
        ("ISO2878 merged center", 3.62 / 2.3, 0.2 / 2.3, 1.0, RAW_CAL_GAIN),
        ("ISO2878 merged corner 2x", 3.62 / 2.3, 0.2 / 2.3, 2.0, RAW_CAL_GAIN),
        ("ISO2878 single center", 3.62, 0.2, 1.0, RAW_CAL_GAIN),
        # ISO 12800 single RAW on POCO back camera (max analog ISO 6400 -> sensorGainEv = +1.0 EV,
        # so total RAW gain = +1.7 EV, noise at analog ISO 6400 ~ 2.2x ISO 2878 -> slope ~ 8.0)
        ("ISO12800 single (+1EV sensor)", 8.0, 0.5, 1.0, 2.0 ** 1.7),
        ("ISO12800 single corner 2x", 8.0, 0.5, 2.0, 2.0 ** 1.7),
    ]

    for stock in ("kodak_portra_400", "fujifilm_c200", "fujifilm_provia_100f"):
        lut, stops = load_lut(stock)
        print(f"=== {stock} ===")
        for label, slope, floor, gm, cal in cases:
            print(f"  [{label}] (sigma^2 = {slope:.2f}*v + {floor:.2f}, GainMap {gm:.1f}x, cal {math.log2(cal):+.1f}EV)")
            shadow_clamped, shadow_signed = [], []
            for ev_rel in (-4.5, -3.5, -2.5, -2.0, -1.5, -1.0, 0.0):
                y_true = 0.18 * (2.0 ** ev_rel)
                L_c, max8, dn_r, res = simulate_patch(rng, lut, stops, y_true, slope, floor, gm, cal)
                c_ev, c_da, c_db = res["clamped_rawler"]
                s_ev, s_da, s_db = res["signed_rawler"]
                in_cm_shadow = (max8 >= 9.0) and (L_c < 35.0)
                if in_cm_shadow:
                    shadow_clamped.append(c_ev)
                    shadow_signed.append(s_ev)
                tag = " [S]" if in_cm_shadow else "    "
                print(
                    f"   {tag} in {ev_rel:+4.1f}EV (L*={L_c:4.1f}, dnR={dn_r:5.1f}): "
                    f"clamped {c_ev:+.3f}EV (da*{c_da:+.1f} db*{c_db:+.1f}) | "
                    f"signed {s_ev:+.3f}EV (da*{s_da:+.1f} db*{s_db:+.1f}) | "
                    f"clamp-only {c_ev - s_ev:+.3f}EV"
                )
            if shadow_clamped:
                mc, ms = np.mean(shadow_clamped), np.mean(shadow_signed)
                print(f"    -> ColorMatch shadow-zone mean [S]: clamped {mc:+.3f}EV | signed {ms:+.3f}EV | clamp-only {mc - ms:+.3f}EV")


if __name__ == "__main__":
    main()
