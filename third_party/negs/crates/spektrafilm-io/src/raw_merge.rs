//! Multi-core RAW HDR burst alignment, ghost rejection, spectral highlight reconstruction,
//! and DNG merge. Matches Silvr's Kotlin `RawMerge` algorithm across noise modeling,
//! coarse-to-fine pyramid alignment, tile SAD refinement with 3x3 median filtering,
//! neighborhood ghost scoring, edge protection, and partial-clip channel recovery.

use std::fs::File;
use std::io::Write;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::Instant;

use anyhow::{Context, Result, bail, ensure};
use rayon::prelude::*;

pub const HEADROOM_EV: f32 = 2.0;
const HEADROOM: f32 = 4.0;
/// Nonzero black-level pedestal written into merged 16-bit DNGs (1/16 of full scale).
/// Preserves ~15.91 bits of positive headroom while keeping signed deep-shadow read-noise
/// excursions below black unrectified in the DNG container.
pub const MERGED_BLACK: u16 = 4096;
const GHOST_LO: f32 = 3.0;
const GHOST_HI: f32 = 9.0;
const SHADOW_LO: f32 = 0.02;
const SHADOW_HI: f32 = 0.08;
const EDGE_LO: f32 = 3.0;
const EDGE_HI: f32 = 8.0;
const EDGE_MIN: f32 = 0.2;
pub const SCORE_STEPS: f32 = 16.0;

pub const TILE: usize = 32;
const TILE_LEVELS: usize = 3;
const TILE_SEARCH: isize = 4;
const TILE_MARGIN: f32 = 0.04;

const MIN_SQUARE_Q25: f64 = 0.05831;
const CLIP: f32 = 0.92;
const RATIO_TRUST: f32 = 0.1;
/// Interquartile spread (stops) below which an aligned `quad_ratio` histogram is tight enough to
/// trust wider hardware exposure deviations (e.g. bright-daylight shutter quantization or clamping).
const RATIO_TIGHT_IQR_STOPS: f32 = 0.25;
/// Maximum deviation from `asked` (stops) trusted when `quad_ratio` has a tight aligned histogram.
const RATIO_TRUST_TIGHT_STOPS: f32 = 1.05;
/// Re-run alignment when the trusted exposure ratio differs from the initial guess by more than this.
const REALIGN_RATIO_DIFF: f32 = 0.08;
const RATIO_LO: f32 = 0.01;
const RATIO_HI: f32 = 0.5;
const RATIO_BINS_PER_STOP: f32 = 256.0;
const RATIO_BINS: usize = 768;
const RATIO_MIN_QUADS: usize = 2000;

/// Timing breakdown reported after a merge finishes.
#[derive(Clone, Debug, Default)]
pub struct MergeTiming {
    pub reference_read_ms: f64,
    pub reference_measure_ms: f64,
    pub frame_ms: Vec<f64>,
    pub wait_ms: f64,
    pub merge_ms: f64,
    pub total_ms: f64,
}

/// Output of a completed RAW HDR merge.
pub struct MergeOutput {
    pub report: String,
    pub gain_ev: f32,
    pub width: usize,
    pub height: usize,
    pub merged_dng_bytes: Arc<Vec<u8>>,
    pub original_ref_bytes: Arc<Vec<u8>>,
    pub timing: MergeTiming,
}

#[derive(Clone)]
pub struct MergeDng {
    /// Full file bytes retained only on the reference frame for DNG rewriting / original backup.
    file_bytes: Option<Arc<Vec<u8>>>,
    pub width: usize,
    pub height: usize,
    pub pixels: Vec<u16>,
    pub black: [f32; 4],
    pub white: f32,
    pub cfa: [u8; 4],
    strip_offset: usize,
    black_level_at: usize,
    black_level_count: usize,
    black_level_type: u16,
    white_level_at: usize,
    white_level_type: u16,
    pub exposure_time: f64,
    pub iso: f64,
    pub neutral: [f32; 3],
    pub noise_slope: f32,
    pub noise_floor: f32,
}

impl MergeDng {
    /// Parses a little-endian uncompressed 16-bit single-strip DNG from `file`.
    pub fn from_file(path: &Path, keep_container_bytes: bool) -> Result<Self> {
        let bytes = std::fs::read(path)
            .with_context(|| format!("reading DNG {}", path.display()))?;
        Self::from_bytes(bytes, keep_container_bytes)
    }

    pub fn from_bytes(bytes: Vec<u8>, keep_container_bytes: bool) -> Result<Self> {
        ensure!(bytes.len() >= 16, "DNG too small");
        ensure!(bytes[0] == b'I' && bytes[1] == b'I', "Only little-endian DNGs are supported");
        let version = u16_le(&bytes, 2)?;
        ensure!(version == 42, "Unsupported TIFF version {version}");
        let ifd = u32_le(&bytes, 4)? as usize;
        let count = usize::from(u16_le(&bytes, ifd)?);
        ensure!(ifd + 2 + count * 12 <= bytes.len(), "Truncated IFD0");

        #[derive(Clone, Copy)]
        struct Entry {
            ty: u16,
            count: usize,
            at: usize,
        }
        let type_size = |ty: u16| -> usize {
            match ty {
                1 | 2 | 7 => 1,
                3 | 8 => 2,
                4 | 9 | 11 => 4,
                5 | 10 | 12 => 8,
                _ => 1,
            }
        };

        let mut tags = std::collections::HashMap::with_capacity(count);
        for i in 0..count {
            let e = ifd + 2 + 12 * i;
            let tag = u16_le(&bytes, e)?;
            let ty = u16_le(&bytes, e + 2)?;
            let n = u32_le(&bytes, e + 4)? as usize;
            let sz = type_size(ty).saturating_mul(n);
            let at = if sz <= 4 { e + 8 } else { u32_le(&bytes, e + 8)? as usize };
            tags.insert(tag, Entry { ty, count: n, at });
        }

        let get_int = |tag: u16, k: usize| -> Result<u32> {
            let e = tags.get(&tag).with_context(|| format!("Missing DNG tag {tag}"))?;
            ensure!(k < e.count, "Out of bounds tag {tag} index {k}");
            match e.ty {
                3 => Ok(u32::from(u16_le(&bytes, e.at + 2 * k)?)),
                4 => u32_le(&bytes, e.at + 4 * k),
                _ => bail!("Tag {tag} has unexpected type {}", e.ty),
            }
        };

        let get_num = |e: Entry, k: usize| -> Result<f32> {
            ensure!(k < e.count, "Out of bounds tag index {k}");
            Ok(match e.ty {
                3 => f32::from(u16_le(&bytes, e.at + 2 * k)?),
                4 => u32_le(&bytes, e.at + 4 * k)? as f32,
                5 => {
                    let num = u32_le(&bytes, e.at + 8 * k)? as f32;
                    let den = u32_le(&bytes, e.at + 8 * k + 4)? as f32;
                    if den != 0.0 { num / den } else { 0.0 }
                }
                8 => f32::from(u16_le(&bytes, e.at + 2 * k)? as i16),
                9 => (u32_le(&bytes, e.at + 4 * k)? as i32) as f32,
                10 => {
                    let num = (u32_le(&bytes, e.at + 8 * k)? as i32) as f32;
                    let den = (u32_le(&bytes, e.at + 8 * k + 4)? as i32) as f32;
                    if den != 0.0 { num / den } else { 0.0 }
                }
                11 => f32::from_le_bytes(bytes.get(e.at + 4 * k..e.at + 4 * k + 4).context("EOF")?.try_into()?),
                12 => f64::from_le_bytes(bytes.get(e.at + 8 * k..e.at + 8 * k + 8).context("EOF")?.try_into()?) as f32,
                other => bail!("Unsupported numeric type {other}"),
            })
        };

        ensure!(get_int(259, 0)? == 1, "Compressed DNG is not supported by RawMerge");
        ensure!(get_int(258, 0)? == 16, "DNG is not 16-bit");
        ensure!(tags.get(&273).is_some_and(|e| e.count == 1), "Expected single-strip DNG");
        let width = get_int(256, 0)? as usize;
        let height = get_int(257, 0)? as usize;
        ensure!(width >= 2 && height >= 2, "Invalid DNG dimensions {width}x{height}");
        let strip_offset = get_int(273, 0)? as usize;
        let strip_bytes = width.checked_mul(height).and_then(|px| px.checked_mul(2)).context("Overflow")?;
        ensure!(strip_offset + strip_bytes <= bytes.len(), "Strip past EOF");

        let black_entry = *tags.get(&50714).context("Missing BlackLevel")?;
        ensure!(
            matches!(black_entry.ty, 3 | 4 | 5 | 8 | 9 | 10),
            "Unsupported BlackLevel type {}",
            black_entry.ty
        );
        let mut black = [0.0f32; 4];
        for (k, slot) in black.iter_mut().enumerate() {
            let idx = if black_entry.count >= 4 { k } else { 0 };
            *slot = get_num(black_entry, idx)?;
        }

        let white_entry = *tags.get(&50717).context("Missing WhiteLevel")?;
        ensure!(
            white_entry.count == 1 && matches!(white_entry.ty, 3 | 4),
            "WhiteLevel must be inline scalar SHORT/LONG"
        );
        let white = get_num(white_entry, 0)?;
        ensure!(white.is_finite() && white > 0.0, "Invalid WhiteLevel {white}");
        for (k, &b) in black.iter().enumerate() {
            ensure!(
                b.is_finite() && white > b,
                "Invalid BlackLevel[{k}]={b} >= WhiteLevel={white}"
            );
        }

        let cfa_entry = *tags.get(&33422).context("Missing CFAPattern")?;
        ensure!(cfa_entry.count >= 4 && cfa_entry.at + 4 <= bytes.len(), "Truncated CFAPattern");
        let cfa = [
            bytes[cfa_entry.at],
            bytes[cfa_entry.at + 1],
            bytes[cfa_entry.at + 2],
            bytes[cfa_entry.at + 3],
        ];

        let mut exposure_time = tags
            .get(&33434)
            .and_then(|e| get_num(*e, 0).ok())
            .map(f64::from)
            .unwrap_or(0.0);
        let mut iso = tags
            .get(&34855)
            .and_then(|e| get_num(*e, 0).ok())
            .map(f64::from)
            .unwrap_or(0.0);
        if exposure_time <= 0.0 || iso <= 0.0 {
            if let Some(meta) = crate::metadata::raw_container_metadata(&bytes) {
                if exposure_time <= 0.0 {
                    if let Some(et) = meta.exif.exposure_time {
                        exposure_time = f64::from(et.n) / f64::from(et.d.max(1));
                    }
                }
                if iso <= 0.0 {
                    if let Some(i) = meta.exif.iso_speed_ratings {
                        iso = f64::from(i);
                    }
                }
            }
        }
        ensure!(exposure_time > 0.0 && iso > 0.0, "Missing exposure time or ISO in DNG");

        let neutral = if let Some(&ne) = tags.get(&50728).filter(|e| e.count >= 3) {
            [get_num(ne, 0)?, get_num(ne, 1)?, get_num(ne, 2)?]
        } else {
            [1.0, 1.0, 1.0]
        };

        let raw_strip = &bytes[strip_offset..strip_offset + strip_bytes];
        let mut pixels = vec![0u16; width * height];
        #[cfg(target_endian = "little")]
        {
            debug_assert_eq!(raw_strip.len(), pixels.len() * 2);
            // SAFETY: `raw_strip` is `pixels.len() * 2` bytes, `pixels` is newly
            // allocated (non-overlapping), and `u8` has alignment 1.
            unsafe {
                std::ptr::copy_nonoverlapping(
                    raw_strip.as_ptr(),
                    pixels.as_mut_ptr().cast::<u8>(),
                    raw_strip.len(),
                );
            }
        }
        #[cfg(not(target_endian = "little"))]
        for (dst, src) in pixels.iter_mut().zip(raw_strip.chunks_exact(2)) {
            *dst = u16::from_le_bytes([src[0], src[1]]);
        }

        let file_bytes = keep_container_bytes.then(|| Arc::new(bytes));
        Ok(Self {
            file_bytes,
            width,
            height,
            pixels,
            black,
            white,
            cfa,
            strip_offset,
            black_level_at: black_entry.at,
            black_level_count: black_entry.count,
            black_level_type: black_entry.ty,
            white_level_at: white_entry.at,
            white_level_type: white_entry.ty,
            exposure_time,
            iso,
            neutral,
            noise_slope: 1.0,
            noise_floor: 1.0,
        })
    }

    pub fn measure_noise(&mut self) {
        let g = self.cfa.iter().position(|&c| c == 1).unwrap_or(1);
        let black_g = self.black[g];
        let range = self.white - black_g;
        const BINS: usize = 12;
        const CAP: usize = 4096;
        let mut samples = vec![vec![0.0f32; CAP]; BINS];
        let mut seen = [0usize; BINS];
        let mut sum_level = [0.0f64; BINS];
        let mut random: u32 = 0x2545_F491;
        let w = self.width;
        let h = self.height;
        let px = &self.pixels;

        if h > 128 && w > 132 {
            let mut y = 64 + (g >> 1);
            while y < h - 64 {
                let row0 = y * w;
                let row2 = (y + 2) * w;
                let mut x = 64 + (g & 1);
                while x < w - 68 {
                    let a = f32::from(px[row0 + x]) - black_g;
                    let c = f32::from(px[row0 + x + 2]) - black_g;
                    let b = f32::from(px[row2 + x]) - black_g;
                    let m = (a + b + c) / 3.0;
                    if m > 0.01 * range && m < 0.6 * range {
                        let bin = (((m / (0.6 * range)) * BINS as f32) as usize).min(BINS - 1);
                        let dc = a - c;
                        let db = a - b;
                        let u = (dc * dc).min(db * db);
                        seen[bin] += 1;
                        let n = seen[bin];
                        sum_level[bin] += f64::from(m);
                        if n <= CAP {
                            samples[bin][n - 1] = u;
                        } else {
                            random = random.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                            let j = ((random >> 1) as usize) % n;
                            if j < CAP {
                                samples[bin][j] = u;
                            }
                        }
                    }
                    x += 6;
                }
                y += 6;
            }
        }

        let mut used = 0usize;
        let mut sw = 0.0f64;
        let mut lowest = f64::MAX;
        let mut highest = 0.0f64;
        let mut sx = 0.0f64;
        let mut sy = 0.0f64;
        let mut sxx = 0.0f64;
        let mut sxy = 0.0f64;

        for b in 0..BINS {
            if seen[b] < 150 {
                continue;
            }
            let kept = seen[b].min(CAP);
            let slice = &mut samples[b][..kept];
            slice.sort_unstable_by(f32::total_cmp);
            let q25 = f64::from(slice[kept / 4]);
            let lx = sum_level[b] / seen[b] as f64;
            let vy = (q25 / MIN_SQUARE_Q25).max(0.25);
            let wt = kept as f64 / (vy * vy);
            lowest = lowest.min(lx);
            highest = highest.max(lx);
            used += 1;
            sw += wt;
            sx += wt * lx;
            sy += wt * vy;
            sxx += wt * lx * lx;
            sxy += wt * lx * vy;
        }

        if used >= 3 && (highest - lowest) > 0.15 * f64::from(range) && sw * sxx - sx * sx > 0.0 {
            let mut slope = ((sw * sxy - sx * sy) / (sw * sxx - sx * sx)).max(0.01);
            let mut floor = (sy - slope * sx) / sw;
            if floor < 0.25 {
                slope = (sxy / sxx).max(0.01);
                floor = 0.25;
            }
            self.noise_slope = slope as f32;
            self.noise_floor = floor as f32;
        } else if used > 0 {
            self.noise_slope = 0.01;
            self.noise_floor = (sy / sw - 0.01 * sx / sw).max(0.25) as f32;
        } else {
            self.noise_slope = 2.0;
            self.noise_floor = 4.0;
        }
    }

    pub fn noise_summary(&self) -> String {
        format!("σ² ≈ {:.2}·v + {:.1}", self.noise_slope, self.noise_floor)
    }

    /// Rebuilds the reference DNG container bytes in memory with BlackLevel=MERGED_BLACK (4096),
    /// WhiteLevel=65535, and the merged 16-bit Bayer strip replacing the original samples.
    pub fn build_merged_dng_bytes(&self, samples: &[u16]) -> Result<Vec<u8>> {
        let orig = self.file_bytes.as_ref().context("Reference DNG container bytes dropped")?;
        ensure!(samples.len() == self.width * self.height, "Sample count mismatch");
        let strip_end = self.strip_offset + samples.len() * 2;
        ensure!(strip_end <= orig.len(), "Merged strip out of bounds");

        // Assemble directly from header prefix + merged samples + trailing bytes
        // without cloning and overwriting the 24+ MB dead raw pixel strip.
        let mut out = Vec::with_capacity(orig.len());
        out.extend_from_slice(&orig[..self.strip_offset]);
        #[cfg(target_endian = "little")]
        {
            // SAFETY: `u16` has no padding bytes and `u8` has alignment 1.
            let sample_bytes = unsafe {
                std::slice::from_raw_parts(samples.as_ptr().cast::<u8>(), samples.len() * 2)
            };
            out.extend_from_slice(sample_bytes);
        }
        #[cfg(not(target_endian = "little"))]
        for &s in samples {
            out.extend_from_slice(&s.to_le_bytes());
        }
        out.extend_from_slice(&orig[strip_end..]);

        let mut put_bytes = |at: usize, bytes: &[u8]| -> Result<()> {
            let end = at + bytes.len();
            ensure!(
                end <= out.len() && (end <= self.strip_offset || at >= strip_end),
                "Tag offset {at}..{end} collides with pixel strip"
            );
            out[at..end].copy_from_slice(bytes);
            Ok(())
        };

        let merged_black_u32 = u32::from(MERGED_BLACK);
        for k in 0..self.black_level_count {
            match self.black_level_type {
                3 | 8 => put_bytes(self.black_level_at + 2 * k, &MERGED_BLACK.to_le_bytes())?,
                4 | 9 => put_bytes(self.black_level_at + 4 * k, &merged_black_u32.to_le_bytes())?,
                _ => {
                    put_bytes(self.black_level_at + 8 * k, &merged_black_u32.to_le_bytes())?;
                    put_bytes(self.black_level_at + 8 * k + 4, &1u32.to_le_bytes())?;
                }
            }
        }
        if self.white_level_type == 3 {
            put_bytes(self.white_level_at, &65535u16.to_le_bytes())?;
        } else {
            put_bytes(self.white_level_at, &65535u32.to_le_bytes())?;
        }

        Ok(out)
    }
}

#[inline]
fn u16_le(bytes: &[u8], at: usize) -> Result<u16> {
    let b: [u8; 2] = bytes.get(at..at + 2).context("TIFF EOF")?.try_into()?;
    Ok(u16::from_le_bytes(b))
}

#[inline]
fn u32_le(bytes: &[u8], at: usize) -> Result<u32> {
    let b: [u8; 4] = bytes.get(at..at + 4).context("TIFF EOF")?.try_into()?;
    Ok(u32::from_le_bytes(b))
}

#[derive(Clone)]
pub struct Plane {
    pub width: usize,
    pub height: usize,
    pub data: Vec<f32>,
}

impl Plane {
    pub fn quarter_luma(d: &MergeDng) -> Self {
        let qw = d.width / 2;
        let qh = d.height / 2;
        let black: f32 = d.black.iter().sum();
        let stride = d.width;
        let px = &d.pixels;
        let mut out = vec![0.0f32; qw * qh];
        out.par_chunks_exact_mut(qw).enumerate().for_each(|(qy, dst)| {
            let top = 2 * qy * stride;
            let bottom = top + stride;
            for (qx, slot) in dst.iter_mut().enumerate() {
                let i = 2 * qx;
                let sum = u32::from(px[top + i])
                    + u32::from(px[top + i + 1])
                    + u32::from(px[bottom + i])
                    + u32::from(px[bottom + i + 1]);
                *slot = (sum as f32 - black).max(0.0);
            }
        });
        Self { width: qw, height: qh, data: out }
    }

    pub fn scaled(&self, ratio: f32, clip: f32) -> Self {
        let mut out = self.clone();
        out.scale_in_place(ratio, clip);
        out
    }

    pub fn scale_in_place(&mut self, ratio: f32, clip: f32) -> &mut Self {
        let inv = 1.0 / ratio;
        self.data.par_iter_mut().for_each(|v| {
            *v = clip.min(*v * inv);
        });
        self
    }

    pub fn half(&self) -> Self {
        let w = self.width / 2;
        let h = self.height / 2;
        let stride = self.width;
        let src = &self.data;
        let mut out = vec![0.0f32; w * h];
        let fill_row = |(y, dst): (usize, &mut [f32])| {
            let r0 = 2 * y * stride;
            let r1 = r0 + stride;
            for (x, slot) in dst.iter_mut().enumerate() {
                let i = 2 * x;
                *slot = (src[r0 + i] + src[r0 + i + 1] + src[r1 + i] + src[r1 + i + 1]) * 0.25;
            }
        };
        if w * h >= 131_072 {
            out.par_chunks_exact_mut(w).enumerate().for_each(fill_row);
        } else {
            out.chunks_exact_mut(w).enumerate().for_each(fill_row);
        }
        Self { width: w, height: h, data: out }
    }

    pub fn pyramid(base: Plane) -> Vec<Plane> {
        let mut levels = vec![base];
        while levels.last().unwrap().width > 128 {
            levels.push(levels.last().unwrap().half());
        }
        levels
    }

    fn tile_sad(
        &self,
        other: &Plane,
        x0: usize,
        y0: usize,
        x1: usize,
        y1: usize,
        ox: isize,
        oy: isize,
    ) -> f32 {
        let ya = (y0 as isize).max(-oy);
        let yb = (y1 as isize).min(other.height as isize - oy);
        let xa = (x0 as isize).max(-ox);
        let xb = (x1 as isize).min(other.width as isize - ox);
        if xb <= xa || yb <= ya {
            return f32::MAX;
        }
        let overlap = ((xb - xa) as usize) * ((yb - ya) as usize);
        let area = (x1 - x0) * (y1 - y0);
        if overlap * 4 < area {
            return f32::MAX;
        }
        let w = self.width;
        let ow = other.width;
        let a = &self.data;
        let b = &other.data;
        let xa_u = xa as usize;
        let xb_u = xb as usize;
        let mut total = 0.0f32;
        for y in ya..yb {
            let yu = y as usize;
            let oyu = (y + oy) as usize;
            let a_row = &a[yu * w + xa_u..yu * w + xb_u];
            let b_start = (oyu as isize * ow as isize + (xa + ox)) as usize;
            let b_row = &b[b_start..b_start + (xb_u - xa_u)];
            for (&va, &vb) in a_row.iter().zip(b_row) {
                total += (va - vb).abs();
            }
        }
        total / overlap as f32
    }

    fn sad(&self, other: &Plane, ox: isize, oy: isize, step: usize) -> f32 {
        let margin = 8isize;
        let x0 = margin.max(margin - ox);
        let y0 = margin.max(margin - oy);
        let x1 = (self.width as isize - margin).min(self.width as isize - margin - ox);
        let y1 = (self.height as isize - margin).min(self.height as isize - margin - oy);
        if x1 <= x0 || y1 <= y0 {
            return f32::MAX;
        }
        let w = self.width;
        let ow = other.width;
        let a = &self.data;
        let b = &other.data;
        let mut sum = 0.0f64;
        let mut n = 0usize;
        let mut y = y0;
        while y < y1 {
            let row = (y as usize) * w;
            let orow = ((y + oy) as isize * ow as isize + ox) as usize;
            let mut row_sum = 0.0f32;
            let mut x = x0 as usize;
            let x_end = x1 as usize;
            if step == 1 {
                for i in x..x_end {
                    row_sum += (a[row + i] - b[orow + i]).abs();
                }
                n += x_end - x;
            } else {
                while x < x_end {
                    row_sum += (a[row + x] - b[orow + x]).abs();
                    n += 1;
                    x += step;
                }
            }
            sum += f64::from(row_sum);
            y += step as isize;
        }
        (sum / n as f64) as f32
    }
}

pub struct TileShifts {
    pub tiles_x: usize,
    pub tiles_y: usize,
    pub dx: Vec<isize>,
    pub dy: Vec<isize>,
    pub global_x: isize,
    pub global_y: isize,
}

impl TileShifts {
    pub fn moved(&self) -> usize {
        self.dx
            .iter()
            .zip(&self.dy)
            .filter(|&(&x, &y)| x != self.global_x || y != self.global_y)
            .count()
    }
}

pub fn round_shift_to_level(shift: isize, level: usize) -> isize {
    if level == 0 {
        return shift;
    }
    ((shift as f32) / (1u32 << level) as f32).round() as isize
}

fn median3(values: &mut [isize], width: usize, height: usize) {
    let source = values.to_vec();
    let mut window = [0isize; 9];
    for y in 0..height {
        for x in 0..width {
            let mut m = 0usize;
            for j in y.saturating_sub(1)..=(y + 1).min(height - 1) {
                for i in x.saturating_sub(1)..=(x + 1).min(width - 1) {
                    window[m] = source[j * width + i];
                    m += 1;
                }
            }
            window[..m].sort_unstable();
            values[y * width + x] = window[m / 2];
        }
    }
}

fn search_tile(
    a: &Plane,
    b: &Plane,
    x0: usize,
    y0: usize,
    x1: usize,
    y1: usize,
    cx: isize,
    cy: isize,
    radius: isize,
) -> (f32, isize, isize) {
    let here = a.tile_sad(b, x0, y0, x1, y1, cx, cy);
    let mut best = here;
    let mut bx = cx;
    let mut by = cy;
    for oy in (cy - radius)..=(cy + radius) {
        for ox in (cx - radius)..=(cx + radius) {
            if ox == cx && oy == cy {
                continue;
            }
            let cost = a.tile_sad(b, x0, y0, x1, y1, ox, oy);
            if cost < best {
                best = cost;
                bx = ox;
                by = oy;
            }
        }
    }
    if best < here * (1.0 - TILE_MARGIN) {
        (best, bx, by)
    } else {
        (here, cx, cy)
    }
}

pub fn align(ref_pyr: &[Plane], frame_pyr: &[Plane]) -> (isize, isize) {
    let mut dx = 0isize;
    let mut dy = 0isize;
    for level in (0..ref_pyr.len().min(frame_pyr.len())).rev() {
        let pa = &ref_pyr[level];
        let pb = &frame_pyr[level];
        let radius = if level + 1 == ref_pyr.len().min(frame_pyr.len()) { 6 } else { 1 };
        let step = if level == 0 { 2 } else { 1 };
        let mut best = f32::MAX;
        let mut bx = dx;
        let mut by = dy;
        for oy in (dy - radius)..=(dy + radius) {
            for ox in (dx - radius)..=(dx + radius) {
                let cost = pa.sad(pb, ox, oy, step);
                if cost < best {
                    best = cost;
                    bx = ox;
                    by = oy;
                }
            }
        }
        dx = bx;
        dy = by;
        if level > 0 {
            dx *= 2;
            dy *= 2;
        }
    }
    (dx * 2, dy * 2)
}

pub fn align_tiles(ref_pyr: &[Plane], frame_pyr: &[Plane], gx: isize, gy: isize) -> TileShifts {
    let base = &ref_pyr[0];
    let tiles_x = (base.width / TILE).max(1);
    let tiles_y = (base.height / TILE).max(1);
    let count = tiles_x * tiles_y;
    let top = (TILE_LEVELS - 1).min(ref_pyr.len() - 1).min(frame_pyr.len() - 1);
    let init_x = round_shift_to_level(gx, top);
    let init_y = round_shift_to_level(gy, top);
    let mut dx = vec![init_x; count];
    let mut dy = vec![init_y; count];

    for level in (0..=top).rev() {
        let a = &ref_pyr[level];
        let b = &frame_pyr[level];
        let size = (TILE >> level).max(2);
        let radius = if level == top { TILE_SEARCH } else { 1 };
        let next_shifts: Vec<(isize, isize)> = (0..count)
            .into_par_iter()
            .map(|t| {
                let tx = t % tiles_x;
                let ty = t / tiles_x;
                let x0 = tx * size;
                let y0 = ty * size;
                let x1 = if tx + 1 == tiles_x { a.width } else { (x0 + size).min(a.width) };
                let y1 = if ty + 1 == tiles_y { a.height } else { (y0 + size).min(a.height) };
                let cur_x = dx[t];
                let cur_y = dy[t];
                let (mut best, mut bx, mut by) = search_tile(a, b, x0, y0, x1, y1, cur_x, cur_y, radius);
                if level == top && (cur_x.abs() > radius || cur_y.abs() > radius) {
                    let (still, sx, sy) = search_tile(a, b, x0, y0, x1, y1, 0, 0, radius);
                    if still < best * (1.0 - TILE_MARGIN) {
                        bx = sx;
                        by = sy;
                        let _ = &mut best;
                    }
                }
                (bx, by)
            })
            .collect();
        for (t, (bx, by)) in next_shifts.into_iter().enumerate() {
            dx[t] = bx;
            dy[t] = by;
        }
        median3(&mut dx, tiles_x, tiles_y);
        median3(&mut dy, tiles_x, tiles_y);
        if level > 0 {
            for t in 0..count {
                dx[t] *= 2;
                dy[t] *= 2;
            }
        }
    }

    TileShifts { tiles_x, tiles_y, dx, dy, global_x: gx, global_y: gy }
}

#[inline]
fn recordable(d: &MergeDng, ratio: f32) -> f32 {
    let black_avg: f32 = d.black.iter().sum::<f32>() * 0.25;
    (d.white - black_avg) * 4.0 * CLIP / ratio
}

/// Downsamples `luma` to match `reference.pyramid[2.min(len - 1)]`'s `width > 128` stopping rule.
fn rough_small(luma: &Plane) -> Plane {
    if luma.width <= 128 {
        return luma.clone();
    }
    let h1 = luma.half();
    if h1.width <= 128 { h1 } else { h1.half() }
}

fn measured_ratio(ref_small: &Plane, frame_small: &Plane, ref_dng: &MergeDng, frame_dng: &MergeDng) -> Option<f32> {
    if ref_small.width != frame_small.width || ref_small.height != frame_small.height {
        return None;
    }
    let ref_max = (ref_dng.white - ref_dng.black.iter().sum::<f32>() * 0.25) * 4.0;
    let frame_max = (frame_dng.white - frame_dng.black.iter().sum::<f32>() * 0.25) * 4.0;
    let mut sum_ref = 0.0f64;
    let mut sum_frame = 0.0f64;
    let mut n = 0usize;
    for y in 0..ref_small.height.min(frame_small.height) {
        let rr = y * ref_small.width;
        let fr = y * frame_small.width;
        for x in 0..ref_small.width.min(frame_small.width) {
            let a = ref_small.data[rr + x];
            let b = frame_small.data[fr + x];
            if a > 0.03 * ref_max && a < 0.8 * ref_max && b > 0.03 * frame_max && b < 0.8 * frame_max {
                sum_ref += f64::from(a);
                sum_frame += f64::from(b);
                n += 1;
            }
        }
    }
    let min_samples = 500usize.min((ref_small.width * ref_small.height / 10).max(16));
    if n < min_samples || sum_ref <= 0.0 {
        return None;
    }
    Some((sum_frame / sum_ref) as f32)
}

#[derive(Clone, Copy, Debug)]
struct QuadRatio {
    ratio: f32,
    iqr_stops: f32,
}

fn select_ratio(asked: Option<f32>, measured: Option<QuadRatio>, rough: f32) -> f32 {
    match asked {
        None => measured.map_or(rough, |m| m.ratio),
        Some(a) => match measured {
            Some(m) if (m.ratio / a).ln().abs() <= (1.0 + RATIO_TRUST).ln() => m.ratio,
            Some(m)
                if m.iqr_stops <= RATIO_TIGHT_IQR_STOPS
                    && (m.ratio / a).log2().abs() <= RATIO_TRUST_TIGHT_STOPS =>
            {
                m.ratio
            }
            _ => a,
        },
    }
}

fn quad_ratio(ref_dng: &MergeDng, frame_dng: &MergeDng, shifts: &TileShifts, guess: f32) -> Option<QuadRatio> {
    let w = ref_dng.width;
    let h = ref_dng.height;
    let rpx = &ref_dng.pixels;
    let fpx = &frame_dng.pixels;
    let rb = ref_dng.black;
    let fb = frame_dng.black;
    let sat_r: [f32; 4] = std::array::from_fn(|k| (ref_dng.white - rb[k]) * CLIP);
    let sat_f: [f32; 4] = std::array::from_fn(|k| (frame_dng.white - fb[k]) * CLIP);
    let range = (ref_dng.white - rb.iter().sum::<f32>() * 0.25) * 4.0;
    let lo = range * RATIO_LO.max(RATIO_LO / guess);
    let hi = range * RATIO_HI.min(RATIO_HI / guess);
    if lo >= hi {
        return None;
    }
    let centre = guess.log2();
    let qy_values: Vec<usize> = (0..(h / 2)).step_by(2).collect();
    let (counts, total) = qy_values
        .par_iter()
        .fold(
            || (vec![0u32; RATIO_BINS], 0usize),
            |(mut counts, mut n), &qy| {
                let y = 2 * qy;
                let tile_row = (qy / TILE).min(shifts.tiles_y - 1) * shifts.tiles_x;
                for qx in (0..(w / 2)).step_by(2) {
                    let x = 2 * qx;
                    let tile = tile_row + (qx / TILE).min(shifts.tiles_x - 1);
                    let xx = x as isize + 2 * shifts.dx[tile];
                    let yy = y as isize + 2 * shifts.dy[tile];
                    if xx < 0 || yy < 0 || xx + 1 >= w as isize || yy + 1 >= h as isize {
                        continue;
                    }
                    let xx = xx as usize;
                    let yy = yy as usize;
                    let mut a = 0.0f32;
                    let mut b = 0.0f32;
                    let mut clipped = false;
                    for k in 0..4 {
                        let va = f32::from(rpx[(y + (k >> 1)) * w + x + (k & 1)]) - rb[k];
                        let vb = f32::from(fpx[(yy + (k >> 1)) * w + xx + (k & 1)]) - fb[k];
                        if va >= sat_r[k] || vb >= sat_f[k] {
                            clipped = true;
                        }
                        a += va;
                        b += vb;
                    }
                    if clipped || a < lo || a > hi || b <= 0.0 {
                        continue;
                    }
                    let bin = (((b / a).log2() - centre) * RATIO_BINS_PER_STOP).floor() as isize
                        + (RATIO_BINS as isize / 2);
                    if bin < 0 || bin >= RATIO_BINS as isize {
                        continue;
                    }
                    counts[bin as usize] += 1;
                    n += 1;
                }
                (counts, n)
            },
        )
        .reduce(
            || (vec![0u32; RATIO_BINS], 0usize),
            |(mut acc_c, acc_n), (c, n)| {
                for (a, b) in acc_c.iter_mut().zip(c) {
                    *a += b;
                }
                (acc_c, acc_n + n)
            },
        );

    if total < RATIO_MIN_QUADS {
        return None;
    }
    let mut seen = 0usize;
    let mut p25 = None;
    let mut p50 = None;
    let mut p75 = None;
    for (bin, &c) in counts.iter().enumerate() {
        seen += c as usize;
        if p25.is_none() && 4 * seen >= total {
            p25 = Some(bin);
        }
        if p50.is_none() && 2 * seen >= total {
            p50 = Some(bin);
        }
        if p75.is_none() && 4 * seen >= 3 * total {
            p75 = Some(bin);
            break;
        }
    }
    let (p25, p50, p75) = (p25?, p50?, p75?);
    let ratio = 2.0f32.powf(
        centre + (p50 as f32 - RATIO_BINS as f32 * 0.5 + 0.5) / RATIO_BINS_PER_STOP,
    );
    let iqr_stops = (p75.saturating_sub(p25)) as f32 / RATIO_BINS_PER_STOP;
    Some(QuadRatio { ratio, iqr_stops })
}

#[inline]
pub fn ghost_weight(mean_squared: f32) -> f32 {
    if mean_squared <= GHOST_LO {
        1.0
    } else if mean_squared >= GHOST_HI {
        0.0
    } else {
        (GHOST_HI - mean_squared) / (GHOST_HI - GHOST_LO)
    }
}

#[inline]
pub fn neighbourhood_score(s: &[u8], qw: usize, qh: usize, qx: usize, qy: usize) -> usize {
    let centre = usize::from(s[qy * qw + qx]);
    let mut first = 0usize;
    let mut second = 0usize;
    let y0 = qy.saturating_sub(1);
    let y1 = (qy + 1).min(qh - 1);
    let x0 = qx.saturating_sub(1);
    let x1 = (qx + 1).min(qw - 1);
    for j in y0..=y1 {
        let row = j * qw;
        for i in x0..=x1 {
            let v = usize::from(s[row + i]);
            if v > first {
                second = first;
                first = v;
            } else if v > second {
                second = v;
            }
        }
    }
    centre.max(second)
}

#[inline]
fn edge_factor(
    luma: &[f32],
    qw: usize,
    qh: usize,
    qx: usize,
    qy: usize,
    slope: f32,
    floor: f32,
) -> f32 {
    if qx < 1 || qy < 1 || qx + 1 >= qw || qy + 1 >= qh {
        return 1.0;
    }
    let at = qy * qw + qx;
    let g = (luma[at + 1] - luma[at - 1])
        .abs()
        .max((luma[at + qw] - luma[at - qw]).abs());
    let variance = 8.0 * (slope * luma[at] * 0.25 + floor).max(0.25);
    let g2 = g * g;
    if g2 <= EDGE_LO * EDGE_LO * variance {
        return 1.0;
    }
    if g2 >= EDGE_HI * EDGE_HI * variance {
        return EDGE_MIN;
    }
    let snr = g / variance.sqrt();
    1.0 - (1.0 - EDGE_MIN) * (snr - EDGE_LO) / (EDGE_HI - EDGE_LO)
}

fn compute_ghost_scores(frames: &[&MergeDng], ratios: &[f32], shifts: &[&TileShifts]) -> Vec<Vec<u8>> {
    let n = frames.len();
    let w = frames[0].width;
    let h = frames[0].height;
    let qw = w / 2;
    let qh = h / 2;
    let tiles_x = shifts.first().map_or(1, |s| s.tiles_x);
    let tiles_y = shifts.first().map_or(1, |s| s.tiles_y);
    let sat: Vec<[f32; 4]> = frames
        .iter()
        .map(|f| std::array::from_fn(|k| (f.white - f.black[k]) * CLIP))
        .collect();
    let inverse: Vec<f32> = ratios.iter().map(|&r| 1.0 / r).collect();
    let mut scores: Vec<Vec<u8>> = (1..n).map(|_| vec![0u8; qw * qh]).collect();
    if n <= 1 || qw == 0 || qh == 0 {
        return scores;
    }

    let ref_dng = frames[0];
    let rpx = &ref_dng.pixels;
    let rb = ref_dng.black;
    let sat0 = sat[0];
    let slope0 = ref_dng.noise_slope;
    let floor0 = ref_dng.noise_floor;

    // Transpose mutable row slices per quad-row so each Rayon worker computes
    // the reference quad's `(v0, ok0, var0)` ONCE per row (L1/L2-hot) and
    // scores all non-reference burst frames against it in a single ref pass.
    let n_alt = n - 1;
    let mut rows_by_qy: Vec<Vec<&mut [u8]>> = (0..qh).map(|_| Vec::with_capacity(n_alt)).collect();
    for frame_scores in &mut scores {
        for (qy, row) in frame_scores.chunks_exact_mut(qw).enumerate() {
            rows_by_qy[qy].push(row);
        }
    }

    rows_by_qy
        .into_par_iter()
        .enumerate()
        .for_each_init(
            || (vec![[0.0f32; 4]; qw], vec![[false; 4]; qw], vec![[0.0f32; 4]; qw]),
            |(v0_row, ok0_row, var0_row), (qy, mut frame_rows)| {
                let y = 2 * qy;
                let tile_row = (qy / TILE).min(tiles_y - 1) * tiles_x;
                for qx in 0..qw {
                    let x = 2 * qx;
                    for k in 0..4 {
                        let v = f32::from(rpx[(y + (k >> 1)) * w + x + (k & 1)]) - rb[k];
                        v0_row[qx][k] = v;
                        ok0_row[qx][k] = v < sat0[k];
                        var0_row[qx][k] = (slope0 * v.max(0.0) + floor0).max(0.25);
                    }
                }
                let mut vf = [0.0f32; 4];
                for (fi, row_scores) in frame_rows.iter_mut().enumerate() {
                    let f_idx = fi + 1;
                    let frm_dng = frames[f_idx];
                    let shift = shifts[fi];
                    let fpx = &frm_dng.pixels;
                    let fb = frm_dng.black;
                    let satf = sat[f_idx];
                    let slopef = frm_dng.noise_slope;
                    let floorf = frm_dng.noise_floor;
                    let inv = inverse[f_idx];

                    for qx in 0..qw {
                        let x = 2 * qx;
                        let tile = tile_row + (qx / TILE).min(tiles_x - 1);
                        let xx = x as isize + 2 * shift.dx[tile];
                        let yy = y as isize + 2 * shift.dy[tile];
                        if xx < 0 || yy < 0 || xx + 1 >= w as isize || yy + 1 >= h as isize {
                            row_scores[qx] = 0;
                            continue;
                        }
                        let xx = xx as usize;
                        let yy = yy as usize;
                        let mut ok_mask = 0u8;
                        let mut ok_count = 0usize;
                        for k in 0..4 {
                            let v = f32::from(fpx[(yy + (k >> 1)) * w + xx + (k & 1)]) - fb[k];
                            vf[k] = v;
                            if v < satf[k] {
                                ok_mask |= 1 << k;
                                ok_count += 1;
                            }
                        }
                        if ok_count == 0 {
                            row_scores[qx] = 0;
                            continue;
                        }
                        let v0 = v0_row[qx];
                        let ok0 = ok0_row[qx];
                        let var0 = var0_row[qx];
                        let mut d = 0.0f32;
                        for k in 0..4 {
                            if (ok_mask & (1 << k)) == 0 {
                                continue;
                            }
                            let var_f = (slopef * vf[k].max(0.0) + floorf).max(0.25);
                            let diff = if ok0[k] {
                                vf[k] * inv - v0[k]
                            } else {
                                (vf[k] * inv - sat0[k]).min(0.0)
                            };
                            d += diff * diff / (var0[k] + var_f * inv * inv);
                        }
                        row_scores[qx] = ((d / ok_count as f32 * SCORE_STEPS).round() as usize).min(255) as u8;
                    }
                }
            },
        );
    scores
}

#[allow(clippy::too_many_arguments)]
fn merge_quads_band(
    frames: &[&MergeDng],
    ratios: &[f32],
    weights: &[f32],
    shifts: &[&TileShifts],
    scores: &[Vec<u8>],
    ref_luma: &[f32],
    qy0: usize,
    qy1: usize,
    scale: f32,
    brightest: f32,
    white_share: [f32; 4],
    ghost_lut: &[f32; 256],
    out_band: &mut [u16],
) -> u64 {
    let mut kept = 0u64;
    let n = frames.len();
    let w = frames[0].width;
    let h = frames[0].height;
    let qw = w / 2;
    let qy1_limit = h / 2;
    let tiles_x = shifts.first().map_or(1, |s| s.tiles_x);
    let tiles_y = shifts.first().map_or(1, |s| s.tiles_y);

    let sat: Vec<[f32; 4]> = frames
        .iter()
        .map(|f| std::array::from_fn(|k| (f.white - f.black[k]) * CLIP))
        .collect();
    let inv_sat0: [f32; 4] = std::array::from_fn(|k| 1.0 / sat[0][k]);
    let inverse: Vec<f32> = ratios.iter().map(|&r| 1.0 / r).collect();
    let cfa = frames[0].cfa;

    const RADIUS: usize = 4;
    const RING_ROWS: usize = 16;
    const RING_MASK: usize = RING_ROWS - 1;

    let mut q_est = vec![0.0f32; RING_ROWS * qw * 4];
    let mut q_mask = vec![0u8; RING_ROWS * qw];
    let mut row_union_mask = [0u8; RING_ROWS];

    let reconstruct_site = |out_qy: usize,
                            qx: usize,
                            base: usize,
                            mask: u8,
                            k: usize,
                            q_est: &[f32],
                            q_mask: &[u8],
                            row_union_mask: &[u8; RING_ROWS]|
     -> f32 {
        for k2 in 0..4 {
            if k2 != k && cfa[k2] == cfa[k] && (mask & (1 << k2)) != 0 {
                return q_est[base + k].max(q_est[base + k2]);
            }
        }
        let mut guide_sum_here = 0.0f32;
        for g in 0..4 {
            if (mask & (1 << g)) != 0 {
                guide_sum_here += q_est[base + g].max(0.0);
            }
        }
        if guide_sum_here <= 0.0 {
            return f32::NAN;
        }
        let min_y = out_qy.saturating_sub(RADIUS);
        let max_y = (qy1_limit - 1).min(out_qy + RADIUS);
        let min_x = qx.saturating_sub(RADIUS);
        let max_x = (qw - 1).min(qx + RADIUS);
        let min_target = q_est[base + k] * 0.25;
        let need_bit = 1u8 << k;
        let multi_guide = mask.count_ones() > 1;
        let inv_guide_sum_here = 1.0 / guide_sum_here;
        let g0 = if (mask & 1) != 0 { q_est[base].max(0.0) * inv_guide_sum_here } else { 0.0 };
        let g1 = if (mask & 2) != 0 { q_est[base + 1].max(0.0) * inv_guide_sum_here } else { 0.0 };
        let g2 = if (mask & 4) != 0 { q_est[base + 2].max(0.0) * inv_guide_sum_here } else { 0.0 };
        let g3 = if (mask & 8) != 0 { q_est[base + 3].max(0.0) * inv_guide_sum_here } else { 0.0 };
        let n_guide_thresh = guide_sum_here * 0.20;
        let mut weight_sum = 0.0f32;
        let mut ratio_sum = 0.0f32;

        for ny in min_y..=max_y {
            let n_ring_row = ny & RING_MASK;
            if (row_union_mask[n_ring_row] & need_bit) == 0 {
                continue;
            }
            let dy = ny as isize - out_qy as isize;
            let dy2 = dy * dy;
            let n_row = n_ring_row * qw;
            for nx in min_x..=max_x {
                if nx == qx && ny == out_qy {
                    continue;
                }
                let n_qi = n_row + nx;
                let n_mask = q_mask[n_qi] & 0xF;
                if (n_mask & mask) != mask || (n_mask & need_bit) == 0 {
                    continue;
                }
                let n_base = n_qi * 4;
                let n_k = q_est[n_base + k];
                if n_k < min_target {
                    continue;
                }
                let ng0 = if (mask & 1) != 0 { q_est[n_base].max(0.0) } else { 0.0 };
                let ng1 = if (mask & 2) != 0 { q_est[n_base + 1].max(0.0) } else { 0.0 };
                let ng2 = if (mask & 4) != 0 { q_est[n_base + 2].max(0.0) } else { 0.0 };
                let ng3 = if (mask & 8) != 0 { q_est[n_base + 3].max(0.0) } else { 0.0 };
                let n_guide_sum = ng0 + ng1 + ng2 + ng3;
                if n_guide_sum < n_guide_thresh {
                    continue;
                }
                let inv_n_guide = 1.0 / n_guide_sum;
                let mut chroma_diff = 0.0f32;
                if multi_guide {
                    if (mask & 1) != 0 { chroma_diff += (g0 - ng0 * inv_n_guide).abs(); }
                    if (mask & 2) != 0 { chroma_diff += (g1 - ng1 * inv_n_guide).abs(); }
                    if (mask & 4) != 0 { chroma_diff += (g2 - ng2 * inv_n_guide).abs(); }
                    if (mask & 8) != 0 { chroma_diff += (g3 - ng3 * inv_n_guide).abs(); }
                    if chroma_diff > 0.25 {
                        continue;
                    }
                }
                let dx = nx as isize - qx as isize;
                let w_dist = n_k / ((dx * dx + dy2) as f32 * (1.0 + chroma_diff * chroma_diff * 16.0));
                ratio_sum += w_dist * (n_k * inv_n_guide);
                weight_sum += w_dist;
            }
        }
        if weight_sum <= 0.0 {
            return f32::NAN;
        }
        let floor_val = q_est[base + k];
        let hi_lim = floor_val.max(brightest * white_share[k]) * 8.0;
        (guide_sum_here * (ratio_sum / weight_sum)).clamp(floor_val, hi_lim)
    };

    let black_offset = f32::from(MERGED_BLACK);
    let max_white_share = white_share.iter().copied().fold(1.0f32, f32::max);
    let max_neutral_level = (65535.0 - black_offset) / (scale * max_white_share);
    let emit_row = |out_qy: usize,
                    q_est: &[f32],
                    q_mask: &[u8],
                    row_union_mask: &[u8; RING_ROWS],
                    out_band: &mut [u16]| {
        let local_y = 2 * (out_qy - qy0);
        let row_off = (out_qy & RING_MASK) * qw;
        for qx in 0..qw {
            let x = 2 * qx;
            let qi = row_off + qx;
            let base = qi * 4;
            let mask = q_mask[qi] & 0xF;
            if mask == 15 {
                for k in 0..4 {
                    let y = local_y + (k >> 1);
                    out_band[y * w + x + (k & 1)] =
                        (black_offset + q_est[base + k] * scale).round().clamp(0.0, 65535.0) as u16;
                }
                continue;
            }
            if mask == 0 {
                // All four sites clipped in every participating frame: keep neutral under the
                // shot's white balance at the participating frames' clip level, capped to the
                // container's neutral ceiling so no channel clamps early and shifts hue.
                let mut level = 0.0f32;
                for k in 0..4 {
                    level = level.max(q_est[base + k] / white_share[k]);
                }
                level = level.min(max_neutral_level);
                for k in 0..4 {
                    let y = local_y + (k >> 1);
                    out_band[y * w + x + (k & 1)] =
                        (black_offset + level * white_share[k] * scale).round().clamp(0.0, 65535.0) as u16;
                }
                continue;
            }
            let mut fallback_colors: Option<([f32; 3], u8, f32)> = None;
            for k in 0..4 {
                let v = if (mask & (1 << k)) != 0 {
                    q_est[base + k]
                } else {
                    let r_site = reconstruct_site(out_qy, qx, base, mask, k, q_est, q_mask, row_union_mask);
                    if !r_site.is_nan() {
                        r_site
                    } else {
                        // Local fallback when no compatible unclipped neighbor exists within RADIUS:
                        // estimate the clipped color from the other two RGB colors in WB space
                        // (using participating clip floors where clipped), floored at the remaining
                        // unclipped color when two colors clipped and never jumping to burst-global
                        // `brightest` when a darker bracket did not participate here.
                        let (c_level, unclipped_colors, single_unclipped) =
                            *fallback_colors.get_or_insert_with(|| {
                                let mut c_level = [0.0f32; 3];
                                let mut unclipped_colors = 0u8;
                                let mut single_unclipped = 0.0f32;
                                for c in 0..3 {
                                    let mut sum = 0.0f32;
                                    let mut cnt = 0u8;
                                    let mut has_unclipped = false;
                                    for j in 0..4 {
                                        if (cfa[j] as usize).min(2) == c {
                                            let val = (q_est[base + j] / white_share[j]).max(0.0);
                                            if (mask & (1 << j)) != 0 {
                                                if !has_unclipped {
                                                    sum = 0.0;
                                                    cnt = 0;
                                                    has_unclipped = true;
                                                }
                                                sum += val;
                                                cnt += 1;
                                            } else if !has_unclipped {
                                                sum += val;
                                                cnt += 1;
                                            }
                                        }
                                    }
                                    if cnt > 0 {
                                        c_level[c] = sum / f32::from(cnt);
                                        if has_unclipped {
                                            unclipped_colors += 1;
                                            single_unclipped = c_level[c];
                                        }
                                    }
                                }
                                (c_level, unclipped_colors, single_unclipped)
                            });
                        let target_c = (cfa[k] as usize).min(2);
                        let m = 0.5
                            * (c_level[(target_c + 1) % 3].cbrt()
                                + c_level[(target_c + 2) % 3].cbrt());
                        let mut est = m * m * m;
                        if unclipped_colors == 1 {
                            est = est.max(single_unclipped);
                        }
                        q_est[base + k].max(est * white_share[k])
                    }
                };
                let y = local_y + (k >> 1);
                out_band[y * w + x + (k & 1)] = (black_offset + v * scale).round().clamp(0.0, 65535.0) as u16;
            }
        }
    };

    let warm0 = qy0.saturating_sub(RADIUS);
    let warm1 = qy1_limit.min(qy1 + RADIUS);
    let mut frame_w = vec![0.0f32; n];
    let slope0 = frames[0].noise_slope;
    let floor0 = frames[0].noise_floor;
    let ref_px = &frames[0].pixels;
    let rb0 = frames[0].black;
    let sat0 = sat[0];

    for qy in warm0..warm1 {
        let count_here = qy >= qy0 && qy < qy1;
        let y = 2 * qy;
        let tile_row = (qy / TILE).min(tiles_y - 1) * tiles_x;
        let qy_ring_row = qy & RING_MASK;
        let ring_row_off = qy_ring_row * qw;
        let mut row_or_mask = 0u8;

        for qx in 0..qw {
            let x = 2 * qx;
            let tile = tile_row + (qx / TILE).min(tiles_x - 1);
            let mut v0 = [0.0f32; 4];
            let mut ok0 = [false; 4];
            let mut clip_floor = [0.0f32; 4];
            let mut ref_quad = true;
            for k in 0..4 {
                let v = f32::from(ref_px[(y + (k >> 1)) * w + x + (k & 1)]) - rb0[k];
                v0[k] = v;
                ok0[k] = v < sat0[k];
                if !ok0[k] {
                    ref_quad = false;
                }
                clip_floor[k] = if !ok0[k] { v } else { 0.0 };
            }
            let mut sum = [0.0f32; 4];
            let mut wsum = [0.0f32; 4];
            if ref_quad {
                for k in 0..4 {
                    sum[k] = v0[k] * weights[0];
                    wsum[k] = weights[0];
                }
            }
            let mut peak = 0.0f32;
            for k in 0..4 {
                peak = peak.max(v0[k] * inv_sat0[k]);
            }
            let shadow = ((SHADOW_HI - peak) / (SHADOW_HI - SHADOW_LO)).clamp(0.0, 1.0);
            let edge = edge_factor(ref_luma, qw, qy1_limit, qx, qy, slope0, floor0);
            frame_w[0] = weights[0];

            for f in 1..n {
                frame_w[f] = 0.0;
                let shift = shifts[f - 1];
                let xx = x as isize + 2 * shift.dx[tile];
                let yy = y as isize + 2 * shift.dy[tile];
                if xx < 0 || yy < 0 || xx + 1 >= w as isize || yy + 1 >= h as isize {
                    continue;
                }
                let xx = xx as usize;
                let yy = yy as usize;
                let fpx = &frames[f].pixels;
                let fb = frames[f].black;
                let satf = sat[f];
                let mut vf = [0.0f32; 4];
                let mut usable = true;
                for k in 0..4 {
                    let v = f32::from(fpx[(yy + (k >> 1)) * w + xx + (k & 1)]) - fb[k];
                    vf[k] = v;
                    if v >= satf[k] {
                        usable = false;
                    }
                }
                let inv = inverse[f];
                let base_w = if weights[f] > 1.0 {
                    1.0 + (weights[f] - 1.0) * shadow
                } else {
                    weights[f]
                };
                let g_score = neighbourhood_score(&scores[f - 1], qw, qy1_limit, qx, qy);
                let wf = base_w * edge * ghost_lut[g_score];
                if wf <= 0.0 {
                    continue;
                }
                frame_w[f] = wf;
                for k in 0..4 {
                    if vf[k] >= satf[k] {
                        clip_floor[k] = clip_floor[k].max(vf[k] * inv);
                    }
                }
                if !usable {
                    continue;
                }
                for k in 0..4 {
                    sum[k] += vf[k] * inv * wf;
                    wsum[k] += wf;
                }
                if count_here {
                    kept += 4;
                }
            }

            let any_missing = wsum.iter().any(|&w| w <= 0.0);
            if any_missing {
                for k in 0..4 {
                    if ok0[k] {
                        sum[k] += v0[k] * weights[0];
                        wsum[k] += weights[0];
                    }
                }
                for f in 1..n {
                    let wf = frame_w[f];
                    if wf <= 0.0 {
                        continue;
                    }
                    let shift = shifts[f - 1];
                    let xx = (x as isize + 2 * shift.dx[tile]) as usize;
                    let yy = (y as isize + 2 * shift.dy[tile]) as usize;
                    let fpx = &frames[f].pixels;
                    let fb = frames[f].black;
                    let satf = sat[f];
                    let inv = inverse[f];
                    for k in 0..4 {
                        let v = f32::from(fpx[(yy + (k >> 1)) * w + xx + (k & 1)]) - fb[k];
                        if v < satf[k] {
                            sum[k] += v * inv * wf;
                            wsum[k] += wf;
                            if count_here {
                                kept += 1;
                            }
                        }
                    }
                }
            }

            let qi = ring_row_off + qx;
            let q_base = qi * 4;
            let mut mask = 0u8;
            for k in 0..4 {
                if wsum[k] > 0.0 {
                    q_est[q_base + k] = sum[k] / wsum[k];
                    mask |= 1 << k;
                } else {
                    q_est[q_base + k] = clip_floor[k];
                }
            }
            row_or_mask |= mask;
            q_mask[qi] = mask;
        }
        row_union_mask[qy_ring_row] = row_or_mask;
        if let Some(out_qy) = qy.checked_sub(RADIUS) {
            if out_qy >= qy0 && out_qy < qy1 {
                emit_row(out_qy, &q_est, &q_mask, &row_union_mask, out_band);
            }
        }
    }
    let tail_start = qy0.max(warm1.saturating_sub(RADIUS));
    for out_qy in tail_start..qy1 {
        emit_row(out_qy, &q_est, &q_mask, &row_union_mask, out_band);
    }
    kept
}

/// Prepared reference frame (pixels + noise model + quarter luma pyramid).
pub struct PreparedRef {
    pub dng: MergeDng,
    pub luma: Plane,
    pub pyramid: Vec<Plane>,
    pub clip: f32,
    pub read_ms: f64,
    pub measure_ms: f64,
}

impl PreparedRef {
    pub fn prepare(path: &Path) -> Result<Self> {
        let t0 = Instant::now();
        let mut dng = MergeDng::from_file(path, true)?;
        let t1 = Instant::now();
        dng.measure_noise();
        let luma = Plane::quarter_luma(&dng);
        let clip = recordable(&dng, 1.0);
        let base = luma.scaled(1.0, clip);
        let pyramid = Plane::pyramid(base);
        let t2 = Instant::now();
        Ok(Self {
            dng,
            luma,
            pyramid,
            clip,
            read_ms: (t1 - t0).as_secs_f64() * 1000.0,
            measure_ms: (t2 - t1).as_secs_f64() * 1000.0,
        })
    }
}

pub struct AlignedFrame {
    pub dng: MergeDng,
    pub ratio: f32,
    pub asked: Option<f32>,
    pub measured: Option<f32>,
    pub shifts: TileShifts,
    pub ms: f64,
}

/// Aligns a single frame file against `reference`.
pub fn align_frame_file(reference: &PreparedRef, path: &Path, asked: Option<f32>) -> Result<AlignedFrame> {
    let t0 = Instant::now();
    let mut dng = MergeDng::from_file(path, false)?;
    ensure!(
        dng.width == reference.dng.width
            && dng.height == reference.dng.height
            && dng.cfa == reference.dng.cfa,
        "Frame {} geometry/CFA differs from reference",
        path.display()
    );
    dng.measure_noise();
    let luma = Plane::quarter_luma(&dng);
    let small = rough_small(&luma);
    let mut aligned = align_prepared_frame(reference, dng, luma, small, asked)?;
    aligned.ms = t0.elapsed().as_secs_f64() * 1000.0;
    Ok(aligned)
}

/// Runs the final multi-core quad merge after `reference` and `aligned` frames are ready.
pub fn finish_merge(
    reference: &PreparedRef,
    aligned: &[AlignedFrame],
    wait_ms: f64,
    started_at: Instant,
) -> Result<MergeOutput> {
    ensure!(!aligned.is_empty(), "No aligned frames to merge");
    let t_merge = Instant::now();
    let ref_dng = &reference.dng;
    let mut frames: Vec<&MergeDng> = Vec::with_capacity(1 + aligned.len());
    frames.push(ref_dng);
    for a in aligned {
        frames.push(&a.dng);
    }

    let mut ratios = Vec::with_capacity(frames.len());
    ratios.push(1.0f32);
    for a in aligned {
        ratios.push(a.ratio);
    }
    let weights = ratios.clone();
    let shifts: Vec<&TileShifts> = aligned.iter().map(|a| &a.shifts).collect();

    let w = ref_dng.width;
    let h = ref_dng.height;
    let black_avg: f32 = ref_dng.black.iter().sum::<f32>() * 0.25;
    let range = ref_dng.white - black_avg;
    let min_ratio = ratios.iter().copied().fold(f32::MAX, f32::min);
    let headroom = if min_ratio < 0.75 {
        HEADROOM.max(1.0 / min_ratio)
    } else {
        1.0f32.max(1.0 / min_ratio)
    };
    let gain_ev = headroom.log2();
    let scale = (65535.0 - f32::from(MERGED_BLACK)) / (range * headroom);

    let g_neutral = if ref_dng.neutral[1] > 0.0 { ref_dng.neutral[1] } else { 1.0 };
    let white_share: [f32; 4] = std::array::from_fn(|k| {
        let idx = (ref_dng.cfa[k] as usize).min(2);
        let s = ref_dng.neutral[idx] / g_neutral;
        if s > 0.0 { s } else { 1.0 }
    });
    let brightest = frames
        .iter()
        .enumerate()
        .map(|(f, d)| (d.white - d.black.iter().sum::<f32>() * 0.25) / ratios[f])
        .fold(0.0f32, f32::max);

    let scores = compute_ghost_scores(&frames, &ratios, &shifts);
    let ghost_lut: [f32; 256] = std::array::from_fn(|i| ghost_weight(i as f32 / SCORE_STEPS));

    let quad_rows = h / 2;
    let strip_quads = (quad_rows / (rayon::current_num_threads().max(1) * 4)).clamp(32, 64);
    let mut out = vec![0u16; w * h];
    let band_pixels = strip_quads * 2 * w;
    let kept: u64 = out
        .par_chunks_mut(band_pixels)
        .enumerate()
        .map(|(band_idx, band)| {
            let qy0 = band_idx * strip_quads;
            let qy1 = ((band_idx + 1) * strip_quads).min(quad_rows);
            merge_quads_band(
                &frames,
                &ratios,
                &weights,
                &shifts,
                &scores,
                &reference.luma.data,
                qy0,
                qy1,
                scale,
                brightest,
                white_share,
                &ghost_lut,
                band,
            )
        })
        .sum();

    let merge_ms = t_merge.elapsed().as_secs_f64() * 1000.0;
    let merged_dng_bytes = Arc::new(ref_dng.build_merged_dng_bytes(&out)?);
    let original_ref_bytes = Arc::clone(ref_dng.file_bytes.as_ref().unwrap());
    let total_ms = started_at.elapsed().as_secs_f64() * 1000.0;

    let fmt_opt = |values: &[Option<f32>]| -> Vec<String> {
        std::iter::once("1.00".to_string())
            .chain(values.iter().map(|v| v.map_or_else(|| "–".to_string(), |x| format!("{x:.2}"))))
            .collect()
    };
    let asked_list: Vec<Option<f32>> = aligned.iter().map(|a| a.asked).collect();
    let measured_list: Vec<Option<f32>> = aligned.iter().map(|a| a.measured).collect();
    let offsets: Vec<(isize, isize)> = std::iter::once((0, 0))
        .chain(shifts.iter().map(|s| (s.global_x * 2, s.global_y * 2)))
        .collect();
    let moved_tiles: Vec<String> = shifts
        .iter()
        .map(|s| format!("{}/{}", s.moved(), s.dx.len()))
        .collect();
    let kept_pct = 100.0 * kept as f64 / (out.len() as f64 * aligned.len() as f64);
    let frame_ms: Vec<f64> = aligned.iter().map(|a| a.ms).collect();

    let report = format!(
        "merged {} frames {w}×{h}: ratios [{}], headroom {:.2} EV, noise {}, offsets {:?}, tiles moved {:?}, kept {:.1}% (asked [{}], measured [{}]); ref read {:.0}+{:.0} ms, frames {:?}, wait {:.0} ms, merge {:.0} ms",
        frames.len(),
        ratios.iter().map(|r| format!("{r:.2}")).collect::<Vec<_>>().join(", "),
        gain_ev,
        ref_dng.noise_summary(),
        offsets,
        moved_tiles,
        kept_pct,
        fmt_opt(&asked_list).join(", "),
        fmt_opt(&measured_list).join(", "),
        reference.read_ms,
        reference.measure_ms,
        frame_ms.iter().map(|m| m.round() as i64).collect::<Vec<_>>(),
        wait_ms,
        merge_ms,
    );

    Ok(MergeOutput {
        report,
        gain_ev,
        width: w,
        height: h,
        merged_dng_bytes,
        original_ref_bytes,
        timing: MergeTiming {
            reference_read_ms: reference.read_ms,
            reference_measure_ms: reference.measure_ms,
            frame_ms,
            wait_ms,
            merge_ms,
            total_ms,
        },
    })
}

/// One-shot multi-core merge of `[reference]` + `others`.
pub fn merge_files(
    reference: &Path,
    others: &[(&Path, Option<f32>)],
) -> Result<MergeOutput> {
    let started = Instant::now();
    let prep_ref = PreparedRef::prepare(reference)?;
    let t_wait = Instant::now();
    let aligned: Vec<AlignedFrame> = others
        .par_iter()
        .filter_map(|&(path, asked)| align_frame_file(&prep_ref, path, asked).ok())
        .collect();
    let wait_ms = t_wait.elapsed().as_secs_f64() * 1000.0;
    finish_merge(&prep_ref, &aligned, wait_ms, started)
}

/// Writes `bytes` atomically via `<target>.merging` -> `rename` (with reversible backup swap on Windows).
pub fn atomic_write_bytes(target: &Path, bytes: &[u8]) -> Result<()> {
    let base_name = target.file_name().and_then(|n| n.to_str()).unwrap_or("tmp");
    let tmp = target.with_file_name(format!("{base_name}.merging"));
    let write_res = (|| -> Result<()> {
        let mut f = File::create(&tmp).with_context(|| format!("creating {}", tmp.display()))?;
        f.write_all(bytes)?;
        f.flush()?;
        Ok(())
    })();
    if let Err(e) = write_res {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    if let Err(err) = std::fs::rename(&tmp, target) {
        #[cfg(not(windows))]
        {
            let _ = std::fs::remove_file(&tmp);
            return Err(err).with_context(|| format!("renaming {} -> {}", tmp.display(), target.display()));
        }
        #[cfg(windows)]
        {
            let backup = target.with_file_name(format!("{base_name}.prev"));
            let _ = std::fs::remove_file(&backup);
            if target.is_file() && std::fs::rename(target, &backup).is_ok() {
                if let Err(e2) = std::fs::rename(&tmp, target) {
                    let _ = std::fs::rename(&backup, target);
                    let _ = std::fs::remove_file(&tmp);
                    return Err(e2).with_context(|| format!("renaming {} -> {}", tmp.display(), target.display()));
                }
                let _ = std::fs::remove_file(&backup);
                return Ok(());
            }
            let _ = std::fs::remove_file(&tmp);
            return Err(err).with_context(|| format!("renaming {} -> {}", tmp.display(), target.display()));
        }
    }
    Ok(())
}

struct RefSlot {
    pair: (Mutex<Option<Result<Arc<PreparedRef>, String>>>, Condvar),
}

impl RefSlot {
    fn new() -> Self {
        Self { pair: (Mutex::new(None), Condvar::new()) }
    }

    fn set(&self, res: Result<Arc<PreparedRef>, String>) {
        let (lock, cvar) = &self.pair;
        *lock.lock().unwrap_or_else(|e| e.into_inner()) = Some(res);
        cvar.notify_all();
    }

    /// Sets [res] unless the slot already holds a result.
    fn set_if_empty(&self, res: Result<Arc<PreparedRef>, String>) {
        let (lock, cvar) = &self.pair;
        let mut guard = lock.lock().unwrap_or_else(|e| e.into_inner());
        if guard.is_none() {
            *guard = Some(res);
            cvar.notify_all();
        }
    }

    fn wait(&self) -> Result<Arc<PreparedRef>> {
        let (lock, cvar) = &self.pair;
        let mut guard = lock.lock().unwrap_or_else(|e| e.into_inner());
        while guard.is_none() {
            guard = cvar.wait(guard).unwrap_or_else(|e| e.into_inner());
        }
        match guard.as_ref().unwrap() {
            Ok(r) => Ok(Arc::clone(r)),
            Err(e) => bail!("{e}"),
        }
    }
}

/// Fills its [RefSlot] with an error when dropped while the slot is still empty: the reference
/// thread holds one, so a panic in [PreparedRef::prepare] wakes `finish` and the frame threads
/// with an error instead of leaving them waiting for good.
struct FailOnDrop(Arc<RefSlot>);

impl Drop for FailOnDrop {
    fn drop(&mut self) {
        self.0.set_if_empty(Err("preparing the reference frame stopped unexpectedly".into()));
    }
}

/// Incremental burst merge session: prepares the reference and aligns frames as each DNG arrives.
pub struct StreamingMerge {
    pub reference_path: std::path::PathBuf,
    started: Instant,
    cancelled: Arc<AtomicBool>,
    ref_slot: Arc<RefSlot>,
    ref_thread: Option<std::thread::JoinHandle<()>>,
    frames: Vec<std::thread::JoinHandle<Result<AlignedFrame>>>,
}

/// Prepares `reference` on its own thread into a [RefSlot] that frame threads wait on.
fn prepare_reference_in_background(
    reference: &Path,
    cancelled: &Arc<AtomicBool>,
) -> (Arc<RefSlot>, Option<std::thread::JoinHandle<()>>) {
    let cancel_bg = Arc::clone(cancelled);
    let ref_slot = Arc::new(RefSlot::new());
    let slot_bg = Arc::clone(&ref_slot);
    let path_owned = reference.to_path_buf();
    let spawned = std::thread::Builder::new()
        .name("raw-merge-ref".into())
        .spawn(move || {
            let _wake_on_panic = FailOnDrop(Arc::clone(&slot_bg));
            if cancel_bg.load(Ordering::Relaxed) {
                slot_bg.set(Err("merge cancelled".into()));
                return;
            }
            let res = PreparedRef::prepare(&path_owned)
                .map(Arc::new)
                .map_err(|e| format!("{e:#}"));
            slot_bg.set(res);
        });
    // No thread means no reference: say so now, or `finish` and the frames would wait forever.
    let ref_thread = match spawned {
        Ok(handle) => Some(handle),
        Err(e) => {
            ref_slot.set(Err(format!("couldn't start preparing the reference frame: {e}")));
            None
        }
    };
    (ref_slot, ref_thread)
}

impl StreamingMerge {
    pub fn start(reference: &Path) -> Self {
        let started = Instant::now();
        let cancelled = Arc::new(AtomicBool::new(false));
        let (ref_slot, ref_thread) = prepare_reference_in_background(reference, &cancelled);
        Self {
            reference_path: reference.to_path_buf(),
            started,
            cancelled,
            ref_slot,
            ref_thread,
            frames: Vec::new(),
        }
    }

    pub fn add_frame(&mut self, path: &Path, asked: Option<f32>) -> bool {
        if self.cancelled.load(Ordering::Relaxed) {
            return false;
        }
        let slot = Arc::clone(&self.ref_slot);
        let cancel_bg = Arc::clone(&self.cancelled);
        let path_owned = path.to_path_buf();
        if let Ok(handle) = std::thread::Builder::new()
            .name(format!("raw-merge-f{}", self.frames.len() + 1))
            .spawn(move || {
                if cancel_bg.load(Ordering::Relaxed) {
                    bail!("merge cancelled");
                }
                // Read & measure noise immediately while reference may still be preparing.
                let mut dng = MergeDng::from_file(&path_owned, false)?;
                if cancel_bg.load(Ordering::Relaxed) {
                    bail!("merge cancelled");
                }
                dng.measure_noise();
                let luma = Plane::quarter_luma(&dng);
                let small = rough_small(&luma);
                let reference = slot.wait()?;
                if cancel_bg.load(Ordering::Relaxed) {
                    bail!("merge cancelled");
                }
                align_prepared_frame(&reference, dng, luma, small, asked)
            })
        {
            self.frames.push(handle);
            true
        } else {
            false
        }
    }

    pub fn finish(mut self) -> Result<MergeOutput> {
        let t_wait = Instant::now();
        if let Some(h) = self.ref_thread.take() {
            let _ = h.join();
        }
        let reference = self.ref_slot.wait()?;
        let mut aligned = Vec::with_capacity(self.frames.len());
        for handle in self.frames.drain(..) {
            if let Ok(Ok(frame)) = handle.join() {
                aligned.push(frame);
            }
        }
        let wait_ms = t_wait.elapsed().as_secs_f64() * 1000.0;
        finish_merge(&reference, &aligned, wait_ms, self.started)
    }
}

impl Drop for StreamingMerge {
    fn drop(&mut self) {
        self.cancelled.store(true, Ordering::Relaxed);
        self.ref_slot.set_if_empty(Err("merge cancelled".into()));
        if let Some(h) = self.ref_thread.take() {
            let _ = h.join();
        }
        for h in self.frames.drain(..) {
            let _ = h.join();
        }
    }
}

fn align_prepared_frame(
    reference: &PreparedRef,
    dng: MergeDng,
    luma: Plane,
    small: Plane,
    asked: Option<f32>,
) -> Result<AlignedFrame> {
    let t0 = Instant::now();
    ensure!(
        dng.width == reference.dng.width
            && dng.height == reference.dng.height
            && dng.cfa == reference.dng.cfa,
        "Frame geometry/CFA differs from reference"
    );
    let ref_small_base = &reference.pyramid[2.min(reference.pyramid.len() - 1)];
    let asked = asked.filter(|&a| a > 0.0 && a.is_finite());
    let tagged = ((dng.exposure_time * dng.iso)
        / (reference.dng.exposure_time * reference.dng.iso)) as f32;
    let rough = asked
        .or_else(|| measured_ratio(ref_small_base, &small, &reference.dng, &dng))
        .unwrap_or(tagged);
    let align_with = |mut frame_luma: Plane, r: f32| -> TileShifts {
        let clip = recordable(&reference.dng, 1.0).min(recordable(&dng, r));
        let ref_pyr: Vec<Plane>;
        let ref_pyr_slice: &[Plane] = if (clip - reference.clip).abs() < 1e-3 {
            &reference.pyramid
        } else {
            ref_pyr = Plane::pyramid(reference.luma.scaled(1.0, clip));
            &ref_pyr
        };
        frame_luma.scale_in_place(r, clip);
        let frame_pyr = Plane::pyramid(frame_luma);
        let global = align(ref_pyr_slice, &frame_pyr);
        align_tiles(ref_pyr_slice, &frame_pyr, global.0 / 2, global.1 / 2)
    };
    let mut shifts = align_with(luma, rough);
    let mut measured = quad_ratio(&reference.dng, &dng, &shifts, rough);
    let mut ratio = select_ratio(asked, measured, rough);
    if (ratio / rough).ln().abs() > (1.0 + REALIGN_RATIO_DIFF).ln() {
        let refined_shifts = align_with(Plane::quarter_luma(&dng), ratio);
        let refined_measured = quad_ratio(&reference.dng, &dng, &refined_shifts, ratio);
        shifts = refined_shifts;
        if refined_measured.is_some() {
            measured = refined_measured;
            ratio = select_ratio(asked, measured, ratio);
        }
    }
    Ok(AlignedFrame {
        dng,
        ratio,
        asked,
        measured: measured.map(|m| m.ratio),
        shifts,
        ms: t0.elapsed().as_secs_f64() * 1000.0,
    })
}


// ---- Handheld long exposure (Silvr, docs/plan-handheld-long-exposure.md) ----------------------

/// Most long-exposure frames read and aligned at once. Each holds a whole RAW (25 MB on the POCO)
/// until it is added, so a deferred merge of sixteen frames doesn't read them all at once.
const LONG_FRAMES_IN_FLIGHT: usize = 3;

/// A counting gate for [LONG_FRAMES_IN_FLIGHT].
struct Permits {
    pair: (Mutex<usize>, Condvar),
}

impl Permits {
    fn new(n: usize) -> Self {
        Self { pair: (Mutex::new(n), Condvar::new()) }
    }

    fn acquire(self: &Arc<Self>) -> PermitGuard {
        let (lock, cvar) = &self.pair;
        let mut free = lock.lock().unwrap_or_else(|e| e.into_inner());
        while *free == 0 {
            free = cvar.wait(free).unwrap_or_else(|e| e.into_inner());
        }
        *free -= 1;
        PermitGuard(Arc::clone(self))
    }
}

struct PermitGuard(Arc<Permits>);

impl Drop for PermitGuard {
    fn drop(&mut self) {
        let (lock, cvar) = &self.0.pair;
        *lock.lock().unwrap_or_else(|e| e.into_inner()) += 1;
        cvar.notify_one();
    }
}

/// A long exposure's running sum: each Bayer pixel in units of the reference frame, and how many
/// frames reached each 2×2 quad.
struct LongSum {
    values: Vec<f32>,
    counts: Vec<u8>,
}

impl LongSum {
    fn new(width: usize, height: usize) -> Self {
        Self { values: vec![0.0; width * height], counts: vec![0; (width / 2) * (height / 2)] }
    }

    /// Adds `frame`, moved by (`sx`, `sy`) quads onto the reference and scaled by `inv`. A quad the
    /// moved frame doesn't cover keeps what the other frames gave it.
    fn add(&mut self, frame: &MergeDng, sx: isize, sy: isize, inv: f32) {
        let w = frame.width;
        let qw = w / 2;
        let qh = frame.height / 2;
        let black = frame.black;
        let px = &frame.pixels;
        self.values
            .par_chunks_mut(2 * w)
            .zip(self.counts.par_chunks_mut(qw))
            .enumerate()
            .for_each(|(qy, (rows, counts))| {
                let fy = qy as isize + sy;
                if fy < 0 || fy >= qh as isize {
                    return;
                }
                let fy = fy as usize;
                for (qx, count) in counts.iter_mut().enumerate() {
                    let fx = qx as isize + sx;
                    if fx < 0 || fx >= qw as isize {
                        continue;
                    }
                    let fx = fx as usize;
                    for k in 0..4 {
                        let v = f32::from(px[(2 * fy + (k >> 1)) * w + 2 * fx + (k & 1)]) - black[k];
                        rows[(k >> 1) * w + 2 * qx + (k & 1)] += v * inv;
                    }
                    *count = count.saturating_add(1);
                }
            });
    }
}

/// A frame added to a long exposure: its shift onto the reference in pixels, and its time.
struct LongFrame {
    shift: (isize, isize),
    ms: f64,
}

/// Where `dng` sits on the reference (the hand's movement, in pixels, a whole 2×2 quad at a time)
/// and the factor that brings it to the reference's exposure. One shift for the whole frame, never
/// tile by tile, so whatever moved in the scene keeps its blur.
fn long_exposure_shift(reference: &PreparedRef, dng: &MergeDng, asked: Option<f32>) -> Result<((isize, isize), f32)> {
    ensure!(
        dng.width == reference.dng.width
            && dng.height == reference.dng.height
            && dng.cfa == reference.dng.cfa,
        "Frame geometry/CFA differs from reference"
    );
    let tagged = ((dng.exposure_time * dng.iso) / (reference.dng.exposure_time * reference.dng.iso)) as f32;
    let ratio = asked.filter(|&a| a > 0.0 && a.is_finite()).unwrap_or(tagged);
    ensure!(ratio > 0.0 && ratio.is_finite(), "Frame exposure unknown");
    let clip = reference.clip.min(recordable(dng, ratio));
    let rebuilt: Vec<Plane>;
    let ref_pyr: &[Plane] = if (clip - reference.clip).abs() < 1e-3 {
        &reference.pyramid
    } else {
        rebuilt = Plane::pyramid(reference.luma.scaled(1.0, clip));
        &rebuilt
    };
    let mut luma = Plane::quarter_luma(dng);
    luma.scale_in_place(ratio, clip);
    let frame_pyr = Plane::pyramid(luma);
    Ok((align(ref_pyr, &frame_pyr), 1.0 / ratio))
}

/// Silvr's handheld long exposure (docs/plan-handheld-long-exposure.md): a run of short frames
/// taken back to back is lined up by one shift each, the hand's movement, and added with equal
/// weight and no ghost rejection. Whatever stood still comes out sharp, and whatever moved keeps
/// its blur over the whole run, as on a frame of that length. Unlike [StreamingMerge] it never
/// holds the frames: each is added to a running sum once aligned and then dropped, so sixteen
/// frames take no more memory than three.
pub struct StreamingLongExposure {
    pub reference_path: std::path::PathBuf,
    started: Instant,
    cancelled: Arc<AtomicBool>,
    ref_slot: Arc<RefSlot>,
    ref_thread: Option<std::thread::JoinHandle<()>>,
    sum: Arc<Mutex<Option<LongSum>>>,
    permits: Arc<Permits>,
    frames: Vec<std::thread::JoinHandle<Result<LongFrame>>>,
}

impl StreamingLongExposure {
    pub fn start(reference: &Path) -> Self {
        let started = Instant::now();
        let cancelled = Arc::new(AtomicBool::new(false));
        let (ref_slot, ref_thread) = prepare_reference_in_background(reference, &cancelled);
        Self {
            reference_path: reference.to_path_buf(),
            started,
            cancelled,
            ref_slot,
            ref_thread,
            sum: Arc::new(Mutex::new(None)),
            permits: Arc::new(Permits::new(LONG_FRAMES_IN_FLIGHT)),
            frames: Vec::new(),
        }
    }

    pub fn add_frame(&mut self, path: &Path, asked: Option<f32>) -> bool {
        if self.cancelled.load(Ordering::Relaxed) {
            return false;
        }
        let slot = Arc::clone(&self.ref_slot);
        let cancel_bg = Arc::clone(&self.cancelled);
        let sum = Arc::clone(&self.sum);
        let permits = Arc::clone(&self.permits);
        let path_owned = path.to_path_buf();
        std::thread::Builder::new()
            .name(format!("raw-long-f{}", self.frames.len() + 1))
            .spawn(move || {
                let _permit = permits.acquire();
                if cancel_bg.load(Ordering::Relaxed) {
                    bail!("merge cancelled");
                }
                let t0 = Instant::now();
                let dng = MergeDng::from_file(&path_owned, false)?;
                let reference = slot.wait()?;
                if cancel_bg.load(Ordering::Relaxed) {
                    bail!("merge cancelled");
                }
                let (shift, inv) = long_exposure_shift(&reference, &dng, asked)?;
                let mut guard = sum.lock().unwrap_or_else(|e| e.into_inner());
                guard
                    .get_or_insert_with(|| LongSum::new(dng.width, dng.height))
                    .add(&dng, shift.0 / 2, shift.1 / 2, inv);
                Ok(LongFrame { shift, ms: t0.elapsed().as_secs_f64() * 1000.0 })
            })
            .map(|handle| self.frames.push(handle))
            .is_ok()
    }

    pub fn finish(mut self) -> Result<MergeOutput> {
        let t_wait = Instant::now();
        if let Some(h) = self.ref_thread.take() {
            let _ = h.join();
        }
        let reference = self.ref_slot.wait()?;
        let mut frames = Vec::with_capacity(self.frames.len());
        for handle in self.frames.drain(..) {
            if let Ok(Ok(frame)) = handle.join() {
                frames.push(frame);
            }
        }
        ensure!(!frames.is_empty(), "No aligned frames to merge");
        let wait_ms = t_wait.elapsed().as_secs_f64() * 1000.0;

        let t_merge = Instant::now();
        let ref_dng = &reference.dng;
        let (w, h) = (ref_dng.width, ref_dng.height);
        let qw = w / 2;
        let mut sum = self
            .sum
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
            .unwrap_or_else(|| LongSum::new(w, h));
        sum.add(ref_dng, 0, 0, 1.0);

        let black_avg: f32 = ref_dng.black.iter().sum::<f32>() * 0.25;
        let scale = (65535.0 - f32::from(MERGED_BLACK)) / (ref_dng.white - black_avg);
        let black_offset = f32::from(MERGED_BLACK);
        let mut out = vec![0u16; w * h];
        out.par_chunks_mut(2 * w)
            .zip(sum.values.par_chunks(2 * w))
            .zip(sum.counts.par_chunks(qw))
            .for_each(|((dst, values), counts)| {
                for (qx, &count) in counts.iter().enumerate() {
                    let inv_n = 1.0 / f32::from(count.max(1));
                    for k in 0..4 {
                        let i = (k >> 1) * w + 2 * qx + (k & 1);
                        dst[i] = (black_offset + values[i] * inv_n * scale).round().clamp(0.0, 65535.0) as u16;
                    }
                }
            });
        let merge_ms = t_merge.elapsed().as_secs_f64() * 1000.0;

        let merged_dng_bytes = Arc::new(ref_dng.build_merged_dng_bytes(&out)?);
        let original_ref_bytes = Arc::clone(ref_dng.file_bytes.as_ref().context("Reference DNG container bytes dropped")?);
        let offsets: Vec<(isize, isize)> = std::iter::once((0, 0)).chain(frames.iter().map(|f| f.shift)).collect();
        let frame_ms: Vec<f64> = frames.iter().map(|f| f.ms).collect();
        let report = format!(
            "long exposure of {} frames {w}×{h}: offsets {:?}, noise {}; ref read {:.0}+{:.0} ms, frames {:?}, wait {:.0} ms, merge {:.0} ms",
            frames.len() + 1,
            offsets,
            ref_dng.noise_summary(),
            reference.read_ms,
            reference.measure_ms,
            frame_ms.iter().map(|m| m.round() as i64).collect::<Vec<_>>(),
            wait_ms,
            merge_ms,
        );
        Ok(MergeOutput {
            report,
            gain_ev: 0.0,
            width: w,
            height: h,
            merged_dng_bytes,
            original_ref_bytes,
            timing: MergeTiming {
                reference_read_ms: reference.read_ms,
                reference_measure_ms: reference.measure_ms,
                frame_ms,
                wait_ms,
                merge_ms,
                total_ms: self.started.elapsed().as_secs_f64() * 1000.0,
            },
        })
    }
}

impl Drop for StreamingLongExposure {
    fn drop(&mut self) {
        self.cancelled.store(true, Ordering::Relaxed);
        self.ref_slot.set_if_empty(Err("merge cancelled".into()));
        if let Some(h) = self.ref_thread.take() {
            let _ = h.join();
        }
        for h in self.frames.drain(..) {
            let _ = h.join();
        }
    }
}

/// One-shot [StreamingLongExposure] of `[reference]` + `others`.
pub fn merge_files_long(reference: &Path, others: &[(&Path, Option<f32>)]) -> Result<MergeOutput> {
    let mut session = StreamingLongExposure::start(reference);
    for &(path, asked) in others {
        session.add_frame(path, asked);
    }
    session.finish()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    const W: usize = 384;
    const H: usize = 288;
    const BLACK: i32 = 64;
    const WHITE: i32 = 1023;

    struct Scratch(PathBuf);
    impl Scratch {
        fn new(name: &str) -> Self {
            let dir = std::env::temp_dir().join(format!("spektrafilm-merge-{}-{name}", std::process::id()));
            let _ = std::fs::remove_dir_all(&dir);
            std::fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }
        fn path(&self, name: &str) -> PathBuf {
            self.0.join(name)
        }
    }
    impl Drop for Scratch {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn scene(x: isize, y: isize) -> f64 {
        let fx = x as f64 / W as f64;
        220.0 + 120.0 * fx + 40.0 * (y as f64 / 9.0).sin() * (x as f64 / 13.0).cos()
    }

    const BGGR: u32 = 0x0001_0102;
    const RGGB: u32 = 0x0201_0100;

    fn write_dng(
        path: &Path,
        pixels: &[u16],
        neutral: Option<[f64; 3]>,
    ) {
        write_dng_with(path, W, H, BGGR, pixels, neutral);
    }

    fn write_dng_with(
        path: &Path,
        w: usize,
        h: usize,
        cfa: u32,
        pixels: &[u16],
        neutral: Option<[f64; 3]>,
    ) {
        let entries = if neutral.is_some() { 11 } else { 10 };
        let ifd_size = 2 + entries * 12 + 4;
        let data_at = 8 + ifd_size;
        let black_at = data_at;
        let exposure_at = black_at + 32;
        let neutral_at = exposure_at + 8;
        let strip_at = neutral_at + 24;
        let mut buf = Vec::with_capacity(strip_at + pixels.len() * 2);
        buf.extend_from_slice(b"II");
        buf.extend_from_slice(&42u16.to_le_bytes());
        buf.extend_from_slice(&8u32.to_le_bytes());
        buf.extend_from_slice(&(entries as u16).to_le_bytes());
        let mut entry = |tag: u16, ty: u16, count: u32, val: u32| {
            buf.extend_from_slice(&tag.to_le_bytes());
            buf.extend_from_slice(&ty.to_le_bytes());
            buf.extend_from_slice(&count.to_le_bytes());
            buf.extend_from_slice(&val.to_le_bytes());
        };
        entry(256, 4, 1, w as u32);
        entry(257, 4, 1, h as u32);
        entry(258, 3, 1, 16);
        entry(259, 3, 1, 1);
        entry(273, 4, 1, strip_at as u32);
        entry(33422, 1, 4, cfa);
        entry(33434, 5, 1, exposure_at as u32);
        entry(34855, 3, 1, 800);
        entry(50714, 5, 4, black_at as u32);
        entry(50717, 4, 1, WHITE as u32);
        if neutral.is_some() {
            entry(50728, 5, 3, neutral_at as u32);
        }
        buf.extend_from_slice(&0u32.to_le_bytes());
        for _ in 0..4 {
            buf.extend_from_slice(&(BLACK as u32).to_le_bytes());
            buf.extend_from_slice(&1u32.to_le_bytes());
        }
        buf.extend_from_slice(&1u32.to_le_bytes());
        buf.extend_from_slice(&30u32.to_le_bytes());
        if let Some(n) = neutral {
            for v in n {
                buf.extend_from_slice(&((v * 10000.0) as u32).to_le_bytes());
                buf.extend_from_slice(&10000u32.to_le_bytes());
            }
        }
        while buf.len() < strip_at {
            buf.push(0);
        }
        for &p in pixels {
            buf.extend_from_slice(&p.to_le_bytes());
        }
        std::fs::write(path, buf).unwrap();
    }

    fn make_frame<F: Fn(isize, isize, f64) -> f64>(
        path: &Path,
        seed: u64,
        gain: f64,
        sigma: f64,
        shift: isize,
        neutral: Option<[f64; 3]>,
        edit: F,
    ) {
        make_frame_xy(path, seed, gain, sigma, (shift, 0), neutral, edit);
    }

    /// [make_frame] with the scene moved by `shift` (x, y) pixels.
    fn make_frame_xy<F: Fn(isize, isize, f64) -> f64>(
        path: &Path,
        seed: u64,
        gain: f64,
        sigma: f64,
        shift: (isize, isize),
        neutral: Option<[f64; 3]>,
        edit: F,
    ) {
        let mut s = seed.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut next_f = || -> f64 {
            s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            ((s >> 11) as f64) / ((1u64 << 53) as f64)
        };
        let mut pixels = Vec::with_capacity(W * H);
        for y0 in 0..H as isize {
            for x0 in 0..W as isize {
                let (x, y) = (x0 - shift.0, y0 - shift.1);
                let sig = edit(x, y, scene(x, y) * gain);
                let u1 = next_f().clamp(1e-12, 1.0 - 1e-12);
                let u2 = next_f();
                let n = (-2.0 * u1.ln()).sqrt() * (2.0 * std::f64::consts::PI * u2).cos() * sigma;
                let v = (f64::from(BLACK) + sig + n).round().clamp(0.0, f64::from(WHITE)) as u16;
                pixels.push(v);
            }
        }
        write_dng(path, &pixels, neutral);
    }

    fn merged_signal(dng_bytes: &[u8], headroom_ev: f32) -> Vec<f64> {
        let dng = MergeDng::from_bytes(dng_bytes.to_vec(), false).unwrap();
        assert_eq!(dng.black, [f32::from(MERGED_BLACK); 4]);
        assert_eq!(dng.white, 65535.0);
        let scale = (65535.0 - f64::from(MERGED_BLACK))
            / (f64::from(WHITE - BLACK) * 2.0f64.powf(f64::from(headroom_ev)));
        dng.pixels
            .iter()
            .map(|&p| (f64::from(p) - f64::from(MERGED_BLACK)) / scale)
            .collect()
    }

    fn measure_noise(vals: &[f64]) -> f64 {
        let mut sum = 0.0f64;
        let mut n = 0usize;
        for y in (40..H - 40).step_by(2) {
            for x in (40..W - 42).step_by(2) {
                let d = vals[y * W + x] - vals[y * W + x + 2];
                sum += d * d * 0.5;
                n += 1;
            }
        }
        (sum / n as f64).sqrt()
    }

    #[test]
    fn merges_dim_stack_cuts_noise_and_rejects_moving_ghost() {
        let dir = Scratch::new("stack-ghost");
        let p_single = dir.path("single.dng");
        let p_ref = dir.path("ref.dng");
        let p_other = dir.path("other.dng");
        make_frame(&p_single, 1, 1.0, 12.0, 0, None, |_, _, v| v);
        make_frame(&p_ref, 1, 1.0, 12.0, 0, None, |_, _, v| v);
        make_frame(&p_other, 2, 1.0, 12.0, 0, None, |x, y, v| {
            if (150..=230).contains(&x) && (100..=180).contains(&y) { v + 400.0 } else { v }
        });

        let single_dng = MergeDng::from_file(&p_single, false).unwrap();
        let single_sig: Vec<f64> = single_dng.pixels.iter().map(|&p| f64::from(p) - f64::from(BLACK)).collect();
        let single_noise = measure_noise(&single_sig);

        let out = merge_files(&p_ref, &[(&p_other, None)]).unwrap();
        assert!(out.gain_ev < 0.1, "got headroom {}", out.gain_ev);
        let merged = merged_signal(&out.merged_dng_bytes, out.gain_ev);
        let ratio = measure_noise(&merged) / single_noise;
        assert!((0.6..=0.8).contains(&ratio), "noise ratio {ratio}");
        let inside = merged[140 * W + 190];
        assert!((inside - scene(190, 140)).abs() < 45.0, "ghost leaked: {inside}");
    }

    #[test]
    fn dark_bracket_scales_back_and_streaming_matches() {
        let dir = Scratch::new("bracket-stream");
        let p_ref = dir.path("ref.dng");
        let p_m2 = dir.path("m2.dng");
        let p_moved = dir.path("moved.dng");
        let neutral = Some([0.55, 1.0, 0.72]);
        make_frame(&p_ref, 5, 1.0, 12.0, 0, neutral, |_, _, v| v);
        make_frame(&p_m2, 6, 0.25, 6.0, 0, neutral, |_, _, v| v);
        make_frame(&p_moved, 7, 1.0, 12.0, 24, neutral, |_, _, v| v);

        let mut stream = StreamingMerge::start(&p_ref);
        stream.add_frame(&p_m2, Some(0.25));
        stream.add_frame(&p_moved, Some(1.0));
        let streamed = stream.finish().unwrap();
        assert!((streamed.gain_ev - HEADROOM_EV).abs() < 0.1);

        let oneshot = merge_files(&p_ref, &[(&p_m2, Some(0.25)), (&p_moved, Some(1.0))]).unwrap();
        assert_eq!(streamed.merged_dng_bytes, oneshot.merged_dng_bytes);
        let sig = merged_signal(&streamed.merged_dng_bytes, streamed.gain_ev);
        let mid = (H / 2) * W + W / 2;
        let mean = (sig[mid - 2] + sig[mid] + sig[mid + 2]) / 3.0;
        assert!((mean - scene(W as isize / 2, H as isize / 2)).abs() < 15.0);
    }

    #[test]
    fn partial_channel_clip_reconstructs_warm_highlight_without_magenta() {
        let dir = Scratch::new("partial-clip");
        let p_ref = dir.path("ref.dng");
        let p_m2 = dir.path("m2.dng");
        let neutral = Some([0.55, 1.0, 0.72]);
        // CFA BGGR: (0,0)=B(2), (1,0)=G(1), (0,1)=G(1), (1,1)=R(0)
        let write_glow = |path: &Path, exposure: f64, ghost_core: bool| {
            let mut px = Vec::with_capacity(W * H);
            for y in 0..H {
                for x in 0..W {
                    let dx = x as f64 - 192.0;
                    let dy = y as f64 - 144.0;
                    let r2 = dx * dx + dy * dy;
                    let falloff = (-r2 / 32.0).exp();
                    let ch = match ((y & 1), (x & 1)) {
                        (1, 1) => 0, // R
                        (0, 0) => 2, // B
                        _ => 1,      // G
                    };
                    let peak = match ch { 0 => 1500.0, 1 => 750.0, _ => 225.0 };
                    let sig = if ghost_core && r2 <= 20.0 {
                        30.0
                    } else if r2 <= 256.0 {
                        (40.0 + peak * falloff) * exposure
                    } else {
                        (160.0 + 30.0 * (x as f64 / 17.0).sin() * (y as f64 / 13.0).cos()) * exposure
                    };
                    px.push((f64::from(BLACK) + sig).round().clamp(0.0, f64::from(WHITE)) as u16);
                }
            }
            write_dng(path, &px, neutral);
        };
        write_glow(&p_ref, 1.0, false);
        write_glow(&p_m2, 0.25, true);

        let out = merge_files(&p_ref, &[(&p_m2, Some(0.25))]).unwrap();
        let dng = MergeDng::from_bytes((*out.merged_dng_bytes).clone(), false).unwrap();
        let b = f64::from(MERGED_BLACK);
        let r = f64::from(dng.pixels[145 * W + 193]) - b;
        let g = ((f64::from(dng.pixels[144 * W + 193]) - b) + (f64::from(dng.pixels[145 * W + 192]) - b)) * 0.5;
        let rg = r / g;
        assert!((1.65..=2.35).contains(&rg), "R/G ratio {rg} out of range (r={r}, g={g})");
    }

    #[test]
    fn ghost_neighbourhood_matches_kotlin_rule() {
        let qw = 5usize;
        let qh = 5usize;
        let mut g = vec![16u8; qw * qh];
        assert_eq!(neighbourhood_score(&g, qw, qh, 2, 2), 16);
        g[1 * qw + 1] = 200;
        assert_eq!(neighbourhood_score(&g, qw, qh, 2, 2), 16);
        g[2 * qw + 1] = 200;
        assert_eq!(neighbourhood_score(&g, qw, qh, 2, 2), 200);
    }

    fn window_mean(sig: &[f64], cx: usize, cy: usize, r: usize) -> f64 {
        let mut sum = 0.0;
        let mut n = 0.0;
        for y in cy - r..=cy + r {
            for x in cx - r..=cx + r {
                sum += sig[y * W + x];
                n += 1.0;
            }
        }
        sum / n
    }

    #[test]
    fn bright_bracket_measures_its_ratio_and_recovers_a_clipped_highlight() {
        // Bright light: a disc at 3x what the sensor records clips every channel of the 0 EV
        // reference, and the -2 EV frame holds it. Both carry the same exposure tags and no
        // asked ratio, so the merge has to measure the 1/4 itself.
        let dir = Scratch::new("bright-bracket");
        let p_ref = dir.path("ref.dng");
        let p_m2 = dir.path("m2.dng");
        let neutral = Some([0.55, 1.0, 0.72]);
        let disc = |x: isize, y: isize| (x - 192).pow(2) + (y - 144).pow(2) <= 40 * 40;
        let highlight = 3.0 * f64::from(WHITE - BLACK);
        make_frame(&p_ref, 11, 1.0, 8.0, 0, neutral, |x, y, v| if disc(x, y) { highlight } else { v });
        make_frame(&p_m2, 12, 0.25, 4.0, 0, neutral, |x, y, v| if disc(x, y) { highlight * 0.25 } else { v });

        let reference = PreparedRef::prepare(&p_ref).unwrap();
        let aligned = align_frame_file(&reference, &p_m2, None).unwrap();
        assert!((aligned.ratio - 0.25).abs() < 0.02, "measured ratio {}", aligned.ratio);
        assert_eq!((aligned.shifts.global_x, aligned.shifts.global_y), (0, 0));

        let out = merge_files(&p_ref, &[(&p_m2, None)]).unwrap();
        assert!((out.gain_ev - HEADROOM_EV).abs() < 0.05, "headroom {}", out.gain_ev);
        let sig = merged_signal(&out.merged_dng_bytes, out.gain_ev);
        let core = window_mean(&sig, 192, 144, 6);
        assert!((core / highlight - 1.0).abs() < 0.08, "highlight {core:.0}, scene {highlight:.0}");
        let away = window_mean(&sig, 60, 60, 2);
        let scene_away = window_mean(&(0..W * H).map(|i| scene((i % W) as isize, (i / W) as isize)).collect::<Vec<_>>(), 60, 60, 2);
        assert!((away - scene_away).abs() < 20.0, "outside the highlight {away:.0}, scene {scene_away:.0}");
    }

    #[test]
    fn aligns_a_frame_moved_across_and_down() {
        let dir = Scratch::new("move-xy");
        let p_ref = dir.path("ref.dng");
        let p_moved = dir.path("moved.dng");
        make_frame(&p_ref, 21, 1.0, 12.0, 0, None, |_, _, v| v);
        make_frame_xy(&p_moved, 22, 1.0, 12.0, (24, -16), None, |_, _, v| v);

        let reference = PreparedRef::prepare(&p_ref).unwrap();
        let aligned = align_frame_file(&reference, &p_moved, Some(1.0)).unwrap();
        let (gx, gy) = (aligned.shifts.global_x * 2, aligned.shifts.global_y * 2);
        assert_eq!((gx.abs(), gy.abs()), (24, 16), "global shift ({gx}, {gy})");
        assert_eq!(gx.signum(), -gy.signum(), "moved right and up, found ({gx}, {gy})");

        let ref_dng = MergeDng::from_file(&p_ref, false).unwrap();
        let single: Vec<f64> = ref_dng.pixels.iter().map(|&p| f64::from(p) - f64::from(BLACK)).collect();
        let out = merge_files(&p_ref, &[(&p_moved, Some(1.0))]).unwrap();
        let merged = merged_signal(&out.merged_dng_bytes, out.gain_ev);
        let ratio = measure_noise(&merged) / measure_noise(&single);
        assert!(ratio < 0.85, "noise ratio {ratio}: the moved frame wasn't merged in");
        let mid = window_mean(&merged, W / 2, H / 2, 3);
        let scene_mid = window_mean(&(0..W * H).map(|i| scene((i % W) as isize, (i / W) as isize)).collect::<Vec<_>>(), W / 2, H / 2, 3);
        assert!((mid - scene_mid).abs() < 15.0, "centre {mid:.0}, scene {scene_mid:.0}");
    }

    #[test]
    fn unusable_frames_are_left_out_and_a_burst_with_none_fails() {
        let dir = Scratch::new("unusable");
        let p_ref = dir.path("ref.dng");
        let p_good = dir.path("good.dng");
        let p_small = dir.path("small.dng");
        let p_rggb = dir.path("rggb.dng");
        let p_junk = dir.path("junk.dng");
        let p_missing = dir.path("missing.dng");
        make_frame(&p_ref, 31, 1.0, 12.0, 0, None, |_, _, v| v);
        make_frame(&p_good, 32, 1.0, 12.0, 0, None, |_, _, v| v);
        write_dng_with(&p_small, W / 2, H / 2, BGGR, &vec![300u16; (W / 2) * (H / 2)], None);
        write_dng_with(&p_rggb, W, H, RGGB, &vec![300u16; W * H], None);
        std::fs::write(&p_junk, b"not a dng at all").unwrap();

        let bad: Vec<(&Path, Option<f32>)> =
            [&p_small, &p_rggb, &p_junk, &p_missing].iter().map(|p| (p.as_path(), Some(1.0))).collect();
        let mut all = bad.clone();
        all.insert(2, (p_good.as_path(), Some(1.0)));

        let out = merge_files(&p_ref, &all).unwrap();
        assert!(out.report.starts_with("merged 2 frames"), "{}", out.report);
        let mut stream = StreamingMerge::start(&p_ref);
        for &(p, asked) in &all {
            stream.add_frame(p, asked);
        }
        let streamed = stream.finish().unwrap();
        assert_eq!(streamed.merged_dng_bytes, out.merged_dng_bytes);

        let err = merge_files(&p_ref, &bad).err().expect("merged a burst with no usable frame");
        assert!(format!("{err:#}").contains("No aligned frames"), "{err:#}");
        let mut stream = StreamingMerge::start(&p_ref);
        for &(p, asked) in &bad {
            stream.add_frame(p, asked);
        }
        assert!(stream.finish().is_err());

        // An unreadable reference fails the merge; the stream's frames don't wait on it forever.
        let mut stream = StreamingMerge::start(&p_junk);
        stream.add_frame(&p_good, Some(1.0));
        assert!(stream.finish().is_err());
        assert!(merge_files(&p_missing, &[(&p_good, Some(1.0))]).is_err());
    }

    #[test]
    fn damaged_dngs_are_errors_not_panics() {
        let dir = Scratch::new("damaged");
        let p = dir.path("ref.dng");
        make_frame(&p, 41, 1.0, 12.0, 0, Some([0.55, 1.0, 0.72]), |_, _, v| v);
        let bytes = std::fs::read(&p).unwrap();
        assert!(MergeDng::from_bytes(bytes.clone(), false).is_ok());

        // Cut short anywhere: a camera or merge killed mid-write.
        let strip_at = 8 + (2 + 11 * 12 + 4) + 32 + 8 + 24;
        for len in (0..strip_at + 64).chain((strip_at..bytes.len()).step_by(997)) {
            assert!(MergeDng::from_bytes(bytes[..len].to_vec(), false).is_err(), "parsed a DNG cut to {len} bytes");
        }
        // Wild values in each IFD entry's type, count and value/offset: Ok or Err, never a panic.
        for entry in 0..11 {
            for (field, width) in [(2usize, 2usize), (4, 4), (8, 4)] {
                for wild in [0u32, 1, 0xFFFF, 0xFFFF_FFFF, bytes.len() as u32] {
                    let mut b = bytes.clone();
                    let at = 10 + entry * 12 + field;
                    b[at..at + width].copy_from_slice(&wild.to_le_bytes()[..width]);
                    let _ = MergeDng::from_bytes(b, false);
                }
            }
        }
    }

    #[test]
    fn merged_dng_keeps_the_references_tags() {
        let dir = Scratch::new("roundtrip");
        let p_ref = dir.path("ref.dng");
        let p_m2 = dir.path("m2.dng");
        let neutral = Some([0.55, 1.0, 0.72]);
        make_frame(&p_ref, 51, 1.0, 12.0, 0, neutral, |_, _, v| v);
        make_frame(&p_m2, 52, 0.25, 6.0, 0, neutral, |_, _, v| v);

        let original = std::fs::read(&p_ref).unwrap();
        let reference = MergeDng::from_bytes(original.clone(), false).unwrap();
        let out = merge_files(&p_ref, &[(&p_m2, Some(0.25))]).unwrap();
        assert_eq!(*out.original_ref_bytes, original);
        assert_eq!((out.width, out.height), (W, H));
        let merged = MergeDng::from_bytes((*out.merged_dng_bytes).clone(), false).unwrap();
        assert_eq!((merged.width, merged.height), (reference.width, reference.height));
        assert_eq!(merged.cfa, reference.cfa);
        assert_eq!(merged.neutral, reference.neutral);
        assert_eq!((merged.exposure_time, merged.iso), (reference.exposure_time, reference.iso));
        assert_eq!(merged.black, [f32::from(MERGED_BLACK); 4]);
        assert_eq!(merged.white, 65535.0);
    }

    #[test]
    fn atomic_write_replaces_the_target_and_leaves_no_temp_file() {
        let dir = Scratch::new("atomic");
        let target = dir.path("raw.dng");
        std::fs::write(&target, b"captured").unwrap();
        atomic_write_bytes(&target, b"merged").unwrap();
        assert_eq!(std::fs::read(&target).unwrap(), b"merged");
        atomic_write_bytes(&dir.path("new.dng"), b"new").unwrap();
        assert_eq!(std::fs::read(dir.path("new.dng")).unwrap(), b"new");
        let names: Vec<String> = std::fs::read_dir(&dir.0)
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        assert!(names.iter().all(|n| !n.ends_with(".merging")), "{names:?}");
        assert!(atomic_write_bytes(&dir.path("no-such-folder").join("raw.dng"), b"x").is_err());
    }

    #[test]
    fn a_reference_thread_that_panics_wakes_its_waiters_with_an_error() {
        let slot = Arc::new(RefSlot::new());
        let held = Arc::clone(&slot);
        let waiter_slot = Arc::clone(&slot);
        // A frame thread already waiting for the reference, as in `add_frame`.
        let waiter = std::thread::spawn(move || waiter_slot.wait().map(|_| ()).map_err(|e| e.to_string()));
        let reference = std::thread::spawn(move || {
            let _wake_on_panic = FailOnDrop(held);
            panic!("prepare blew up");
        });
        assert!(reference.join().is_err());
        let woken = waiter.join().unwrap();
        assert!(woken.unwrap_err().contains("stopped unexpectedly"));
        assert!(slot.wait().is_err(), "finish must get the error too, not wait");
    }

    #[test]
    fn a_reference_that_is_set_is_not_replaced_by_the_guard() {
        let slot = Arc::new(RefSlot::new());
        slot.set(Err("damaged DNG".into()));
        drop(FailOnDrop(Arc::clone(&slot)));
        assert!(slot.wait().err().expect("the set error").to_string().contains("damaged DNG"));
    }

    #[test]
    fn streaming_merge_drop_cancels_and_joins_workers() {
        let dir = Scratch::new("stream-drop-join");
        let p_ref = dir.path("ref.dng");
        let p_f2 = dir.path("f2.dng");
        make_frame(&p_ref, 61, 1.0, 12.0, 0, None, |_, _, v| v);
        make_frame(&p_f2, 62, 0.5, 6.0, 0, None, |_, _, v| v);

        let mut stream = StreamingMerge::start(&p_ref);
        assert!(stream.add_frame(&p_f2, Some(0.5)));
        drop(stream);

        // Once Drop returns, worker threads have joined so files can be rewritten/removed cleanly.
        std::fs::remove_file(&p_ref).unwrap();
        std::fs::remove_file(&p_f2).unwrap();
    }

    #[test]
    fn from_bytes_rejects_white_less_than_or_equal_to_black() {
        let dir = Scratch::new("white-gt-black");
        let p = dir.path("ref.dng");
        make_frame(&p, 71, 1.0, 4.0, 0, None, |_, _, v| v);
        let bytes = std::fs::read(&p).unwrap();

        // Patch tag 50717 (WhiteLevel) inline value in IFD0.
        let count = u16::from_le_bytes([bytes[8], bytes[9]]) as usize;
        let white_val_off = (0..count)
            .find_map(|i| {
                let off = 10 + i * 12;
                let tag = u16::from_le_bytes([bytes[off], bytes[off + 1]]);
                (tag == 50717).then_some(off + 8)
            })
            .expect("WhiteLevel entry");

        for bad_white in [BLACK as u32, (BLACK - 1) as u32] {
            let mut bad = bytes.clone();
            bad[white_val_off..white_val_off + 4].copy_from_slice(&bad_white.to_le_bytes());
            assert!(
                MergeDng::from_bytes(bad, false).is_err(),
                "expected error for WhiteLevel={bad_white} <= BlackLevel={BLACK}"
            );
        }
    }

    #[test]
    fn measured_ratio_matches_scale_for_small_frames_under_516px() {
        let dir = Scratch::new("small-measured-ratio");
        for (w, h) in [(384usize, 288usize), (256usize, 192usize)] {
            let p_ref = dir.path(&format!("ref-{w}.dng"));
            let p_half = dir.path(&format!("half-{w}.dng"));
            let make_asym = |gain: f64| -> Vec<u16> {
                (0..w * h)
                    .map(|idx| {
                        let x = idx % w;
                        // Top-left quadrant is dark/near-floor; right half holds bright signal.
                        let sig = if x < w / 2 { 40.0 } else { 520.0 };
                        (f64::from(BLACK) + sig * gain).round().clamp(0.0, f64::from(WHITE)) as u16
                    })
                    .collect()
            };
            write_dng_with(&p_ref, w, h, BGGR, &make_asym(1.0), None);
            write_dng_with(&p_half, w, h, BGGR, &make_asym(0.5), None);

            let prep = PreparedRef::prepare(&p_ref).unwrap();
            let half_dng = MergeDng::from_file(&p_half, false).unwrap();
            let frame_small = rough_small(&Plane::quarter_luma(&half_dng));
            let ref_small = &prep.pyramid[2.min(prep.pyramid.len() - 1)];
            assert_eq!((ref_small.width, ref_small.height), (frame_small.width, frame_small.height));
            let ratio = measured_ratio(ref_small, &frame_small, &prep.dng, &half_dng).expect("measured ratio");
            assert!((ratio - 0.5).abs() < 0.05, "{w}x{h}: ratio {ratio} != 0.5");
        }
    }

    #[test]
    fn atomic_write_bytes_cleans_temp_and_keeps_target_when_rename_fails() {
        let dir = Scratch::new("atomic-fail");
        let target_dir = dir.path("raw.dng");
        std::fs::create_dir_all(&target_dir).unwrap();
        let sentinel = target_dir.join("keep.txt");
        std::fs::write(&sentinel, b"important").unwrap();

        assert!(atomic_write_bytes(&target_dir, b"overwrite").is_err());
        assert!(target_dir.is_dir());
        assert_eq!(std::fs::read(&sentinel).unwrap(), b"important");

        let names: Vec<String> = std::fs::read_dir(&dir.0)
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .collect();
        assert!(
            names.iter().all(|n| !n.ends_with(".merging") && !n.ends_with(".prev")),
            "leftover temp files: {names:?}"
        );
    }

    #[test]
    fn deep_shadow_merge_preserves_zero_mean_without_rectification_bias() {
        let dir = Scratch::new("shadow-pedestal");
        let p_ref = dir.path("ref.dng");
        let p_other = dir.path("other.dng");
        make_frame(&p_ref, 81, 0.0, 24.0, 0, None, |_, _, _| 0.0);
        make_frame(&p_other, 82, 0.0, 24.0, 0, None, |_, _, _| 0.0);

        let out = merge_files(&p_ref, &[(&p_other, Some(1.0))]).unwrap();
        let merged = MergeDng::from_bytes((*out.merged_dng_bytes).clone(), false).unwrap();
        assert_eq!(merged.black, [f32::from(MERGED_BLACK); 4]);
        assert_eq!(merged.white, 65535.0);

        let below_black = merged.pixels.iter().filter(|&&p| p < MERGED_BLACK).count();
        assert!(
            below_black * 100 >= merged.pixels.len() * 35,
            "expected >= 35% of zero-signal pixels below pedestal {MERGED_BLACK}, got {below_black}/{}",
            merged.pixels.len()
        );

        let sig = merged_signal(&out.merged_dng_bytes, out.gain_ev);
        let mean = sig.iter().sum::<f64>() / sig.len() as f64;
        assert!(mean.abs() < 1.5, "zero-signal mean biased to {mean:.3} DN");
    }

    /// Four frames of a still scene with the hand moving between them (even shifts, so they line
    /// up to the pixel) and a bright square crossing it, each frame's square further right.
    fn long_exposure_frames(dir: &Scratch) -> (PathBuf, Vec<PathBuf>) {
        const HAND: [(isize, isize); 4] = [(0, 0), (24, 10), (-18, 16), (8, -22)];
        let paths: Vec<PathBuf> = (0..4).map(|i| dir.path(&format!("f{i}.dng"))).collect();
        for (i, path) in paths.iter().enumerate() {
            let sq = LONG_SQUARES[i];
            make_frame_xy(path, 40 + i as u64, 1.0, 12.0, HAND[i], None, move |x, y, v| {
                if (sq..sq + 40).contains(&x) && (120..160).contains(&y) { v + 400.0 } else { v }
            });
        }
        (paths[0].clone(), paths[1..].to_vec())
    }

    const LONG_SQUARES: [isize; 4] = [60, 130, 200, 270];

    fn equal_frames(others: &[PathBuf]) -> Vec<(&Path, Option<f32>)> {
        others.iter().map(|p| (p.as_path(), Some(1.0))).collect()
    }

    /// The mean of `sig` less the scene over the 4×4 block at (`x`, `y`).
    fn excess(sig: &[f64], x: usize, y: usize) -> f64 {
        let mut sum = 0.0;
        for yy in y..y + 4 {
            for xx in x..x + 4 {
                sum += sig[yy * W + xx] - scene(xx as isize, yy as isize);
            }
        }
        sum / 16.0
    }

    #[test]
    fn long_exposure_lines_up_the_hand_and_keeps_what_moved() {
        let dir = Scratch::new("long-exposure");
        let (reference, others) = long_exposure_frames(&dir);
        let out = merge_files_long(&reference, &equal_frames(&others)).unwrap();
        assert_eq!(out.gain_ev, 0.0);
        assert!(out.report.starts_with("long exposure of 4 frames"), "{}", out.report);
        let sig = merged_signal(&out.merged_dng_bytes, 0.0);

        // The still scene is sharp: lined up, it is off the scene by noise alone (σ 12 a frame, 6 for four).
        let (mut sq, mut n) = (0.0f64, 0usize);
        for y in 40..100 {
            for x in 40..W - 40 {
                let d = sig[y * W + x] - scene(x as isize, y as isize);
                sq += d * d;
                n += 1;
            }
        }
        let rms = (sq / n as f64).sqrt();
        assert!(rms < 7.0, "still scene off by {rms:.1} DN rms");

        // Every frame's square is there at a quarter of its brightness: none is left out as a ghost.
        for sq in LONG_SQUARES {
            let e = excess(&sig, sq as usize + 18, 138);
            assert!((e - 100.0).abs() < 15.0, "square at {sq}: {e:+.0} DN, wanted +100");
        }

        // The burst merge, made to freeze motion, leaves the other frames' squares out.
        let hdr = merge_files(&reference, &equal_frames(&others)).unwrap();
        let hdr_sig = merged_signal(&hdr.merged_dng_bytes, hdr.gain_ev);
        let e = excess(&hdr_sig, LONG_SQUARES[2] as usize + 18, 138);
        assert!(e < 40.0, "the burst merge kept a ghost: {e:+.0} DN");
    }

    #[test]
    fn long_exposure_streaming_matches_the_files_in_any_order() {
        let dir = Scratch::new("long-stream");
        let (reference, others) = long_exposure_frames(&dir);
        let mut stream = StreamingLongExposure::start(&reference);
        for path in others.iter().rev() {
            assert!(stream.add_frame(path, Some(1.0)));
        }
        let streamed = stream.finish().unwrap();
        let oneshot = merge_files_long(&reference, &equal_frames(&others)).unwrap();
        assert_eq!(streamed.merged_dng_bytes, oneshot.merged_dng_bytes);
        assert_eq!(streamed.original_ref_bytes.as_slice(), std::fs::read(&reference).unwrap().as_slice());
    }

    #[test]
    fn long_exposure_edges_average_the_frames_that_reach_them() {
        let dir = Scratch::new("long-edges");
        let (reference, others) = long_exposure_frames(&dir);
        let out = merge_files_long(&reference, &equal_frames(&others)).unwrap();
        let sig = merged_signal(&out.merged_dng_bytes, 0.0);
        // Two of the four frames don't reach the top-left corner; the other two aren't dimmed.
        let e = excess(&sig, 0, 0);
        assert!(e.abs() < 10.0, "corner off by {e:+.0} DN");
        // Without a single frame to add, there's no long exposure.
        assert!(StreamingLongExposure::start(&reference).finish().is_err());
    }

    #[test]
    fn ghosted_dark_bracket_in_bright_sky_does_not_spike_clipped_channels_or_punch_holes() {
        // Reproduces the bright-sky yellow-band + 9x9-quad cutout bug: a 3-frame [0, 0, -2] EV
        // burst has headroom = 4x (brightest = 4 * range), while the -2 EV frame is ghost-rejected
        // over a wide bright sky gradient crossing 0 EV Green (and Red) clip. Clipped quads more
        // than RADIUS = 4 quads from unclipped sky must stay neutral and continuous at local
        // participating levels instead of spiking 4x to global `brightest`.
        let dir = Scratch::new("ghosted-sky-fallback");
        let p_ref = dir.path("ref.dng");
        let p_zero = dir.path("zero.dng");
        let p_m2 = dir.path("m2.dng");
        let neutral = [0.65, 1.0, 0.50];
        let range = f64::from(WHITE - BLACK);

        let write_sky = |path: &Path, gain: f64, ghost_sky: bool, seed: u64| {
            let mut s = seed.wrapping_add(0x9E37_79B9_7F4A_7C15);
            let mut next_f = || -> f64 {
                s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                ((s >> 11) as f64) / ((1u64 << 53) as f64)
            };
            let mut px = Vec::with_capacity(W * H);
            for y in 0..H {
                for x in 0..W {
                    // RGGB: (0,0)=R, (1,0)=G, (0,1)=G, (1,1)=B
                    let ch = match (y & 1, x & 1) {
                        (0, 0) => 0,
                        (1, 1) => 2,
                        _ => 1,
                    };
                    let sig = if y < 144 {
                        let l = 0.65 + 1.85 * (x as f64 / (W - 1) as f64);
                        let mul = if ghost_sky { 0.10 } else { 1.0 };
                        l * neutral[ch] * range * gain * mul
                    } else {
                        let fg = 0.18
                            + 0.10 * (x as f64 / 11.0).sin() * (y as f64 / 9.0).cos()
                            + 0.08 * (x as f64 / W as f64);
                        fg * neutral[ch] * range * gain
                    };
                    let u1 = next_f().clamp(1e-12, 1.0 - 1e-12);
                    let u2 = next_f();
                    let n = (-2.0 * u1.ln()).sqrt() * (2.0 * std::f64::consts::PI * u2).cos() * 4.0;
                    px.push((f64::from(BLACK) + sig + n).round().clamp(0.0, f64::from(WHITE)) as u16);
                }
            }
            write_dng_with(path, W, H, RGGB, &px, Some(neutral));
        };

        write_sky(&p_ref, 1.0, false, 101);
        write_sky(&p_zero, 1.0, false, 102);
        write_sky(&p_m2, 0.25, true, 103);

        let out = merge_files(&p_ref, &[(&p_zero, Some(1.0)), (&p_m2, Some(0.25))]).unwrap();
        assert!(out.gain_ev >= 1.9, "expected -2 EV headroom, got {}", out.gain_ev);
        let sig = merged_signal(&out.merged_dng_bytes, out.gain_ev);

        // Sweep across the entire sky interior (well past RADIUS = 4 quads from unclipped sky and
        // from the foreground horizon): verify every quad stays neutral (no 4x G/R spike) and
        // bounded by local participating 0 EV levels (no 4x brightest white shelf).
        for y in (16..112).step_by(2) {
            let mut prev_g_wb: Option<f64> = None;
            for x in (16..W - 16).step_by(2) {
                let r_wb = sig[y * W + x] / neutral[0];
                let g_wb = (sig[y * W + x + 1] + sig[(y + 1) * W + x]) * 0.5 / neutral[1];
                let b_wb = sig[(y + 1) * W + x + 1] / neutral[2];
                let hi = r_wb.max(g_wb).max(b_wb);
                let lo = r_wb.min(g_wb).min(b_wb);
                assert!(
                    hi / lo.max(1.0) <= 1.15,
                    "chroma spike at ({x},{y}): WB=[{r_wb:.1}, {g_wb:.1}, {b_wb:.1}]"
                );
                assert!(
                    g_wb <= 2.25 * range,
                    "ghosted sky jumped toward global brightest at ({x},{y}): g_wb={g_wb:.1} vs range={range:.1}"
                );
                if let Some(prev) = prev_g_wb {
                    assert!(
                        (g_wb - prev).abs() <= 0.20 * range,
                        "sharp highlight discontinuity at ({x},{y}): {prev:.1} -> {g_wb:.1}"
                    );
                }
                prev_g_wb = Some(g_wb);
            }
        }
    }

    #[test]
    fn tight_aligned_quad_ratio_accepts_hardware_exposure_deviation_beyond_10_percent() {
        // Real phones can quantize short daylight -2 EV shutter speeds >10% away from asked 0.25.
        // A tight aligned quad_ratio histogram must trust the measured 0.22 ratio and re-align so
        // the -2 EV bracket is not ghost-rejected across the bright sky.
        let dir = Scratch::new("tight-ratio-trust");
        let p_ref = dir.path("ref.dng");
        let p_m2 = dir.path("m2.dng");
        let neutral = [0.65, 1.0, 0.50];
        let range = f64::from(WHITE - BLACK);

        let write_frame = |path: &Path, gain: f64, seed: u64| {
            let mut s = seed.wrapping_add(0x9E37_79B9_7F4A_7C15);
            let mut next_f = || -> f64 {
                s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                ((s >> 11) as f64) / ((1u64 << 53) as f64)
            };
            let mut px = Vec::with_capacity(W * H);
            for y in 0..H {
                for x in 0..W {
                    let ch = match (y & 1, x & 1) {
                        (0, 0) => 0,
                        (1, 1) => 2,
                        _ => 1,
                    };
                    let sig = if y < 120 {
                        // Bright neutral sky at 2.2x range (clips 0 EV G/R/B, clean in -2 EV).
                        2.2 * neutral[ch] * range * gain
                    } else {
                        let fg = 0.22
                            + 0.12 * (x as f64 / 11.0).sin() * (y as f64 / 9.0).cos()
                            + 0.08 * (x as f64 / W as f64);
                        fg * neutral[ch] * range * gain
                    };
                    let u1 = next_f().clamp(1e-12, 1.0 - 1e-12);
                    let u2 = next_f();
                    let n = (-2.0 * u1.ln()).sqrt() * (2.0 * std::f64::consts::PI * u2).cos() * 3.0;
                    px.push((f64::from(BLACK) + sig + n).round().clamp(0.0, f64::from(WHITE)) as u16);
                }
            }
            write_dng_with(path, W, H, RGGB, &px, Some(neutral));
        };

        write_frame(&p_ref, 1.0, 201);
        write_frame(&p_m2, 0.22, 202);

        let prep = PreparedRef::prepare(&p_ref).unwrap();
        let aligned = align_frame_file(&prep, &p_m2, Some(0.25)).unwrap();
        assert!(
            (aligned.ratio - 0.22).abs() < 0.015,
            "expected tight measured ratio ~0.22 instead of asked 0.25, got {}",
            aligned.ratio
        );
        assert_eq!((aligned.shifts.global_x, aligned.shifts.global_y), (0, 0));

        let out = merge_files(&p_ref, &[(&p_m2, Some(0.25))]).unwrap();
        let sig = merged_signal(&out.merged_dng_bytes, out.gain_ev);
        let y = 60;
        let x = 192;
        let r_wb = sig[y * W + x] / neutral[0];
        let g_wb = (sig[y * W + x + 1] + sig[(y + 1) * W + x]) * 0.5 / neutral[1];
        let b_wb = sig[(y + 1) * W + x + 1] / neutral[2];
        assert!(
            (g_wb / (2.2 * range) - 1.0).abs() < 0.08,
            "recovered sky G {g_wb:.1} should match 2.2x range ({:.1})",
            2.2 * range
        );
        assert!((r_wb / g_wb - 1.0).abs() < 0.08 && (b_wb / g_wb - 1.0).abs() < 0.08);
    }

    #[test]
    fn select_ratio_rejects_wide_spread_or_extreme_measured_deviations() {
        // Within RATIO_TRUST (10%): trusted even with wider spread.
        assert!((select_ratio(Some(0.25), Some(QuadRatio { ratio: 0.26, iqr_stops: 0.50 }), 0.25) - 0.26).abs() < 1e-6);
        // Beyond 10% with tight spread: trusted (shutter quantization / clamping).
        assert!((select_ratio(Some(0.25), Some(QuadRatio { ratio: 0.22, iqr_stops: 0.08 }), 0.25) - 0.22).abs() < 1e-6);
        assert!((select_ratio(Some(0.25), Some(QuadRatio { ratio: 0.35, iqr_stops: 0.12 }), 0.25) - 0.35).abs() < 1e-6);
        // Beyond 10% with wide spread (misaligned scene): falls back to asked.
        assert!((select_ratio(Some(0.25), Some(QuadRatio { ratio: 0.35, iqr_stops: 0.60 }), 0.25) - 0.25).abs() < 1e-6);
        // Beyond RATIO_TRUST_TIGHT_STOPS (>1.05 stops): falls back to asked even if tight.
        assert!((select_ratio(Some(0.25), Some(QuadRatio { ratio: 0.60, iqr_stops: 0.05 }), 0.25) - 0.25).abs() < 1e-6);
    }
}
