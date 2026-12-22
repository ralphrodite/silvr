//! Image and camera-RAW loading shared by the GUI, the CLI and
//! `decode_raw_gui`.
//!
//! Every loader returns an [`ImageBuf`] in the engine's input representation:
//! linear light, unclamped, in sRGB (BT.709) primaries with a D65 white.
//! - RAW files use the platform decoder (scene-referred).
//! - JPEG, PNG and TIFF are read through their embedded profile or colour
//!   metadata, with documented fallbacks for untagged files ([`colour`]).
//!
//! [`load_image_colour`] also reports what the file was read as
//! ([`InputColour`]), and takes the input interpretation override.
//!
//! [`save_image`] writes the rendered result as TIFF/PNG/JPEG, carrying
//! over the source file's camera metadata read by [`read_metadata`].

pub mod border;
pub mod brightness;
pub mod bounded;
pub mod colour;
pub mod crop;
pub mod denoise;
pub mod encoding;
pub mod film35;
mod gain_map;
pub mod icc;
pub mod image_size;
pub mod jpeg_fast;
pub mod lens;
#[cfg(all(feature = "libraw", not(target_arch = "wasm32")))]
mod libraw;
pub mod metadata;
pub mod raw;
pub mod raw_merge;
pub mod resize;
pub mod save;
mod white_balance;

pub use colour::{InputColour, InputInterpretation, InputMode};
pub use metadata::{ImageMetadata, read_metadata};
pub use save::save_image;
pub use raw::LensCorrection;
pub use rawler::imgop::develop::XTransDemosaic;
pub use white_balance::{RawWhiteBalance, RawWhiteBalanceMode};

use std::path::Path;

use anyhow::{Context, Result, bail};
use rayon::prelude::*;
use spektrafilm_math::image::ImageBuf;
use spektrafilm_math::precision::{Scalar, from_f32};

/// Which non-RAW formats [`load_image`] accepts.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Formats {
    /// Any format the `image` crate can decode (GUI).
    Any,
    /// Only TIFF, PNG and camera RAW; anything else is an error (CLI).
    TiffPngRaw,
}

/// Lower-cased file extension of `path`, or `""` when it has none.
fn extension(path: &Path) -> String {
    path.extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_lowercase()
}

/// True if `ext` (lower case, without the dot) is a camera RAW
/// extension. The list only decides when to use the RAW decoder.
pub fn is_raw_extension(ext: &str) -> bool {
    matches!(
        ext,
        "dng"
            | "cr2"
            | "cr3"
            | "nef"
            | "nrw"
            | "arw"
            | "srf"
            | "sr2"
            | "raf"
            | "orf"
            | "rw2"
            | "pef"
            | "ptx"
            | "srw"
            | "x3f"
            | "iiq"
            | "3fr"
            | "ari"
            | "bay"
            | "crw"
            | "dcr"
            | "drf"
            | "erf"
            | "fff"
            | "k25"
            | "kdc"
            | "mef"
            | "mos"
            | "mrw"
            | "rwl"
    )
}

/// Whether the file extension selects the RAW decoder (case-insensitive).
pub fn is_raw(path: &Path) -> bool {
    is_raw_extension(&extension(path))
}

/// Load an image in the engine's representation, applying its EXIF
/// orientation. RAW extensions go to [`load_raw`] in both modes.
pub fn load_image(path: &Path, formats: Formats) -> Result<ImageBuf> {
    load_image_with_wb(path, formats, RawWhiteBalance::default())
}

/// [`load_image_colour`] with automatic input interpretation, without the report.
pub fn load_image_with_wb(path: &Path, formats: Formats, wb: RawWhiteBalance) -> Result<ImageBuf> {
    Ok(load_image_colour(path, formats, wb, LensCorrection::default(), &InputInterpretation::default())?.image)
}

/// An input in the engine's representation, and what it was read as.
pub struct LoadedImage {
    pub image: ImageBuf,
    pub colour: InputColour,
    /// A RAW whose decoder can apply [`LensCorrection`]; false for other files.
    pub lens_correction_supported: bool,
    /// The size of the whole photograph: `image`'s, unless a reduced read
    /// ([`load_image_colour_limited`]) returned less.
    pub full_size: (u32, u32),
}

/// Shared preview/export loader. RAW WB applies to RAW files only, and the
/// input interpretation to non-RAW files only: a RAW is always developed by
/// its decoder. A non-RAW file's white balance is already in its pixels, as
/// are its lens corrections.
pub fn load_image_colour(
    path: &Path,
    formats: Formats,
    wb: RawWhiteBalance,
    lens: LensCorrection,
    interpretation: &InputInterpretation,
) -> Result<LoadedImage> {
    load_image_colour_limited(path, formats, wb, lens, interpretation, 0)
}

/// As [`load_image_colour`], with a RAW developed no larger than `max_long_side`
/// on the long side where the decoder can do that, for small copies; 0 is all of
/// it. Other files, and RAWs the decoder can't reduce, are read whole.
pub fn load_image_colour_limited(
    path: &Path,
    formats: Formats,
    wb: RawWhiteBalance,
    lens: LensCorrection,
    interpretation: &InputInterpretation,
    max_long_side: u32,
) -> Result<LoadedImage> {
    let ext = extension(path);
    if is_raw_extension(&ext) {
        let decoded = raw::decode_raw(
            path,
            raw::RawDecodeOptions { white_balance: wb, apply_orientation: true, lens_correction: lens, max_long_side },
            raw::RawDecoderPreference::Auto,
        )?;
        let full_size = decoded.reduced_from.unwrap_or((decoded.image.width, decoded.image.height));
        return Ok(LoadedImage {
            image: decoded.image,
            colour: InputColour::raw(decoded.decoder),
            lens_correction_supported: decoded.lens_correction_supported,
            full_size,
        });
    }
    if formats == Formats::TiffPngRaw && !matches!(ext.as_str(), "tif" | "tiff" | "png") {
        bail!("unsupported image format: .{ext} (supported: tiff, png, raw)");
    }
    let (img, info, format) = decode_no_limits(path)?;
    let (image, colour) = colour::convert(img, &info, interpretation, format == image::ImageFormat::Png)?;
    let full_size = (image.width, image.height);
    Ok(LoadedImage { image, colour, lens_correction_supported: false, full_size })
}

/// As [`load_image_colour_limited`], optionally bounding the kept working copy
/// to at most `max_pixels` pixels (0 disables the pixel cap and matches
/// [`load_image_colour_limited`] identically). Large Bayer/X-Trans RAWs use
/// banded development ([`bounded`]) so a full-resolution `f32` RGB frame is
/// never allocated; [`LoadedImage::full_size`] still reports the true upright
/// photograph dimensions.
pub fn load_image_colour_bounded(
    path: &Path,
    formats: Formats,
    wb: RawWhiteBalance,
    lens: LensCorrection,
    interpretation: &InputInterpretation,
    max_long_side: u32,
    max_pixels: usize,
) -> Result<LoadedImage> {
    if max_pixels == 0 {
        return load_image_colour_limited(path, formats, wb, lens, interpretation, max_long_side);
    }
    let ext = extension(path);
    if is_raw_extension(&ext) {
        let kept = bounded::load_raw_path_kept(
            path,
            wb,
            lens,
            max_long_side,
            max_pixels as f64,
            bounded::Mode::AutoBayer,
        )?;
        return Ok(LoadedImage {
            image: kept.image,
            colour: InputColour::raw(kept.decoder),
            lens_correction_supported: kept.lens_correction_supported,
            full_size: kept.full_size,
        });
    }
    if formats == Formats::TiffPngRaw && !matches!(ext.as_str(), "tif" | "tiff" | "png") {
        bail!("unsupported image format: .{ext} (supported: tiff, png, raw)");
    }
    let (img, info, format) = decode_no_limits(path)?;
    let (image, colour) = colour::convert(img, &info, interpretation, format == image::ImageFormat::Png)?;
    let full_size = (image.width, image.height);
    let target = bounded::kept_size(full_size.0, full_size.1, max_long_side, max_pixels as f64);
    let image = if target == full_size {
        image
    } else {
        bounded::downsample_reference(&image, target)
    };
    Ok(LoadedImage { image, colour, lens_correction_supported: false, full_size })
}

/// Decode with the `image` crate's memory limits disabled and apply the
/// EXIF/TIFF orientation tag, keeping what the file says about its colour.
/// The default 512 MiB cap rejects large float TIFFs (a 60 MP 32-bit RGB
/// frame alone is ~720 MiB). Local files are trusted.
fn decode_no_limits(path: &Path) -> Result<(image::DynamicImage, colour::FileColour, image::ImageFormat)> {
    let mut reader = image::ImageReader::open(path)
        .with_context(|| format!("opening image: {}", path.display()))?
        .with_guessed_format()
        .with_context(|| format!("detecting image format: {}", path.display()))?;
    reader.no_limits();
    let format = reader.format().with_context(|| format!("unknown image format: {}", path.display()))?;
    let mut decoder = reader
        .into_decoder()
        .with_context(|| format!("decoding image: {}", path.display()))?;
    use image::ImageDecoder;
    let orientation = decoder.orientation().unwrap_or(image::metadata::Orientation::NoTransforms);
    let open = || std::fs::File::open(path).map(std::io::BufReader::new);
    let mut info = colour::FileColour {
        icc: decoder.icc_profile().ok().flatten(),
        exif: decoder.exif_metadata().ok().flatten(),
        cmyk: matches!(decoder.original_color_type(), image::ExtendedColorType::Cmyk8 | image::ExtendedColorType::Cmyk16),
        ..Default::default()
    };
    match format {
        image::ImageFormat::Png => info.png = open().ok().and_then(colour::tags::png_chunks),
        image::ImageFormat::Jpeg => info.cmyk |= open().ok().and_then(colour::tags::jpeg_components) == Some(4),
        image::ImageFormat::Tiff if info.icc.is_none() => info.icc = open().ok().and_then(colour::tags::tiff_icc),
        _ => {}
    }
    let mut img = image::DynamicImage::from_decoder(decoder)
        .with_context(|| format!("decoding image: {}", path.display()))?;
    img.apply_orientation(orientation);
    info.float = matches!(img, image::DynamicImage::ImageRgb32F(_) | image::DynamicImage::ImageRgba32F(_));
    info.gray = !img.color().has_color();
    Ok((img, info, format))
}

/// Decode a camera RAW file to **linear** sRGB primaries, with its EXIF
/// orientation applied.
///
/// Auto selects Apple's full-resolution RAW developer on macOS and rawler
/// elsewhere. Unsupported Apple formats fall back to rawler. Both produce
/// unclamped linear sRGB: values above 1 and negative (outside-sRGB)
/// coordinates are kept.
pub fn load_raw(path: &Path) -> Result<ImageBuf> {
    load_raw_with_wb(path, RawWhiteBalance::default())
}

/// Like [`load_raw`], using the selected input white balance. As shot uses
/// the camera white balance through the selected platform backend.
pub fn load_raw_with_wb(path: &Path, wb: RawWhiteBalance) -> Result<ImageBuf> {
    load_raw_impl(path, true, wb)
}

/// Same as [`load_raw`], but without applying the EXIF orientation.
/// The output keeps the sensor's native layout.
pub fn load_raw_unoriented(path: &Path) -> Result<ImageBuf> {
    load_raw_impl(path, false, RawWhiteBalance::default())
}

fn load_raw_impl(path: &Path, orient: bool, wb: RawWhiteBalance) -> Result<ImageBuf> {
    Ok(raw::decode_raw(
        path,
        raw::RawDecodeOptions {
            white_balance: wb,
            apply_orientation: orient,
            ..Default::default()
        },
        raw::RawDecoderPreference::Auto,
    )?
    .image)
}

/// A RAW developed by rawler, and the lens corrections it carries.
pub(crate) struct RawlerImage {
    pub image: ImageBuf,
    pub lens: Option<lens::Source>,
    /// LibRaw's version when it unpacked the sensor because rawler couldn't.
    pub libraw: Option<String>,
    /// The EXIF orientation (1 to 8), applied or not.
    pub orientation: u16,
}

fn load_raw_rawler(path: &Path, orient: bool, wb: RawWhiteBalance, lens: LensCorrection) -> Result<RawlerImage> {
    load_raw_rawler_with(path, orient, wb, lens, Unpacker::Rawler)
}

/// Who unpacks the sensor.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Unpacker {
    /// rawler, and LibRaw where rawler can't.
    Rawler,
    /// LibRaw even where rawler could, for comparing the two: with rawler's
    /// metadata where it reads it, or only LibRaw's.
    #[allow(dead_code)]
    LibRaw,
    #[allow(dead_code)]
    LibRawOnly,
}

/// [`load_raw_rawler`], with the sensor unpacked as `unpacker` says.
pub(crate) fn load_raw_rawler_with(path: &Path, orient: bool, wb: RawWhiteBalance, lens: LensCorrection, unpacker: Unpacker) -> Result<RawlerImage> {
    use rawler::rawsource::RawSource;
    wb.validate()?;
    let src =
        RawSource::new(path).with_context(|| format!("opening RAW file: {}", path.display()))?;
    develop_rawler_with(&src, orient, wb, lens, |_| XTransDemosaic::default(), unpacker)
}

/// [`load_raw_with_wb`] from the file's bytes, with rawler: for browsers,
/// which have no files.
pub fn load_raw_bytes(bytes: &[u8], wb: RawWhiteBalance) -> Result<ImageBuf> {
    wb.validate()?;
    Ok(develop_rawler(&rawler::rawsource::RawSource::new_from_slice(bytes), true, wb, LensCorrection::default(), |_| XTransDemosaic::default())?.image)
}

/// Decodes a RAW image directly from an in-memory DNG/RAW byte buffer without re-reading disk.
pub fn load_raw_shared_bytes_colour(
    bytes: std::sync::Arc<Vec<u8>>,
    path: &Path,
    wb: RawWhiteBalance,
    lens: LensCorrection,
) -> Result<LoadedImage> {
    wb.validate()?;
    let src = rawler::rawsource::RawSource::new_from_shared_vec(bytes).with_path(path);
    let raw = develop_rawler(&src, true, wb, lens, |_| XTransDemosaic::default())?;
    let full_size = (raw.image.width, raw.image.height);
    Ok(LoadedImage {
        image: raw.image,
        colour: InputColour::raw("rawler"),
        lens_correction_supported: raw.lens.is_some(),
        full_size,
    })
}

/// [`load_raw_bytes`] without turning the image upright, and the EXIF
/// orientation (1 to 8) that would: for a caller that shrinks it first,
/// which then turns a smaller copy.
pub fn load_raw_bytes_unoriented(bytes: &[u8], wb: RawWhiteBalance) -> Result<(ImageBuf, u16)> {
    load_raw_bytes_unoriented_with(bytes, wb, |_| XTransDemosaic::default())
}

/// [`load_raw_bytes_unoriented`], demosaicing a Fuji X-Trans sensor as
/// `xtrans` says for its pixel count (the whole sensor's, before any crop).
/// Every other sensor ignores it.
pub fn load_raw_bytes_unoriented_with(
    bytes: &[u8],
    wb: RawWhiteBalance,
    xtrans: impl FnOnce(usize) -> XTransDemosaic,
) -> Result<(ImageBuf, u16)> {
    wb.validate()?;
    let src = rawler::rawsource::RawSource::new_from_slice(bytes);
    let developed = develop_rawler(&src, false, wb, LensCorrection::default(), xtrans)?;
    Ok((developed.image, developed.orientation))
}

fn develop_rawler(
    src: &rawler::rawsource::RawSource,
    orient: bool,
    wb: RawWhiteBalance,
    lens_correction: LensCorrection,
    xtrans: impl FnOnce(usize) -> XTransDemosaic,
) -> Result<RawlerImage> {
    develop_rawler_with(src, orient, wb, lens_correction, xtrans, Unpacker::Rawler)
}

fn develop_rawler_with(
    src: &rawler::rawsource::RawSource,
    orient: bool,
    wb: RawWhiteBalance,
    lens_correction: LensCorrection,
    xtrans: impl FnOnce(usize) -> XTransDemosaic,
    unpacker: Unpacker,
) -> Result<RawlerImage> {
    use rawler::decoders::RawDecodeParams;
    let decode_params = RawDecodeParams::default();
    let decoded = if unpacker == Unpacker::Rawler {
        rawler::decode(src, &decode_params)
    } else {
        Err(rawler::RawlerError::DecoderFailed("LibRaw requested".into()))
    };
    let (raw, libraw) = match decoded {
        Ok(raw) => (raw, None),
        #[cfg(all(feature = "libraw", not(target_arch = "wasm32")))]
        Err(e) => {
            let metadata = if unpacker == Unpacker::LibRawOnly { libraw::Metadata::LibRaw } else { libraw::Metadata::Best };
            match libraw::unpack(src, metadata) {
                Ok(unpacked) => (unpacked.raw, Some((unpacked.version, unpacked.orientation))),
                Err(other) => bail!("RAW decode failed: {e:?}; {other}"),
            }
        }
        #[cfg(not(all(feature = "libraw", not(target_arch = "wasm32"))))]
        Err(e) => bail!("RAW decode failed: {e:?}"),
    };
    let area = lens_area(&raw);
    // Silvr: DNG `GainMap`s go through Silvr's `lens::GainMaps` (the lens
    // correction switch, the kept falloff, highlight headroom), never through
    // upstream's `gain_map` as well, which would apply them a second time.
    // Lens corrections are defined in sensor coordinates: before orientation.
    // Their placement is rawler's frame, so none for LibRaw's (Nikon carries
    // none anyway).
    let gain_maps = if libraw.is_none() { lens::read_gain_maps_from(src) } else { None };
    let profile = if libraw.is_none() { lens::read_profile_from(src) } else { None };
    // Silvr keeps part of the lens's falloff: the maps' colour shading stays whole.
    let kept_falloff = (lens_correction.enabled && lens_correction.keep_vignette > 0)
        .then(|| gain_maps.as_ref().map(|g| g.keeping_falloff(lens_correction.keep_vignette)))
        .flatten();
    let active_gains = if lens_correction.enabled { kept_falloff.as_ref().or(gain_maps.as_ref()) } else { None };
    let xtrans = xtrans(raw.width * raw.height);
    let mut img = develop_decoded_full(raw, wb, xtrans, &[], active_gains)?;
    if lens_correction.enabled && let Some(profile) = &profile {
        let area = area.filter(|a| a.developed == (img.width as usize, img.height as usize)).map(|a| a.area);
        lens::apply(&mut img, profile, area);
    }
    let lens = profile.map(|p| p.source).or_else(|| gain_maps.map(|_| lens::Source::Dng));
    // rawler still sets RawImage::orientation to Normal: read EXIF ourselves.
    let (libraw, orientation) = match libraw {
        Some((version, Some(orientation))) => (Some(version), orientation),
        Some((version, None)) => (Some(version), raw_exif_orientation(src, &decode_params)),
        None => (None, raw_exif_orientation(src, &decode_params)),
    };
    let image = if orient { img.oriented(orientation) } else { img };
    Ok(RawlerImage { image, lens, libraw, orientation })
}

/// The active area (where DNG lens opcodes are defined) relative to the image
/// rawler develops: the default crop within it.
struct LensArea {
    area: lens::Area,
    developed: (usize, usize),
}

fn lens_area(raw: &rawler::RawImage) -> Option<LensArea> {
    let active = raw.active_area?;
    let crop = raw.crop_area.unwrap_or(active);
    if crop.p.x < active.p.x || crop.p.y < active.p.y {
        return None;
    }
    Some(LensArea {
        area: [
            active.p.x as f64 - crop.p.x as f64,
            active.p.y as f64 - crop.p.y as f64,
            active.d.w as f64,
            active.d.h as f64,
        ],
        developed: (crop.d.w, crop.d.h),
    })
}

/// Develop an already decoded sensor; shared with the opt-in bounded loader tests.
#[cfg(test)]
fn develop_decoded(raw: rawler::RawImage, wb: RawWhiteBalance) -> Result<ImageBuf> {
    develop_decoded_with(raw, wb, XTransDemosaic::default(), &[])
}

fn develop_decoded_with(
    raw: rawler::RawImage,
    wb: RawWhiteBalance,
    xtrans: XTransDemosaic,
    gain_maps: &[gain_map::GainMap],
) -> Result<ImageBuf> {
    develop_decoded_full(raw, wb, xtrans, gain_maps, None)
}

/// Silvr: develops with upstream's `gain_map` list or Silvr's `lens::GainMaps`
/// (one of them, never both: they read the same DNG opcodes).
fn develop_decoded_full(
    mut raw: rawler::RawImage,
    wb: RawWhiteBalance,
    xtrans: XTransDemosaic,
    gain_maps: &[gain_map::GainMap],
    lens_gains: Option<&lens::GainMaps>,
) -> Result<ImageBuf> {
    debug_assert!(gain_maps.is_empty() || lens_gains.is_none(), "DNG GainMaps applied twice");
    use rawler::imgop::develop::{Intermediate, ProcessingStep, RawDevelop};
    let mut dev = RawDevelop { xtrans, ..RawDevelop::default() };
    // Our `calibrate` replaces rawler's, which clips (see there).
    dev.steps.retain(|s| !matches!(s, ProcessingStep::SRgb | ProcessingStep::Calibrate));
    let pre_gain = lens_gains.is_none() && gain_map::has_pre_demosaic(gain_maps, &raw);
    if pre_gain || lens_gains.is_some() {
        // Scale once and apply GainMaps in place; drop Rescale so rawler does
        // not clone the full `Vec<f32>` on a second `apply_scaling()`.
        dev.steps.retain(|s| !matches!(s, ProcessingStep::Rescale));
    }
    // rawler guards `decode` against panics but not `develop_intermediate`,
    // which still has `panic!`/`unimplemented!`/`assert!` paths for unusual
    // files (e.g. Fuji SuperCCD with an active area, non-3x3 colour matrices
    // without a D65 entry). The GUI loads on its UI thread, so turn a panic
    // into an error instead of taking the app down.
    let intermediate = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<_> {
        white_balance::prepare(&mut raw, wb)?;
        if let Some(gains) = lens_gains {
            raw.apply_scaling().map_err(|e| anyhow::anyhow!("{e:?}"))?;
            gains.apply_raw(&mut raw);
        } else if pre_gain {
            raw.apply_scaling().map_err(|e| anyhow::anyhow!("{e:?}"))?;
            gain_map::apply_full(gain_maps, &mut raw);
        }
        // The develop consumes the sensor data, so it never holds a second
        // copy; the rest (the matrices, the white balance) calibrates.
        let meta = without_data(&mut raw);
        let mut intermediate = dev
            .develop_intermediate_owned(raw)
            .map_err(|e| anyhow::anyhow!("{e:?}"))?;
        if lens_gains.is_none()
            && gain_map::has_post_demosaic_cfa(gain_maps, &meta)
            && meta.fuji_rotation_width.is_none()
            && let Intermediate::ThreeColor(ref mut pixels) = intermediate
        {
            let active = gain_map::active_rect(&meta);
            let crop = meta.crop_area.or(meta.active_area).unwrap_or(active);
            if pixels.width == crop.d.w && pixels.height == crop.d.h {
                gain_map::apply_cfa_post_demosaic(gain_maps, pixels, crop.p.x, crop.p.y, active);
            }
        }
        let mut intermediate = calibrate_with_gains_cct(&meta, intermediate, lens_gains, wb_target_cct(&wb));
        white_balance::finish(&mut intermediate, wb, white_balance::is_monochrome(&meta))?;
        Ok(intermediate)
    }))
    .map_err(|p| anyhow::anyhow!("RAW develop failed: panicked: {}", panic_message(&p)))?
    .context("RAW develop failed")?;
    Ok(intermediate_to_image_buf(intermediate))
}

/// A copy of `raw` without its sensor data.
fn without_data(raw: &mut rawler::RawImage) -> rawler::RawImage {
    let data = std::mem::replace(&mut raw.data, rawler::rawimage::RawImageData::Integer(Vec::new()));
    let meta = raw.clone();
    raw.data = data;
    meta
}

/// Where `profile` lies on another decoder's unoriented development of `path`
/// (Apple's), `size` pixels: `Some(None)` about the image itself (vendor
/// profiles), `Some(Some(area))` for a DNG frame. `None` when rawler would
/// develop a different frame, so the profile cannot be placed with confidence.
/// Reads metadata only.
#[cfg(all(target_os = "macos", feature = "apple-raw"))]
pub(crate) fn lens_placement(path: &Path, profile: &lens::Profile, size: (usize, usize)) -> Option<Option<lens::Area>> {
    let src = rawler::rawsource::RawSource::new(path).ok()?;
    let params = rawler::decoders::RawDecodeParams::default();
    // A dummy decode reads the geometry without the sensor data; rawler
    // panics on some malformed files.
    let raw = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        rawler::get_decoder(&src).and_then(|d| d.raw_image(&src, &params, true)).ok()
    }))
    .ok()
    .flatten()?;
    if profile.source == lens::Source::Dng {
        let area = lens_area(&raw)?;
        return (area.developed == size).then_some(Some(area.area));
    }
    let developed = raw.crop_area.or(raw.active_area).map(|r| r.d).unwrap_or_else(|| raw.dim());
    ((developed.w, developed.h) == size).then_some(None)
}

/// Text of a caught panic payload (`panic!` with a literal or a format).
fn panic_message(payload: &Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown panic".to_string()
    }
}

/// EXIF orientation tag (1..=8) of a RAW file, or 1 if it is missing or
/// unreadable. rawler only guards `decode` against panics, not the
/// metadata parsers. Orientation is best-effort (and the GUI calls this
/// on its UI thread), so a panic falls back to 1.
fn raw_exif_orientation(
    src: &rawler::rawsource::RawSource,
    params: &rawler::decoders::RawDecodeParams,
) -> u16 {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        rawler::get_decoder(src)
            .and_then(|d| d.raw_metadata(src, params))
            .ok()
            .and_then(|m| m.exif.orientation)
    }))
    .ok()
    .flatten()
    .unwrap_or(1)
}

/// Raw sensor values (white level 1) from which a pixel is desaturated toward
/// neutral, reaching neutral at the white level. See [`calibrate`].
const RAW_DESATURATE_FROM: f32 = 0.85;

/// rawler 0.8's Calibrate step (white balance, then camera RGB → linear
/// sRGB through the camera's D65 matrix, Bradford-adapted when it has
/// none), without its final `clip_euclidean_norm_avg`. That clip floored
/// negative channels (colours outside sRGB) and rescaled every pixel with a
/// channel above 1, whether or not the sensor had clipped there, so bright
/// but unclipped highlights lost their linearity and saturation. Here the
/// result stays linear and unclamped. Only near the sensor's white level,
/// where a clipped channel would show as false (typically magenta) colour,
/// is a pixel blended toward the neutral of the same luminance: not at all
/// below [`RAW_DESATURATE_FROM`] of the white level, fully at it.
fn calibrate(
    raw: &rawler::RawImage,
    intermediate: rawler::imgop::develop::Intermediate,
    target_cct_k: Option<f32>,
) -> rawler::imgop::develop::Intermediate {
    calibrate_with_gains_cct(raw, intermediate, None, target_cct_k)
}

/// Silvr: the white point [`calibrate`] adapts to for `wb`: none As shot,
/// D65 (6504 K) otherwise.
fn wb_target_cct(wb: &RawWhiteBalance) -> Option<f32> {
    (wb.mode != RawWhiteBalanceMode::AsShot).then_some(6504.0)
}

static RECONSTRUCT_WEIGHTS: [[f64; 5]; 5] = [
    [1.0 / 8.0, 1.0 / 5.0, 1.0 / 4.0, 1.0 / 5.0, 1.0 / 8.0],
    [1.0 / 5.0, 1.0 / 2.0, 1.0 / 1.0, 1.0 / 2.0, 1.0 / 5.0],
    [1.0 / 4.0, 1.0 / 1.0, 0.0,       1.0 / 1.0, 1.0 / 4.0],
    [1.0 / 5.0, 1.0 / 2.0, 1.0 / 1.0, 1.0 / 2.0, 1.0 / 5.0],
    [1.0 / 8.0, 1.0 / 5.0, 1.0 / 4.0, 1.0 / 5.0, 1.0 / 8.0],
];

struct GainRowCache {
    row_idx: usize,
    row: Vec<[f32; 3]>,
}

impl GainRowCache {
    fn new() -> Self {
        Self { row_idx: usize::MAX, row: Vec::new() }
    }
}

#[inline]
fn row_has_hot(row: &[[f32; 3]], hot_threshold: f32) -> bool {
    row.iter().any(|p| p[0].max(p[1]).max(p[2]) > hot_threshold)
}

#[allow(clippy::too_many_arguments)]
fn reconstruct_partial_clip_rows(
    row_refs: &[&[[f32; 3]]],
    center_row_idx: usize,
    y: usize,
    y_min: usize,
    w: usize,
    x: usize,
    off_x: usize,
    off_y: usize,
    sampler: Option<&lens::ChannelGainSampler<'_>>,
    gain_cache: Option<&[GainRowCache; 8]>,
    center_gains: [f32; 3],
) -> Option<[f32; 3]> {
    let c_px = row_refs[center_row_idx][x];
    let mut clipped = [false; 3];
    let mut n_clip = 0usize;
    let mut u = [0usize; 3];
    let mut n_unclip = 0usize;
    for c in 0..3 {
        if c_px[c] > RAW_DESATURATE_FROM * center_gains[c] {
            clipped[c] = true;
            n_clip += 1;
        } else {
            u[n_unclip] = c;
            n_unclip += 1;
        }
    }
    if n_clip == 0 || n_unclip == 0 {
        return None;
    }
    let unclip_pre_sum: f32 = (0..n_unclip).map(|i| c_px[u[i]] / center_gains[u[i]]).sum();
    if unclip_pre_sum < 0.05 {
        return None;
    }

    let mut acc = [0.0f64; 3];
    let mut w_sum = 0.0f64;
    let x0 = x.saturating_sub(2);
    let x1 = (x + 2).min(w - 1);

    for (r_idx, &n_row) in row_refs.iter().enumerate() {
        let ny = y_min + r_idx;
        let wy_idx = ny + 2 - y;
        let n_gain_row = sampler
            .zip(gain_cache)
            .map(|(samp, cache)| cache[samp.row_index(ny + off_y) & 7].row.as_slice());
        for nx in x0..=x1 {
            if ny == y && nx == x {
                continue;
            }
            let n_px = n_row[nx];
            let n_gains = sampler
                .zip(n_gain_row)
                .and_then(|(samp, row)| row.get(samp.col_index(nx + off_x)).copied())
                .unwrap_or([1.0; 3]);
            let mut usable = true;
            for c in 0..3 {
                let hi_thresh = RAW_DESATURATE_FROM * n_gains[c];
                if n_px[c] <= 1e-4 * n_gains[c]
                    || n_px[c] > hi_thresh
                    || (clipped[c] && n_px[c] < 0.25 * hi_thresh)
                {
                    usable = false;
                    break;
                }
            }
            if !usable {
                continue;
            }
            let n_unclip_pre_sum: f32 = if n_unclip == 1 {
                n_px[u[0]] / n_gains[u[0]]
            } else {
                n_px[u[0]] / n_gains[u[0]] + n_px[u[1]] / n_gains[u[1]]
            };
            if n_unclip_pre_sum < 0.05 {
                continue;
            }
            let scale = unclip_pre_sum / n_unclip_pre_sum;
            if !(1.0..=8.0).contains(&scale) {
                continue;
            }
            if n_unclip == 2 {
                let r0 = (c_px[u[0]] / center_gains[u[0]]) / (n_px[u[0]] / n_gains[u[0]]);
                let r1 = (c_px[u[1]] / center_gains[u[1]]) / (n_px[u[1]] / n_gains[u[1]]);
                if (r0 - r1).abs() > 0.35 * r0.max(r1) {
                    continue;
                }
            }
            if (clipped[0] && (n_px[0] / n_gains[0]) * scale * center_gains[0] < c_px[0] * 0.95)
                || (clipped[1] && (n_px[1] / n_gains[1]) * scale * center_gains[1] < c_px[1] * 0.95)
                || (clipped[2] && (n_px[2] / n_gains[2]) * scale * center_gains[2] < c_px[2] * 0.95)
            {
                continue;
            }
            let wx_idx = nx + 2 - x;
            let weight = RECONSTRUCT_WEIGHTS[wy_idx][wx_idx];
            let sw = (scale as f64) * weight;
            for c in 0..3 {
                if clipped[c] {
                    acc[c] += f64::from(n_px[c] / n_gains[c]) * f64::from(center_gains[c]) * sw;
                }
            }
            w_sum += weight;
        }
    }
    if w_sum <= 0.0 {
        return None;
    }
    let inv_w = 1.0 / w_sum;
    let mut out = c_px;
    for c in 0..3 {
        if clipped[c] {
            let rec = (acc[c] * inv_w) as f32;
            let hi = c_px[c].max(center_gains[c]) * 8.0;
            out[c] = rec.max(c_px[c]).min(hi);
        }
    }
    Some(out)
}

#[cfg(test)]
fn calibrate_with_gains(
    raw: &rawler::RawImage,
    intermediate: rawler::imgop::develop::Intermediate,
    gain_maps: Option<&lens::GainMaps>,
) -> rawler::imgop::develop::Intermediate {
    calibrate_with_gains_cct(raw, intermediate, gain_maps, None)
}

fn calibrate_with_gains_cct(
    raw: &rawler::RawImage,
    intermediate: rawler::imgop::develop::Intermediate,
    gain_maps: Option<&lens::GainMaps>,
    target_cct_k: Option<f32>,
) -> rawler::imgop::develop::Intermediate {
    use rawler::imgop::develop::Intermediate;
    use rawler::imgop::matrix::{multiply, normalize, pseudo_inverse};
    use rawler::imgop::sensor::SensorType;
    use rawler::imgop::xyz::SRGB_TO_XYZ_D65;
    use rawler::imgop::{Point, Rect};
    use rawler::rawimage::RawPhotometricInterpretation;
    let matrix = raw
        .resolve_d65_color_matrix(target_cct_k)
        .unwrap_or_else(|| vec![1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0]);
    let mut xyz2cam = [[0.0f32; 3]; 4];
    for (i, row) in matrix.chunks_exact(3).take(4).enumerate() {
        xyz2cam[i].copy_from_slice(row);
    }
    let wb = if raw.wb_coeffs[0].is_nan() { [1.0; 4] } else { raw.wb_coeffs };
    let cam2rgb = pseudo_inverse(normalize(multiply(&xyz2cam, &SRGB_TO_XYZ_D65)));
    let active = raw
        .active_area
        .unwrap_or_else(|| Rect::new(Point::new(0, 0), raw.dim()));
    let crop = raw.crop_area.unwrap_or(active);
    let (off_x, off_y) = (
        crop.p.x.saturating_sub(active.p.x),
        crop.p.y.saturating_sub(active.p.y),
    );
    let gain_layout = if raw.cpp >= 3 {
        lens::ChannelGainLayout::MultiPlane(raw.cpp.min(4))
    } else if let RawPhotometricInterpretation::Cfa(config) = &raw.photometric
        && config.sensor == SensorType::Bayer
        && config.cfa.width == 2
        && config.cfa.height == 2
        && config.cfa.is_rgb()
    {
        let shifted = config.cfa.shift(active.p.x, active.p.y);
        lens::ChannelGainLayout::Bayer2x2([
            shifted.color_at(0, 0) as u8,
            shifted.color_at(0, 1) as u8,
            shifted.color_at(1, 0) as u8,
            shifted.color_at(1, 1) as u8,
        ])
    } else {
        lens::ChannelGainLayout::SinglePlaneQuad
    };
    let hot_threshold = RAW_DESATURATE_FROM * gain_maps.map_or(1.0, |g| g.min_gain_floor(raw.cpp));
    let luma = [0.2126f32, 0.7152, 0.0722];
    let cam_to_rgb3 = |cam: &[f32; 3]| -> [f32; 3] {
        let mut rgb = [0.0f32; 3];
        for (c, &v) in cam.iter().enumerate() {
            for (i, out) in rgb.iter_mut().enumerate() {
                *out += cam2rgb[i][c] * v * wb[c];
            }
        }
        rgb
    };
    let develop4 = |cam: &[f32; 4], ay: usize, ax: usize| -> [f32; 3] {
        let mut rgb = [0.0f32; 3];
        for (c, &v) in cam.iter().enumerate() {
            for (i, out) in rgb.iter_mut().enumerate() {
                *out += cam2rgb[i][c] * v * wb[c];
            }
        }
        let raw_peak = cam[0].max(cam[1]).max(cam[2]).max(cam[3]);
        if raw_peak > hot_threshold {
            let gains = gain_maps
                .map_or([1.0; 4], |g| g.channel_gains_at(ay, ax, active.d.w, active.d.h, gain_layout));
            let peak = (cam[0] / gains[0])
                .max(cam[1] / gains[1])
                .max(cam[2] / gains[2])
                .max(cam[3] / gains[3]);
            let t = ((peak - RAW_DESATURATE_FROM) / (1.0 - RAW_DESATURATE_FROM)).clamp(0.0, 1.0);
            if t > 0.0 {
                let t = t * t * (3.0 - 2.0 * t);
                let y = luma[0] * rgb[0] + luma[1] * rgb[1] + luma[2] * rgb[2];
                rgb = rgb.map(|v| v + (y - v) * t);
            }
        }
        rgb
    };
    match intermediate {
        Intermediate::ThreeColor(mut pixels) => {
            let w = pixels.width;
            let h = if w > 0 { pixels.data.len() / w } else { 0 };
            if w > 0 && h > 0 {
                let sampler = gain_maps
                    .map(|g| lens::ChannelGainSampler::new(g, active.d.w, active.d.h, gain_layout));
                let n_threads = rayon::current_num_threads().max(1);
                let chunk_rows = ((h + n_threads * 2 - 1) / (n_threads * 2)).clamp(32, 256);
                let num_chunks = (h + chunk_rows - 1) / chunk_rows;
                let seams: Vec<(Vec<[f32; 3]>, Vec<[f32; 3]>)> = (0..num_chunks)
                    .map(|c| {
                        let y0 = c * chunk_rows;
                        let y1 = (y0 + chunk_rows).min(h);
                        let top = if c > 0 {
                            pixels.data[(y0 - 2) * w..y0 * w].to_vec()
                        } else {
                            Vec::new()
                        };
                        let bot = if c + 1 < num_chunks {
                            let b1 = (y1 + 2).min(h);
                            pixels.data[y1 * w..b1 * w].to_vec()
                        } else {
                            Vec::new()
                        };
                        (top, bot)
                    })
                    .collect();

                pixels.data.par_chunks_mut(chunk_rows * w).enumerate().for_each(|(chunk_idx, chunk)| {
                    let chunk_h = chunk.len() / w;
                    let y0 = chunk_idx * chunk_rows;
                    let (ref top_seam, ref bot_seam) = seams[chunk_idx];
                    let top_rows = top_seam.len() / w;
                    let bot_rows = bot_seam.len() / w;

                    let mut ring: [Vec<[f32; 3]>; 3] = [Vec::new(), Vec::new(), Vec::new()];
                    let mut gain_cache = sampler.as_ref().map(|_| [
                        GainRowCache::new(),
                        GainRowCache::new(),
                        GainRowCache::new(),
                        GainRowCache::new(),
                        GainRowCache::new(),
                        GainRowCache::new(),
                        GainRowCache::new(),
                        GainRowCache::new(),
                    ]);
                    let mut even_buf = Vec::new();
                    let mut odd_buf = Vec::new();
                    let mut row_gains = Vec::new();
                    let mut row_diffs = Vec::new();

                    let mut h_cur = row_has_hot(&chunk[0..w], hot_threshold);
                    let mut h_p1 = if chunk_h > 1 { row_has_hot(&chunk[w..2 * w], hot_threshold) } else { false };

                    for y_local in 0..chunk_h {
                        let h_p2 = if y_local + 2 < chunk_h {
                            row_has_hot(&chunk[(y_local + 2) * w..(y_local + 3) * w], hot_threshold)
                        } else {
                            false
                        };
                        let y = y0 + y_local;
                        let ay = y + off_y;

                        if h_cur || h_p1 || h_p2 {
                            let r_slot = y_local % 3;
                            if ring[r_slot].len() != w {
                                ring[r_slot].resize(w, [0.0; 3]);
                            }
                            ring[r_slot].copy_from_slice(&chunk[y_local * w..(y_local + 1) * w]);
                        }

                        if !h_cur {
                            let row = &mut chunk[y_local * w..(y_local + 1) * w];
                            for p in row.iter_mut() {
                                *p = cam_to_rgb3(p);
                            }
                        } else {
                            if let (Some(samp), Some(cache)) = (sampler.as_ref(), gain_cache.as_mut()) {
                                let rw = samp.row_width();
                                let r_idx0 = samp.row_index(y.saturating_sub(2).saturating_add(off_y));
                                let r_idx1 = samp.row_index((y + 2).min(h - 1).saturating_add(off_y));
                                for r_idx in r_idx0..=r_idx1 {
                                    let slot = &mut cache[r_idx & 7];
                                    if slot.row_idx != r_idx {
                                        if slot.row.len() != rw {
                                            slot.row.resize(rw, [1.0; 3]);
                                        }
                                        samp.fill_row(r_idx, &mut slot.row, &mut even_buf, &mut odd_buf, &mut row_gains, &mut row_diffs);
                                        slot.row_idx = r_idx;
                                    }
                                }
                            }

                            let (done_and_cur, after_cur) = chunk.split_at_mut((y_local + 1) * w);
                            let out_row = &mut done_and_cur[y_local * w..(y_local + 1) * w];
                            let ny_min = y.saturating_sub(2);
                            let ny_max = (y + 2).min(h - 1);
                            let mut row_refs: [&[[f32; 3]]; 5] = [&[], &[], &[], &[], &[]];
                            let mut n_rows = 0usize;
                            let mut center_idx = 0usize;
                            for ny in ny_min..=ny_max {
                                if ny == y {
                                    center_idx = n_rows;
                                }
                                let r_slice: &[[f32; 3]] = if ny < y0 {
                                    let ti = ny - (y0 - top_rows);
                                    &top_seam[ti * w..(ti + 1) * w]
                                } else if ny <= y {
                                    let nl = ny - y0;
                                    ring[nl % 3].as_slice()
                                } else if ny - y0 < chunk_h {
                                    let rem_i = ny - (y + 1);
                                    &after_cur[rem_i * w..(rem_i + 1) * w]
                                } else {
                                    let bi = ny - (y0 + chunk_h);
                                    debug_assert!(bi < bot_rows);
                                    &bot_seam[bi * w..(bi + 1) * w]
                                };
                                row_refs[n_rows] = r_slice;
                                n_rows += 1;
                            }
                            let center_gain_row = sampler
                                .as_ref()
                                .zip(gain_cache.as_ref())
                                .map(|(samp, c)| c[samp.row_index(ay) & 7].row.as_slice());

                            for (x, p) in out_row.iter_mut().enumerate() {
                                let raw_peak = p[0].max(p[1]).max(p[2]);
                                if raw_peak > hot_threshold {
                                    let gains = sampler
                                        .as_ref()
                                        .zip(center_gain_row)
                                        .and_then(|(samp, row)| row.get(samp.col_index(x + off_x)).copied())
                                        .unwrap_or([1.0; 3]);
                                    let peak = (p[0] / gains[0])
                                        .max(p[1] / gains[1])
                                        .max(p[2] / gains[2]);
                                    if peak > RAW_DESATURATE_FROM {
                                        if let Some(reconstructed) = reconstruct_partial_clip_rows(
                                            &row_refs[..n_rows],
                                            center_idx,
                                            y,
                                            ny_min,
                                            w,
                                            x,
                                            off_x,
                                            off_y,
                                            sampler.as_ref(),
                                            gain_cache.as_ref(),
                                            gains,
                                        ) {
                                            *p = cam_to_rgb3(&reconstructed);
                                            continue;
                                        }
                                        let mut rgb = cam_to_rgb3(p);
                                        let t = ((peak - RAW_DESATURATE_FROM) / (1.0 - RAW_DESATURATE_FROM)).clamp(0.0, 1.0);
                                        if t > 0.0 {
                                            let t = t * t * (3.0 - 2.0 * t);
                                            let y_luma = luma[0] * rgb[0] + luma[1] * rgb[1] + luma[2] * rgb[2];
                                            rgb = rgb.map(|v| v + (y_luma - v) * t);
                                        }
                                        *p = rgb;
                                        continue;
                                    }
                                }
                                *p = cam_to_rgb3(p);
                            }
                        }

                        h_cur = h_p1;
                        h_p1 = h_p2;
                    }
                });
            }
            Intermediate::ThreeColor(pixels)
        }
        Intermediate::FourColor(pixels) => {
            let w = pixels.width;
            let data: Vec<[f32; 3]> = pixels
                .data
                .par_chunks_exact(w)
                .enumerate()
                .flat_map_iter(|(y, row)| {
                    let ay = y + off_y;
                    row.iter().enumerate().map(move |(x, p)| develop4(p, ay, x + off_x))
                })
                .collect();
            Intermediate::ThreeColor(rawler::pixarray::Color2D::new_with(data, pixels.width, pixels.height))
        }
        mono @ Intermediate::Monochrome(_) => mono,
    }
}

/// Convert rawler's developed output to RGB, unclamped. Monochrome is copied
/// into all three channels; FourColor (only without calibration) drops the
/// fourth channel.
fn intermediate_to_image_buf(intermediate: rawler::imgop::develop::Intermediate) -> ImageBuf {
    use rawler::imgop::develop::Intermediate;

    let (w, h, scalars): (usize, usize, Vec<Scalar>) = match intermediate {
        Intermediate::Monochrome(pixels) => {
            let mut out = vec![from_f32(0.0); pixels.width * pixels.height * 3];
            out.par_chunks_exact_mut(3)
                .zip(pixels.data.par_iter())
                .for_each(|(dst, &v)| dst.fill(from_f32(v)));
            (pixels.width, pixels.height, out)
        }
        // The same f32s, in their buffer.
        #[cfg(not(feature = "precision-f64"))]
        Intermediate::ThreeColor(pixels) => (pixels.width, pixels.height, flatten_rgb(pixels.data)),
        #[cfg(feature = "precision-f64")]
        Intermediate::ThreeColor(pixels) => {
            let mut out = vec![from_f32(0.0); pixels.width * pixels.height * 3];
            out.par_chunks_exact_mut(3)
                .zip(pixels.data.par_iter())
                .for_each(|(dst, src)| {
                    dst.copy_from_slice(&[from_f32(src[0]), from_f32(src[1]), from_f32(src[2])]);
                });
            (pixels.width, pixels.height, out)
        }
        Intermediate::FourColor(pixels) => {
            let mut out = vec![from_f32(0.0); pixels.width * pixels.height * 3];
            out.par_chunks_exact_mut(3)
                .zip(pixels.data.par_iter())
                .for_each(|(dst, src)| {
                    dst.copy_from_slice(&[from_f32(src[0]), from_f32(src[1]), from_f32(src[2])]);
                });
            (pixels.width, pixels.height, out)
        }
    };
    ImageBuf::from_data(w as u32, h as u32, scalars)
}

/// RGB pixels as their channels, without a copy.
#[cfg(not(feature = "precision-f64"))]
fn flatten_rgb(pixels: Vec<[f32; 3]>) -> Vec<f32> {
    let mut pixels = std::mem::ManuallyDrop::new(pixels);
    let (ptr, len, capacity) = (pixels.as_mut_ptr(), pixels.len(), pixels.capacity());
    // SAFETY: [f32; 3] is three f32s with f32's alignment, so the allocation
    // is one of `capacity * 3` f32s, `len * 3` of them initialised.
    unsafe { Vec::from_raw_parts(ptr.cast::<f32>(), len * 3, capacity * 3) }
}

#[cfg(test)]
mod wb_tests;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn raw_extension_list() {
        for ext in ["nef", "dng", "cr3", "arw", "raf", "orf", "rwl"] {
            assert!(is_raw_extension(ext), "{ext}");
        }
        for ext in ["png", "tif", "jpg", "NEF", ""] {
            assert!(!is_raw_extension(ext), "{ext}");
        }
    }

    // No real camera file reliably reaches every `Intermediate` variant:
    // with rawler 0.8's default steps, Calibrate always turns FourColor
    // into ThreeColor (falling back to an identity matrix), and Monochrome
    // needs a true monochrome sensor. So test the conversion on synthetic
    // data. 3 px wide x 2 px high so width/height mixups show.
    mod intermediate {
        use super::super::intermediate_to_image_buf;
        use rawler::imgop::develop::Intermediate;
        use rawler::pixarray::{Color2D, PixF32};
        use spektrafilm_math::precision::{Scalar, from_f32};

        fn s(v: &[f32]) -> Vec<Scalar> {
            v.iter().copied().map(from_f32).collect()
        }

        #[test]
        fn monochrome_is_copied_into_rgb_unclamped() {
            let px = vec![0.25, -0.5, 1.5, 0.0, -0.0, 0.125];
            let img =
                intermediate_to_image_buf(Intermediate::Monochrome(PixF32::new_with(px, 3, 2)));
            assert_eq!((img.width, img.height), (3, 2));
            #[rustfmt::skip]
            let want = s(&[
                0.25, 0.25, 0.25,  -0.5, -0.5, -0.5,  1.5, 1.5, 1.5,
                0.0, 0.0, 0.0,     -0.0, -0.0, -0.0,  0.125, 0.125, 0.125,
            ]);
            assert_eq!(img.data, want);
        }

        #[test]
        fn three_color_keeps_channel_order_unclamped() {
            let px = vec![
                [0.1, 0.2, 0.3],
                [-1.0, 0.5, 2.0],
                [0.0, -0.25, 0.75],
                [1.0, 1.0, -1.0],
                [0.4, 0.5, 0.6],
                [0.7, 0.8, 0.9],
            ];
            let img =
                intermediate_to_image_buf(Intermediate::ThreeColor(Color2D::new_with(px, 3, 2)));
            assert_eq!((img.width, img.height), (3, 2));
            #[rustfmt::skip]
            let want = s(&[
                0.1, 0.2, 0.3,  -1.0, 0.5, 2.0,  0.0, -0.25, 0.75,
                1.0, 1.0, -1.0,  0.4, 0.5, 0.6,  0.7, 0.8, 0.9,
            ]);
            assert_eq!(img.data, want);
        }

        #[test]
        fn four_color_drops_fourth_channel_and_clamps() {
            let px = vec![
                [0.1, 0.2, 0.3, 9.0],
                [-1.0, 0.5, 2.0, 9.0],
                [0.0, -0.25, 0.75, -9.0],
                [1.0, 1.0, -1.0, 9.0],
                [0.4, 0.5, 0.6, 9.0],
                [0.7, 0.8, 0.9, 9.0],
            ];
            let img =
                intermediate_to_image_buf(Intermediate::FourColor(Color2D::new_with(px, 3, 2)));
            assert_eq!((img.width, img.height), (3, 2));
            #[rustfmt::skip]
            let want = s(&[
                0.1, 0.2, 0.3,  -1.0, 0.5, 2.0,  0.0, -0.25, 0.75,
                1.0, 1.0, -1.0,  0.4, 0.5, 0.6,  0.7, 0.8, 0.9,
            ]);
            assert_eq!(img.data, want);
        }
    }

    #[test]
    fn panic_message_reads_str_and_string_payloads() {
        // libtest captures the panic output, so no need to touch the
        // (process-global) panic hook.
        let quiet = |f: fn()| panic_message(&std::panic::catch_unwind(f).unwrap_err());
        assert_eq!(quiet(|| panic!("literal")), "literal");
        assert_eq!(quiet(|| panic!("formatted {}", 42)), "formatted 42");
        assert_eq!(quiet(|| std::panic::panic_any(7u8)), "unknown panic");
    }

    #[test]
    fn cli_mode_rejects_other_formats() {
        let err = load_image(Path::new("does-not-matter.jpg"), Formats::TiffPngRaw).unwrap_err();
        assert_eq!(
            err.to_string(),
            "unsupported image format: .jpg (supported: tiff, png, raw)"
        );
    }
}
