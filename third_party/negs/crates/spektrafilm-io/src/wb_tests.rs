//! End-to-end RAW loading tests use a generated linear DNG: no proprietary
//! camera fixture, download, or GPU is required.
use super::*;
use rawler::{
    RawImage,
    decoders::Camera,
    dng::{CropMode, DngCompression, DngPhotometricConversion, writer::DngWriter},
    imgop::{
        develop::{ProcessingStep, RawDevelop},
        xyz::Illuminant,
    },
    pixarray::PixU16,
    rawimage::{BlackLevel, RawPhotometricInterpretation, WhiteLevel},
};
use std::{
    path::PathBuf,
    sync::atomic::{AtomicU64, Ordering},
};

struct TempFile(PathBuf);
impl TempFile {
    fn new(ext: &str) -> Self {
        static SEQUENCE: AtomicU64 = AtomicU64::new(0);
        Self(std::env::temp_dir().join(format!(
            "spektrafilm-wb-{}-{}.{}",
            std::process::id(),
            SEQUENCE.fetch_add(1, Ordering::Relaxed),
            ext
        )))
    }
}
impl Drop for TempFile {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

fn raw_fixture() -> RawImage {
    let mut camera = Camera::new();
    camera.clean_make = "Spektrafilm".into();
    camera.clean_model = "WB test".into();
    camera.color_matrix.insert(
        Illuminant::D65,
        vec![0.5, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.75],
    );
    RawImage::new(
        camera,
        PixU16::new_with([6000, 9000, 7000].repeat(12), 12, 3),
        3,
        [2.2, 1.0, 1.4, 1.0],
        RawPhotometricInterpretation::LinearRaw,
        Some(BlackLevel::zero(1, 1, 3)),
        Some(WhiteLevel::new_bits(16, 3)),
        false,
    )
}

fn write_fixture() -> TempFile {
    write_dng(&raw_fixture(), None)
}

fn write_dng(raw: &RawImage, analog_balance: Option<[f64; 3]>) -> TempFile {
    let file = TempFile::new("DNG");
    let mut writer = DngWriter::new(std::fs::File::create(&file.0).unwrap(), [1, 4, 0, 0]).unwrap();
    writer.load_base_tags(raw).unwrap();
    if let Some(balance) = analog_balance {
        let balance = balance.map(|v| rawler::formats::tiff::Rational::new_f64(v, 1000));
        writer
            .root_ifd_mut()
            .add_tag(rawler::tags::DngTag::AnalogBalance, &balance[..]);
    }
    writer
        .root_ifd_mut()
        .add_tag(rawler::tags::TiffCommonTag::Orientation, 6_u16);
    let mut frame = writer.subframe_on_root(0);
    frame
        .raw_image(
            raw,
            CropMode::None,
            DngCompression::Uncompressed,
            DngPhotometricConversion::Original,
            1,
        )
        .unwrap();
    frame.finalize().unwrap();
    writer.close().unwrap();
    file
}

#[test]
fn unsupported_tiny_dng_falls_through_to_rawler_with_orientation_intact() {
    let file = write_fixture();
    let options = raw::RawDecodeOptions::default();
    let automatic = raw::decode_raw(&file.0, options, raw::RawDecoderPreference::Auto).unwrap();
    let portable = raw::decode_raw(&file.0, options, raw::RawDecoderPreference::Rawler).unwrap();
    assert_eq!(automatic.decoder, "rawler");
    assert_eq!(automatic.decoder_version, None);
    assert_eq!((automatic.image.width, automatic.image.height), (3, 4));
    assert_eq!(automatic.image.data, portable.image.data);
}

#[test]
fn selection_reloads_raw_and_export_json_reproduces_preview_pixels() {
    let file = write_fixture();
    let default = load_image(&file.0, Formats::Any).unwrap();
    assert_eq!((default.width, default.height), (3, 4)); // EXIF remains applied

    // Independent old loading path: decode, default develop minus gamma.
    let src = rawler::rawsource::RawSource::new(&file.0).unwrap();
    let raw = rawler::decode(&src, &Default::default()).unwrap();
    let mut dev = RawDevelop::default();
    dev.steps.retain(|s| *s != ProcessingStep::SRgb);
    let old = intermediate_to_image_buf(dev.develop_intermediate(&raw).unwrap()).oriented(6);
    assert_eq!(default.data, old.data);

    for mode in RawWhiteBalanceMode::ALL {
        let wb = RawWhiteBalance {
            mode,
            temperature: 3200.0,
            tint: 0.85,
            cast: None,
        };
        let preview = load_image_with_wb(&file.0, Formats::Any, wb).unwrap();
        let export_wb = serde_json::from_str(&serde_json::to_string(&wb).unwrap()).unwrap();
        let export = load_image_with_wb(&file.0, Formats::TiffPngRaw, export_wb).unwrap();
        assert_eq!(preview.data, export.data, "{mode:?}");
        assert_eq!(
            (preview.width, preview.height),
            (export.width, export.height)
        );
        if mode == RawWhiteBalanceMode::AsShot {
            assert_eq!(preview.data, default.data);
        } else {
            assert_ne!(
                preview.data, default.data,
                "{mode:?} must affect input pixels"
            );
        }
        assert!(preview.data.iter().all(|v| v.is_finite() && *v >= 0.0));
    }
    // Switching back doesn't compound the previous correction.
    assert_eq!(load_raw(&file.0).unwrap().data, default.data);
    let daylight = load_raw_with_wb(
        &file.0,
        RawWhiteBalance {
            mode: RawWhiteBalanceMode::Daylight,
            ..Default::default()
        },
    )
    .unwrap();
    let custom_daylight = load_raw_with_wb(
        &file.0,
        RawWhiteBalance {
            mode: RawWhiteBalanceMode::Custom,
            temperature: 6504.0,
            tint: 1.0,
            cast: None,
        },
    )
    .unwrap();
    assert_eq!(daylight.data, custom_daylight.data);
}

/// The browser's routes (`spektrafilm-wasm` decode/load and the opt-in
/// bounded decode) develop RAW bytes, not paths: they must apply the same
/// shared WB as the path loaders, mode by mode, and validate it.
#[test]
fn byte_loaders_apply_the_same_wb_as_path_loaders() {
    let file = write_fixture();
    let bytes = std::fs::read(&file.0).unwrap();
    let wbs = RawWhiteBalanceMode::ALL.map(|mode| RawWhiteBalance { mode, temperature: 3200.0, tint: 0.85, cast: None });
    for wb in wbs {
        let path = load_raw_with_wb(&file.0, wb).unwrap();
        assert_eq!(load_raw_bytes(&bytes, wb).unwrap().data, path.data, "{:?}", wb.mode);
        let (unoriented, orientation) = load_raw_bytes_unoriented(&bytes, wb).unwrap();
        assert_eq!(orientation, 6);
        assert_eq!(unoriented.oriented(orientation).data, path.data, "{:?}", wb.mode);
        for mode in [bounded::Mode::LargeBayer, bounded::Mode::ForceBayer] {
            match bounded::load_raw_bytes_kept(&bytes, wb, 0, 1e9, mode) {
                Ok(kept) => assert_eq!(kept.image.oriented(kept.orientation).data, path.data, "{:?} {mode:?}", wb.mode),
                // The linear fixture isn't a Bayer mosaic: forcing the banded
                // developer refuses it rather than ignoring the WB.
                Err(e) => assert!(matches!(mode, bounded::Mode::ForceBayer), "{e:#}"),
            }
        }
    }
    let [as_shot, daylight, tungsten, custom] = wbs.map(|wb| load_raw_bytes(&bytes, wb).unwrap().data);
    assert_ne!(daylight, as_shot);
    assert_ne!(tungsten, daylight);
    assert_ne!(custom, daylight);
    let custom_daylight = RawWhiteBalance { mode: RawWhiteBalanceMode::Custom, temperature: 6504.0, tint: 1.0, cast: None };
    assert_eq!(load_raw_bytes(&bytes, custom_daylight).unwrap().data, daylight);
    assert_eq!(load_raw_bytes(&bytes, RawWhiteBalance::default()).unwrap().data, as_shot);
    let invalid = RawWhiteBalance { mode: RawWhiteBalanceMode::Custom, temperature: 1000.0, tint: 1.0, cast: None };
    for error in [
        load_raw_bytes(&bytes, invalid).unwrap_err(),
        load_raw_bytes_unoriented(&bytes, invalid).unwrap_err(),
        bounded::load_raw_bytes_kept(&bytes, invalid, 0, 1e9, bounded::Mode::LargeBayer).err().unwrap(),
    ] {
        assert!(format!("{error:#}").contains("temperature must be between 1667 and 25000 K"), "{error:#}");
    }
    // Inactive custom values are kept but not validated or applied.
    let inactive = RawWhiteBalance { mode: RawWhiteBalanceMode::Daylight, temperature: f64::NAN, tint: -1.0, cast: None };
    assert_eq!(load_raw_bytes(&bytes, inactive).unwrap().data, daylight);
}

/// Issue #31: iPhone 18 ProRAW stores values already scaled by AnalogBalance
/// (AsShotNeutral 1, 1, 1). A WB worked out from ColorMatrix must take that
/// scaling out, or it applies it twice (a strong magenta cast). The same
/// scene stored pre-balanced develops like the unbalanced one, in every mode,
/// with the iPhone's own (non-diagonal) D65 matrix.
#[test]
fn daylight_undoes_analog_balance() {
    let iphone_d65 = vec![0.9964, -0.4368, -0.0925, -0.3132, 1.1573, 0.1753, -0.0161, 0.1066, 0.4823];
    let balance = [2.0, 1.0, 0.5];
    let mut plain = raw_fixture();
    plain.camera.color_matrix.insert(Illuminant::D65, iphone_d65.clone());
    plain.color_matrix.insert(Illuminant::D65, iphone_d65);
    let mut balanced = plain.clone();
    balanced.data = rawler::rawimage::RawImageData::Integer([12000, 9000, 3500].repeat(12));
    balanced.wb_coeffs = [1.1, 1.0, 2.8, 1.0];
    let plain = write_dng(&plain, None);
    let balanced = write_dng(&balanced, Some(balance));
    let bytes = std::fs::read(&balanced.0).unwrap();
    for mode in RawWhiteBalanceMode::ALL {
        let wb = RawWhiteBalance { mode, temperature: 3200.0, tint: 0.85, cast: None };
        let expected = load_raw_with_wb(&plain.0, wb).unwrap().data;
        for actual in [load_raw_with_wb(&balanced.0, wb).unwrap().data, load_raw_bytes(&bytes, wb).unwrap().data] {
            assert_eq!(actual.len(), expected.len());
            for (a, e) in actual.iter().zip(&expected) {
                assert!((a - e).abs() <= 1e-5 * e.abs().max(1.0), "{mode:?}: {a} != {e}");
            }
        }
    }
}

#[test]
fn as_shot_keeps_coefficients_and_missing_metadata_fallback() {
    let mut raw = raw_fixture();
    for coeffs in [[2.2, 1.0, 1.4, 1.0], [f32::NAN; 4]] {
        raw.wb_coeffs = coeffs;
        white_balance::prepare(&mut raw, RawWhiteBalance::default()).unwrap();
        assert_eq!(raw.wb_coeffs.map(f32::to_bits), coeffs.map(f32::to_bits));
    }
    raw.color_matrix.clear();
    assert!(white_balance::prepare(&mut raw, RawWhiteBalance::default()).is_ok());
    assert!(
        white_balance::prepare(
            &mut raw,
            RawWhiteBalance {
                mode: RawWhiteBalanceMode::Daylight,
                ..Default::default()
            }
        )
        .is_err()
    );
}

#[test]
fn non_raw_ignores_wb_including_inapplicable_custom_values() {
    for ext in ["png", "tiff"] {
        let file = TempFile::new(ext);
        image::RgbImage::from_pixel(2, 3, image::Rgb([120, 90, 30]))
            .save(&file.0)
            .unwrap();
        let baseline = load_image(&file.0, Formats::Any).unwrap();
        let wb = RawWhiteBalance {
            mode: RawWhiteBalanceMode::Custom,
            temperature: f64::NAN,
            tint: -1.0,
            cast: None,
        };
        assert_eq!(
            baseline.data,
            load_image_with_wb(&file.0, Formats::TiffPngRaw, wb)
                .unwrap()
                .data
        );
    }
}

#[test]
fn monochrome_is_not_tinted() {
    let mut raw = raw_fixture();
    raw.photometric = RawPhotometricInterpretation::BlackIsZero;
    raw.color_matrix.clear();
    let wb = RawWhiteBalance {
        mode: RawWhiteBalanceMode::Custom,
        temperature: 2850.0,
        tint: 0.5,
        cast: None,
    };
    white_balance::prepare(&mut raw, wb).unwrap();
    assert!(white_balance::is_monochrome(&raw));
    raw.photometric = RawPhotometricInterpretation::LinearRaw;
    raw.cpp = 1; // Leica monochrome DNG layout
    assert!(white_balance::is_monochrome(&raw));
    white_balance::prepare(&mut raw, wb).unwrap();
    let mut image = rawler::imgop::develop::Intermediate::Monochrome(
        rawler::pixarray::PixF32::new_with(vec![0.2], 1, 1),
    );
    white_balance::finish(&mut image, wb, true).unwrap();
    assert_eq!(
        intermediate_to_image_buf(image).data,
        vec![from_f32(0.2); 3]
    );
}

/// Supply an OS path-list to exercise real decoder/camera matrices without
/// bundling large proprietary fixtures.
#[test]
#[ignore = "requires local camera RAW files in SPEKTRAFILM_TEST_RAWS"]
fn camera_raw_smoke() {
    let paths = std::env::var_os("SPEKTRAFILM_TEST_RAWS").expect("set SPEKTRAFILM_TEST_RAWS");
    for path in std::env::split_paths(&paths) {
        let baseline = load_raw(&path).unwrap();
        for mode in RawWhiteBalanceMode::ALL {
            let wb = RawWhiteBalance {
                mode,
                temperature: 3200.0,
                tint: 0.85,
                cast: None,
            };
            let image = load_raw_with_wb(&path, wb).unwrap();
            assert_eq!(
                (image.width, image.height),
                (baseline.width, baseline.height)
            );
            // Colours outside sRGB arrive as negative coordinates on purpose
            // (raw/apple.rs keeps the decode unclamped for the spectral model).
            // A wrong white balance raises their share (Tungsten on a daylight
            // Z 6 frame: 12 %); only a broken decode makes them the majority.
            assert!(image.data.iter().all(|v| v.is_finite()));
            let negative = image.data.iter().filter(|v| **v < 0.0).count();
            let negative_share = negative as f64 / image.data.len() as f64;
            assert!(
                negative_share < 0.25,
                "{}: {mode:?}: {:.1} % negative",
                path.display(),
                100.0 * negative_share
            );
            if mode == RawWhiteBalanceMode::AsShot {
                assert_eq!(image.data, baseline.data);
            }
            eprintln!(
                "{}: {mode:?}, {}x{}, {:.2} % negative, OK",
                path.display(),
                image.width,
                image.height,
                100.0 * negative_share
            );
        }
    }
}

#[test]
fn dual_illuminant_mired_interpolation_resolves_shot_cct_and_daylight_target() {
    use rawler::{
        RawImage,
        cfa::{CFA, PlaneColor},
        decoders::Camera,
        imgop::{
            chromatic_adaption::cct_to_xyz,
            xyz::{CIE_1931_TRISTIMULUS_A, CIE_1931_TRISTIMULUS_D65, Illuminant},
        },
        pixarray::PixU16,
        rawimage::{BlackLevel, CFAConfig, RawPhotometricInterpretation, WhiteLevel},
    };

    let mat_a: [f32; 9] = [
        0.75, 0.12, 0.04,
        0.18, 0.82, 0.06,
        0.03, 0.11, 0.92,
    ];
    let mat_d65: [f32; 9] = [
        0.4124, 0.3576, 0.1805,
        0.2126, 0.7152, 0.0722,
        0.0193, 0.1192, 0.9505,
    ];

    let mut cam = Camera::new();
    cam.color_matrix.insert(Illuminant::A, mat_a.to_vec());
    cam.color_matrix.insert(Illuminant::D65, mat_d65.to_vec());

    let wb_for = |m: &[f32; 9], wp: [f32; 3]| -> [f32; 4] {
        let r = m[0] * wp[0] + m[1] * wp[1] + m[2] * wp[2];
        let g = m[3] * wp[0] + m[4] * wp[1] + m[5] * wp[2];
        let b = m[6] * wp[0] + m[7] * wp[1] + m[8] * wp[2];
        [g / r, 1.0, g / b, 1.0]
    };

    let config = CFAConfig::new(&CFA::new("RGGB"), &PlaneColor::new("RGB"));
    let mut raw = RawImage::new(
        cam,
        PixU16::new_with(vec![0u16; 16], 4, 4),
        1,
        wb_for(&mat_a, CIE_1931_TRISTIMULUS_A),
        RawPhotometricInterpretation::Cfa(config),
        Some(BlackLevel::zero(1, 1, 1)),
        Some(WhiteLevel::new_bits(16, 1)),
        false,
    );

    // 1. Explicit 6504 K daylight target resolves directly to mat_d65.
    let d65_resolved = raw.resolve_d65_color_matrix(Some(6504.0)).unwrap();
    for (a, b) in d65_resolved.iter().zip(mat_d65.iter()) {
        assert!((a - b).abs() < 1e-5, "6504 K should match D65 matrix: {d65_resolved:?}");
    }

    // 2. Auto shot CCT under Tungsten A recovers A matrix adapted for D65.
    let a_resolved = raw.resolve_d65_color_matrix(None).unwrap();
    assert!((a_resolved[0] - mat_d65[0]).abs() > 0.15, "Tungsten CCT must not stay at D65");

    // 3. Auto shot CCT at 4200 K interpolates between A and D65 in mired space.
    let g_4200 = (1_000_000.0 / 4200.0 - 1_000_000.0 / 2856.0)
        / (1_000_000.0 / 6504.0 - 1_000_000.0 / 2856.0);
    let mut mat_4200 = [0.0f32; 9];
    for i in 0..9 {
        mat_4200[i] = mat_a[i] + g_4200 * (mat_d65[i] - mat_a[i]);
    }
    raw.wb_coeffs = wb_for(&mat_4200, cct_to_xyz(4200.0));
    let mid_resolved = raw.resolve_d65_color_matrix(None).unwrap();
    assert!(
        (mid_resolved[0] - a_resolved[0]).abs() > 0.05
            && (mid_resolved[0] - mat_d65[0]).abs() > 0.05,
        "4200 K should sit strictly between A and D65: a={}, mid={}, d65={}",
        a_resolved[0],
        mid_resolved[0],
        mat_d65[0]
    );

    // 4. Explicit Daylight WB mode updates wb_coeffs to D65 daylight balance.
    let d65_wb = wb_for(&mat_d65, CIE_1931_TRISTIMULUS_D65);
    crate::white_balance::prepare(
        &mut raw,
        RawWhiteBalance {
            mode: RawWhiteBalanceMode::Daylight,
            ..Default::default()
        },
    )
    .unwrap();
    for c in 0..3 {
        assert!((raw.wb_coeffs[c] - d65_wb[c]).abs() < 1e-2, "ch {c}: {:?} vs {:?}", raw.wb_coeffs, d65_wb);
    }
}

#[test]
fn calibrate_preserves_partially_clipped_warm_highlight_using_spatial_neighbors() {
    use rawler::{
        RawImage,
        decoders::Camera,
        imgop::{develop::Intermediate, xyz::Illuminant},
        pixarray::{Color2D, PixU16},
        rawimage::{BlackLevel, RawPhotometricInterpretation, WhiteLevel},
    };

    let srgb_to_cam = rawler::imgop::matrix::pseudo_inverse(rawler::imgop::xyz::SRGB_TO_XYZ_D65);
    let mut cam = Camera::new();
    cam.color_matrix.insert(
        Illuminant::D65,
        vec![
            srgb_to_cam[0][0], srgb_to_cam[0][1], srgb_to_cam[0][2],
            srgb_to_cam[1][0], srgb_to_cam[1][1], srgb_to_cam[1][2],
            srgb_to_cam[2][0], srgb_to_cam[2][1], srgb_to_cam[2][2],
        ],
    );
    let raw = RawImage::new(
        cam,
        PixU16::new_with(vec![0u16; 75], 15, 5),
        3,
        [1.0; 4],
        RawPhotometricInterpretation::LinearRaw,
        Some(BlackLevel::zero(1, 1, 3)),
        Some(WhiteLevel::new_bits(16, 3)),
        false,
    );

    // 5x5 frame: warm unclipped shoulder [0.80, 0.56, 0.32], center (2,2) clipped in R: [1.00, 0.77, 0.44],
    // corner (0,0) all-3-clipped [1.00, 1.00, 1.00].
    let mut pixels = vec![[0.80f32, 0.56, 0.32]; 25];
    pixels[2 * 5 + 2] = [1.00, 0.77, 0.44];
    pixels[0] = [1.00, 1.00, 1.00];
    let img = Intermediate::ThreeColor(Color2D::new_with(pixels, 5, 5));
    let out = match crate::calibrate_with_gains(&raw, img, None) {
        Intermediate::ThreeColor(out) => out,
        _ => unreachable!(),
    };

    let center = out.data[2 * 5 + 2];
    // Reconstructed R preserves 0.80 / 0.56 ratio (~1.10) instead of collapsing toward neutral grey!
    assert!(
        center[0] > 1.05 && center[0] > center[1] && center[1] > center[2],
        "Expected warm reconstructed highlight preserving R > 1.0 and R > G > B, got {center:?}"
    );

    // All-3-clipped corner has no unclipped channel and still neutralizes.
    let corner = out.data[0];
    assert!(
        (corner[0] - corner[1]).abs() < 1e-4 && (corner[1] - corner[2]).abs() < 1e-4,
        "All-3-clipped pixel must still neutralize cleanly, got {corner:?}"
    );
}

/// An X-Trans DNG, 72 × 72 pixels of a varying mosaic.
fn write_xtrans_fixture() -> TempFile {
    let mut camera = Camera::new();
    camera.clean_make = "Spektrafilm".into();
    camera.clean_model = "X-Trans test".into();
    camera.cfa = rawler::cfa::CFA::new("GGRGGBGGBGGRBRGRBGGGBGGRGGRGGBRBGBRG");
    camera.color_matrix.insert(Illuminant::D65, vec![0.5, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.75]);
    let (width, height) = (72, 72);
    let data = (0..width * height).map(|i| (2000 + (i * 7919) % 50000) as u16).collect();
    let raw = RawImage::new(
        camera.clone(),
        PixU16::new_with(data, width, height),
        1,
        [2.2, 1.0, 1.4, 1.0],
        RawPhotometricInterpretation::Cfa(rawler::rawimage::CFAConfig::new_from_camera(&camera)),
        Some(BlackLevel::zero(1, 1, 1)),
        Some(WhiteLevel::new_bits(16, 1)),
        false,
    );
    let file = TempFile::new("DNG");
    let mut writer = DngWriter::new(std::fs::File::create(&file.0).unwrap(), [1, 4, 0, 0]).unwrap();
    writer.load_base_tags(&raw).unwrap();
    let mut frame = writer.subframe_on_root(0);
    frame
        .raw_image(&raw, CropMode::None, DngCompression::Uncompressed, DngPhotometricConversion::Original, 1)
        .unwrap();
    frame.finalize().unwrap();
    writer.close().unwrap();
    file
}

/// X-Trans develops with Markesteijn unless the byte loader's caller asks
/// for bilinear (the web's reduced copy of a large sensor), which it asks
/// knowing the whole sensor's pixel count.
#[test]
fn xtrans_demosaic_is_markesteijn_unless_asked() {
    let file = write_xtrans_fixture();
    let bytes = std::fs::read(&file.0).unwrap();
    let (default, _) = load_raw_bytes_unoriented(&bytes, RawWhiteBalance::default()).unwrap();
    let mut asked = 0;
    let (markesteijn, _) = load_raw_bytes_unoriented_with(&bytes, RawWhiteBalance::default(), |pixels| {
        asked = pixels;
        XTransDemosaic::Markesteijn
    })
    .unwrap();
    assert_eq!(asked, 72 * 72);
    assert_eq!(markesteijn.data, default.data);
    assert_eq!(load_raw_bytes(&bytes, RawWhiteBalance::default()).unwrap().data, default.data);
    let (bilinear, _) = load_raw_bytes_unoriented_with(&bytes, RawWhiteBalance::default(), |_| XTransDemosaic::Bilinear).unwrap();
    assert_eq!((bilinear.width, bilinear.height), (default.width, default.height));
    assert_ne!(bilinear.data, default.data);

    // The same develop with rawler's own two demosaics, directly.
    let raw = rawler::decode(&rawler::rawsource::RawSource::new_from_slice(&bytes), &Default::default()).unwrap();
    let rgb = |xtrans| match (RawDevelop { xtrans, ..RawDevelop::default() }).develop_intermediate(&raw).unwrap() {
        rawler::imgop::develop::Intermediate::ThreeColor(rgb) => rgb.data,
        _ => panic!("not RGB"),
    };
    assert_ne!(rgb(XTransDemosaic::Markesteijn), rgb(XTransDemosaic::Bilinear));
    assert_eq!(rgb(XTransDemosaic::Markesteijn), rgb(XTransDemosaic::default()));
}
