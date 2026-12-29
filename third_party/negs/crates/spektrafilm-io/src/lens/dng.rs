//! DNG lens corrections (DNG 1.6 specification, chapter 7):
//! - `OpcodeList2`: `GainMap` (opcode 9, applied to linearised sensor data
//!   before demosaicing). Silvr's develops use these, behind the lens
//!   correction switch; upstream's [`crate::gain_map`] reads the same opcodes
//!   for the decode paths that don't, so a develop never applies both.
//! - `OpcodeList3`: `WarpRectilinear` (opcode 1: radial and tangential
//!   distortion, per plane, so also lateral chromatic aberration) and
//!   `FixVignetteRadial` (opcode 3), defined on the linear reference image
//!   (the active area) with radii normalised to the distance from the optical
//!   centre to the farthest corner.

use rawler::decoders::WellKnownIFD;
use rawler::formats::tiff::Value;
#[cfg(test)]
use rawler::imgop::{Point, Rect};
#[cfg(test)]
use rawler::rawimage::RawImageData;
use rawler::rawsource::RawSource;
#[cfg(test)]
use rayon::prelude::*;

use super::{Area, Model, Profile, Source};

const OPCODE_LIST2: u16 = 51009;
const OPCODE_LIST3: u16 = 51022;
const WARP_RECTILINEAR: u32 = 1;
const FIX_VIGNETTE_RADIAL: u32 = 3;
const GAIN_MAP: u32 = 9;

#[derive(Clone, Debug, PartialEq)]
pub(super) struct Opcodes {
    pub warp: Option<Warp>,
    pub vignette: Option<Vignette>,
}

/// Per plane `[kr0, kr1, kr2, kr3, kt0, kt1]`; one plane applies to all.
#[derive(Clone, Debug, PartialEq)]
pub(super) struct Warp {
    pub planes: Vec<[f64; 6]>,
    /// Optical centre, normalised to the area.
    pub centre: (f64, f64),
}

/// Gain `1 + k0 r² + k1 r⁴ + k2 r⁶ + k3 r⁸ + k4 r¹⁰`.
#[derive(Clone, Debug, PartialEq)]
pub(super) struct Vignette {
    pub k: [f64; 5],
    pub centre: (f64, f64),
}

pub(super) fn read(src: &RawSource) -> Option<Profile> {
    if !crate::raw::is_dng(src.buf()) {
        return None;
    }
    let bytes = read_opcode_list(src, OPCODE_LIST3)?;
    let opcodes = parse(&bytes)?;
    Some(Profile { source: Source::Dng, model: Model::Dng(opcodes) })
}

/// Reads `OpcodeList3` (lens warp/vignette), `OpcodeList2` (`GainMap`s),
/// upstream `gain_map::GainMap`s, and EXIF orientation from a DNG in one
/// `rawler::get_decoder` pass.
pub(super) struct DngSideData {
    pub profile: Option<Profile>,
    pub lens_gain_maps: Option<GainMaps>,
    pub raw_gain_maps: Vec<crate::gain_map::GainMap>,
    pub orientation: Option<u16>,
}

pub(super) fn read_dng_side_data(src: &RawSource) -> DngSideData {
    if !crate::raw::is_dng(src.buf()) {
        return DngSideData {
            profile: None,
            lens_gain_maps: None,
            raw_gain_maps: Vec::new(),
            orientation: None,
        };
    }
    let Ok(decoder) = rawler::get_decoder(src) else {
        return DngSideData {
            profile: None,
            lens_gain_maps: None,
            raw_gain_maps: Vec::new(),
            orientation: None,
        };
    };
    let orientation = decoder
        .raw_metadata(src, &rawler::decoders::RawDecodeParams::default())
        .ok()
        .and_then(|m| m.exif.orientation);
    let Ok(Some(tags)) = decoder.ifd(WellKnownIFD::VirtualDngRawTags) else {
        return DngSideData {
            profile: None,
            lens_gain_maps: None,
            raw_gain_maps: Vec::new(),
            orientation,
        };
    };
    let bytes_for = |tag: u16| match &tags.get_entry(tag)?.value {
        Value::Undefined(b) | Value::Byte(b) => Some(b.as_slice()),
        _ => None,
    };
    let profile = bytes_for(OPCODE_LIST3)
        .and_then(parse)
        .map(|opcodes| Profile { source: Source::Dng, model: Model::Dng(opcodes) });
    let lens_gain_maps = bytes_for(OPCODE_LIST2).and_then(parse_gain_maps);
    let raw_gain_maps = crate::gain_map::read_from_ifd(&tags);
    DngSideData {
        profile,
        lens_gain_maps,
        raw_gain_maps,
        orientation,
    }
}

fn read_opcode_list(src: &RawSource, tag: u16) -> Option<Vec<u8>> {
    let decoder = rawler::get_decoder(src).ok()?;
    let tags = decoder.ifd(WellKnownIFD::VirtualDngRawTags).ok()??;
    match &tags.get_entry(tag)?.value {
        Value::Undefined(b) | Value::Byte(b) => Some(b.clone()),
        _ => None,
    }
}

fn be_u32(b: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_be_bytes(b.get(at..at + 4)?.try_into().ok()?))
}

fn be_f32(b: &[u8], at: usize) -> Option<f32> {
    let v = f32::from_be_bytes(b.get(at..at + 4)?.try_into().ok()?);
    v.is_finite().then_some(v)
}

fn be_f64(b: &[u8], at: usize) -> Option<f64> {
    let v = f64::from_be_bytes(b.get(at..at + 8)?.try_into().ok()?);
    v.is_finite().then_some(v)
}

fn centre(b: &[u8], at: usize) -> Option<(f64, f64)> {
    let c = (be_f64(b, at)?, be_f64(b, at + 8)?);
    ((0.0..=1.0).contains(&c.0) && (0.0..=1.0).contains(&c.1)).then_some(c)
}

/// Parse a big-endian opcode list, keeping the first warp and vignette. An
/// opcode that does not parse is skipped, as are unknown ones.
pub(super) fn parse(b: &[u8]) -> Option<Opcodes> {
    let count = be_u32(b, 0)?;
    let mut at = 4;
    let mut out = Opcodes { warp: None, vignette: None };
    for _ in 0..count.min(256) {
        let id = be_u32(b, at)?;
        let size = be_u32(b, at + 12)? as usize;
        let body = b.get(at + 16..at + 16 + size)?;
        at += 16 + size;
        match id {
            WARP_RECTILINEAR if out.warp.is_none() => out.warp = warp(body),
            FIX_VIGNETTE_RADIAL if out.vignette.is_none() => out.vignette = vignette(body),
            _ => {}
        }
    }
    (out.warp.is_some() || out.vignette.is_some()).then_some(out)
}

fn warp(b: &[u8]) -> Option<Warp> {
    let n = be_u32(b, 0)? as usize;
    if n != 1 && n != 3 {
        return None;
    }
    let mut planes = Vec::with_capacity(n);
    for p in 0..n {
        let mut k = [0.0; 6];
        for (i, v) in k.iter_mut().enumerate() {
            *v = be_f64(b, 4 + 8 * (6 * p + i))?;
        }
        planes.push(k);
    }
    let centre = centre(b, 4 + 8 * 6 * n)?;
    let identity = planes.iter().all(|k| *k == [1.0, 0.0, 0.0, 0.0, 0.0, 0.0]);
    (!identity).then_some(Warp { planes, centre })
}

fn vignette(b: &[u8]) -> Option<Vignette> {
    let mut k = [0.0; 5];
    for (i, v) in k.iter_mut().enumerate() {
        *v = be_f64(b, 8 * i)?;
    }
    let centre = centre(b, 40)?;
    (k != [0.0; 5]).then_some(Vignette { k, centre })
}

/// Optical centre in image pixels and the normalising distance to the
/// farthest corner of `area`.
fn frame(c: (f64, f64), area: Area) -> (f64, f64, f64) {
    let [left, top, w, h] = area;
    let (cx, cy) = (left + c.0 * w, top + c.1 * h);
    let mx = (cx - left).abs().max((left + w - cx).abs());
    let my = (cy - top).abs().max((top + h - cy).abs());
    (cx, cy, mx.hypot(my).max(1e-9))
}

pub(super) struct Placed<'a> {
    warp: Option<(&'a Warp, f64, f64, f64)>,
    vignette: Option<(&'a Vignette, f64, f64, f64)>,
}

impl Opcodes {
    pub(super) fn place(&self, area: Area) -> Placed<'_> {
        Placed {
            warp: self.warp.as_ref().map(|w| {
                let (cx, cy, m) = frame(w.centre, area);
                (w, cx, cy, m)
            }),
            vignette: self.vignette.as_ref().map(|v| {
                let (cx, cy, m) = frame(v.centre, area);
                (v, cx, cy, m)
            }),
        }
    }
}

impl Placed<'_> {
    pub(super) fn gain(&self, x: f64, y: f64) -> f64 {
        let Some((v, cx, cy, m)) = self.vignette else { return 1.0 };
        let r2 = ((x - cx) / m).powi(2) + ((y - cy) / m).powi(2);
        let k = &v.k;
        1.0 + r2 * (k[0] + r2 * (k[1] + r2 * (k[2] + r2 * (k[3] + r2 * k[4]))))
    }

    pub(super) fn splits_planes(&self) -> bool {
        self.warp.is_some_and(|(w, ..)| w.planes.windows(2).any(|p| p[0] != p[1]))
    }

    pub(super) fn source(&self, plane: usize, x: f64, y: f64) -> (f64, f64) {
        let Some((w, cx, cy, m)) = self.warp else { return (x, y) };
        let k = &w.planes[plane.min(w.planes.len() - 1)];
        let (dx, dy) = ((x - cx) / m, (y - cy) / m);
        let r2 = dx * dx + dy * dy;
        let f = k[0] + r2 * (k[1] + r2 * (k[2] + r2 * k[3]));
        let tx = k[4] * 2.0 * dx * dy + k[5] * (r2 + 2.0 * dx * dx);
        let ty = k[5] * 2.0 * dx * dy + k[4] * (r2 + 2.0 * dy * dy);
        (cx + m * (f * dx + tx), cy + m * (f * dy + ty))
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct GainMap {
    pub top: usize,
    pub left: usize,
    pub bottom: usize,
    pub right: usize,
    pub plane: usize,
    pub planes: usize,
    pub row_pitch: usize,
    pub col_pitch: usize,
    pub map_points_v: usize,
    pub map_points_h: usize,
    pub map_spacing_v: f64,
    pub map_spacing_h: f64,
    pub map_origin_v: f64,
    pub map_origin_h: f64,
    pub map_planes: usize,
    pub gains: Vec<f32>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct GainMaps(pub Vec<GainMap>);

/// Parse big-endian `OpcodeList2`, keeping valid non-identity `GainMap` opcodes.
pub(crate) fn parse_gain_maps(b: &[u8]) -> Option<GainMaps> {
    let count = be_u32(b, 0)?;
    let mut at = 4;
    let mut maps = Vec::new();
    for _ in 0..count.min(256) {
        let id = be_u32(b, at)?;
        let size = be_u32(b, at + 12)? as usize;
        let body = b.get(at + 16..at + 16 + size)?;
        at += 16 + size;
        if id == GAIN_MAP {
            if let Some(map) = gain_map(body) {
                maps.push(map);
            }
        }
    }
    (!maps.is_empty()).then_some(GainMaps(maps))
}

fn gain_map(b: &[u8]) -> Option<GainMap> {
    if b.len() < 76 {
        return None;
    }
    let top = be_u32(b, 0)? as usize;
    let left = be_u32(b, 4)? as usize;
    let bottom = be_u32(b, 8)? as usize;
    let right = be_u32(b, 12)? as usize;
    let plane = be_u32(b, 16)? as usize;
    let planes = be_u32(b, 20)? as usize;
    let row_pitch = be_u32(b, 24)? as usize;
    let col_pitch = be_u32(b, 28)? as usize;
    let map_points_v = be_u32(b, 32)? as usize;
    let map_points_h = be_u32(b, 36)? as usize;
    let map_spacing_v = be_f64(b, 40)?;
    let map_spacing_h = be_f64(b, 48)?;
    let map_origin_v = be_f64(b, 56)?;
    let map_origin_h = be_f64(b, 64)?;
    let map_planes = be_u32(b, 72)? as usize;

    if top >= bottom
        || left >= right
        || planes < 1
        || row_pitch < 1
        || col_pitch < 1
        || !(1..=4096).contains(&map_points_v)
        || !(1..=4096).contains(&map_points_h)
        || !(1..=4).contains(&map_planes)
        || (map_points_v > 1 && map_spacing_v <= 0.0)
        || (map_points_h > 1 && map_spacing_h <= 0.0)
    {
        return None;
    }

    let n = map_points_v.checked_mul(map_points_h)?.checked_mul(map_planes)?;
    if b.len() < 76 + n.checked_mul(4)? {
        return None;
    }
    let mut gains = Vec::with_capacity(n);
    for i in 0..n {
        let g = be_f32(b, 76 + i * 4)?;
        if !g.is_finite() || g <= 0.0 {
            return None;
        }
        gains.push(g);
    }
    if gains.iter().all(|&g| g == 1.0) {
        return None;
    }
    Some(GainMap {
        top,
        left,
        bottom,
        right,
        plane,
        planes,
        row_pitch,
        col_pitch,
        map_points_v,
        map_points_h,
        map_spacing_v,
        map_spacing_h,
        map_origin_v,
        map_origin_h,
        map_planes,
        gains,
    })
}

#[cfg(test)]
impl GainMap {
    pub fn gain_at(&self, r: usize, c: usize, active_w: usize, active_h: usize, mp: usize) -> f32 {
        let v_rel = r as f64 / active_h.max(1) as f64;
        let h_rel = c as f64 / active_w.max(1) as f64;
        let gv = if self.map_points_v <= 1 {
            0.0
        } else {
            ((v_rel - self.map_origin_v) / self.map_spacing_v).clamp(0.0, (self.map_points_v - 1) as f64)
        };
        let gh = if self.map_points_h <= 1 {
            0.0
        } else {
            ((h_rel - self.map_origin_h) / self.map_spacing_h).clamp(0.0, (self.map_points_h - 1) as f64)
        };
        let iv = (gv.floor() as usize).min(self.map_points_v - 1);
        let ih = (gh.floor() as usize).min(self.map_points_h - 1);
        let iv1 = (iv + 1).min(self.map_points_v - 1);
        let ih1 = (ih + 1).min(self.map_points_h - 1);
        let fv = (gv - iv as f64) as f32;
        let fh = (gh - ih as f64) as f32;
        let mp = mp.min(self.map_planes - 1);
        let at = |vi: usize, hi: usize| self.gains[(vi * self.map_points_h + hi) * self.map_planes + mp];
        let g00 = at(iv, ih);
        let g01 = at(iv, ih1);
        let g10 = at(iv1, ih);
        let g11 = at(iv1, ih1);
        let top = g00 + (g01 - g00) * fh;
        let bot = g10 + (g11 - g10) * fh;
        top + (bot - top) * fv
    }

    fn covers(&self, r: usize, c: usize) -> bool {
        r >= self.top
            && r < self.bottom
            && c >= self.left
            && c < self.right
            && (r - self.top) % self.row_pitch == 0
            && (c - self.left) % self.col_pitch == 0
    }

    fn col_lut(&self, active_w: usize) -> Vec<(usize, f32)> {
        let c_end = self.right.min(active_w);
        if self.left >= c_end || self.col_pitch == 0 {
            return Vec::new();
        }
        let inv_w = 1.0 / active_w.max(1) as f64;
        let max_ih = self.map_points_h - 1;
        let mut lut = Vec::with_capacity((c_end - self.left + self.col_pitch - 1) / self.col_pitch);
        let mut c = self.left;
        while c < c_end {
            let gh = if self.map_points_h <= 1 {
                0.0
            } else {
                ((c as f64 * inv_w - self.map_origin_h) / self.map_spacing_h).clamp(0.0, max_ih as f64)
            };
            let ih = (gh.floor() as usize).min(max_ih);
            let fh = (gh - ih as f64) as f32;
            lut.push((ih, fh));
            c += self.col_pitch;
        }
        lut
    }
}

#[cfg(test)]
#[allow(dead_code)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ChannelGainLayout {
    Bayer2x2([u8; 4]),
    MultiPlane(usize),
    SinglePlaneQuad,
}

#[cfg(test)]
fn fill_row_gains(
    map: &GainMap,
    iv: usize,
    iv1: usize,
    fv: f32,
    mp: usize,
    row_gains: &mut Vec<f32>,
    row_diffs: &mut Vec<f32>,
) {
    let mp = mp.min(map.map_planes - 1);
    row_gains.clear();
    row_diffs.clear();
    row_gains.reserve(map.map_points_h + 1);
    row_diffs.reserve(map.map_points_h + 1);
    for hi in 0..map.map_points_h {
        let g0 = map.gains[(iv * map.map_points_h + hi) * map.map_planes + mp];
        let g1 = map.gains[(iv1 * map.map_points_h + hi) * map.map_planes + mp];
        row_gains.push(g0 + (g1 - g0) * fv);
    }
    if let Some(&last) = row_gains.last() {
        row_gains.push(last);
    }
    for hi in 0..map.map_points_h {
        row_diffs.push(row_gains[hi + 1] - row_gains[hi]);
    }
}

#[cfg(test)]
pub(crate) struct ChannelGainSampler<'a> {
    maps: &'a GainMaps,
    active_w: usize,
    active_h: usize,
    layout: ChannelGainLayout,
    col_luts: Vec<Vec<(usize, f32)>>,
}

#[cfg(test)]
#[allow(dead_code)]
impl<'a> ChannelGainSampler<'a> {
    pub(crate) fn new(
        maps: &'a GainMaps,
        active_w: usize,
        active_h: usize,
        layout: ChannelGainLayout,
    ) -> Self {
        let col_luts = maps.0.iter().map(|m| m.col_lut(active_w)).collect();
        Self { maps, active_w, active_h, layout, col_luts }
    }

    pub(crate) fn is_per_pixel(&self) -> bool {
        matches!(self.layout, ChannelGainLayout::MultiPlane(_))
    }

    pub(crate) fn row_width(&self) -> usize {
        if self.is_per_pixel() {
            self.active_w
        } else {
            (self.active_w + 1) / 2
        }
    }

    pub(crate) fn row_index(&self, active_y: usize) -> usize {
        if self.is_per_pixel() { active_y } else { active_y >> 1 }
    }

    pub(crate) fn col_index(&self, active_x: usize) -> usize {
        if self.is_per_pixel() { active_x } else { active_x >> 1 }
    }

    /// Fill `out_row` (`len >= row_width()`) with per-channel minimum effective GainMap gains
    /// matching `GainMaps::channel_gains_at`.
    pub(crate) fn fill_row(
        &self,
        row_idx: usize,
        out_row: &mut [[f32; 3]],
        even_buf: &mut Vec<f32>,
        odd_buf: &mut Vec<f32>,
        row_gains: &mut Vec<f32>,
        row_diffs: &mut Vec<f32>,
    ) {
        let rw = self.row_width();
        if rw == 0 || self.active_h == 0 {
            return;
        }
        let inv_h = 1.0 / self.active_h.max(1) as f64;

        if let ChannelGainLayout::MultiPlane(cpp) = self.layout {
            let r = row_idx.min(self.active_h - 1);
            out_row[..rw].fill([1.0; 3]);
            let v_rel = r as f64 * inv_h;
            for (m_idx, map) in self.maps.0.iter().enumerate() {
                let col_lut = &self.col_luts[m_idx];
                if col_lut.is_empty()
                    || r < map.top
                    || r >= map.bottom
                    || (r - map.top) % map.row_pitch != 0
                    || map.plane >= cpp
                {
                    continue;
                }
                let gv = if map.map_points_v <= 1 {
                    0.0
                } else {
                    ((v_rel - map.map_origin_v) / map.map_spacing_v)
                        .clamp(0.0, (map.map_points_v - 1) as f64)
                };
                let iv = (gv.floor() as usize).min(map.map_points_v - 1);
                let iv1 = (iv + 1).min(map.map_points_v - 1);
                let fv = (gv - iv as f64) as f32;
                let plane_count = map.planes.min(cpp - map.plane);
                for p in 0..plane_count {
                    let ch = map.plane + p;
                    if ch >= 3 {
                        continue;
                    }
                    fill_row_gains(map, iv, iv1, fv, p, row_gains, row_diffs);
                    let mut c = map.left;
                    for &(ih, fh) in col_lut {
                        out_row[c][ch] *= row_gains[ih] + row_diffs[ih] * fh;
                        c += map.col_pitch;
                    }
                }
            }
            for px in &mut out_row[..rw] {
                for v in px.iter_mut() {
                    *v = if v.is_finite() { v.max(1e-6) } else { 1.0 };
                }
            }
            return;
        }

        even_buf.resize(rw, 1.0);
        odd_buf.resize(rw, 1.0);
        out_row[..rw].fill([f32::INFINITY; 3]);

        let r0 = (row_idx * 2).min(self.active_h - 1);
        let r1 = (r0 + 1).min(self.active_h - 1);
        let has_trailing_odd = (self.active_w & 1) == 0;
        let pair_w = if has_trailing_odd { rw } else { rw - 1 };

        for rr in r0..=r1 {
            even_buf[..rw].fill(1.0);
            odd_buf[..rw].fill(1.0);
            let v_rel = rr as f64 * inv_h;

            for (m_idx, map) in self.maps.0.iter().enumerate() {
                let col_lut = &self.col_luts[m_idx];
                if col_lut.is_empty()
                    || map.plane != 0
                    || rr < map.top
                    || rr >= map.bottom
                    || (rr - map.top) % map.row_pitch != 0
                {
                    continue;
                }
                let gv = if map.map_points_v <= 1 {
                    0.0
                } else {
                    ((v_rel - map.map_origin_v) / map.map_spacing_v)
                        .clamp(0.0, (map.map_points_v - 1) as f64)
                };
                let iv = (gv.floor() as usize).min(map.map_points_v - 1);
                let iv1 = (iv + 1).min(map.map_points_v - 1);
                let fv = (gv - iv as f64) as f32;

                fill_row_gains(map, iv, iv1, fv, 0, row_gains, row_diffs);

                let mut c = map.left;
                if (map.col_pitch & 1) == 0 {
                    let target = if (map.left & 1) == 0 { &mut even_buf[..rw] } else { &mut odd_buf[..rw] };
                    let mut qx = map.left >> 1;
                    let qstep = map.col_pitch >> 1;
                    for &(ih, fh) in col_lut {
                        target[qx] *= row_gains[ih] + row_diffs[ih] * fh;
                        qx += qstep;
                    }
                } else {
                    for &(ih, fh) in col_lut {
                        let g = row_gains[ih] + row_diffs[ih] * fh;
                        let target = if (c & 1) == 0 { &mut even_buf[..rw] } else { &mut odd_buf[..rw] };
                        target[c >> 1] *= g;
                        c += map.col_pitch;
                    }
                }
            }

            match self.layout {
                ChannelGainLayout::Bayer2x2(colors) => {
                    let c_even = (colors[(rr & 1) << 1] as usize).min(2);
                    let c_odd = (colors[((rr & 1) << 1) | 1] as usize).min(2);
                    for qx in 0..pair_w {
                        out_row[qx][c_even] = out_row[qx][c_even].min(even_buf[qx]);
                        out_row[qx][c_odd] = out_row[qx][c_odd].min(odd_buf[qx]);
                    }
                    if !has_trailing_odd {
                        out_row[rw - 1][c_even] = out_row[rw - 1][c_even].min(even_buf[rw - 1]);
                    }
                }
                ChannelGainLayout::SinglePlaneQuad => {
                    for qx in 0..pair_w {
                        let m = even_buf[qx].min(odd_buf[qx]);
                        for c in 0..3 {
                            out_row[qx][c] = out_row[qx][c].min(m);
                        }
                    }
                    if !has_trailing_odd {
                        let m = even_buf[rw - 1];
                        for c in 0..3 {
                            out_row[rw - 1][c] = out_row[rw - 1][c].min(m);
                        }
                    }
                }
                ChannelGainLayout::MultiPlane(_) => unreachable!(),
            }
        }

        for px in &mut out_row[..rw] {
            let mut fallback = f32::INFINITY;
            for &v in px.iter() {
                if v.is_finite() && v < fallback {
                    fallback = v;
                }
            }
            let fallback = if fallback.is_finite() { fallback.max(1e-6) } else { 1.0 };
            for v in px.iter_mut() {
                *v = if v.is_finite() { v.max(1e-6) } else { fallback };
            }
        }
    }
}

impl GainMaps {
    /// Silvr: these maps with `keep_percent` of the lens's light falloff left
    /// in. At each map point the falloff is the geometric mean of every map's
    /// gain there (all channels, so the green planes weigh double, near
    /// luminance); each gain is divided by that mean to the power of the kept
    /// share. The ratios between the maps, the colour shading, stay as
    /// recorded, so corners keep their light falloff but not a colour cast.
    /// Maps on different grids can't be compared point by point: they come
    /// back unchanged.
    pub fn keeping_falloff(&self, keep_percent: u8) -> GainMaps {
        let keep = f64::from(keep_percent.min(100)) / 100.0;
        let Some(first) = self.0.first() else {
            return self.clone();
        };
        let same_grid = self.0.iter().all(|m| {
            m.map_points_v == first.map_points_v
                && m.map_points_h == first.map_points_h
                && m.map_spacing_v == first.map_spacing_v
                && m.map_spacing_h == first.map_spacing_h
                && m.map_origin_v == first.map_origin_v
                && m.map_origin_h == first.map_origin_h
        });
        if keep == 0.0 || !same_grid {
            return self.clone();
        }
        let points = first.map_points_v * first.map_points_h;
        let scale: Vec<f32> = (0..points)
            .map(|p| {
                let (sum, n) = self.0.iter().fold((0.0f64, 0u32), |(sum, n), m| {
                    let at = p * m.map_planes;
                    let logs: f64 = m.gains[at..at + m.map_planes].iter().map(|&g| f64::from(g).ln()).sum();
                    (sum + logs, n + m.map_planes as u32)
                });
                (-keep * sum / f64::from(n)).exp() as f32
            })
            .collect();
        GainMaps(
            self.0
                .iter()
                .map(|m| {
                    let mut kept = m.clone();
                    for (i, g) in kept.gains.iter_mut().enumerate() {
                        *g *= scale[i / m.map_planes];
                    }
                    kept
                })
                .collect(),
        )
    }

    /// Apply all `GainMap` opcodes in order to linearised floating-point sensor data.
    #[cfg(test)]
    pub fn apply_raw(&self, raw: &mut rawler::RawImage) {
        let active = raw
            .active_area
            .unwrap_or_else(|| Rect::new(Point::new(0, 0), raw.dim()));
        let cpp = raw.cpp;
        let width = raw.width;
        let height = raw.height;
        let stride = width.saturating_mul(cpp);
        if cpp < 1
            || active.d.w == 0
            || active.d.h == 0
            || active.p.x.saturating_add(active.d.w) > width
            || active.p.y.saturating_add(active.d.h) > height
        {
            return;
        }
        let RawImageData::Float(ref mut data) = raw.data else {
            return;
        };
        if data.len() != height.saturating_mul(stride) {
            return;
        }
        let start = active.p.y * stride;
        let end = (active.p.y + active.d.h) * stride;
        let active_w = active.d.w;
        let active_h = active.d.h;
        let ax = active.p.x;
        let col_luts: Vec<Vec<(usize, f32)>> = self.0.iter().map(|m| m.col_lut(active_w)).collect();

        data[start..end]
            .par_chunks_exact_mut(stride)
            .enumerate()
            .for_each(|(r, row)| {
                let v_rel = r as f64 / active_h.max(1) as f64;
                let mut row_gains = Vec::new();
                let mut row_diffs = Vec::new();
                for (m_idx, map) in self.0.iter().enumerate() {
                    let col_lut = &col_luts[m_idx];
                    if col_lut.is_empty()
                        || r < map.top
                        || r >= map.bottom
                        || (r - map.top) % map.row_pitch != 0
                        || map.plane >= cpp
                    {
                        continue;
                    }
                    let gv = if map.map_points_v <= 1 {
                        0.0
                    } else {
                        ((v_rel - map.map_origin_v) / map.map_spacing_v)
                            .clamp(0.0, (map.map_points_v - 1) as f64)
                    };
                    let iv = (gv.floor() as usize).min(map.map_points_v - 1);
                    let iv1 = (iv + 1).min(map.map_points_v - 1);
                    let fv = (gv - iv as f64) as f32;
                    let plane_count = map.planes.min(cpp - map.plane);

                    for p in 0..plane_count {
                        let mp = p.min(map.map_planes - 1);
                        row_gains.clear();
                        row_diffs.clear();
                        row_gains.reserve(map.map_points_h + 1);
                        row_diffs.reserve(map.map_points_h + 1);
                        for hi in 0..map.map_points_h {
                            let g0 = map.gains[(iv * map.map_points_h + hi) * map.map_planes + mp];
                            let g1 = map.gains[(iv1 * map.map_points_h + hi) * map.map_planes + mp];
                            row_gains.push(g0 + (g1 - g0) * fv);
                        }
                        if let Some(&last) = row_gains.last() {
                            row_gains.push(last);
                        }
                        for hi in 0..map.map_points_h {
                            row_diffs.push(row_gains[hi + 1] - row_gains[hi]);
                        }
                        let mut c = map.left;
                        let base_plane = map.plane + p;
                        for &(ih, fh) in col_lut {
                            let gain = row_gains[ih] + row_diffs[ih] * fh;
                            row[(ax + c) * cpp + base_plane] *= gain;
                            c += map.col_pitch;
                        }
                    }
                }
            });
    }

    /// Lower bound on any gain applied across active planes, used to gate highlight protection
    /// safely even when a GainMap attenuates pixels (`gain < 1.0`).
    #[cfg(test)]
    pub(crate) fn min_gain_floor(&self, cpp: usize) -> f32 {
        let mut floor = 1.0f32;
        for map in &self.0 {
            if map.plane >= cpp {
                continue;
            }
            let map_min = map.gains.iter().copied().fold(f32::INFINITY, f32::min);
            if map_min.is_finite() && map_min < 1.0 {
                floor *= map_min;
            }
        }
        if floor.is_finite() { floor.max(1e-6) } else { 1.0 }
    }

    /// Per-channel effective GainMap gain at active-area coordinates `(r, c)`.
    #[cfg(test)]
    pub(crate) fn channel_gains_at(
        &self,
        r: usize,
        c: usize,
        active_w: usize,
        active_h: usize,
        layout: ChannelGainLayout,
    ) -> [f32; 4] {
        match layout {
            ChannelGainLayout::MultiPlane(cpp) => {
                let mut gains = [1.0f32; 4];
                let rr = r.min(active_h.saturating_sub(1));
                let cc = c.min(active_w.saturating_sub(1));
                for map in &self.0 {
                    if map.plane < cpp && map.covers(rr, cc) {
                        let plane_count = map.planes.min(cpp - map.plane);
                        for p in 0..plane_count {
                            let ch = map.plane + p;
                            if ch < 4 {
                                gains[ch] *= map.gain_at(rr, cc, active_w, active_h, p);
                            }
                        }
                    }
                }
                for g in &mut gains {
                    *g = if g.is_finite() { g.max(1e-6) } else { 1.0 };
                }
                gains
            }
            ChannelGainLayout::Bayer2x2(colors) => {
                let r0 = r & !1;
                let r1 = (r0 + 1).min(active_h.saturating_sub(1));
                let c0 = c & !1;
                let c1 = (c0 + 1).min(active_w.saturating_sub(1));
                let mut min_ch = [f32::INFINITY; 4];
                for rr in r0..=r1 {
                    for cc in c0..=c1 {
                        let mut total = 1.0f32;
                        for map in &self.0 {
                            if map.plane == 0 && map.covers(rr, cc) {
                                total *= map.gain_at(rr, cc, active_w, active_h, 0);
                            }
                        }
                        let ch = (colors[((rr & 1) << 1) | (cc & 1)] as usize).min(2);
                        min_ch[ch] = min_ch[ch].min(total);
                    }
                }
                let fallback = min_ch[..3]
                    .iter()
                    .copied()
                    .filter(|v| v.is_finite())
                    .fold(f32::INFINITY, f32::min);
                let fallback = if fallback.is_finite() { fallback.max(1e-6) } else { 1.0 };
                for v in &mut min_ch[..3] {
                    *v = if v.is_finite() { v.max(1e-6) } else { fallback };
                }
                min_ch[3] = fallback;
                min_ch
            }
            ChannelGainLayout::SinglePlaneQuad => {
                let g = self.min_gain_at(r, c, active_w, active_h);
                [g; 4]
            }
        }
    }

    /// Minimum gain across the 2×2 Bayer quad containing `(r, c)` in active-area coordinates.
    #[cfg(test)]
    pub fn min_gain_at(&self, r: usize, c: usize, active_w: usize, active_h: usize) -> f32 {
        let r0 = r & !1;
        let r1 = (r0 + 1).min(active_h.saturating_sub(1));
        let c0 = c & !1;
        let c1 = (c0 + 1).min(active_w.saturating_sub(1));
        let mut min_g = f32::INFINITY;
        for rr in r0..=r1 {
            for cc in c0..=c1 {
                let mut total = 1.0f32;
                for map in &self.0 {
                    if map.plane == 0 && map.covers(rr, cc) {
                        let mp_min = (0..map.map_planes)
                            .map(|mp| map.gain_at(rr, cc, active_w, active_h, mp))
                            .fold(f32::INFINITY, f32::min);
                        if mp_min.is_finite() {
                            total *= mp_min;
                        }
                    }
                }
                if total < min_g {
                    min_g = total;
                }
            }
        }
        if min_g.is_finite() { min_g.max(1e-6) } else { 1.0 }
    }

    /// Converts these List2 gain maps into `crate::gain_map::GainMap` entries so upstream's
    /// pre-demosaic highlight reconstruction and gain application see Silvr's `keep_vignette` maps.
    pub(crate) fn to_gain_maps(&self) -> Vec<crate::gain_map::GainMap> {
        self.0
            .iter()
            .map(|m| {
                crate::gain_map::GainMap::new_list2(
                    m.top,
                    m.left,
                    m.bottom,
                    m.right,
                    m.plane,
                    m.planes,
                    m.row_pitch,
                    m.col_pitch,
                    m.map_points_v,
                    m.map_points_h,
                    m.map_spacing_v,
                    m.map_spacing_h,
                    m.map_origin_v,
                    m.map_origin_h,
                    m.map_planes,
                    m.gains.clone(),
                )
            })
            .collect()
    }
}
