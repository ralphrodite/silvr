//! Silvr: the GPU's kept glare field. Every frame of a clip makes the same
//! glare field, so the next chains of that size and glare reuse it, and
//! render bit for bit what making it again renders.
use spektrafilm_core::{params::RuntimeParams, pipeline::Pipeline, profile};
use spektrafilm_gpu::{ComputeBackend, wgpu_backend::WgpuBackend};
use spektrafilm_math::{image::ImageBuf, precision::from_f64};
use std::path::Path;

/// A gradient, different for each `frame`, like a clip's frames.
fn image(width: u32, height: u32, frame: u32) -> ImageBuf {
    let shift = frame as f64 * 0.07;
    ImageBuf::from_data(
        width,
        height,
        (0..width * height)
            .flat_map(|i| {
                let x = (i % width) as f64 / (width - 1) as f64;
                let y = (i / width) as f64 / (height - 1) as f64;
                [0.02 + x * 0.9 * (1.0 - shift), 0.01 + x * y * 1.4, 0.05 + y * 0.5 + shift]
            })
            .map(from_f64)
            .collect(),
    )
}

fn pipeline(params: &RuntimeParams) -> Pipeline {
    let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data");
    Pipeline::new_with_spectral(
        profile::load_profile_by_name(&dir, "kodak_vision3_500t").unwrap(),
        profile::load_profile_by_name(&dir, "kodak_2383").unwrap(),
        params.clone(),
        &dir,
    )
    .unwrap()
}

fn bits(image: &ImageBuf) -> Vec<u32> {
    image.data.iter().map(|v| v.to_bits()).collect()
}

#[test]
fn a_kept_glare_field_renders_what_a_new_one_renders() {
    let (Some(gpu), Some(reference)) = (WgpuBackend::new(), WgpuBackend::new()) else {
        eprintln!("no GPU adapter available; skipping the glare cache test");
        return;
    };
    // The reference makes every field again, as upstream does.
    reference.set_glare_cache_budget(0);

    struct Step {
        what: &'static str,
        edit: fn(&mut RuntimeParams),
        frame: u32,
        size: (u32, u32),
        hit: bool,
    }
    let steps = [
        Step { what: "first frame", edit: |_| {}, frame: 0, size: (96, 64), hit: false },
        Step { what: "next frame", edit: |_| {}, frame: 1, size: (96, 64), hit: true },
        Step { what: "a frame later", edit: |_| {}, frame: 5, size: (96, 64), hit: true },
        Step { what: "print exposure", edit: |p| p.enlarger.print_exposure = 1.3, frame: 5, size: (96, 64), hit: true },
        Step { what: "glare amount", edit: |p| p.print_render.glare.percent = 0.05, frame: 5, size: (96, 64), hit: false },
        Step { what: "glare roughness", edit: |p| p.print_render.glare.roughness = 0.5, frame: 5, size: (96, 64), hit: false },
        Step { what: "glare blur", edit: |p| p.print_render.glare.blur = 0.8, frame: 5, size: (96, 64), hit: false },
        Step { what: "the same glare", edit: |_| {}, frame: 6, size: (96, 64), hit: true },
        Step { what: "another size", edit: |_| {}, frame: 6, size: (80, 64), hit: false },
        Step { what: "the first size, still kept", edit: |_| {}, frame: 7, size: (96, 64), hit: true },
        Step { what: "a third size", edit: |_| {}, frame: 7, size: (64, 48), hit: false },
        Step { what: "the second size, still kept", edit: |_| {}, frame: 7, size: (96, 64), hit: true },
        Step { what: "the oldest size, let go", edit: |_| {}, frame: 8, size: (80, 64), hit: false },
        Step { what: "glare off", edit: |p| p.print_render.glare.active = false, frame: 8, size: (80, 64), hit: false },
    ];

    let mut params = RuntimeParams::default();
    params.camera.auto_exposure = true;
    assert!(params.print_render.glare.active && params.print_render.glare.percent > 0.0, "print glare is on by default");
    let mut hits = gpu.glare_cache_hits();
    for step in &steps {
        (step.edit)(&mut params);
        let source = image(step.size.0, step.size.1, step.frame);
        let kept = pipeline(&params).process_resident_borrowed(&source, &gpu).expect("resident render");
        let hit = gpu.glare_cache_hits() > hits;
        hits = gpu.glare_cache_hits();
        let made = pipeline(&params).process_resident_borrowed(&source, &reference).expect("resident render");
        assert_eq!(reference.glare_cache_hits(), 0, "{}: the reference kept a field", step.what);
        assert!(bits(&kept) == bits(&made), "{}: a kept glare field renders differently", step.what);
        assert_eq!(hit, step.hit, "{}: hit {hit}, expected {}", step.what, step.hit);
    }
    assert_eq!(gpu.glare_cache_bytes(), (96 * 64 + 80 * 64) * 4, "two fields at most, one float a pixel");

    // Released (a clip's develop is over): nothing is kept, and the next
    // render makes the field again and renders the same.
    params.print_render.glare.active = true;
    let held = gpu.glare_cache_bytes();
    assert_eq!(gpu.release_glare_cache(), held);
    assert_eq!(gpu.glare_cache_bytes(), 0);
    assert_eq!(gpu.release_glare_cache(), 0, "releasing again is harmless");
    let source = image(96, 64, 9);
    let after = pipeline(&params).process_resident_borrowed(&source, &gpu).unwrap();
    assert_eq!(gpu.glare_cache_hits(), hits, "a released field was reused");
    let made = pipeline(&params).process_resident_borrowed(&source, &reference).unwrap();
    assert!(bits(&after) == bits(&made), "the render after a release renders differently");
    assert_eq!(gpu.glare_cache_bytes(), 96 * 64 * 4, "kept again");

    // A field above the budget isn't kept (a full-size still).
    assert_eq!(gpu.release_glare_cache(), 96 * 64 * 4);
    gpu.set_glare_cache_budget(96 * 64 * 4 - 1);
    let big = pipeline(&params).process_resident_borrowed(&source, &gpu).unwrap();
    assert!(bits(&big) == bits(&made));
    assert_eq!(gpu.glare_cache_bytes(), 0, "a field above the budget was kept");

    // A new photograph (another source) keeps the field: the film cache's
    // release doesn't touch it.
    gpu.set_glare_cache_budget(32 << 20);
    pipeline(&params).process_resident_borrowed(&source, &gpu).unwrap();
    gpu.release_film_cache();
    assert_eq!(gpu.glare_cache_bytes(), 96 * 64 * 4);
}
