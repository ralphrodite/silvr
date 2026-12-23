//! RAW import white balance. See docs/raw-white-balance.md for upstream
//! provenance and the differences between LibRaw and rawler development.

use anyhow::{Result, bail, ensure};
use rawler::{RawImage, imgop::develop::Intermediate};
use rayon::prelude::*;
use serde::{Deserialize, Serialize};

/// Whether a decoded image can be re-balanced for another [`RawWhiteBalance`]
/// by multiplying its pixels with [`adjustment_matrix_for`] without decoding
/// the RAW file again — bit-identical to a fresh decode.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum RawWbBase {
    /// Cannot reuse across white balances (non-RAW, As Shot, Negs lens warp
    /// applied after WB, rawler with active highlight reconstruction, or
    /// bounded banded decode).
    #[default]
    Fixed,
    /// Pixels are the unadjusted D65 development (before `finish` / `finish_rgb`).
    /// Multiplying by [`adjustment_matrix_for`] is bit-identical to decoding
    /// with any non-AsShot [`RawWhiteBalance`] (Daylight, Tungsten, Custom).
    D65Unadjusted,
    /// Monochrome sensor: every [`RawWhiteBalance`] mode (including As Shot)
    /// produces these exact pixels with no matrix.
    Monochrome,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RawWhiteBalanceMode {
    #[default]
    AsShot,
    Daylight,
    Tungsten,
    Custom,
}

impl RawWhiteBalanceMode {
    pub const ALL: [Self; 4] = [Self::AsShot, Self::Daylight, Self::Tungsten, Self::Custom];

    /// Stable command-line spelling, matching the serialized mode.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::AsShot => "as_shot",
            Self::Daylight => "daylight",
            Self::Tungsten => "tungsten",
            Self::Custom => "custom",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::AsShot => "As shot",
            Self::Daylight => "Daylight",
            Self::Tungsten => "Tungsten (2850 K)",
            Self::Custom => "Custom",
        }
    }
}

/// Settings shared by preview and export. Inactive temperature/tint values
/// are retained for the UI but are ignored unless the mode is Custom.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct RawWhiteBalance {
    pub mode: RawWhiteBalanceMode,
    pub temperature: f64,
    pub tint: f64,
    /// Silvr: `[film, light]` in kelvin. After the mode's balance, grey takes
    /// the cast that light at `light` K has on film balanced for `film` K
    /// (CAT02 from the one white to the other, in the space the Custom
    /// adjustment uses). With As shot, which renders the light's grey grey,
    /// this puts back part of a cast the way a lab printing daylight film
    /// leaves some in, while the camera matrix stays interpolated at the
    /// light's own temperature. `None` (or equal values) leaves grey alone.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cast: Option<[f64; 2]>,
}

impl Default for RawWhiteBalance {
    fn default() -> Self {
        Self {
            mode: RawWhiteBalanceMode::AsShot,
            temperature: 5500.0,
            tint: 1.0,
            cast: None,
        }
    }
}

impl RawWhiteBalance {
    /// What the decoder uses: the temperature and tint only in Custom mode,
    /// and the cast in every mode. Two settings with the same effective value
    /// decode identically.
    pub fn effective(self) -> Self {
        if self.mode == RawWhiteBalanceMode::Custom {
            self
        } else {
            Self { mode: self.mode, cast: self.cast, ..Self::default() }
        }
    }

    pub fn validate(self) -> Result<()> {
        if self.mode == RawWhiteBalanceMode::Custom {
            ensure!(
                self.temperature.is_finite() && (1667.0..=25000.0).contains(&self.temperature),
                "RAW WB temperature must be between 1667 and 25000 K"
            );
            ensure!(
                self.tint.is_finite() && self.tint > 0.0 && self.tint <= 4.0,
                "RAW WB tint must be greater than 0 and at most 4"
            );
        }
        if let Some(cast) = self.cast {
            ensure!(
                cast.iter().all(|k| k.is_finite() && (1667.0..=25000.0).contains(k)),
                "RAW WB cast temperatures must be between 1667 and 25000 K"
            );
        }
        Ok(())
    }

    /// The whole post-development matrix: the mode's adjustment, then the
    /// cast. `None` when both leave the image alone.
    fn matrix(self) -> Option<Matrix> {
        let adjustment = self
            .adjustment()
            .filter(|&(t, tint)| !(t == 6504.0 && tint == 1.0))
            .map(|(t, tint)| adjustment_matrix(t, tint));
        let cast = self
            .cast
            .filter(|[film, light]| film != light)
            .map(|[film, light]| cast_matrix(film, light));
        match (adjustment, cast) {
            (Some(a), Some(c)) => Some(mm(c, a)),
            (a, c) => a.or(c),
        }
    }

    fn adjustment(self) -> Option<(f64, f64)> {
        match self.mode {
            RawWhiteBalanceMode::AsShot | RawWhiteBalanceMode::Daylight => None,
            RawWhiteBalanceMode::Tungsten => Some((2850.0, 1.0)),
            RawWhiteBalanceMode::Custom => Some((self.temperature, self.tint)),
        }
    }
}

/// Leave As-shot entirely untouched (including rawler's missing-WB fallback).
/// Other modes start with a camera-matrix-derived daylight development.
pub(crate) fn prepare(raw: &mut RawImage, settings: RawWhiteBalance) -> Result<()> {
    settings.validate()?;
    if settings.mode == RawWhiteBalanceMode::AsShot || is_monochrome(raw) {
        return Ok(());
    }
    // Resolve the camera matrix at Daylight (6504 K), interpolating when dual
    // illuminant matrices are calibrated, matching calibrate_with_gains().
    let matrix = raw.resolve_d65_color_matrix(Some(6504.0)).ok_or_else(|| {
        anyhow::anyhow!("RAW has no usable camera matrix for daylight white balance")
    })?;
    let tag = u16::from(rawler::tags::DngTag::AnalogBalance);
    let balance = analog_balance(raw.dng_tags.get(&tag), matrix.len() / 3);
    raw.wb_coeffs = daylight_coefficients(&matrix, balance)?;
    Ok(())
}

/// The DNG's AnalogBalance, which the stored values already carry (DNG
/// spec: camera neutral = AnalogBalance · CameraCalibration · ColorMatrix ·
/// XYZ white). iPhone 18 ProRAW stores pre-balanced values (AnalogBalance
/// about 2.5, 1, 1.7 with AsShotNeutral 1, 1, 1); without it the daylight
/// coefficients apply that balance a second time and the photograph turns
/// magenta. All ones without the tag, and for a malformed one: a value per
/// colour plane of the matrix (`channels`), each finite and positive. A
/// 3-plane camera's fourth (second green) entry follows green.
fn analog_balance(tag: Option<&rawler::formats::tiff::Value>, channels: usize) -> [f64; 4] {
    let ones = [1.0; 4];
    let Some(value) = tag else {
        return ones;
    };
    if !matches!(channels, 3 | 4) || value.count() != channels {
        return ones;
    }
    let mut balance = ones;
    for (i, v) in balance.iter_mut().take(channels).enumerate() {
        match value.get_f32(i) {
            Ok(Some(x)) if x.is_finite() && x > 0.0 => *v = f64::from(x),
            _ => return ones,
        }
    }
    if channels == 3 {
        balance[3] = balance[1];
    }
    balance
}

pub(crate) fn is_monochrome(raw: &RawImage) -> bool {
    // Monochrome DNGs can be tagged LinearRaw with one sample per pixel,
    // which rawler's is_monochrome() (BlackIsZero only) doesn't recognize.
    raw.is_monochrome()
        || (raw.cpp == 1
            && !matches!(
                raw.photometric,
                rawler::rawimage::RawPhotometricInterpretation::Cfa(_)
            ))
}

fn daylight_coefficients(matrix: &[f32], analog_balance: [f64; 4]) -> Result<[f32; 4]> {
    ensure!(
        matches!(matrix.len(), 9 | 12),
        "RAW WB requires a 3- or 4-channel XYZ-to-camera matrix"
    );
    let white = whitepoint(6504.0);
    let mut response = [0.0; 4];
    for (i, row) in matrix.chunks_exact(3).enumerate() {
        response[i] = row
            .iter()
            .zip(white)
            .map(|(&m, w)| f64::from(m) * w)
            .sum::<f64>();
        ensure!(
            response[i].is_finite() && response[i] > 0.0,
            "RAW camera matrix gives an invalid daylight response for channel {i}"
        );
    }
    if matrix.len() == 9 {
        response[3] = response[1];
    }
    for (r, balance) in response.iter_mut().zip(analog_balance) {
        *r *= balance;
    }
    let wb = response.map(|v| (response[1] / v) as f32);
    ensure!(
        wb.iter().all(|v| v.is_finite() && *v > 0.0),
        "Invalid RAW daylight coefficients"
    );
    Ok(wb)
}

type Matrix = [[f64; 3]; 3];
const IDENTITY: Matrix = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
const CAT02: Matrix = [
    [0.7328, 0.4296, -0.1624],
    [-0.7036, 1.6975, 0.0061],
    [0.0030, 0.0136, 0.9834],
];
const SRGB_TO_XYZ: Matrix = [
    [0.4124, 0.3576, 0.1805],
    [0.2126, 0.7152, 0.0722],
    [0.0193, 0.1192, 0.9505],
];
const ACES_TO_XYZ: Matrix = [
    [0.9525523959, 0.0, 0.0000936786],
    [0.3439664498, 0.7281660966, -0.0721325464],
    [0.0, 0.0, 1.0088251844],
];

fn mv(m: Matrix, v: [f64; 3]) -> [f64; 3] {
    m.map(|r| r.iter().zip(v).map(|(a, b)| a * b).sum())
}

fn mm(a: Matrix, b: Matrix) -> Matrix {
    std::array::from_fn(|i| std::array::from_fn(|j| (0..3).map(|k| a[i][k] * b[k][j]).sum()))
}

fn inverse(m: Matrix) -> Matrix {
    let c: Matrix = std::array::from_fn(|i| {
        std::array::from_fn(|j| {
            m[(i + 1) % 3][(j + 1) % 3] * m[(i + 2) % 3][(j + 2) % 3]
                - m[(i + 1) % 3][(j + 2) % 3] * m[(i + 2) % 3][(j + 1) % 3]
        })
    });
    let det: f64 = (0..3).map(|j| m[0][j] * c[0][j]).sum();
    std::array::from_fn(|i| std::array::from_fn(|j| c[j][i] / det))
}

/// CIE daylight locus >=4000 K; Kang 2002 Planckian locus below, as upstream.
fn whitepoint(t: f64) -> [f64; 3] {
    let x = if t >= 4000.0 {
        if t <= 7000.0 {
            -4.607e9 / t.powi(3) + 2.9678e6 / t.powi(2) + 99.11 / t + 0.244063
        } else {
            -2.0064e9 / t.powi(3) + 1.9018e6 / t.powi(2) + 247.48 / t + 0.237040
        }
    } else {
        -0.2661239e9 / t.powi(3) - 0.2343589e6 / t.powi(2) + 0.8776956e3 / t + 0.179910
    };
    let y = if t >= 4000.0 {
        -3.0 * x * x + 2.87 * x - 0.275
    } else if t <= 2222.0 {
        -1.1063814 * x.powi(3) - 1.34811020 * x.powi(2) + 2.18555832 * x - 0.20219683
    } else {
        -0.9549476 * x.powi(3) - 1.37418593 * x.powi(2) + 2.09137015 * x - 0.16748867
    };
    [x / y, 1.0, (1.0 - x - y) / y]
}

fn adaptation(source: [f64; 3], target: [f64; 3]) -> Matrix {
    if source == target {
        return IDENTITY;
    }
    let s = mv(CAT02, source);
    let t = mv(CAT02, target);
    let mut scale = IDENTITY;
    for i in 0..3 {
        scale[i][i] = t[i] / s[i];
    }
    mm(inverse(CAT02), mm(scale, CAT02))
}

/// Linear sRGB (D65) to XYZ adapted to ACES' D60 white, where upstream's
/// adjustment works.
fn to_aces_xyz() -> Matrix {
    let d65 = [0.3127 / 0.3290, 1.0, (1.0 - 0.3127 - 0.3290) / 0.3290];
    let d60 = [0.32168 / 0.33767, 1.0, (1.0 - 0.32168 - 0.33767) / 0.33767];
    adaptation(d65, d60)
}

/// The cast light at `light` K has on film balanced for `film` K, on linear
/// sRGB: CAT02 from the film's white to the light's, in the adjustment's
/// space. It equals `adjustment_matrix(film, 1)` after undoing
/// `adjustment_matrix(light, 1)`, so on an As shot develop (grey already
/// grey) it leaves what a Custom `film` K develop of the light would.
fn cast_matrix(film: f64, light: f64) -> Matrix {
    if film == light {
        return IDENTITY;
    }
    let to_aces_xyz = to_aces_xyz();
    mm(
        inverse(SRGB_TO_XYZ),
        mm(
            inverse(to_aces_xyz),
            mm(adaptation(whitepoint(film), whitepoint(light)), mm(to_aces_xyz, SRGB_TO_XYZ)),
        ),
    )
}

fn adjustment_matrix(temperature: f64, tint: f64) -> Matrix {
    if temperature == 6504.0 && tint == 1.0 {
        return IDENTITY;
    }
    let temperature_adjust = adaptation(whitepoint(temperature), whitepoint(6504.0));
    // Upstream operates in ACES2065-1 (D60). Move our linear sRGB (D65)
    // into the same space, apply its XYZ adaptation and ACES green tint,
    // then return to sRGB. colour.RGB_to_RGB defaults to CAT02 adaptation.
    let to_aces_xyz = to_aces_xyz();
    let mut tint_scale = IDENTITY;
    tint_scale[1][1] = tint;
    let tint_xyz = mm(ACES_TO_XYZ, mm(tint_scale, inverse(ACES_TO_XYZ)));
    mm(
        inverse(SRGB_TO_XYZ),
        mm(
            inverse(to_aces_xyz),
            mm(
                tint_xyz,
                mm(temperature_adjust, mm(to_aces_xyz, SRGB_TO_XYZ)),
            ),
        ),
    )
}

/// The 3×3 linear sRGB adjustment matrix for `settings` relative to the D65
/// development, or `None` when no matrix is applied (As Shot, Daylight, or
/// Custom 6504 K with tint 1.0).
pub fn adjustment_matrix_for(settings: RawWhiteBalance) -> Option<[[f64; 3]; 3]> {
    settings.matrix()
}

/// Multiply one linear sRGB pixel by a white-balance adjustment matrix using
/// the exact `f64 -> f32` arithmetic of [`finish`] and [`finish_rgb`].
#[inline]
pub fn apply_pixel(matrix: &[[f64; 3]; 3], pixel: [f32; 3]) -> [f32; 3] {
    let out = mv(*matrix, [f64::from(pixel[0]), f64::from(pixel[1]), f64::from(pixel[2])]);
    [out[0] as f32, out[1] as f32, out[2] as f32]
}

/// Apply a white-balance adjustment matrix to an [`spektrafilm_math::image::ImageBuf`]
/// in place with the exact `f64 -> f32` rounding of [`finish_rgb`].
pub fn apply_image(image: &mut spektrafilm_math::image::ImageBuf, matrix: &[[f64; 3]; 3]) {
    use spektrafilm_math::precision::{from_f32, to_f32};
    image.data.par_chunks_exact_mut(3).for_each(|p| {
        let out = apply_pixel(matrix, [to_f32(p[0]), to_f32(p[1]), to_f32(p[2])]);
        p[0] = from_f32(out[0]);
        p[1] = from_f32(out[1]);
        p[2] = from_f32(out[2]);
    });
}

/// Return a copy of `image` multiplied by `matrix` with the exact `f64 -> f32`
/// rounding of [`finish_rgb`].
pub fn applied_image(
    image: &spektrafilm_math::image::ImageBuf,
    matrix: &[[f64; 3]; 3],
) -> spektrafilm_math::image::ImageBuf {
    use spektrafilm_math::precision::{from_f32, to_f32};
    let mut data = vec![from_f32(0.0); image.data.len()];
    data.par_chunks_exact_mut(3)
        .zip(image.data.par_chunks_exact(3))
        .for_each(|(dst, src)| {
            let out = apply_pixel(matrix, [to_f32(src[0]), to_f32(src[1]), to_f32(src[2])]);
            dst[0] = from_f32(out[0]);
            dst[1] = from_f32(out[1]);
            dst[2] = from_f32(out[2]);
        });
    spektrafilm_math::image::ImageBuf::from_data(image.width, image.height, data)
}

/// The inverse of the sRGB adjustment [`finish`] applies for `settings`, if
/// any (tungsten and custom; as shot and daylight balance in camera space).
pub(crate) fn adjustment_inverse(settings: RawWhiteBalance) -> Option<Matrix> {
    let (temperature, tint) = settings.adjustment()?;
    let matrix = adjustment_matrix(temperature, tint);
    (matrix != IDENTITY).then(|| inverse(matrix))
}

/// Apply the corrected upstream post-development WB before the loader's
/// final negative clamp. A monochrome sensor has no chromatic balance.
pub(crate) fn finish(
    image: &mut Intermediate,
    settings: RawWhiteBalance,
    monochrome: bool,
) -> Result<()> {
    if monochrome {
        return Ok(());
    }
    let Some(matrix) = settings.matrix() else {
        return Ok(());
    };
    match image {
        Intermediate::ThreeColor(pixels) => pixels.data.par_iter_mut().for_each(|p| {
            *p = mv(matrix, p.map(f64::from)).map(|v| v as f32);
        }),
        Intermediate::Monochrome(_) => {}
        Intermediate::FourColor(_) => bail!("RAW WB expected calibrated RGB output"),
    }
    Ok(())
}

/// Apply the same backend-independent adaptation to Apple's D65 linear RGB.
#[cfg_attr(not(all(target_os = "macos", feature = "apple-raw")), allow(dead_code))]
pub(crate) fn finish_rgb(
    rgb: &mut [f32],
    settings: RawWhiteBalance,
    monochrome: bool,
) -> Result<()> {
    settings.validate()?;
    if monochrome {
        return Ok(());
    }
    let Some(matrix) = settings.matrix() else {
        return Ok(());
    };
    rgb.par_chunks_exact_mut(3).for_each(|p| {
        let out = apply_pixel(&matrix, [p[0], p[1], p[2]]);
        p.copy_from_slice(&out);
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn modes_and_validation() {
        let mut wb = RawWhiteBalance::default();
        assert_eq!(wb.mode, RawWhiteBalanceMode::AsShot);
        assert_eq!(wb.adjustment(), None);
        wb.mode = RawWhiteBalanceMode::Daylight;
        assert_eq!(wb.adjustment(), None);
        wb.mode = RawWhiteBalanceMode::Tungsten;
        wb.temperature = f64::NAN; // inactive controls are ignored
        wb.tint = -1.0;
        assert_eq!(wb.adjustment(), Some((2850.0, 1.0)));
        assert!(wb.validate().is_ok());
        wb.mode = RawWhiteBalanceMode::Custom;
        assert!(wb.validate().is_err());
        for temperature in [1667.0, 5500.0, 25000.0] {
            wb.temperature = temperature;
            wb.tint = 1.0;
            assert!(wb.validate().is_ok());
        }
        for tint in [0.0, -1.0, f64::INFINITY, f64::NAN, 4.01] {
            wb.tint = tint;
            assert!(wb.validate().is_err());
        }
        wb.tint = 1.0;
        for temperature in [0.0, 1666.0, 25001.0, f64::INFINITY, f64::NAN] {
            wb.temperature = temperature;
            assert!(wb.validate().is_err());
        }
    }

    #[test]
    fn daylight_coefficients_project_white_and_normalize_green() {
        let m = [0.5, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.75];
        let wb = daylight_coefficients(&m, [1.0; 4]).unwrap();
        let white = whitepoint(6504.0);
        assert!((f64::from(wb[0]) * 0.5 * white[0] - 1.0).abs() < 1e-7);
        assert_eq!(wb[1], 1.0);
        assert!((f64::from(wb[2]) * 0.75 * white[2] - 1.0).abs() < 1e-7);
        assert_eq!(wb[3], wb[1]);
        let mut four = m.to_vec();
        four.extend_from_slice(&[0.0, 0.5, 0.0]);
        assert_eq!(daylight_coefficients(&four, [1.0; 4]).unwrap()[3], 2.0);
        // Stored values already carry AnalogBalance: undo it, not twice.
        let balanced = daylight_coefficients(&m, [2.0, 1.0, 0.5, 1.0]).unwrap();
        assert!((balanced[0] - wb[0] / 2.0).abs() < 1e-6);
        assert!((balanced[2] - wb[2] * 2.0).abs() < 1e-6);
        assert_eq!(balanced[1], 1.0);
        assert!(daylight_coefficients(&[0.0; 9], [1.0; 4]).is_err());
        assert!(daylight_coefficients(&[f32::NAN; 9], [1.0; 4]).is_err());
        assert!(daylight_coefficients(&[1.0; 6], [1.0; 4]).is_err());
    }

    #[test]
    fn analog_balance_needs_one_valid_value_per_plane() {
        use rawler::formats::tiff::{Rational, SRational, Value};
        let r = |v: &[(u32, u32)]| Value::Rational(v.iter().map(|&(n, d)| Rational::new(n, d)).collect());
        assert_eq!(analog_balance(None, 3), [1.0; 4]);
        let three = r(&[(5, 2), (3, 2), (7, 4)]);
        assert_eq!(analog_balance(Some(&three), 3), [2.5, 1.5, 1.75, 1.5]);
        let four = r(&[(5, 2), (3, 2), (7, 4), (1, 2)]);
        assert_eq!(analog_balance(Some(&four), 4), [2.5, 1.5, 1.75, 0.5]);
        // The count must match the matrix's planes.
        assert_eq!(analog_balance(Some(&three), 4), [1.0; 4]);
        assert_eq!(analog_balance(Some(&four), 3), [1.0; 4]);
        assert_eq!(analog_balance(Some(&r(&[(1, 1); 2])), 3), [1.0; 4]);
        // Zero, infinite, NaN, negative and non-numeric values are ignored.
        for bad in [(0, 1), (1, 0), (0, 0)] {
            assert_eq!(analog_balance(Some(&r(&[(1, 1), bad, (1, 1)])), 3), [1.0; 4], "{bad:?}");
        }
        let negative = Value::SRational(vec![SRational::new(1, 1), SRational::new(-1, 1), SRational::new(1, 1)]);
        assert_eq!(analog_balance(Some(&negative), 3), [1.0; 4]);
        assert_eq!(analog_balance(Some(&Value::Undefined(vec![1, 1, 1])), 3), [1.0; 4]);
    }

    #[test]
    fn whitepoints_and_adjustment_match_colour_science_reference() {
        // colour 0.4.x: CCT_to_xy(Kang 2002 / CIE Illuminant D Series),
        // xy_to_XYZ. Reference generated independently in Python.
        for (t, expected) in [
            (2850.0, [1.09784235, 1.0, 0.35530371]),
            (6504.0, [0.95015469, 1.0, 1.08825907]),
        ] {
            for (a, b) in whitepoint(t).into_iter().zip(expected) {
                assert!((a - b).abs() < 1e-8);
            }
        }
        // sRGB -> ACES; upstream's Von Kries/CAT02 XYZ adaptation
        // (3200 -> 6504 K); ACES green * .85; ACES -> sRGB.
        let matrix = adjustment_matrix(3200.0, 0.85);
        for (input, expected) in [
            ([0.12, 0.18, 0.09], [0.05512882, 0.16371677, 0.25686877]),
            ([0.25, 0.05, 0.14], [0.19382519, 0.04054611, 0.35510906]),
        ] {
            for (a, b) in mv(matrix, input).into_iter().zip(expected) {
                // colour uses rounded published sRGB forward/inverse matrices;
                // here the inverse is computed, so allow their rounding error.
                assert!((a - b).abs() < 3e-5, "{a} != {b}");
            }
        }
        assert_eq!(adjustment_matrix(6504.0, 1.0), IDENTITY);
        let warm = mv(adjustment_matrix(2850.0, 1.0), [0.2; 3]);
        assert!(warm[2] > warm[0]); // tungsten WB cools a daylight image
    }

    #[test]
    fn cast_puts_back_the_light_a_custom_film_develop_leaves() {
        // Undoing the light's full correction and applying the film's equals
        // the cast, so As shot plus the cast matches a Custom develop's grey.
        for (film, light) in [(3473.0, 3000.0), (5500.0, 2856.0), (6330.0, 8000.0)] {
            let composed = mm(adjustment_matrix(film, 1.0), inverse(adjustment_matrix(light, 1.0)));
            let cast = cast_matrix(film, light);
            for i in 0..3 {
                for j in 0..3 {
                    assert!((composed[i][j] - cast[i][j]).abs() < 1e-9, "{film}/{light} [{i}][{j}]");
                }
            }
        }
        assert_eq!(cast_matrix(5500.0, 5500.0), IDENTITY);
        let warm = mv(cast_matrix(5500.0, 3000.0), [0.2; 3]);
        assert!(warm[0] > warm[1] && warm[1] > warm[2], "tungsten on daylight film is warm: {warm:?}");
        let cool = mv(cast_matrix(5500.0, 8000.0), [0.2; 3]);
        assert!(cool[2] > cool[0], "shade on daylight film is blue: {cool:?}");
    }

    #[test]
    fn cast_is_kept_validated_and_combined() {
        let mut wb = RawWhiteBalance { cast: Some([3500.0, 3000.0]), ..Default::default() };
        assert_eq!(wb.effective().cast, Some([3500.0, 3000.0]));
        assert!(wb.validate().is_ok());
        assert_eq!(wb.matrix(), Some(cast_matrix(3500.0, 3000.0)));
        wb.cast = Some([3000.0, 3000.0]);
        assert_eq!(wb.matrix(), None);
        wb.cast = Some([1000.0, 3000.0]);
        assert!(wb.validate().is_err());
        wb.cast = Some([f64::NAN, 3000.0]);
        assert!(wb.validate().is_err());
        let custom = RawWhiteBalance {
            mode: RawWhiteBalanceMode::Custom,
            temperature: 3200.0,
            tint: 0.9,
            cast: Some([5500.0, 4000.0]),
        };
        assert_eq!(custom.matrix(), Some(mm(cast_matrix(5500.0, 4000.0), adjustment_matrix(3200.0, 0.9))));
        // Params from before the cast read without one, and write none.
        let old: RawWhiteBalance =
            serde_json::from_str(r#"{"mode":"as_shot","temperature":5500,"tint":1}"#).unwrap();
        assert_eq!(old.cast, None);
        assert!(!serde_json::to_string(&old).unwrap().contains("cast"));
    }

    #[test]
    fn rawler_cct_to_xyz_matches_kang_planckian_locus() {
        for t in [1800.0, 2221.0, 2223.0, 2856.0, 3200.0, 3999.0, 4001.0] {
            let xyz = rawler::imgop::chromatic_adaption::cct_to_xyz(t as f32);
            let sum = f64::from(xyz[0]) + f64::from(xyz[1]) + f64::from(xyz[2]);
            let (got_x, got_y) = (f64::from(xyz[0]) / sum, f64::from(xyz[1]) / sum);

            let wp = whitepoint(t);
            let wp_sum = wp[0] + wp[1] + wp[2];
            let (exp_x, exp_y) = (wp[0] / wp_sum, wp[1] / wp_sum);

            assert!(
                (got_x - exp_x).abs() < 1e-4 && (got_y - exp_y).abs() < 1e-4,
                "{t} K: rawler ({got_x:.6}, {got_y:.6}) != Kang ({exp_x:.6}, {exp_y:.6})"
            );
        }
    }
}
