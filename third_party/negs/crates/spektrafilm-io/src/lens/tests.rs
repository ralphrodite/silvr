use super::vendor::{fuji_radial, olympus_radial, panasonic_radial, sony_radial};
use super::*;

fn opcode_list(ops: &[(u32, Vec<u8>)]) -> Vec<u8> {
    let mut b = (ops.len() as u32).to_be_bytes().to_vec();
    for (id, body) in ops {
        for v in [*id, 0x0103_0000, 0, body.len() as u32] {
            b.extend(v.to_be_bytes());
        }
        b.extend(body);
    }
    b
}

fn doubles(v: &[f64]) -> Vec<u8> {
    v.iter().flat_map(|x| x.to_be_bytes()).collect()
}

fn warp_body(planes: &[[f64; 6]], centre: (f64, f64)) -> Vec<u8> {
    let mut b = (planes.len() as u32).to_be_bytes().to_vec();
    for p in planes {
        b.extend(doubles(p));
    }
    b.extend(doubles(&[centre.0, centre.1]));
    b
}

fn dng_profile(bytes: &[u8]) -> Profile {
    Profile { source: Source::Dng, model: Model::Dng(dng::parse(bytes).unwrap()) }
}

#[test]
fn spline_is_linear_between_knots_and_constant_outside() {
    let (x, y) = ([0.0, 0.5, 1.0], [1.0, 2.0, 4.0]);
    assert_eq!(spline(&x, &y, -1.0), 1.0);
    assert_eq!(spline(&x, &y, 0.25), 1.5);
    assert_eq!(spline(&x, &y, 0.75), 3.0);
    assert_eq!(spline(&x, &y, 2.0), 4.0);
}

#[test]
fn dng_opcodes_parse_and_skip_unknown_ones() {
    let warp = [1.0, -0.05, 0.01, 0.0, 0.001, -0.002];
    let bytes = opcode_list(&[
        (4, vec![0; 8]),
        (1, warp_body(&[warp], (0.5, 0.5))),
        (3, doubles(&[-0.2, 0.05, 0.0, 0.0, 0.0, 0.4, 0.6])),
    ]);
    let ops = dng::parse(&bytes).unwrap();
    assert_eq!(ops.warp.as_ref().unwrap().planes, vec![warp]);
    assert_eq!(ops.vignette.as_ref().unwrap().centre, (0.4, 0.6));
    // Identity warps and empty vignettes are not corrections.
    let identity = opcode_list(&[(1, warp_body(&[[1.0, 0.0, 0.0, 0.0, 0.0, 0.0]], (0.5, 0.5)))]);
    assert!(dng::parse(&identity).is_none());
    // Truncated data is rejected, not read past.
    assert!(dng::parse(&bytes[..bytes.len() - 3]).is_none());
}

#[test]
fn dng_warp_maps_points_as_the_specification_says() {
    // 200 x 100 area, centre in the middle: m is the half diagonal.
    let k = [0.98, -0.05, 0.0, 0.0, 0.002, -0.001];
    let p = dng_profile(&opcode_list(&[(1, warp_body(&[k], (0.5, 0.5)))]));
    let lens = Prepared::new(&p, 200.0, 100.0, None);
    let m = 100f64.hypot(50.0);
    let (x, y) = (180.0, 20.0);
    let (dx, dy) = ((x - 100.0) / m, (y - 50.0) / m);
    let r2 = dx * dx + dy * dy;
    let f = k[0] + k[1] * r2;
    let want_x = 100.0 + m * (f * dx + k[4] * 2.0 * dx * dy + k[5] * (r2 + 2.0 * dx * dx));
    let want_y = 50.0 + m * (f * dy + k[5] * 2.0 * dx * dy + k[4] * (r2 + 2.0 * dy * dy));
    let (sx, sy) = lens.source(1, x, y);
    assert!((sx - want_x).abs() < 1e-9 && (sy - want_y).abs() < 1e-9);
    // One plane applies to all three.
    assert_eq!(lens.source(0, x, y), lens.source(2, x, y));
}

#[test]
fn dng_area_offsets_the_optical_centre() {
    // The developed image starts 10 px into a 220 x 120 active area.
    let k = [0.95, 0.0, 0.0, 0.0, 0.0, 0.0];
    let p = dng_profile(&opcode_list(&[(1, warp_body(&[k], (0.5, 0.5)))]));
    let lens = Prepared::new(&p, 200.0, 100.0, Some([-10.0, -10.0, 220.0, 120.0]));
    // The area centre (100, 50) in image pixels stays fixed.
    assert_eq!(lens.source(1, 100.0, 50.0), (100.0, 50.0));
}

#[test]
fn dng_vignette_gain_at_the_corner_is_the_polynomial() {
    let k = [0.3, 0.1, 0.0, 0.0, 0.0];
    let mut body = doubles(&k);
    body.extend(doubles(&[0.5, 0.5]));
    let p = dng_profile(&opcode_list(&[(3, body)]));
    let lens = Prepared::new(&p, 200.0, 100.0, None);
    assert!((lens.gain(0.0, 0.0) - 1.4).abs() < 1e-12);
    assert_eq!(lens.gain(100.0, 50.0), 1.0);
    assert!(!p.warps());
}

fn constant(w: u32, h: u32, rgb: [f32; 3]) -> ImageBuf {
    let data = (0..w * h).flat_map(|_| rgb.map(from_f32)).collect();
    ImageBuf::from_data(w, h, data)
}

#[test]
fn warps_keep_a_flat_field_flat_and_fill_the_frame() {
    // Barrel correction with lateral CA: every output pixel samples real
    // data, so a constant image stays constant (no black corners, weights
    // sum to one).
    let planes = [
        [1.0, 0.08, 0.0, 0.0, 0.0, 0.0],
        [1.0, 0.07, 0.0, 0.0, 0.0, 0.0],
        [1.0, 0.06, 0.0, 0.0, 0.0, 0.0],
    ];
    let p = dng_profile(&opcode_list(&[(1, warp_body(&planes, (0.5, 0.5)))]));
    let mut img = constant(64, 48, [0.2, 1.5, -0.1]);
    apply(&mut img, &p, None);
    for px in img.data.chunks_exact(3) {
        for (v, want) in px.iter().zip([0.2, 1.5, -0.1]) {
            assert!((to_f32(*v) - want).abs() < 1e-5, "{v} vs {want}");
        }
    }
    let lens = Prepared::new(&p, 64.0, 48.0, None);
    assert!(fill_zoom(&lens, 64.0, 48.0, 1.0) > 1.0);
}

#[test]
fn vignette_only_profiles_do_not_resample() {
    let mut body = doubles(&[1.0, 0.0, 0.0, 0.0, 0.0]);
    body.extend(doubles(&[0.5, 0.5]));
    let p = dng_profile(&opcode_list(&[(3, body)]));
    // A single bright pixel stays where it is.
    let mut img = constant(9, 9, [0.0; 3]);
    img.set(2, 3, [from_f32(1.0); 3]);
    apply(&mut img, &p, None);
    let lit: Vec<_> = (0..81).filter(|i| to_f32(img.data[i * 3]) != 0.0).collect();
    assert_eq!(lit, vec![3 * 9 + 2]);
    assert!(to_f32(img.data[(3 * 9 + 2) * 3]) > 1.0);
}

/// Values from a Sony ARW (`DSC09488.ARW`).
#[test]
fn sony_coefficients_follow_darktable() {
    let dist = [16., -2., 0., 2., 4., 6., 9., 12., 13., 14., 13., 10., 2., -10., -28., -52., -84.];
    let ca = [
        32., -640., -512., -384., -256., -256., -256., -256., -128., -128., -128., -128., -128., -128., 0., 0., 0.,
        -1024., -768., -640., -512., -512., -512., -640., -512., -512., -512., -512., -512., -512., -512., -512., -384.,
    ];
    let vig = [16., 0., 96., 448., 1024., 1744., 2560., 3472., 4432., 5424., 6432., 7440., 8432., 9424., 10400., 11344., 12256.];
    let r = sony_radial(&dist, &ca, &vig).unwrap();
    assert_eq!(r.knots_dist[0], 0.5 / 15.0);
    assert_eq!(r.cor[1][15], 1.0 - 84.0 / 16384.0);
    assert_eq!(r.cor[0][0], (1.0 - 2.0 / 16384.0) * (1.0 - 640.0 / 2097152.0));
    // No vignetting correction at the centre; about +0.9 EV in the corner.
    assert_eq!(r.vig[0], 1.0);
    let corner_ev = -r.vig[15].log2();
    assert!((0.85..0.95).contains(&corner_ev), "{corner_ev}");
    // Mismatched counts are not Sony data.
    assert!(sony_radial(&dist, &ca[..20], &vig).is_none());
}

/// Values from a Fujifilm X100V RAF: vignetting and CA, no distortion.
#[test]
fn fujifilm_coefficients_follow_darktable() {
    let knots = [502., 710., 870., 1004., 1123., 1230., 1328., 1420., 1506.].map(|k| k / 1420.0);
    let mut dist = vec![416.5];
    dist.extend(knots);
    dist.extend([0.0; 9]);
    let mut vig = vec![416.5];
    vig.extend(knots);
    vig.extend([95.7, 93.7, 91.9, 90.0, 87.9, 85.3, 82.0, 79.5, 69.6]);
    let mut ca = vec![416.5];
    ca.extend(knots);
    ca.extend([48., 42., 38., 32., 26., 22., 18., 12., 12.].map(|v| v / 65536.0));
    ca.extend([-28., -24., -14., -6., 2., 10., 16., 24., 24.].map(|v| v / 65536.0));
    ca.push(416.5);
    let r = fuji_radial(&dist, &ca, &vig).unwrap();
    // A knot without correction is added at the centre.
    assert_eq!((r.knots_vig[0], r.vig[0]), (0.0, 1.0));
    assert!((r.vig[1] - 0.957).abs() < 1e-12);
    // No distortion: green is unmoved, red and blue scale by their CA.
    assert!(r.cor[1].iter().all(|&m| m == 1.0));
    assert!(r.cor[0][15] > 1.0 && r.cor[2][15] > 1.0);
    assert!(fuji_radial(&dist[..18], &ca, &vig).is_none());
}

/// `DistortionInfo` from a Panasonic RW2 (`6269228880.rw2`).
#[test]
fn panasonic_distortion_follows_darktable() {
    let v: [i16; 16] = [-10583, -3487, 1, 642, 252, -12, 335, -1535, 2150, 616, 344, 428, 3605, 1116, 31400, -4762];
    let bytes: Vec<u8> = v.iter().flat_map(|x| x.to_le_bytes()).collect();
    let r = panasonic_radial(&bytes).unwrap();
    assert_eq!(r.cor[1][0], 1.0);
    // a, b, c > 0: barrel; the source radius shrinks toward the corner.
    let corner = r.cor[1][15];
    let (scale, a, b, c) = (1.0 / (1.0 - 12.0 / 32768.0), 2150.0 / 32768.0, 252.0 / 32768.0, 428.0 / 32768.0);
    let rd = corner;
    let ru = rd + scale * (a * rd.powi(3) + b * rd.powi(5) + c * rd.powi(7));
    assert!((ru - 1.0).abs() < 1e-6, "{ru}");
    assert!(corner < 0.95);
    // Correction off (low nibble of entry 7 not 1).
    let mut off = bytes.clone();
    off[14] = 0;
    assert!(panasonic_radial(&off).is_none());
}

/// An OM/Olympus E-M1 Mark III ORF: no distortion ('0 0 0 1'), lateral CA.
#[test]
fn olympus_coefficients_follow_darktable() {
    let dist = [0.0, 0.0, 0.0, 1.0];
    let ca = [-0.000128627, 0.00019455, -0.0000100136, 0.00019634, -0.000285864, 0.0000486374];
    let r = olympus_radial(Some(&dist), Some(&ca)).unwrap();
    assert!(r.cor[1].iter().all(|&g| g == 1.0));
    let (red, blue) = (r.cor[0][15], r.cor[2][15]);
    assert!((red - (1.0 - 0.000128627 + 0.00019455 - 0.0000100136)).abs() < 1e-9);
    assert!((blue - (1.0 + 0.00019634 - 0.000285864 + 0.0000486374)).abs() < 1e-9);
    assert!(olympus_radial(Some(&dist), None).is_none());
    // Distortion scales the radius by drs (1 + dk2 (r drs)² ...).
    let barrel = olympus_radial(Some(&[-0.05, 0.0, 0.0, 0.98]), None).unwrap();
    assert!((barrel.cor[1][15] - 0.98 * (1.0 - 0.05 * 0.98f64.powi(2))).abs() < 1e-12);
}

#[test]
#[ignore = "requires local camera RAWs: set SPEKTRAFILM_LENS_TEST_FILES (colon-separated)"]
fn real_files_have_profiles() {
    let files = std::env::var("SPEKTRAFILM_LENS_TEST_FILES").unwrap();
    for path in files.split(':') {
        let p = read_profile(Path::new(path));
        eprintln!("{path}: {:?}", p.as_ref().map(|p| (p.source, p.warps(), p.vignettes())));
        assert!(p.is_some(), "{path}");
    }
}

#[test]
#[ignore = "benchmark: cargo test --release -- --ignored bench_resample --nocapture"]
fn bench_resample() {
    let planes = [
        [0.99, -0.05, 0.01, 0.0, 0.0, 0.0],
        [0.99, -0.051, 0.01, 0.0, 0.0, 0.0],
        [0.99, -0.052, 0.01, 0.0, 0.0, 0.0],
    ];
    for (name, planes) in [("ca", planes.to_vec()), ("shared", vec![planes[1]])] {
        let p = dng_profile(&opcode_list(&[(1, warp_body(&planes, (0.5, 0.5)))]));
        let mut img = constant(6000, 4000, [0.2, 0.3, 0.4]);
        for _ in 0..3 {
            let t = std::time::Instant::now();
            apply(&mut img, &p, None);
            eprintln!("{name} 24 MP: {:?} ({} threads)", t.elapsed(), rayon::current_num_threads());
        }
    }
}

fn gain_map_body_planes(
    top: u32,
    left: u32,
    bottom: u32,
    right: u32,
    plane: u32,
    planes: u32,
    row_pitch: u32,
    col_pitch: u32,
    pts_v: u32,
    pts_h: u32,
    map_planes: u32,
    gains: &[f32],
) -> Vec<u8> {
    let mut b = Vec::new();
    for v in [top, left, bottom, right, plane, planes, row_pitch, col_pitch, pts_v, pts_h] {
        b.extend(v.to_be_bytes());
    }
    let sp_v = if pts_v > 1 { 1.0 / (pts_v - 1) as f64 } else { 0.0 };
    let sp_h = if pts_h > 1 { 1.0 / (pts_h - 1) as f64 } else { 0.0 };
    b.extend(doubles(&[sp_v, sp_h, 0.0, 0.0]));
    b.extend(map_planes.to_be_bytes());
    for g in gains {
        b.extend(g.to_be_bytes());
    }
    b
}

fn gain_map_body(
    top: u32,
    left: u32,
    bottom: u32,
    right: u32,
    pts_v: u32,
    pts_h: u32,
    gains: &[f32],
) -> Vec<u8> {
    gain_map_body_planes(top, left, bottom, right, 0, 1, 2, 2, pts_v, pts_h, 1, gains)
}

#[test]
fn dng_gain_maps_parse_skip_identity_and_reject_truncated() {
    let identity = gain_map_body(0, 0, 8, 8, 2, 2, &[1.0, 1.0, 1.0, 1.0]);
    let scaled = gain_map_body(1, 1, 8, 8, 2, 2, &[2.0, 2.0, 2.0, 2.0]);
    let bytes = opcode_list(&[(9, identity.clone()), (9, scaled)]);
    let maps = parse_gain_maps(&bytes).unwrap();
    assert_eq!(maps.0.len(), 1);
    assert_eq!((maps.0[0].top, maps.0[0].left), (1, 1));
    assert!(parse_gain_maps(&opcode_list(&[(9, identity)])).is_none());
    assert!(parse_gain_maps(&bytes[..bytes.len() - 4]).is_none());
}

#[test]
fn dng_gain_maps_scale_four_bayer_planes_and_preserve_unclipped_corner_saturation() {
    use rawler::{
        RawImage,
        decoders::Camera,
        imgop::{develop::Intermediate, xyz::Illuminant},
        pixarray::{Color2D, PixU16},
        rawimage::{BlackLevel, RawImageData, RawPhotometricInterpretation, WhiteLevel},
    };

    // 4x4 active image with 4 interleaved Bayer GainMaps (row_pitch=2, col_pitch=2):
    // top-left gain = 4.0 on R (1,1) and 2.0 on others, decaying to 1.0 at bottom-right.
    let r_gains = [4.0f32, 1.0, 1.0, 1.0];
    let other_gains = [2.0f32, 1.0, 1.0, 1.0];
    let bytes = opcode_list(&[
        (9, gain_map_body(1, 1, 4, 4, 2, 2, &r_gains)),
        (9, gain_map_body(0, 1, 4, 4, 2, 2, &other_gains)),
        (9, gain_map_body(1, 0, 4, 4, 2, 2, &other_gains)),
        (9, gain_map_body(0, 0, 4, 4, 2, 2, &other_gains)),
    ]);
    let maps = parse_gain_maps(&bytes).unwrap();

    let mut cam = Camera::new();
    // Identity RGB->XYZ->cam via XYZ_TO_SRGB inverse: use D65 sRGB matrix in reverse? Simply pass D65 matrix
    // so cam2rgb = identity when normalized: use rawler's SRGB_TO_XYZ_D65 inverse? We can use any invertible matrix,
    // and check desaturation by checking whether R == G == B (neutralized) vs colored!
    cam.color_matrix.insert(Illuminant::D65, vec![
        0.4124, 0.3576, 0.1805,
        0.2126, 0.7152, 0.0722,
        0.0193, 0.1192, 0.9505,
    ]);
    let mut raw = RawImage::new(
        cam,
        PixU16::new_with(vec![0u16; 16], 4, 4),
        1,
        [1.0; 4],
        RawPhotometricInterpretation::LinearRaw,
        Some(BlackLevel::zero(1, 1, 1)),
        Some(WhiteLevel::new_bits(16, 1)),
        false,
    );
    raw.data = RawImageData::Float(vec![0.25f32; 16]);
    maps.apply_raw(&mut raw);
    let RawImageData::Float(ref scaled) = raw.data else { unreachable!() };
    // Pixel (1,1) is R at v_rel=0.25, h_rel=0.25 -> bilinear weight (0.75)*(0.75) on 4.0 + (1 - 0.5625)*1.0 = 2.6875
    assert!((scaled[1 * 4 + 1] - 0.25 * 2.6875).abs() < 1e-5);
    // Pixel (0,0) is B at v_rel=0.0, h_rel=0.0 -> gain 2.0 exactly
    assert!((scaled[0] - 0.50).abs() < 1e-6);

    // Check desaturation guard in calibrate_with_gains:
    // At corner (0,0), min_gain >= 2.0 (at (0,0) quad min is ~1.5-2.0):
    // Compute exact min_gain_at(0, 0, 4, 4) and construct an unclipped corner pixel with camera value 0.5 * min_gain
    // (above RAW_DESATURATE_FROM=0.85 post-GainMap, but 0.5 pre-GainMap) vs clipped 1.0 * min_gain.
    let mg = maps.min_gain_at(0, 0, 4, 4);
    assert!(mg > 1.5, "expected corner min_gain > 1.5, got {mg}");
    let unclipped_boosted = [0.6 * mg, 0.1, 0.1];
    let clipped_boosted = [1.0 * mg, 0.1, 0.1];
    let img = Intermediate::ThreeColor(Color2D::new_with(
        vec![unclipped_boosted, [0.1, 0.1, 0.1], [0.1, 0.1, 0.1], [0.1, 0.1, 0.1]],
        2,
        2,
    ));
    let out_unclipped = match crate::calibrate_with_gains(&raw, img, Some(&maps)) {
        Intermediate::ThreeColor(c) => c.data[0],
        _ => unreachable!(),
    };
    // Pre-gain peak is 0.6 < 0.85, so no neutral blending should happen: R must remain dominant over G/B.
    assert!(out_unclipped[0] > out_unclipped[1] + 0.5, "unclipped corner desaturated: {out_unclipped:?}");

    let img_clipped = Intermediate::ThreeColor(Color2D::new_with(
        vec![clipped_boosted, [0.1, 0.1, 0.1], [0.1, 0.1, 0.1], [0.1, 0.1, 0.1]],
        2,
        2,
    ));
    let out_clipped = match crate::calibrate_with_gains(&raw, img_clipped, Some(&maps)) {
        Intermediate::ThreeColor(c) => c.data[0],
        _ => unreachable!(),
    };
    // Pre-gain peak is 1.0 -> t = 1.0 -> fully neutralised (R == G == B).
    assert!((out_clipped[0] - out_clipped[1]).abs() < 1e-4 && (out_clipped[1] - out_clipped[2]).abs() < 1e-4, "clipped corner not desaturated: {out_clipped:?}");
}

#[test]
#[ignore = "requires local Silvr DNG: set SILVR_TEST_DNG"]
fn real_silvr_dng_applies_gain_maps() {
    let path = std::env::var("SILVR_TEST_DNG").unwrap();
    let p = Path::new(&path);
    let off = crate::load_image_colour(
        p,
        crate::Formats::TiffPngRaw,
        crate::RawWhiteBalance::default(),
        crate::LensCorrection { enabled: false, keep_vignette: 0 },
        &crate::InputInterpretation::default(),
    )
    .unwrap();
    let on = crate::load_image_colour(
        p,
        crate::Formats::TiffPngRaw,
        crate::RawWhiteBalance::default(),
        crate::LensCorrection { enabled: true, keep_vignette: 0 },
        &crate::InputInterpretation::default(),
    )
    .unwrap();
    assert!(off.lens_correction_supported);
    assert!(on.lens_correction_supported);
    let mean_rgb = |img: &ImageBuf, y0: u32, y1: u32, x0: u32, x1: u32| -> [f64; 3] {
        let mut s = [0.0f64; 3];
        let mut n = 0usize;
        for y in y0..y1 {
            for x in x0..x1 {
                let px = img.get(x, y);
                for c in 0..3 {
                    s[c] += to_f32(px[c]) as f64;
                }
                n += 1;
            }
        }
        [s[0] / n as f64, s[1] / n as f64, s[2] / n as f64]
    };
    let (w, h) = (on.image.width, on.image.height);
    let c_off = mean_rgb(&off.image, h / 2 - 32, h / 2 + 32, w / 2 - 32, w / 2 + 32);
    let c_on = mean_rgb(&on.image, h / 2 - 32, h / 2 + 32, w / 2 - 32, w / 2 + 32);
    let tl_off = mean_rgb(&off.image, 0, 64, 0, 64);
    let tl_on = mean_rgb(&on.image, 0, 64, 0, 64);
    let br_off = mean_rgb(&off.image, h - 64, h, w - 64, w);
    let br_on = mean_rgb(&on.image, h - 64, h, w - 64, w);
    eprintln!("center off={c_off:?} on={c_on:?}");
    eprintln!("tl off={tl_off:?} on={tl_on:?} ratio={:?}", [tl_on[0]/tl_off[0], tl_on[1]/tl_off[1], tl_on[2]/tl_off[2]]);
    eprintln!("br off={br_off:?} on={br_on:?} ratio={:?}", [br_on[0]/br_off[0], br_on[1]/br_off[1], br_on[2]/br_off[2]]);
    assert!((c_on[1] / c_off[1] - 1.0).abs() < 0.02);
    assert!(tl_on[1] / tl_off[1] > 2.5);
    assert!(br_on[1] / br_off[1] > 2.5);
}

#[test]
fn channel_gain_sampler_matches_scalar_reference_for_bayer_and_multiplane() {
    let r_gains: Vec<f32> = (0..7 * 5).map(|i| 1.05 + 0.04 * (i as f32) + ((i * 3) % 5) as f32 * 0.03).collect();
    let gr_gains: Vec<f32> = (0..7 * 5).map(|i| 1.25 - 0.015 * (i as f32)).collect();
    let gb_gains: Vec<f32> = (0..7 * 5).map(|i| 0.45 + 0.025 * ((i * 7) % 11) as f32).collect();
    let b_gains: Vec<f32> = (0..7 * 5).map(|i| 1.40 - 0.02 * (i as f32)).collect();

    for &(w, h) in &[(38usize, 30usize), (37usize, 29usize), (1usize, 1usize), (3usize, 2usize)] {
        let bytes = opcode_list(&[
            (9, gain_map_body(0, 0, h as u32, w as u32, 5, 7, &b_gains)),
            (9, gain_map_body(0, 1, h as u32, w as u32, 5, 7, &gb_gains)),
            (9, gain_map_body(1, 0, h as u32, w as u32, 5, 7, &gr_gains)),
            (9, gain_map_body(1, 1, h as u32, w as u32, 5, 7, &r_gains)),
        ]);
        let maps = parse_gain_maps(&bytes).unwrap();
        let layout = ChannelGainLayout::Bayer2x2([2, 1, 1, 0]);
        let sampler = ChannelGainSampler::new(&maps, w, h, layout);
        let rw = sampler.row_width();
        let row_count = (h + 1) / 2;
        let mut out_row = vec![[0.0f32; 3]; rw];
        let (mut even_buf, mut odd_buf, mut row_gains, mut row_diffs) =
            (Vec::new(), Vec::new(), Vec::new(), Vec::new());

        for r_idx in 0..row_count {
            sampler.fill_row(r_idx, &mut out_row, &mut even_buf, &mut odd_buf, &mut row_gains, &mut row_diffs);
            for c_idx in 0..rw {
                let expected = maps.channel_gains_at(r_idx * 2, c_idx * 2, w, h, layout);
                let actual = out_row[c_idx];
                for ch in 0..3 {
                    assert!(
                        (actual[ch] - expected[ch]).abs() < 1e-5,
                        "bayer size=({w},{h}) q=({c_idx},{r_idx}) ch={ch}: actual={actual:?} expected={expected:?}"
                    );
                }
            }
        }
    }

    // Multi-plane 3-channel LinearRaw: verify interleaved map_planes=3 and 3 separate single-plane maps.
    let (w, h) = (17usize, 11usize);
    let interleaved: Vec<f32> = (0..4 * 3)
        .flat_map(|i| [2.4 - 0.08 * (i as f32), 0.7 + 0.04 * (i as f32), 1.3 + 0.03 * (i as f32)])
        .collect();
    let multi_bytes = opcode_list(&[
        (9, gain_map_body_planes(0, 0, h as u32, w as u32, 0, 3, 1, 1, 3, 4, 3, &interleaved)),
    ]);
    let sep_bytes = opcode_list(&[
        (9, gain_map_body_planes(0, 0, h as u32, w as u32, 0, 1, 1, 1, 2, 2, 1, &[2.5, 1.0, 1.0, 1.0])),
        (9, gain_map_body_planes(0, 0, h as u32, w as u32, 1, 1, 1, 1, 2, 2, 1, &[0.6, 1.0, 1.0, 1.0])),
        (9, gain_map_body_planes(0, 0, h as u32, w as u32, 2, 1, 1, 1, 2, 2, 1, &[1.8, 1.0, 1.0, 1.0])),
    ]);
    for bytes in [multi_bytes, sep_bytes] {
        let maps = parse_gain_maps(&bytes).unwrap();
        let layout = ChannelGainLayout::MultiPlane(3);
        let sampler = ChannelGainSampler::new(&maps, w, h, layout);
        let mut out_row = vec![[0.0f32; 3]; sampler.row_width()];
        let (mut even_buf, mut odd_buf, mut row_gains, mut row_diffs) =
            (Vec::new(), Vec::new(), Vec::new(), Vec::new());
        for y in 0..h {
            sampler.fill_row(y, &mut out_row, &mut even_buf, &mut odd_buf, &mut row_gains, &mut row_diffs);
            for x in 0..w {
                let expected = maps.channel_gains_at(y, x, w, h, layout);
                for ch in 0..3 {
                    assert!(
                        (out_row[x][ch] - expected[ch]).abs() < 1e-5,
                        "multiplane ({x},{y}) ch={ch}: actual={:?} expected={expected:?}",
                        out_row[x]
                    );
                }
            }
        }
    }
}

#[test]
fn dng_bayer_gain_maps_preserve_unclipped_color_under_cra_shading() {
    use rawler::{
        RawImage,
        cfa::{CFA, PlaneColor},
        decoders::Camera,
        imgop::{develop::Intermediate, xyz::Illuminant},
        pixarray::{Color2D, PixU16},
        rawimage::{BlackLevel, CFAConfig, RawPhotometricInterpretation, WhiteLevel},
    };

    let bytes = opcode_list(&[
        (9, gain_map_body(0, 0, 6, 6, 2, 2, &[1.8; 4])), // B at (0,0)
        (9, gain_map_body(0, 1, 6, 6, 2, 2, &[2.2; 4])), // G at (0,1)
        (9, gain_map_body(1, 0, 6, 6, 2, 2, &[2.2; 4])), // G at (1,0)
        (9, gain_map_body(1, 1, 6, 6, 2, 2, &[2.8; 4])), // R at (1,1)
    ]);
    let maps = parse_gain_maps(&bytes).unwrap();

    let srgb_to_cam = rawler::imgop::matrix::pseudo_inverse(rawler::imgop::xyz::SRGB_TO_XYZ_D65);
    let mut cam = Camera::new();
    cam.color_matrix.insert(Illuminant::D65, vec![
        srgb_to_cam[0][0], srgb_to_cam[0][1], srgb_to_cam[0][2],
        srgb_to_cam[1][0], srgb_to_cam[1][1], srgb_to_cam[1][2],
        srgb_to_cam[2][0], srgb_to_cam[2][1], srgb_to_cam[2][2],
    ]);
    let config = CFAConfig::new(&CFA::new("BGGR"), &PlaneColor::new("RGB"));
    let raw = RawImage::new(
        cam,
        PixU16::new_with(vec![0u16; 36], 6, 6),
        1,
        [1.0; 4],
        RawPhotometricInterpretation::Cfa(config),
        Some(BlackLevel::zero(1, 1, 1)),
        Some(WhiteLevel::new_bits(16, 1)),
        false,
    );

    // Pre-gain [0.70, 0.75, 0.75] is unclipped on all 3 channels; after CRA GainMaps (2.8, 2.2, 1.8)
    // R reaches 1.96 (> 1.8 = old scalar min_gain), which previously collapsed the sky/surface to grey.
    let unclipped_corner = [2.8 * 0.70, 2.2 * 0.75, 1.8 * 0.75];
    let clipped_corner = [2.8 * 1.00, 2.2 * 1.00, 1.8 * 1.00];
    let mut pixels = vec![[1.12, 1.10, 0.90]; 36]; // pre-gain [0.40, 0.50, 0.50]
    pixels[0] = unclipped_corner;
    pixels[5] = clipped_corner;
    let out = match crate::calibrate_with_gains(&raw, Intermediate::ThreeColor(Color2D::new_with(pixels, 6, 6)), Some(&maps)) {
        Intermediate::ThreeColor(c) => c,
        _ => unreachable!(),
    };
    let u = out.data[0];
    assert!(u[0] > u[2] + 0.55, "unclipped Bayer CRA corner desaturated: {u:?}");
    let c = out.data[5];
    assert!((c[0] - c[1]).abs() < 1e-4 && (c[1] - c[2]).abs() < 1e-4, "clipped corner not neutralized: {c:?}");
}

#[test]
fn dng_linear_raw_gain_maps_separate_three_planes() {
    use rawler::{
        RawImage,
        decoders::Camera,
        imgop::{develop::Intermediate, xyz::Illuminant},
        pixarray::{Color2D, PixU16},
        rawimage::{BlackLevel, RawImageData, RawPhotometricInterpretation, WhiteLevel},
    };

    let separate = opcode_list(&[
        (9, gain_map_body_planes(0, 0, 4, 4, 0, 1, 1, 1, 2, 2, 1, &[2.5; 4])),
        (9, gain_map_body_planes(0, 0, 4, 4, 1, 1, 1, 1, 2, 2, 1, &[1.8; 4])),
        (9, gain_map_body_planes(0, 0, 4, 4, 2, 1, 1, 1, 2, 2, 1, &[1.2; 4])),
    ]);
    let combined = opcode_list(&[
        (9, gain_map_body_planes(0, 0, 4, 4, 0, 3, 1, 1, 2, 2, 3, &[2.5, 1.8, 1.2, 2.5, 1.8, 1.2, 2.5, 1.8, 1.2, 2.5, 1.8, 1.2])),
    ]);

    let srgb_to_cam = rawler::imgop::matrix::pseudo_inverse(rawler::imgop::xyz::SRGB_TO_XYZ_D65);
    let mut cam = Camera::new();
    cam.color_matrix.insert(Illuminant::D65, vec![
        srgb_to_cam[0][0], srgb_to_cam[0][1], srgb_to_cam[0][2],
        srgb_to_cam[1][0], srgb_to_cam[1][1], srgb_to_cam[1][2],
        srgb_to_cam[2][0], srgb_to_cam[2][1], srgb_to_cam[2][2],
    ]);
    for bytes in [separate, combined] {
        let maps = parse_gain_maps(&bytes).unwrap();
        let mut raw = RawImage::new(
            cam.clone(),
            PixU16::new_with(vec![0u16; 48], 12, 4),
            3,
            [1.0; 4],
            RawPhotometricInterpretation::LinearRaw,
            Some(BlackLevel::zero(1, 1, 3)),
            Some(WhiteLevel::new_bits(16, 3)),
            false,
        );
        raw.data = RawImageData::Float([0.2f32; 48].to_vec());
        maps.apply_raw(&mut raw);
        let RawImageData::Float(ref scaled) = raw.data else { unreachable!() };
        assert!((scaled[0] - 0.50).abs() < 1e-5 && (scaled[1] - 0.36).abs() < 1e-5 && (scaled[2] - 0.24).abs() < 1e-5);

        // Pre-gain [0.70, 0.75, 0.75] -> post-gain [1.75, 1.35, 0.90] stays unclipped and colored.
        // Pre-gain [1.00, 1.00, 1.00] -> post-gain [2.50, 1.80, 1.20] neutralizes completely.
        let mut pixels = vec![[1.25, 0.90, 0.60]; 16];
        pixels[0] = [2.5 * 0.70, 1.8 * 0.75, 1.2 * 0.75];
        pixels[3] = [2.5, 1.8, 1.2];
        let out = match crate::calibrate_with_gains(&raw, Intermediate::ThreeColor(Color2D::new_with(pixels, 4, 4)), Some(&maps)) {
            Intermediate::ThreeColor(c) => c,
            _ => unreachable!(),
        };
        assert!(out.data[0][0] > out.data[0][2] + 0.75, "LinearRaw unclipped pixel lost chroma: {:?}", out.data[0]);
        assert!(
            (out.data[3][0] - out.data[3][1]).abs() < 1e-4 && (out.data[3][1] - out.data[3][2]).abs() < 1e-4,
            "LinearRaw clipped pixel did not neutralize: {:?}",
            out.data[3]
        );
    }
}

#[test]
fn dng_gain_maps_below_one_attenuate_and_reject_non_finite() {
    use rawler::{
        RawImage,
        decoders::Camera,
        imgop::{develop::Intermediate, xyz::Illuminant},
        pixarray::{Color2D, PixU16},
        rawimage::{BlackLevel, RawPhotometricInterpretation, WhiteLevel},
    };

    assert!(parse_gain_maps(&opcode_list(&[(9, gain_map_body_planes(0, 0, 4, 4, 0, 1, 1, 1, 2, 2, 1, &[f32::NAN; 4]))])).is_none());
    assert!(parse_gain_maps(&opcode_list(&[(9, gain_map_body_planes(0, 0, 4, 4, 0, 1, 1, 1, 2, 2, 1, &[f32::INFINITY; 4]))])).is_none());

    let bytes = opcode_list(&[
        (9, gain_map_body_planes(0, 0, 4, 4, 0, 3, 1, 1, 2, 2, 3, &[0.5; 12])),
    ]);
    let maps = parse_gain_maps(&bytes).unwrap();
    assert!((maps.min_gain_floor(3) - 0.5).abs() < 1e-5);

    let srgb_to_cam = rawler::imgop::matrix::pseudo_inverse(rawler::imgop::xyz::SRGB_TO_XYZ_D65);
    let mut cam = Camera::new();
    cam.color_matrix.insert(Illuminant::D65, vec![
        srgb_to_cam[0][0], srgb_to_cam[0][1], srgb_to_cam[0][2],
        srgb_to_cam[1][0], srgb_to_cam[1][1], srgb_to_cam[1][2],
        srgb_to_cam[2][0], srgb_to_cam[2][1], srgb_to_cam[2][2],
    ]);
    let raw = RawImage::new(
        cam,
        PixU16::new_with(vec![0u16; 48], 12, 4),
        3,
        [1.0; 4],
        RawPhotometricInterpretation::LinearRaw,
        Some(BlackLevel::zero(1, 1, 3)),
        Some(WhiteLevel::new_bits(16, 3)),
        false,
    );

    // Pre-gain [1.0, 1.0, 1.0] becomes post-gain [0.5, 0.5, 0.5] under 0.5x attenuation:
    // below 0.85 post-gain, yet must still be caught as clipped and neutralized.
    // Pre-gain [1.0 (clipped from 1.2), 0.56, 0.336] -> post-gain [0.50, 0.28, 0.168] surrounded
    // by unclipped warm shoulder [0.80, 0.37333, 0.224] -> post [0.40, 0.18667, 0.112] (scale=1.5)
    // must reconstruct R above 0.50 -> ~0.60 instead of collapsing to neutral grey.
    let mut pixels = vec![[0.40, 0.186_67, 0.112]; 16];
    pixels[0] = [0.50, 0.50, 0.50];
    pixels[1 * 4 + 2] = [0.50, 0.28, 0.168]; // partially clipped in R only
    let out = match crate::calibrate_with_gains(&raw, Intermediate::ThreeColor(Color2D::new_with(pixels, 4, 4)), Some(&maps)) {
        Intermediate::ThreeColor(c) => c,
        _ => unreachable!(),
    };
    assert!(
        (out.data[0][0] - out.data[0][1]).abs() < 1e-4 && (out.data[0][1] - out.data[0][2]).abs() < 1e-4,
        "attenuated 3-channel clip must neutralize: {:?}",
        out.data[0]
    );
    assert!(
        out.data[1 * 4 + 2][0] > 0.55 && out.data[1 * 4 + 2][0] > out.data[1 * 4 + 2][1],
        "attenuated R-clipped pixel must reconstruct R from neighbors: {:?}",
        out.data[1 * 4 + 2]
    );
}

/// A 3×3 Bayer-plane gain map: `centre` in the middle, `corner` at the corners.
fn falloff_map(plane: usize, centre: f32, edge: f32, corner: f32) -> dng::GainMap {
    dng::GainMap {
        top: 0,
        left: 0,
        bottom: 100,
        right: 100,
        plane,
        planes: 1,
        row_pitch: 2,
        col_pitch: 2,
        map_points_v: 3,
        map_points_h: 3,
        map_spacing_v: 0.5,
        map_spacing_h: 0.5,
        map_origin_v: 0.0,
        map_origin_h: 0.0,
        map_planes: 1,
        gains: vec![corner, edge, corner, edge, centre, edge, corner, edge, corner],
    }
}

#[test]
fn keeping_falloff_leaves_light_falloff_but_corrects_colour_shading() {
    // R needs more corner gain than green, B less: colour shading on top of falloff.
    let maps = GainMaps(vec![
        falloff_map(0, 1.0, 1.6, 2.8),
        falloff_map(1, 1.0, 1.5, 2.5),
        falloff_map(1, 1.0, 1.5, 2.5),
        falloff_map(2, 1.0, 1.4, 2.2),
    ]);
    assert_eq!(maps.keeping_falloff(0), maps);
    let kept = maps.keeping_falloff(40);
    let mean = |m: &GainMaps, i: usize| m.0.iter().map(|g| f64::from(g.gains[i]).ln()).sum::<f64>() / 4.0;
    for i in 0..9 {
        // The common (luminance) gain is raised to 1 - 0.4.
        assert!((mean(&kept, i) - 0.6 * mean(&maps, i)).abs() < 1e-6, "point {i}");
        // Channel ratios (colour shading) are untouched.
        for c in 1..4 {
            let before = maps.0[0].gains[i] / maps.0[c].gains[i];
            let after = kept.0[0].gains[i] / kept.0[c].gains[i];
            assert!((before - after).abs() < 1e-5, "point {i} channel {c}");
        }
    }
    // Keeping it all leaves only colour shading: the corner's mean gain is 1.
    let all = maps.keeping_falloff(100);
    assert!(mean(&all, 0).abs() < 1e-6);
    // Maps on another grid can't be split.
    let mut odd = maps.clone();
    odd.0[3].map_spacing_h = 0.25;
    assert_eq!(odd.keeping_falloff(40), odd);
}
