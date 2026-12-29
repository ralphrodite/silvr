//! Silvr: colour (chroma) noise reduction for a developed RAW.
//!
//! A phone sensor's noise reaches the film as blotches of colour, the plainest
//! sign of a digital source; film grain is dye clouds that follow the image's
//! density, not its hue. This smooths only colour: the image is split, in a
//! square-root space where shot noise is roughly even across tones (and which
//! is cheap to go in and out of), into luma and two colour-difference planes. The colour planes go through a
//! guided filter (He, Sun and Tang) steered by luma, in its fast form
//! (coefficients found at quarter size), so colour stays put where luma has an edge and is averaged where it
//! has none. Luma comes back exactly as it was, so luminance noise is left
//! for the simulated grain to sit with, as a scan of film would show it.
//!
//! The strength follows the noise measured in the colour planes: a clean
//! daylight frame is left nearly alone, a high-ISO one gets the full effect.

use rayon::prelude::*;
use spektrafilm_math::image::ImageBuf;
use spektrafilm_math::precision::{from_f32, to_f32};

const LUMA: [f32; 3] = [0.2126, 0.7152, 0.0722];
/// Colour noise (encoded, robust σ) at which the full strength applies; less
/// noise gets proportionally less smoothing. A starting point to tune on
/// phone shots.
const FULL_EFFECT_NOISE: f32 = 0.012;
/// The filter's radius at a 4000 px long side; it scales with the image.
const RADIUS_AT_4000: f32 = 4.0;
/// The fast guided filter finds its coefficients on a copy this many times smaller.
const SCALE: usize = 4;

/// The measured noise and what was applied, for logs.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ChromaReport {
    pub luma_noise: f32,
    pub chroma_noise: f32,
    pub applied: f32,
    pub radius: usize,
}

/// Square root, keeping the sign of the (unclamped) linear value: shot noise's
/// variance grows with the signal, so its σ is about even after a square root.
fn encode(v: f32) -> f32 {
    v.signum() * v.abs().sqrt()
}

fn decode(v: f32) -> f32 {
    v * v.abs()
}

/// Smooths `image`'s colour noise in place. `strength` 0–100 scales the
/// effect (0 leaves the image untouched). Returns what it measured and did,
/// or `None` when it did nothing.
pub fn chroma(image: &mut ImageBuf, strength: u8) -> Option<ChromaReport> {
    let s = f32::from(strength.min(100)) / 100.0;
    let (w, h) = (image.width as usize, image.height as usize);
    if s == 0.0 || w < 8 || h < 8 {
        return None;
    }

    // Measure noise directly from every 8th row first (bit-identical to running
    // `noise_sigma` on the full encoded planes) so clean/flat frames skip all
    // three full-resolution plane allocations.
    let (luma_noise, chroma_noise) = noise_sigmas_from_rgb(&image.data, w, h);
    let applied = s * (chroma_noise / FULL_EFFECT_NOISE).clamp(0.0, 1.0);
    let radius = ((RADIUS_AT_4000 * w.max(h) as f32 / 4000.0).round() as usize).max(2);
    let report = ChromaReport { luma_noise, chroma_noise, applied, radius };
    if applied <= 0.0 {
        return Some(report);
    }

    let n = w * h;
    let (lw, lh) = (w.div_ceil(SCALE), h.div_ceil(SCALE));
    let mut y = vec![0f32; n];
    let mut cb = vec![0f32; n];
    let mut cr = vec![0f32; n];
    let mut small_y = vec![0f32; lw * lh];
    let mut small_cb = vec![0f32; lw * lh];
    let mut small_cr = vec![0f32; lw * lh];

    // Encode full-size Y/Cb/Cr and immediately accumulate the SCALE×SCALE
    // shrunk blocks per 4-row strip while the strip is still hot in cache,
    // preserving the exact row-by-row summation order of `shrink()`.
    let strip_elems = w * SCALE;
    image
        .data
        .par_chunks(strip_elems * 3)
        .zip(y.par_chunks_mut(strip_elems))
        .zip(cb.par_chunks_mut(strip_elems))
        .zip(cr.par_chunks_mut(strip_elems))
        .zip(small_y.par_chunks_mut(lw))
        .zip(small_cb.par_chunks_mut(lw))
        .zip(small_cr.par_chunks_mut(lw))
        .for_each(|((((((src_strip, y_strip), cb_strip), cr_strip), sy_row), scb_row), scr_row)| {
            let strip_rows = y_strip.len() / w;
            for (((p, yv), cbv), crv) in src_strip
                .chunks_exact(3)
                .zip(y_strip.iter_mut())
                .zip(cb_strip.iter_mut())
                .zip(cr_strip.iter_mut())
            {
                let e = [encode(to_f32(p[0])), encode(to_f32(p[1])), encode(to_f32(p[2]))];
                *yv = LUMA[0] * e[0] + LUMA[1] * e[1] + LUMA[2] * e[2];
                *cbv = e[2] - *yv;
                *crv = e[0] - *yv;
            }
            for lx in 0..lw {
                let c0 = SCALE * lx;
                let c1 = (c0 + SCALE).min(w);
                let inv = (strip_rows * (c1 - c0)) as f32;
                let (mut sum_y, mut sum_cb, mut sum_cr) = (0.0f32, 0.0f32, 0.0f32);
                for r in 0..strip_rows {
                    let row_off = r * w;
                    sum_y += y_strip[row_off + c0..row_off + c1].iter().sum::<f32>();
                    sum_cb += cb_strip[row_off + c0..row_off + c1].iter().sum::<f32>();
                    sum_cr += cr_strip[row_off + c0..row_off + c1].iter().sum::<f32>();
                }
                sy_row[lx] = sum_y / inv;
                scb_row[lx] = sum_cb / inv;
                scr_row[lx] = sum_cr / inv;
            }
        });

    // Trust a luma edge once it stands clear of luma's own noise.
    let eps = (2.0 * luma_noise).powi(2) + 1e-6;
    let coefficients = fast_guided_shrunk(&small_y, &small_cb, &small_cr, lw, lh, radius, eps);
    let (columns, rows) = (taps(w, lw), taps(h, lh));

    // One pass: each row's coefficients interpolated from the small grid, applied
    // to the full-size luma, and the colour rebuilt around the unchanged luma.
    let fill_row = |plane: &[f32], y0: u32, y1: u32, ty: f32, dst: &mut [f32]| {
        let (top, bottom) = (&plane[y0 as usize * lw..][..lw], &plane[y1 as usize * lw..][..lw]);
        for ((d, &t), &b) in dst.iter_mut().zip(top).zip(bottom) {
            *d = t + ty * (b - t);
        }
    };
    image
        .data
        .par_chunks_mut(3 * w)
        .enumerate()
        .for_each_init(
            || (vec![0f32; lw], vec![0f32; lw], vec![0f32; lw], vec![0f32; lw]),
            |(a_cb, b_cb, a_cr, b_cr), (row, line)| {
                let (y0, y1, ty) = rows[row];
                fill_row(&coefficients[0].0, y0, y1, ty, a_cb);
                fill_row(&coefficients[0].1, y0, y1, ty, b_cb);
                fill_row(&coefficients[1].0, y0, y1, ty, a_cr);
                fill_row(&coefficients[1].1, y0, y1, ty, b_cr);
                for (x, p) in line.chunks_mut(3).enumerate() {
                    let i = row * w + x;
                    let (x0, x1, tx) = columns[x];
                    let at = |v: &[f32]| v[x0 as usize] + tx * (v[x1 as usize] - v[x0 as usize]);
                    let smooth_cb = at(a_cb) * y[i] + at(b_cb);
                    let smooth_cr = at(a_cr) * y[i] + at(b_cr);
                    let cb = cb[i] + applied * (smooth_cb - cb[i]);
                    let cr = cr[i] + applied * (smooth_cr - cr[i]);
                    let er = y[i] + cr;
                    let eb = y[i] + cb;
                    let eg = (y[i] - LUMA[0] * er - LUMA[2] * eb) / LUMA[1];
                    p[0] = from_f32(decode(er));
                    p[1] = from_f32(decode(eg));
                    p[2] = from_f32(decode(eb));
                }
            },
        );
    Some(report)
}

fn median_sigma(mut diffs: Vec<f32>) -> f32 {
    if diffs.is_empty() {
        return 0.0;
    }
    let mid = diffs.len() / 2;
    let (_, median, _) = diffs.select_nth_unstable_by(mid, f32::total_cmp);
    1.4826 * *median / std::f32::consts::SQRT_2
}

/// Robust noise σ of `(luma, chroma)` measured directly from every 8th row and
/// every other horizontal pixel pair of `rgb`, bit-identical to encoding the
/// full planes and running `noise_sigma` on each.
fn noise_sigmas_from_rgb(
    rgb: &[spektrafilm_math::precision::Scalar],
    w: usize,
    h: usize,
) -> (f32, f32) {
    let pairs_per_row = w / 2;
    let n_rows = h.div_ceil(8);
    let cap = n_rows * pairs_per_row;
    let mut dy = Vec::with_capacity(cap);
    let mut dcb = Vec::with_capacity(cap);
    let mut dcr = Vec::with_capacity(cap);
    let ycbcr = |p: &[spektrafilm_math::precision::Scalar]| {
        let e0 = encode(to_f32(p[0]));
        let e1 = encode(to_f32(p[1]));
        let e2 = encode(to_f32(p[2]));
        let y = LUMA[0] * e0 + LUMA[1] * e1 + LUMA[2] * e2;
        (y, e2 - y, e0 - y)
    };
    for row in (0..h).step_by(8) {
        let line = &rgb[row * w * 3..(row + 1) * w * 3];
        for pair in line.chunks_exact(6) {
            let (y0, cb0, cr0) = ycbcr(&pair[0..3]);
            let (y1, cb1, cr1) = ycbcr(&pair[3..6]);
            let y_diff = (y1 - y0).abs();
            if y_diff.is_finite() {
                dy.push(y_diff);
            }
            let cb_diff = (cb1 - cb0).abs();
            if cb_diff.is_finite() {
                dcb.push(cb_diff);
            }
            let cr_diff = (cr1 - cr0).abs();
            if cr_diff.is_finite() {
                dcr.push(cr_diff);
            }
        }
    }
    let (luma_noise, (cb_noise, cr_noise)) = rayon::join(
        || median_sigma(dy),
        || rayon::join(|| median_sigma(dcb), || median_sigma(dcr)),
    );
    (luma_noise, 0.5 * (cb_noise + cr_noise))
}

/// He and Sun's fast guided filter on already-shrunk `(small_guide, small_cb,
/// small_cr)` planes (`lw × lh`). Solves `cb` and `cr` concurrently.
#[allow(clippy::type_complexity)]
fn fast_guided_shrunk(
    small_guide: &[f32],
    small_cb: &[f32],
    small_cr: &[f32],
    lw: usize,
    lh: usize,
    radius: usize,
    eps: f32,
) -> [(Vec<f32>, Vec<f32>); 2] {
    let r = (radius / SCALE).max(1);
    let ii: Vec<f32> = small_guide.par_iter().map(|v| v * v).collect();
    let (mean_i, mean_ii) = rayon::join(
        || box_mean(small_guide, lw, lh, r),
        || box_mean(&ii, lw, lh, r),
    );
    let var_i: Vec<f32> = mean_ii
        .par_iter()
        .zip(&mean_i)
        .map(|(m2, m)| (m2 - m * m).max(0.0))
        .collect();
    let solve = |small: &[f32]| {
        let ip: Vec<f32> = small_guide.par_iter().zip(small).map(|(i, p)| i * p).collect();
        let (mean_p, mean_ip) = rayon::join(
            || box_mean(small, lw, lh, r),
            || box_mean(&ip, lw, lh, r),
        );
        let a: Vec<f32> = (0..lw * lh)
            .into_par_iter()
            .map(|k| (mean_ip[k] - mean_i[k] * mean_p[k]) / (var_i[k] + eps))
            .collect();
        let b: Vec<f32> = (0..lw * lh).into_par_iter().map(|k| mean_p[k] - a[k] * mean_i[k]).collect();
        rayon::join(|| box_mean(&a, lw, lh, r), || box_mean(&b, lw, lh, r))
    };
    let (cb_coeff, cr_coeff) = rayon::join(|| solve(small_cb), || solve(small_cr));
    [cb_coeff, cr_coeff]
}

/// Where each of `n` full-size positions falls on an `ln`-long grid [SCALE]
/// times coarser: its two neighbouring grid points and the second's weight.
fn taps(n: usize, ln: usize) -> Vec<(u32, u32, f32)> {
    (0..n)
        .map(|x| {
            let f = ((x as f32 + 0.5) / SCALE as f32 - 0.5).clamp(0.0, (ln - 1) as f32);
            let x0 = f as usize;
            (x0 as u32, (x0 + 1).min(ln - 1) as u32, f - x0 as f32)
        })
        .collect()
}

/// The mean over a (2r+1)² window, shrunk at the borders: a sliding sum along
/// each row, then down the columns in bands of rows, both in parallel.
fn box_mean(src: &[f32], w: usize, h: usize, r: usize) -> Vec<f32> {
    let across = box_rows(src, w, r);
    box_columns(&across, w, h, r)
}

fn box_rows(src: &[f32], w: usize, r: usize) -> Vec<f32> {
    let mut out = vec![0f32; src.len()];
    out.par_chunks_mut(w).zip(src.par_chunks(w)).for_each(|(line, row)| {
        // Window [x - r, x + r] clipped to the row; f64 so the running sum doesn't drift.
        let mut sum: f64 = row[..(r + 1).min(w)].iter().map(|&v| f64::from(v)).sum();
        for x in 0..w {
            let (a, b) = (x.saturating_sub(r), (x + r + 1).min(w));
            line[x] = (sum / (b - a) as f64) as f32;
            if x + r + 1 < w {
                sum += f64::from(row[x + r + 1]);
            }
            if x >= r {
                sum -= f64::from(row[x - r]);
            }
        }
    });
    out
}

fn box_columns(src: &[f32], w: usize, h: usize, r: usize) -> Vec<f32> {
    const BAND: usize = 32;
    let mut out = vec![0f32; src.len()];
    out.par_chunks_mut(w * BAND).enumerate().for_each_init(
        || vec![0f64; w],
        |sum, (band, rows)| {
            let y0 = band * BAND;
            sum.fill(0.0);
            let first = y0.saturating_sub(r);
            let last = (y0 + r + 1).min(h);
            for y in first..last {
                for (s, &v) in sum.iter_mut().zip(&src[y * w..(y + 1) * w]) {
                    *s += f64::from(v);
                }
            }
            for (i, line) in rows.chunks_mut(w).enumerate() {
                let y = y0 + i;
                let (a, b) = (y.saturating_sub(r), (y + r + 1).min(h));
                let scale = 1.0 / (b - a) as f64;
                for (o, s) in line.iter_mut().zip(sum.iter()) {
                    *o = (s * scale) as f32;
                }
                if y + r + 1 < h {
                    for (s, &v) in sum.iter_mut().zip(&src[(y + r + 1) * w..(y + r + 2) * w]) {
                        *s += f64::from(v);
                    }
                }
                if y >= r {
                    for (s, &v) in sum.iter_mut().zip(&src[(y - r) * w..(y - r + 1) * w]) {
                        *s -= f64::from(v);
                    }
                }
            }
        },
    );
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A deterministic noise source in [-1, 1).
    struct Lcg(u64);
    impl Lcg {
        fn next(&mut self) -> f32 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            ((self.0 >> 40) as f32 / (1u64 << 24) as f32) * 2.0 - 1.0
        }
    }

    fn image(w: u32, h: u32, mut f: impl FnMut(u32, u32) -> [f32; 3]) -> ImageBuf {
        let mut img = ImageBuf::new(w, h);
        for y in 0..h {
            for x in 0..w {
                let i = ((y * w + x) * 3) as usize;
                let p = f(x, y);
                for c in 0..3 {
                    img.data[i + c] = from_f32(p[c]);
                }
            }
        }
        img
    }

    fn planes(img: &ImageBuf) -> (Vec<f32>, Vec<f32>, Vec<f32>) {
        let mut y = Vec::new();
        let mut cb = Vec::new();
        let mut cr = Vec::new();
        for p in img.data.chunks(3) {
            let e = [encode(to_f32(p[0])), encode(to_f32(p[1])), encode(to_f32(p[2]))];
            let l = LUMA[0] * e[0] + LUMA[1] * e[1] + LUMA[2] * e[2];
            y.push(l);
            cb.push(e[2] - l);
            cr.push(e[0] - l);
        }
        (y, cb, cr)
    }

    fn std(v: &[f32]) -> f32 {
        let mean = v.iter().sum::<f32>() / v.len() as f32;
        (v.iter().map(|x| (x - mean).powi(2)).sum::<f32>() / v.len() as f32).sqrt()
    }

    /// Times a 12 MP develop's denoise: `cargo test --release -p spektrafilm-io --lib
    /// denoise_timing -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn denoise_timing() {
        let mut rng = Lcg(11);
        let mut img = image(3056, 4080, |_, _| {
            let l = 0.2 + 0.01 * rng.next();
            [l + 0.03 * rng.next(), l + 0.03 * rng.next(), l + 0.03 * rng.next()]
        });
        let started = std::time::Instant::now();
        let report = chroma(&mut img, 100).unwrap();
        println!("denoise 3056x4080: {} ms, {report:?}", started.elapsed().as_millis());
    }

    #[test]
    fn box_mean_matches_a_direct_window_mean() {
        let (w, h, r) = (37, 23, 3);
        let src: Vec<f32> = (0..w * h).map(|i| ((i * 7919) % 101) as f32 / 101.0).collect();
        let fast = box_mean(&src, w, h, r);
        for y in 0..h {
            for x in 0..w {
                let (mut sum, mut n) = (0.0f64, 0.0);
                for yy in y.saturating_sub(r)..(y + r + 1).min(h) {
                    for xx in x.saturating_sub(r)..(x + r + 1).min(w) {
                        sum += f64::from(src[yy * w + xx]);
                        n += 1.0;
                    }
                }
                assert!((fast[y * w + x] as f64 - sum / n).abs() < 1e-5, "({x}, {y})");
            }
        }
    }

    #[test]
    fn strength_zero_leaves_the_image_alone() {
        let mut rng = Lcg(1);
        let original = image(64, 48, |_, _| [0.18 + 0.05 * rng.next(), 0.18, 0.18]);
        let mut img = original.clone();
        assert_eq!(chroma(&mut img, 0), None);
        assert_eq!(img.data, original.data);
    }

    #[test]
    fn colour_noise_on_grey_is_smoothed_and_luma_kept() {
        let mut rng = Lcg(7);
        // Grey with noise that differs per channel: colour blotches, plus some luma noise.
        let mut img = image(400, 300, |_, _| {
            let l = 0.2 + 0.01 * rng.next();
            [l + 0.03 * rng.next(), l + 0.03 * rng.next(), l + 0.03 * rng.next()]
        });
        let (y0, cb0, cr0) = planes(&img);
        let report = chroma(&mut img, 100).unwrap();
        assert!(report.chroma_noise > FULL_EFFECT_NOISE, "{report:?}");
        assert_eq!(report.applied, 1.0);
        let (y1, cb1, cr1) = planes(&img);
        assert!(std(&cb1) < std(&cb0) / 3.0, "cb {} -> {}", std(&cb0), std(&cb1));
        assert!(std(&cr1) < std(&cr0) / 3.0, "cr {} -> {}", std(&cr0), std(&cr1));
        let worst = y0.iter().zip(&y1).map(|(a, b)| (a - b).abs()).fold(0.0, f32::max);
        assert!(worst < 1e-4, "luma moved by {worst}");
    }

    #[test]
    fn colour_stays_on_its_side_of_a_luma_edge() {
        let mut rng = Lcg(3);
        // Dark red on the left, bright blue on the right, with colour noise.
        let mut img = image(200, 120, |x, _| {
            let base = if x < 100 { [0.08, 0.02, 0.02] } else { [0.2, 0.4, 0.9] };
            base.map(|v| v + 0.01 * rng.next())
        });
        chroma(&mut img, 100).unwrap();
        let (_, cb, cr) = planes(&img);
        let at = |x: usize, plane: &[f32]| (0..120).map(|y| plane[y * 200 + x]).sum::<f32>() / 120.0;
        let red = planes(&image(1, 1, |_, _| [0.08, 0.02, 0.02]));
        let blue = planes(&image(1, 1, |_, _| [0.2, 0.4, 0.9]));
        for x in [20, 80, 92] {
            assert!((at(x, &cr) - red.2[0]).abs() < 0.02, "red side x={x}");
            assert!((at(x, &cb) - red.1[0]).abs() < 0.02, "red side x={x}");
        }
        for x in [108, 120, 180] {
            assert!((at(x, &cr) - blue.2[0]).abs() < 0.02, "blue side x={x}");
            assert!((at(x, &cb) - blue.1[0]).abs() < 0.02, "blue side x={x}");
        }
    }

    #[test]
    fn a_clean_frame_is_barely_touched() {
        // A smooth colour gradient with no noise.
        let original = image(300, 200, |x, y| [0.1 + x as f32 / 6000.0, 0.2, 0.1 + y as f32 / 4000.0]);
        let mut img = original.clone();
        let report = chroma(&mut img, 100).unwrap();
        assert!(report.applied < 0.05, "{report:?}");
        let worst = original.data.iter().zip(&img.data).map(|(a, b)| (to_f32(*a) - to_f32(*b)).abs()).fold(0.0, f32::max);
        assert!(worst < 2e-3, "moved by {worst}");
    }
}
