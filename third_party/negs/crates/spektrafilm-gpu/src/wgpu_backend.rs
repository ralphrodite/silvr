/// wgpu compute backend — dispatches WGSL shaders on GPU via Metal/Vulkan.

#[cfg(feature = "wgpu-backend")]
use std::borrow::Cow;

#[cfg(feature = "wgpu-backend")]
use spektrafilm_math::image::ImageBuf;

#[cfg(feature = "wgpu-backend")]
use crate::{ComputeBackend, Lut3D, cpu_backend};

/// Borrow a `&[Scalar]` as `&[f32]` for GPU upload.
/// Zero-copy in f32 mode; allocates a converted Vec in f64 mode.
#[cfg(all(feature = "wgpu-backend", not(feature = "precision-f64")))]
#[inline]
fn scalars_to_f32(v: &[spektrafilm_math::precision::Scalar]) -> std::borrow::Cow<'_, [f32]> {
    std::borrow::Cow::Borrowed(v)
}

/// Apply a 3×3 linear white-balance matrix to one pixel with the exact
/// `f64 -> f32` arithmetic of `spektrafilm_io::white_balance::apply_pixel`.
#[inline]
fn apply_input_matrix(m: &[[f64; 3]; 3], p: [f32; 3]) -> [f32; 3] {
    let v = [f64::from(p[0]), f64::from(p[1]), f64::from(p[2])];
    m.map(|r| r.iter().zip(v).map(|(a, b)| a * b).sum::<f64>() as f32)
}

/// Fill `dst` (`f32` RGB) from `src` (`Scalar` RGB), optionally applying `m`
/// in parallel without allocating an intermediate full-frame buffer.
fn write_input_f32(
    dst: &mut [f32],
    src: &[spektrafilm_math::precision::Scalar],
    matrix: Option<[[f64; 3]; 3]>,
) {
    use rayon::prelude::*;
    use spektrafilm_math::precision::to_f32;
    if let Some(m) = matrix {
        dst.par_chunks_exact_mut(3)
            .zip(src.par_chunks_exact(3))
            .for_each(|(out, px)| {
                let rgb = apply_input_matrix(&m, [to_f32(px[0]), to_f32(px[1]), to_f32(px[2])]);
                out.copy_from_slice(&rgb);
            });
    } else {
        dst.copy_from_slice(&scalars_to_f32(src));
    }
}

/// Convert `src` (`Scalar` RGB) to `f32`, optionally applying `matrix`.
fn input_scalars_to_f32(
    src: &[spektrafilm_math::precision::Scalar],
    matrix: Option<[[f64; 3]; 3]>,
) -> std::borrow::Cow<'_, [f32]> {
    if let Some(m) = matrix {
        let mut out = vec![0.0f32; src.len()];
        write_input_f32(&mut out, src, Some(m));
        std::borrow::Cow::Owned(out)
    } else {
        scalars_to_f32(src)
    }
}

/// Default `WORKGROUP_SIZE` of the flat per-pixel shaders (one thread per
/// pixel or value, `idx = gid.y * groups.x * WORKGROUP_SIZE + gid.x`). Each
/// pipeline's actual size is [`WgpuBackend::workgroup_size`].
#[cfg(all(feature = "wgpu-backend", test))]
const LINEAR_WORKGROUP_SIZE: u32 = 1024;

/// Default `WORKGROUP_SIZE` of grain.wgsl.
#[cfg(all(feature = "wgpu-backend", test))]
const GRAIN_WORKGROUP_SIZE: u32 = 256;

/// WebGPU's default (and Metal's actual) limit on workgroups per dispatch
/// dimension.
#[cfg(feature = "wgpu-backend")]
const MAX_WORKGROUPS_PER_DIMENSION: u32 = 65535;

#[cfg(feature = "wgpu-backend")]
const SPECTRAL_GUARD_WGSL: &str = include_str!("../../spektrafilm-shaders/wgsl/spectral_guard.wgsl");

/// `spectral_guard.wgsl`'s uniform: the front pass's RGB → adapted XYZ matrix
/// and its inverse, as std140 columns.
#[cfg(feature = "wgpu-backend")]
#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct SpectralGuardParams {
    n_pixels: u32,
    _pad: [u32; 3],
    rgb_to_xyz: [[f32; 4]; 3],
    xyz_to_rgb: [[f32; 4]; 3],
}

#[cfg(feature = "wgpu-backend")]
impl SpectralGuardParams {
    fn new(n_pixels: u32, rgb_to_xyz: &[[f64; 3]; 3]) -> Self {
        let columns = |m: &[[f64; 3]; 3]| {
            std::array::from_fn(|j| [m[0][j] as f32, m[1][j] as f32, m[2][j] as f32, 0.0])
        };
        Self {
            n_pixels,
            _pad: [0; 3],
            rgb_to_xyz: columns(rgb_to_xyz),
            xyz_to_rgb: columns(&spektrafilm_math::colorspace::mat3_inverse(rgb_to_xyz)),
        }
    }
}

/// Workgroup grid for `n_threads` threads in groups of `workgroup_size`.
/// Wraps into y so neither dimension exceeds the 65535 limit: 1024-thread
/// groups in x alone stop at 67.1 M threads, 256-thread groups at 16.7 M.
/// The grid can overshoot `n_threads` by up to one row; shaders guard with
/// `idx >= n`.
#[cfg(feature = "wgpu-backend")]
fn linear_dispatch_grid(n_threads: u32, workgroup_size: u32) -> (u32, u32) {
    linear_dispatch_grid_capped(n_threads, workgroup_size, MAX_WORKGROUPS_PER_DIMENSION)
}

/// [`linear_dispatch_grid`] with an explicit per-dimension cap, so tests can
/// force the wrapped (y > 1) layout at small sizes.
#[cfg(feature = "wgpu-backend")]
fn linear_dispatch_grid_capped(n_threads: u32, workgroup_size: u32, max_per_dim: u32) -> (u32, u32) {
    let groups = n_threads.div_ceil(workgroup_size).max(1);
    let y = groups.div_ceil(max_per_dim);
    (groups.div_ceil(y), y)
}

/// Shaders built without naga's loop bounding, which makes every loop
/// iteration touch a volatile local; it cost the blurs about a fifth of
/// their time. Their loops all have finite bounds.
#[cfg(feature = "wgpu-backend")]
fn relaxed_loop_bounding(shader_source: &str) -> bool {
    [
        include_str!("../../spektrafilm-shaders/wgsl/ref_blur_fir_rows.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/ref_blur_fir_cols.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/ref_blur_fir_wide.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/ref_blur_iir_rows.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/ref_blur_iir_cols.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/upsample_bilinear_add.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/grain_sum_reduce.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/grain_usm_combine_reduce.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/film_log10_density.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/dir_subtract_density.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/scatter_mix.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/grain_finalize.wgsl"),
        include_str!("../../spektrafilm-shaders/wgsl/add_scaled_per_channel.wgsl"),
    ]
    .iter()
    .any(|s| std::ptr::eq(s.as_ptr(), shader_source.as_ptr()))
}

/// Dispatch a flat per-pixel shader over `n_threads` threads in groups of
/// the pipeline's `workgroup_size`.
#[cfg(feature = "wgpu-backend")]
fn dispatch_linear(pass: &mut wgpu::ComputePass<'_>, n_threads: u32, workgroup_size: u32) {
    let (x, y) = linear_dispatch_grid(n_threads, workgroup_size);
    pass.dispatch_workgroups(x, y, 1);
}

/// The default of a shader's `override WORKGROUP_SIZE: u32 = N;`, or `None`
/// for shaders with a fixed `@workgroup_size`.
#[cfg(feature = "wgpu-backend")]
fn declared_workgroup_size(shader_source: &str) -> Option<u32> {
    let rest = shader_source.split_once("override WORKGROUP_SIZE: u32 = ")?.1;
    rest.split_once("u;")?.0.parse().ok()
}

/// Threads per workgroup of a fixed `@workgroup_size(x[, y[, z]])`.
#[cfg(all(feature = "wgpu-backend", target_os = "macos"))]
fn fixed_workgroup_threads(shader_source: &str) -> Option<u32> {
    let dims = shader_source.split_once("@workgroup_size(")?.1.split_once(')')?.0;
    dims.split(',').map(|d| d.trim().parse::<u32>().ok()).product()
}

/// `maxTotalThreadsPerThreadgroup` of compiled Metal pipelines. It depends
/// on the GPU and on each shader's register use, and Metal drops a larger
/// dispatch without an error (grain.wgsl hit this on Apple GPUs at 1024).
#[cfg(all(feature = "wgpu-backend", target_os = "macos"))]
mod metal_threadgroups {
    use wgpu::naga;

    pub(super) fn raw_device(device: &wgpu::Device) -> Option<metal::Device> {
        // SAFETY: only clones the retained MTLDevice handle out of wgpu.
        unsafe {
            device.as_hal::<wgpu::hal::api::Metal, _, _>(|d| d.map(|d| d.raw_device().lock().clone()))
        }
    }

    /// Apple-designed GPUs; Intel and AMD GPUs in Macs are only `Mac2`.
    pub(super) fn is_apple_gpu(device: &metal::Device) -> bool {
        device.supports_family(metal::MTLGPUFamily::Apple1)
    }

    /// The limit of the pipeline wgpu 24's Metal backend builds for
    /// `shader_source`'s `main` with one bind group of `entries` and
    /// `WORKGROUP_SIZE` set to `workgroup_size`. Mirrors wgpu-hal's
    /// `load_shader`, `create_pipeline_layout` and `create_compute_pipeline`:
    /// the same MSL (version, bounds checks, binding slots, sizes buffer) and
    /// the same pipeline descriptor (immutable read-only buffers), since a
    /// different compilation may allow more threads than the real pipeline.
    pub(super) fn max_threads(
        device: &metal::Device,
        shader_source: &str,
        entries: &[wgpu::BindGroupLayoutEntry],
        workgroup_size: Option<u32>,
    ) -> Result<u32, String> {
        let module = naga::front::wgsl::parse_str(shader_source).map_err(|e| e.to_string())?;
        let info = naga::valid::Validator::new(
            naga::valid::ValidationFlags::all(),
            naga::valid::Capabilities::all(),
        )
        .validate(&module)
        .map_err(|e| e.to_string())?;
        let constants: std::collections::HashMap<String, f64> = workgroup_size
            .map(|size| ("WORKGROUP_SIZE".to_string(), size as f64))
            .into_iter()
            .collect();
        let (module, info) =
            naga::back::pipeline_constants::process_overrides(&module, &info, &constants)
                .map_err(|e| e.to_string())?;

        // Buffer slots in layout order; storage buffers get a sizes buffer.
        let mut resources = naga::back::msl::EntryPointResources::default();
        let mut slot = 0u8;
        let mut needs_sizes = false;
        for entry in entries {
            let wgpu::BindingType::Buffer { ty, .. } = entry.ty else {
                return Err("only buffer bindings are mirrored".into());
            };
            let mutable = matches!(ty, wgpu::BufferBindingType::Storage { read_only: false });
            needs_sizes |= matches!(ty, wgpu::BufferBindingType::Storage { .. });
            let target = naga::back::msl::BindTarget { buffer: Some(slot), mutable, ..Default::default() };
            resources.resources.insert(naga::ResourceBinding { group: 0, binding: entry.binding }, target);
            slot += 1;
        }
        resources.sizes_buffer = needs_sizes.then_some(slot);

        // Buffers the entry point uses but never stores to are immutable.
        let ep_info = info.get_entry_point(0);
        let mut immutable_slots = Vec::new();
        for (handle, var) in module.global_variables.iter() {
            let stores = match var.space {
                naga::AddressSpace::Uniform => false,
                naga::AddressSpace::Storage { access } => access.contains(naga::StorageAccess::STORE),
                _ => continue,
            };
            let Some(binding) = &var.binding else { continue };
            if !ep_info[handle].is_empty() && !stores {
                let target = resources.resources.get(binding).ok_or("binding missing from layout")?;
                immutable_slots.extend(target.buffer);
            }
        }

        let checks = naga::proc::BoundsCheckPolicy::Restrict;
        let options = naga::back::msl::Options {
            // wgpu-hal uses MSL 3.1 from macOS 14, the oldest we deploy to.
            lang_version: (3, 1),
            per_entry_point_map: [("main".to_string(), resources)].into(),
            bounds_check_policies: naga::proc::BoundsCheckPolicies {
                index: checks,
                buffer: checks,
                image_load: checks,
                binding_array: naga::proc::BoundsCheckPolicy::Unchecked,
            },
            zero_initialize_workgroup_memory: false, // as in `build_pipeline`
            force_loop_bounding: !super::relaxed_loop_bounding(shader_source),
            fake_missing_bindings: false,
            ..Default::default()
        };
        let pipeline_options = naga::back::msl::PipelineOptions {
            vertex_pulling_transform: true,
            ..Default::default()
        };
        let (msl, translation) =
            naga::back::msl::write_string(&module, &info, &options, &pipeline_options)
                .map_err(|e| e.to_string())?;
        let entry = translation
            .entry_point_names
            .first()
            .and_then(|name| name.as_ref().ok())
            .ok_or("no entry point")?;
        let compile = metal::CompileOptions::new();
        compile.set_language_version(metal::MTLLanguageVersion::V3_1);
        compile.set_preserve_invariance(true);
        let library = device.new_library_with_source(&msl, &compile)?;
        let function = library.get_function(entry, None)?;
        let descriptor = metal::ComputePipelineDescriptor::new();
        descriptor.set_compute_function(Some(&function));
        let buffers = descriptor.buffers().ok_or("no buffer descriptors")?;
        for slot in immutable_slots {
            let buffer = buffers.object_at(slot as u64).ok_or("no buffer descriptor")?;
            buffer.set_mutability(metal::MTLMutability::Immutable);
        }
        let pipeline = device.new_compute_pipeline_state(&descriptor)?;
        Ok(pipeline.max_total_threads_per_threadgroup() as u32)
    }
}

#[cfg(all(feature = "wgpu-backend", feature = "precision-f64"))]
#[inline]
fn scalars_to_f32(v: &[spektrafilm_math::precision::Scalar]) -> std::borrow::Cow<'static, [f32]> {
    std::borrow::Cow::Owned(v.iter().map(|&s| s as f32).collect())
}

/// Convert a `Vec<f32>` from GPU readback into `Vec<Scalar>`.
/// Zero-copy (identity) in f32 mode; allocates in f64 mode.
#[cfg(all(feature = "wgpu-backend", not(feature = "precision-f64")))]
#[inline]
fn f32_to_scalars(v: Vec<f32>) -> Vec<spektrafilm_math::precision::Scalar> {
    v
}

#[cfg(feature = "wgpu-backend")]
const MAX_SPECTRAL_TAPS: usize = 128;

#[cfg(feature = "wgpu-backend")]
#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct SpectralTap {
    neg_cd_log2: [f32; 4],
    weight: [f32; 4],
}

/// Pre-fold NaN skipping, `-channel_density * log2(10)`, and
/// `10^(-base_density) * illuminant * projection` on the CPU so the GPU
/// spectral loops only iterate over active non-zero wavelengths using `exp2(dot)`
/// from a compact uniform table.
#[cfg(feature = "wgpu-backend")]
fn build_spectral_taps(
    channel_density: &[[f64; 3]],
    base_density: &[f64],
    illuminant: &[f64],
    proj_at: impl Fn(usize) -> [f64; 3],
    n_wl: usize,
) -> Vec<SpectralTap> {
    let mut taps = Vec::with_capacity(n_wl);
    for wl in 0..n_wl {
        let cd = channel_density[wl];
        let bd = if base_density.is_empty() {
            0.0
        } else if wl < base_density.len() {
            base_density[wl]
        } else {
            f64::NAN
        };
        let ill = illuminant[wl];
        if cd[0].is_nan() || cd[1].is_nan() || cd[2].is_nan() || bd.is_nan() || ill.is_nan() {
            continue;
        }
        let w_scalar = 10.0_f64.powf(-bd) * ill;
        let proj = proj_at(wl);
        let p0 = if proj[0].is_nan() { 0.0 } else { proj[0] };
        let p1 = if proj[1].is_nan() { 0.0 } else { proj[1] };
        let p2 = if proj[2].is_nan() { 0.0 } else { proj[2] };
        let w = [
            (w_scalar * p0) as f32,
            (w_scalar * p1) as f32,
            (w_scalar * p2) as f32,
            0.0,
        ];
        if (w[0] == 0.0 && w[1] == 0.0 && w[2] == 0.0)
            || !w[0].is_finite()
            || !w[1].is_finite()
            || !w[2].is_finite()
        {
            continue;
        }
        const NEG_LOG2_10: f64 = -std::f64::consts::LOG2_10;
        taps.push(SpectralTap {
            neg_cd_log2: [
                (cd[0] * NEG_LOG2_10) as f32,
                (cd[1] * NEG_LOG2_10) as f32,
                (cd[2] * NEG_LOG2_10) as f32,
                0.0,
            ],
            weight: w,
        });
    }
    assert!(
        taps.len() <= MAX_SPECTRAL_TAPS,
        "spectral tap count {} exceeds shader capacity {}",
        taps.len(),
        MAX_SPECTRAL_TAPS
    );
    taps
}

#[cfg(feature = "wgpu-backend")]
fn pack_print_params(
    width: u32,
    height: u32,
    normalization_factor: f32,
    preflash: [f32; 3],
    has_light: bool,
    taps: &[SpectralTap],
) -> Vec<u8> {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Header {
        width: u32,
        height: u32,
        n_wavelengths: u32,
        normalization_factor: f32,
        preflash: [f32; 3],
        has_light: u32,
    }
    let header = Header {
        width,
        height,
        n_wavelengths: taps.len() as u32,
        normalization_factor,
        preflash,
        has_light: u32::from(has_light),
    };
    let hdr_size = std::mem::size_of::<Header>();
    let mut bytes = vec![0u8; hdr_size + MAX_SPECTRAL_TAPS * std::mem::size_of::<SpectralTap>()];
    bytes[..hdr_size].copy_from_slice(bytemuck::bytes_of(&header));
    let tap_bytes = bytemuck::cast_slice(taps);
    bytes[hdr_size..hdr_size + tap_bytes.len()].copy_from_slice(tap_bytes);
    bytes
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn pack_scan_params(
    width: u32,
    height: u32,
    normalization: f32,
    col0: [f32; 4],
    col1: [f32; 4],
    col2: [f32; 4],
    bw: [f32; 4],
    taps: &[SpectralTap],
) -> Vec<u8> {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Header {
        width: u32,
        height: u32,
        n_wavelengths: u32,
        normalization: f32,
        col0: [f32; 4],
        col1: [f32; 4],
        col2: [f32; 4],
        bw: [f32; 4],
    }
    let header = Header {
        width,
        height,
        n_wavelengths: taps.len() as u32,
        normalization,
        col0,
        col1,
        col2,
        bw,
    };
    let hdr_size = std::mem::size_of::<Header>();
    let mut bytes = vec![0u8; hdr_size + MAX_SPECTRAL_TAPS * std::mem::size_of::<SpectralTap>()];
    bytes[..hdr_size].copy_from_slice(bytemuck::bytes_of(&header));
    let tap_bytes = bytemuck::cast_slice(taps);
    bytes[hdr_size..hdr_size + tap_bytes.len()].copy_from_slice(tap_bytes);
    bytes
}

#[cfg(all(feature = "wgpu-backend", feature = "precision-f64"))]
#[inline]
fn f32_to_scalars(v: Vec<f32>) -> Vec<spektrafilm_math::precision::Scalar> {
    v.into_iter().map(|x| x as f64).collect()
}

#[cfg(feature = "wgpu-backend")]
fn preferred_max_workgroup_size(
    info: &wgpu::AdapterInfo,
    hw_max: u32,
    env_override: Option<u32>,
) -> u32 {
    if let Some(cap) = env_override {
        return hw_max.min(cap.max(1));
    }
    let name_lower = info.name.to_ascii_lowercase();
    let is_mali = info.vendor == 0x13B5
        || name_lower.contains("mali")
        || name_lower.contains("immortalis");
    if is_mali {
        // ARM Valhall (e.g. Mali-G720) executes 16-wide warps; capping 1024->128
        // reduces VGPR/slot pressure per workgroup while remaining bit-identical.
        return hw_max.min(128);
    }
    // Upstream (negs 0.20.2): on Qualcomm Adreno mobile GPUs, 1024-thread
    // workgroups spill registers on the spectral shaders and risk KGSL
    // hangcheck timeouts; 256 matches Qualcomm's compute guidance.
    #[cfg(target_os = "android")]
    if name_lower.contains("adreno") {
        return hw_max.min(256);
    }
    hw_max
}

#[cfg(feature = "wgpu-backend")]
pub struct WgpuBackend {
    device: wgpu::Device,
    queue: wgpu::Queue,
    /// Cache compiled compute pipelines keyed by shader source pointer.
    /// `&'static str` is fine because all our shader sources come from `include_str!`.
    pipeline_cache: std::sync::Mutex<std::collections::HashMap<usize, CachedPipeline>>,
    /// Vulkan driver binaries reused between processes (Metal has its own cache).
    disk_pipeline_cache: Option<crate::pipeline_cache::DiskPipelineCache>,
    #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
    capacity: crate::capacity::CapacityLimits,
    /// Upper bound for `WORKGROUP_SIZE` overrides: the adapter's limit, or
    /// lower with `SPEKTRAFILM_WGPU_WORKGROUP_SIZE` (a diagnostic to exercise
    /// the smaller sizes other GPUs get).
    max_workgroup_size: u32,
    /// The Metal device whose per-pipeline thread limits are queried: GPUs
    /// that are not Apple-designed, or any with
    /// `SPEKTRAFILM_WGPU_PROBE_WORKGROUPS` set.
    #[cfg(target_os = "macos")]
    threadgroup_probe: Option<metal::Device>,
    image_pool: ImagePool,
    /// The canvas display output is presented on (`ChainOutput::Present`),
    /// and what makes its surface.
    #[cfg(target_arch = "wasm32")]
    canvas: std::sync::Mutex<Option<Canvas>>,
    #[cfg(target_arch = "wasm32")]
    instance: wgpu::Instance,
    #[cfg(target_arch = "wasm32")]
    adapter: wgpu::Adapter,
    /// Keyed inputs (`FilmChainParams::image_key`), newest first.
    resident_inputs: std::sync::Mutex<Vec<(u64, wgpu::Buffer)>>,
    /// The last film chain's TC LUT, by its f64 data.
    tc_lut_cache: std::sync::Mutex<Option<(Vec<f64>, wgpu::Buffer)>>,
    /// Buffers the chain being encoded made for itself (see `transient`).
    #[cfg(target_arch = "wasm32")]
    transient: std::sync::Mutex<Vec<wgpu::Buffer>>,
    /// The most a diffusion filter's FFT grid may take, in bytes, 0 for no
    /// limit: past it the glow is made from a smaller copy of the image
    /// (`set_diffusion_grid_budget`).
    diffusion_grid_budget: std::sync::atomic::AtomicU64,
    /// Kept film sides (`FilmChainParams::film_cache`), at most one per slot.
    film_cache: std::sync::Mutex<Vec<FilmCacheEntry>>,
    /// The most the kept film sides may take together, in bytes; 0 keeps
    /// none (see `film_cache_budget`).
    film_cache_budget: u64,
    /// Chains that reused a kept film side, for tests and diagnostics.
    film_cache_hits: std::sync::atomic::AtomicU64,
    /// Silvr: the last glare fields made (`GlareField`), newest first, at
    /// most two (a clip's frames and the viewfinder's).
    glare_cache: std::sync::Mutex<Vec<GlareField>>,
    /// The most one kept glare field may take, in bytes; 0 keeps none.
    glare_cache_budget: std::sync::atomic::AtomicU64,
    /// Chains that reused a kept glare field, for tests.
    glare_cache_hits: std::sync::atomic::AtomicU64,
    /// Set if the Vulkan/Metal/WebGPU device is lost, hits an internal/OOM
    /// error, or times out waiting for readback. Checked before submitting new
    /// work so callers fall back to CPU or recreate the backend instead of
    /// hanging on a wedged driver context (e.g. Adreno KGSL `EDEADLK`).
    device_lost: std::sync::Arc<std::sync::atomic::AtomicBool>,
}

/// One kept film side: the film density after grain of the last chain
/// with this slot, and the exact inputs it was made from.
#[cfg(feature = "wgpu-backend")]
struct FilmCacheEntry {
    slot: u32,
    signature: Vec<u8>,
    buffer: wgpu::Buffer,
}

/// Silvr: a glare field kept for the next chains of the same size. Glare's
/// noise is seeded by its settings and the pixel's place alone
/// (`glare_gen.wgsl`; the pipeline's seed is fixed), so every frame of a
/// clip makes the same blurred field: one channel, 4 bytes a pixel.
#[cfg(feature = "wgpu-backend")]
struct GlareField {
    key: GlareKey,
    buffer: wgpu::Buffer,
}

/// What a glare field is made from: the image's size and the glare settings
/// (floats by their bits), for an untiled chain.
#[cfg(feature = "wgpu-backend")]
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
struct GlareKey {
    width: u32,
    height: u32,
    base_seed: u32,
    mu: u32,
    sigma: u32,
    blur_px: u32,
}

/// The most one kept glare field may take by default: 8.4 MP, so a clip
/// frame's (2048×1536, 12.6 MB) is kept and a full-size still's is not.
#[cfg(feature = "wgpu-backend")]
const GLARE_CACHE_FIELD_BYTES: u64 = 32 << 20;

/// Frees `buffer`'s memory now in browsers. There, dropping a buffer does
/// nothing (wgpu's WebGPU backend): its memory waits for the garbage
/// collector to take the JavaScript object, which in the engine's worker can
/// be many renders later, and full-image buffers left waiting ran a GPU out
/// of memory (a failed allocation renders black). The browser keeps the
/// memory until the GPU work already submitted with it is done. Natively a
/// buffer is freed when dropped, so this does nothing.
#[cfg(feature = "wgpu-backend")]
fn release(buffer: &wgpu::Buffer) {
    #[cfg(target_arch = "wasm32")]
    buffer.destroy();
    #[cfg(not(target_arch = "wasm32"))]
    let _ = buffer;
}

/// The most the kept film sides (ticket 41) may take, in bytes: an eighth of
/// what Metal recommends this process keeps on the GPU at most (on Apple
/// silicon, memory it shares with the system: about 2/3 of RAM on a 16 GB
/// Mac, so ~1.3 GB, and ~0.7 GB on an 8 GB one, which then keeps no 60 MP
/// frame). On Windows, an eighth of the Vulkan admission budget
/// (`capacity::vulkan_limits`: 80% of a discrete GPU's VRAM; ~600 MB on a
/// 6 GB card, which keeps 24 and 33 MP frames but not 60 MP ones). None on
/// shared-memory GPUs there, which have no admission budget. None on Linux
/// (its app doesn't send `release_film_cache` yet) nor on the web.
/// `SPEKTRAFILM_FILM_CACHE=0` (or `off`) turns the cache off; a number sets
/// the budget in MiB, on any platform.
#[cfg(feature = "wgpu-backend")]
fn film_cache_budget(device: &wgpu::Device, admission: Option<u64>) -> u64 {
    if let Ok(value) = std::env::var("SPEKTRAFILM_FILM_CACHE") {
        return value.trim().parse::<u64>().map_or(0, |mib| mib << 20);
    }
    #[cfg(target_os = "macos")]
    return {
        let _ = admission;
        metal_threadgroups::raw_device(device).map_or(0, |raw| raw.recommended_max_working_set_size() / 8)
    };
    #[cfg(target_os = "windows")]
    return {
        let _ = device;
        admission.map_or(0, |bytes| bytes / 8)
    };
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        let _ = (device, admission);
        0
    }
}

/// Every input of the resident chain's stages up to grain, the film side,
/// as exact bytes: equal bytes, equal film density. Destructured in full,
/// so a new field must be sorted into the film side or after it. Floats by
/// their bits (so -0.0 and 0.0 differ, which only costs a miss).
#[cfg(feature = "wgpu-backend")]
fn film_side_signature(p: &crate::FilmChainParams<'_>, image_name: &[u8], diffusion_grid_budget: u64) -> Vec<u8> {
    let crate::FilmChainParams {
        image,
        input_matrix,
        // How the input is uploaded, not what it is.
        image_key: _,
        film_cache: _,
        tile_origin,
        front,
        film_log_exposure,
        film_density_curves_normalized,
        halation,
        dir_couplers,
        grain,
        camera_lens_blur_px,
        highlight_boost,
        diffusion,
        // Print, scan and after: read only after the film side.
        film_channel_density: _,
        film_base_density: _,
        print_illuminant: _,
        print_sensitivity: _,
        print_normalization_factor: _,
        print_log_exposure: _,
        print_density_curves: _,
        print_channel_density: _,
        print_base_density: _,
        preflash: _,
        viewing_illuminant: _,
        scan_normalization: _,
        scan_xyz_to_rgb: _,
        bw_xyz_remap: _,
        scan_film: _,
        lab_scan: _,
        glare: _,
        gamut: _,
        unsharp: _,
        chroma_denoise: _,
        scanner_lens_blur_px: _,
        enlarger_diffusion: _,
        print_exposure_scale: _,
        light_mask: _,
        output_cctf_encoding: _,
        output_encode_matrix: _,
    } = p;
    let mut s = Signature::default();
    s.bytes(b"film side 1");
    s.bytes(image_name);
    s.u64(image.width as u64);
    s.u64(image.height as u64);
    s.u64(image.data.len() as u64);
    s.bool(input_matrix.is_some());
    if let Some(m) = input_matrix {
        for row in m {
            s.f64s(row);
        }
    }
    s.bool(tile_origin.is_some());
    if let Some((ox, oy, fw)) = tile_origin {
        s.u64(*ox as u64);
        s.u64(*oy as u64);
        s.u64(*fw as u64);
    }
    match front {
        crate::FrontPass::Hanatos2025 { tc_lut, rgb_to_adapted_xyz, guard } => {
            let spektrafilm_math::spectral::TcLut { size, channels, data } = tc_lut;
            s.u64(*size as u64);
            s.u64(*channels as u64);
            s.f64s(data);
            s.f64s(rgb_to_adapted_xyz.as_flattened());
            s.bool(*guard);
        }
        crate::FrontPass::ConvertFilm(crate::ConvertGpuParams {
            pretransform,
            cmy0,
            logrgb0,
            ginv,
            x_hi,
            dye_base,
            weights,
            cast_scale,
            cast_r,
            cast_b,
        }) => {
            s.bytes(b"convert film");
            s.f64s(pretransform.as_flattened());
            s.f64s(cmy0);
            s.f64s(logrgb0);
            s.f64s(ginv.as_flattened());
            s.f64s(x_hi);
            s.u64(dye_base.len() as u64);
            s.f64s(dye_base.as_flattened());
            s.f64s(weights.as_flattened());
            s.f64s(&[
                *cast_scale,
                cast_r.d_mid,
                cast_r.a,
                cast_r.b,
                cast_r.u_lo,
                cast_r.u_hi,
                cast_b.d_mid,
                cast_b.a,
                cast_b.b,
                cast_b.u_lo,
                cast_b.u_hi,
            ]);
        }
    }
    s.f64s(film_log_exposure);
    s.f64s(film_density_curves_normalized.as_flattened());
    s.bool(highlight_boost.is_some());
    if let Some(crate::HighlightBoostGpuParams { boost_ev, boost_range, protect_ev }) = highlight_boost {
        s.f32s(&[*boost_ev, *boost_range, *protect_ev]);
    }
    s.bool(diffusion.is_some());
    if let Some(crate::DiffusionGpuPlan { d, small_w, small_h, p_s, sigmas, coeffs, psf }) = diffusion {
        s.u64(*d as u64);
        s.u64(*small_w as u64);
        s.u64(*small_h as u64);
        s.f32s(&[*p_s]);
        s.f32s(sigmas);
        s.f32s(coeffs.as_flattened());
        let crate::DiffusionPsf { radius, components } = psf;
        s.u64(*radius as u64);
        for channel in components {
            s.u64(channel.len() as u64);
            for &(lambda, amplitude) in channel {
                s.f64s(&[lambda, amplitude]);
            }
        }
        // Past it the glow is made from a reduced copy (`build_diffusion_state`).
        s.u64(diffusion_grid_budget);
    }
    s.bool(camera_lens_blur_px.is_some());
    if let Some(sigma) = camera_lens_blur_px {
        s.f32s(&[*sigma]);
    }
    s.bool(halation.is_some());
    if let Some(crate::HalationGpuParams {
        scatter_amount,
        scatter_core_px,
        scatter_tail_px,
        scatter_tail_weight,
        halation_amount,
        halation_a_tot,
        halation_first_sigma_px,
        halation_n_bounces,
        halation_bounce_decay,
        halation_renormalize,
    }) = halation
    {
        s.f32s(&[*scatter_amount, *halation_amount, *halation_bounce_decay]);
        s.f32s(scatter_core_px);
        s.f32s(scatter_tail_px);
        s.f32s(scatter_tail_weight);
        s.f32s(halation_a_tot);
        s.f64s(halation_first_sigma_px);
        s.u64(*halation_n_bounces as u64);
        s.bool(*halation_renormalize);
    }
    s.bool(dir_couplers.is_some());
    if let Some(crate::DirCouplersGpuParams {
        couplers_matrix_scaled,
        density_max,
        is_positive,
        donor,
        receiver,
        diffusion_size_px,
        diffusion_tail_px,
        diffusion_tail_weight,
        density_curves_0,
        log_exposure,
    }) = dir_couplers
    {
        s.f32s(couplers_matrix_scaled.as_flattened());
        s.f32s(density_max);
        s.bool(*is_positive);
        for langmuir in [donor, receiver] {
            s.bool(langmuir.is_some());
            if let Some(crate::LangmuirGpuParams { k, x_ref, saturating }) = langmuir {
                s.f32s(k);
                s.f32s(x_ref);
                saturating.iter().for_each(|&b| s.bool(b));
            }
        }
        s.f32s(&[*diffusion_size_px, *diffusion_tail_px, *diffusion_tail_weight]);
        s.f64s(density_curves_0.as_flattened());
        s.f64s(log_exposure);
    }
    s.bool(grain.is_some());
    if let Some(crate::GrainGpuParams {
        interp_x,
        positive,
        interp_inv_dx,
        curves_layers,
        density_min_layers,
        density_max_layers,
        n_particles_per_pixel,
        dye_cloud_sigma_px,
        grain_uniformity,
        density_min,
        micro_structure,
        blur_px,
        mult_usm,
        mult_usm_sums_override,
        base_seed,
        monochrome,
        amount,
        luma_grain,
        sparkle,
        sparkle_lam,
        clump,
    }) = grain
    {
        for rows in [interp_x, interp_inv_dx, curves_layers, density_min_layers, density_max_layers, n_particles_per_pixel, dye_cloud_sigma_px] {
            s.f32s(rows.as_flattened());
        }
        s.bool(*positive);
        s.f32s(grain_uniformity);
        s.f32s(density_min);
        for pair in [micro_structure, mult_usm] {
            s.bool(pair.is_some());
            if let Some(pair) = pair {
                s.f32s(pair);
            }
        }
        s.bool(mult_usm_sums_override.is_some());
        if let Some(r) = mult_usm_sums_override {
            s.f32s(r);
        }
        s.f32s(&[*blur_px, *amount, *luma_grain, *sparkle, *sparkle_lam]);
        s.u64(*base_seed as u64);
        s.bool(*monochrome);
        s.bool(clump.is_some());
        if let Some(c) = clump {
            s.f32s(&[c.medium_sigma_px, c.coarse_step_sigma_px]);
            s.f32s(c.weights.as_flattened());
        }
    }
    s.0
}

/// Exact bytes of a film side's inputs; slices carry their lengths.
#[cfg(feature = "wgpu-backend")]
#[derive(Default)]
struct Signature(Vec<u8>);

#[cfg(feature = "wgpu-backend")]
const IDENTITY3: [[f64; 3]; 3] = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];

/// `convert_film.wgsl`'s params: the pretransform's and the seed matrix's
/// rows, the seed and the box.
#[cfg(feature = "wgpu-backend")]
#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct ConvertParams {
    n_pixels: u32,
    n_wavelengths: u32,
    _pad: [u32; 2],
    pre: [[f32; 4]; 3],
    ginv: [[f32; 4]; 3],
    cmy0: [f32; 4],
    logrgb0: [f32; 4],
    x_hi: [f32; 4],
    // [d_mid, a, b, u_lo] for red/cyan channel
    cast_r0: [f32; 4],
    // [d_mid, a, b, u_lo] for blue/yellow channel
    cast_b0: [f32; 4],
    // [cast_scale, r.u_hi, b.u_hi, 0.0]
    cast_hi: [f32; 4],
}

#[cfg(feature = "wgpu-backend")]
impl ConvertParams {
    fn new(n_pixels: u32, p: &crate::ConvertGpuParams) -> Self {
        let v4 = |v: [f64; 3]| [v[0] as f32, v[1] as f32, v[2] as f32, 0.0];
        Self {
            n_pixels,
            n_wavelengths: p.dye_base.len() as u32,
            _pad: [0; 2],
            pre: p.pretransform.map(v4),
            ginv: p.ginv.map(v4),
            cmy0: v4(p.cmy0),
            logrgb0: v4(p.logrgb0),
            x_hi: v4(p.x_hi),
            cast_r0: [p.cast_r.d_mid as f32, p.cast_r.a as f32, p.cast_r.b as f32, p.cast_r.u_lo as f32],
            cast_b0: [p.cast_b.d_mid as f32, p.cast_b.a as f32, p.cast_b.b as f32, p.cast_b.u_lo as f32],
            cast_hi: [p.cast_scale as f32, p.cast_r.u_hi as f32, p.cast_b.u_hi as f32, 0.0],
        }
    }
}

/// `convert_film.wgsl`'s spectra: per wavelength, the dyes and base, then
/// the light's weight.
#[cfg(feature = "wgpu-backend")]
fn convert_spectra_f32(p: &crate::ConvertGpuParams) -> Vec<f32> {
    p.dye_base
        .iter()
        .zip(&p.weights)
        .flat_map(|(d, w)| [d[0], d[1], d[2], d[3], w[0], w[1], w[2], 0.0])
        .map(|v| v as f32)
        .collect()
}

#[cfg(feature = "wgpu-backend")]
impl Signature {
    fn bytes(&mut self, v: &[u8]) {
        self.u64(v.len() as u64);
        self.0.extend_from_slice(v);
    }
    fn u64(&mut self, v: u64) {
        self.0.extend_from_slice(&v.to_le_bytes());
    }
    fn bool(&mut self, v: bool) {
        self.0.push(v as u8);
    }
    fn f32s(&mut self, v: &[f32]) {
        self.u64(v.len() as u64);
        v.iter().for_each(|x| self.0.extend_from_slice(&x.to_bits().to_le_bytes()));
    }
    fn f64s(&mut self, v: &[f64]) {
        self.u64(v.len() as u64);
        v.iter().for_each(|x| self.0.extend_from_slice(&x.to_bits().to_le_bytes()));
    }
}

#[cfg(feature = "wgpu-backend")]
struct CachedPipeline {
    bind_group_layout: wgpu::BindGroupLayout,
    pipeline: wgpu::ComputePipeline,
    /// `WORKGROUP_SIZE` the pipeline was built with; 0 for shaders with a
    /// fixed `@workgroup_size`.
    workgroup_size: u32,
}

#[cfg(feature = "wgpu-backend")]
impl WgpuBackend {
    pub fn new() -> Option<Self> {
        pollster::block_on(Self::new_async())
    }

    /// [`Self::new`] for browsers, where the adapter and device can only be
    /// awaited.
    pub async fn new_async() -> Option<Self> {
        // Metal on macOS, Vulkan everywhere else. DX12 is left out on purpose:
        // every Windows GPU that can run this well has Vulkan (NVIDIA and AMD
        // since 2012, Intel since Skylake), and a second Windows backend would
        // need its own shader compiler and golden calibration. Without Vulkan
        // the CPU engine renders instead. Browsers offer WebGPU.
        #[cfg(not(target_arch = "wasm32"))]
        let backends = wgpu::Backends::VULKAN | wgpu::Backends::METAL;
        #[cfg(target_arch = "wasm32")]
        let backends = wgpu::Backends::BROWSER_WEBGPU;
        let instance = wgpu::Instance::new(&wgpu::InstanceDescriptor {
            backends,
            ..Default::default()
        });

        // TODO(intel): on MacBook Pros with an Intel iGPU and an AMD dGPU this
        // picks the AMD GPU, which switches the discrete GPU on. Measure both
        // for speed and battery, and check large RAWs (e.g. 60 MP) fit the
        // 4 GB of VRAM on smaller Radeon Pro parts.
        let adapter = instance
            .request_adapter(&wgpu::RequestAdapterOptions {
                power_preference: wgpu::PowerPreference::HighPerformance,
                compatible_surface: None,
                force_fallback_adapter: false,
            })
            .await?;

        // The default `Limits` cap storage buffer bindings at 128 MB,
        // which a 6-channel ≥ 14 MP image exceeds (image_bytes =
        // width × height × 3 × 4). Bump every relevant limit up to the
        // adapter's hardware ceiling so we can render arbitrary
        // megapixel counts (within RAM).
        let adapter_info = adapter.get_info();
        #[cfg(any(target_os = "linux", target_os = "android"))]
        if adapter_info.device_type == wgpu::DeviceType::Cpu
            && std::env::var_os("SPEKTRAFILM_ALLOW_CPU_GPU").is_none()
        {
            tracing::warn!(adapter = adapter_info.name, "software Vulkan adapter; using the CPU engine");
            return None;
        }
        #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android"))]
        let capacity = crate::capacity::vulkan_limits(&adapter);
        #[cfg(target_arch = "wasm32")]
        let capacity = crate::capacity::browser_limits(&adapter);
        let adapter_limits = adapter.limits();
        let mut limits = wgpu::Limits::default();
        limits.max_storage_buffer_binding_size = adapter_limits.max_storage_buffer_binding_size;
        limits.max_buffer_size = adapter_limits.max_buffer_size;
        limits.max_compute_workgroups_per_dimension =
            adapter_limits.max_compute_workgroups_per_dimension;
        limits.max_bind_groups = adapter_limits.max_bind_groups.max(limits.max_bind_groups);
        // A browser shows a full-size frame as a texture (`Shown`).
        #[cfg(target_arch = "wasm32")]
        {
            limits.max_texture_dimension_2d = adapter_limits.max_texture_dimension_2d;
        }
        // Our per-pixel shaders use `@workgroup_size(1024)`; the default
        // Limits cap workgroup invocations at 256, so lift that here too.
        // Large images wrap the dispatch grid into y (`linear_dispatch_grid`)
        // to stay under the 65535-workgroups-per-dimension limit.
        limits.max_compute_invocations_per_workgroup =
            adapter_limits.max_compute_invocations_per_workgroup;
        limits.max_compute_workgroup_size_x = adapter_limits.max_compute_workgroup_size_x;
        limits.max_compute_workgroup_size_y = adapter_limits.max_compute_workgroup_size_y;
        limits.max_compute_workgroup_size_z = adapter_limits.max_compute_workgroup_size_z;
        // MAPPABLE_PRIMARY_BUFFERS lets the input/output STORAGE buffers also
        // be MAP_WRITE / MAP_READ, so they map directly for a zero-copy
        // upload/readback. On unified-memory GPUs this skips the slow
        // Private↔Shared staging blits (~0.5 GB/s) that otherwise dominate the
        // per-frame cost. No-op (falls back to the blit path) if unsupported.
        // Diagnostic override to exercise the dedicated upload/readback path
        // on integrated GPUs that normally map the primary image buffers.
        // TODO(intel): Intel iGPUs also report IntegratedGpu, so they take the
        // mapped path. Check it renders the same as SPEKTRAFILM_WGPU_FORCE_STAGING
        // there and is actually faster.
        // On Android mobile GPUs (Adreno/Mali), pure DEVICE_LOCAL storage
        // buffers keep full L2/UBWC caching and avoid KGSL host-mapped primary
        // storage bugs; preview readback uses compact RGBA8 staging anyway.
        let force_staging = match std::env::var("SPEKTRAFILM_WGPU_FORCE_STAGING").ok().as_deref() {
            Some("0") => false,
            Some(_) => true,
            None => cfg!(target_os = "android"),
        };
        let mut opt_feats =
            if adapter_info.device_type == wgpu::DeviceType::IntegratedGpu && !force_staging {
                wgpu::Features::MAPPABLE_PRIMARY_BUFFERS & adapter.features()
            } else {
                wgpu::Features::empty()
            };
        let cache_path = crate::pipeline_cache::DiskPipelineCache::path(&adapter_info)
            .filter(|_| adapter.features().contains(wgpu::Features::PIPELINE_CACHE));
        if cache_path.is_some() {
            opt_feats |= wgpu::Features::PIPELINE_CACHE;
        }
        let (device, queue) = adapter
            .request_device(
                &wgpu::DeviceDescriptor {
                    label: Some("spektrafilm"),
                    required_features: opt_feats,
                    required_limits: limits,
                    memory_hints: wgpu::MemoryHints::Performance,
                },
                None,
            )
            .await
            .ok()?;

        let device_lost = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        {
            let lost = device_lost.clone();
            device.set_device_lost_callback(move |reason, message| {
                if reason != wgpu::DeviceLostReason::Destroyed {
                    tracing::error!(?reason, %message, "wgpu device lost");
                    lost.store(true, std::sync::atomic::Ordering::Release);
                }
            });
            let lost = device_lost.clone();
            device.on_uncaptured_error(Box::new(move |error| {
                tracing::error!(?error, "wgpu uncaptured error");
                if matches!(error, wgpu::Error::OutOfMemory { .. } | wgpu::Error::Internal { .. }) {
                    lost.store(true, std::sync::atomic::Ordering::Release);
                }
            }));
        }

        let disk_pipeline_cache = cache_path
            .map(|path| crate::pipeline_cache::DiskPipelineCache::new(&device, path));

        let limits = device.limits();
        let hw_max = limits
            .max_compute_invocations_per_workgroup
            .min(limits.max_compute_workgroup_size_x);
        let env_cap = std::env::var("SPEKTRAFILM_WGPU_WORKGROUP_SIZE")
            .ok()
            .and_then(|v| v.parse::<u32>().ok());
        let max_workgroup_size = preferred_max_workgroup_size(&adapter_info, hw_max, env_cap);
        #[cfg(target_os = "macos")]
        let threadgroup_probe = metal_threadgroups::raw_device(&device).filter(|raw| {
            !metal_threadgroups::is_apple_gpu(raw)
                || std::env::var_os("SPEKTRAFILM_WGPU_PROBE_WORKGROUPS").is_some()
        });

        #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
        let film_cache_budget = film_cache_budget(&device, capacity.memory_budget);
        #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32")))]
        let film_cache_budget = film_cache_budget(&device, None);
        let mappable_primary = device.features().contains(wgpu::Features::MAPPABLE_PRIMARY_BUFFERS);
        #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
        tracing::info!(
            adapter = adapter_info.name,
            backend = ?adapter_info.backend,
            driver = adapter_info.driver,
            driver_info = adapter_info.driver_info,
            max_workgroup_size,
            mappable_primary,
            max_storage_buffer_binding_size = capacity.max_binding,
            max_buffer_size = capacity.max_buffer,
            memory_budget_mib = capacity.memory_budget.map(|b| b >> 20),
            film_cache_budget,
            "wgpu backend initialized"
        );
        #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32")))]
        tracing::info!(
            adapter = adapter_info.name,
            backend = ?adapter_info.backend,
            max_workgroup_size,
            mappable_primary,
            max_storage_buffer_binding_size = adapter_limits.max_storage_buffer_binding_size,
            max_buffer_size = adapter_limits.max_buffer_size,
            film_cache_budget,
            "wgpu backend initialized"
        );

        Some(Self {
            device,
            queue,
            pipeline_cache: std::sync::Mutex::new(std::collections::HashMap::new()),
            disk_pipeline_cache,
            #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
            capacity,
            max_workgroup_size,
            #[cfg(target_os = "macos")]
            threadgroup_probe,
            image_pool: ImagePool::default(),
            tc_lut_cache: std::sync::Mutex::new(None),
            resident_inputs: std::sync::Mutex::new(Vec::new()),
            #[cfg(target_arch = "wasm32")]
            transient: std::sync::Mutex::new(Vec::new()),
            // SPEKTRAFILM_DIFFUSION_GRID_BUDGET (bytes) tries a limit natively.
            diffusion_grid_budget: std::sync::atomic::AtomicU64::new(
                std::env::var("SPEKTRAFILM_DIFFUSION_GRID_BUDGET").ok().and_then(|v| v.parse().ok()).unwrap_or(0),
            ),
            film_cache: std::sync::Mutex::new(Vec::new()),
            film_cache_budget,
            film_cache_hits: std::sync::atomic::AtomicU64::new(0),
            glare_cache: std::sync::Mutex::new(Vec::new()),
            glare_cache_budget: std::sync::atomic::AtomicU64::new(GLARE_CACHE_FIELD_BYTES),
            glare_cache_hits: std::sync::atomic::AtomicU64::new(0),
            device_lost,
            #[cfg(target_arch = "wasm32")]
            canvas: std::sync::Mutex::new(None),
            #[cfg(target_arch = "wasm32")]
            instance,
            #[cfg(target_arch = "wasm32")]
            adapter,
        })
    }

    /// True if the device has reported a loss, internal/OOM error, or timed out.
    pub fn is_device_lost(&self) -> bool {
        self.device_lost.load(std::sync::atomic::Ordering::Acquire)
    }

    /// `WORKGROUP_SIZE` for `shader_source`: its default, lowered to the
    /// largest power of two this GPU runs for the compiled pipeline. 0 for
    /// shaders with a fixed `@workgroup_size`, which are only checked.
    ///
    /// Apple GPUs run every default (grain.wgsl already asks for 256), so
    /// only other GPUs are queried, once per pipeline.
    // TODO(intel): on Intel (Iris/UHD) and AMD Radeon Macs, run with
    // RUST_LOG=spektrafilm_gpu=debug and record which shaders are lowered,
    // check none of the fixed-size shaders warn, and compare a render with
    // Apple silicon's.
    fn workgroup_size(&self, shader_source: &str, entries: &[wgpu::BindGroupLayoutEntry]) -> u32 {
        let floor_pow2 = |n: u32| 1u32 << (31 - n.max(1).leading_zeros());
        let declared = declared_workgroup_size(shader_source);
        #[cfg_attr(not(target_os = "macos"), allow(unused_mut))]
        let mut size = declared.map_or(0, |d| floor_pow2(d.min(self.max_workgroup_size)));
        #[cfg(target_os = "macos")]
        if let Some(device) = &self.threadgroup_probe {
            let query = |size: Option<u32>| {
                metal_threadgroups::max_threads(device, shader_source, entries, size)
                    .unwrap_or_else(|error| {
                        // Unexpected; a 64-thread group runs on every Mac GPU.
                        tracing::warn!(%error, "could not query the Metal threadgroup limit");
                        64
                    })
            };
            if declared.is_none() {
                let threads = fixed_workgroup_threads(shader_source).unwrap_or(1);
                let limit = query(None);
                tracing::debug!(threads, limit, "Metal threadgroup limit");
                if threads > limit {
                    tracing::warn!(
                        threads,
                        limit,
                        "fixed workgroup exceeds the GPU's limit; its dispatches may be dropped"
                    );
                }
                return 0;
            }
            // The limit is of the pipeline specialized to `size`, so step
            // down until the specialization that will be built fits.
            loop {
                let limit = query(Some(size));
                tracing::debug!(size, limit, "Metal threadgroup limit");
                if size <= limit || size == 1 {
                    break;
                }
                size = floor_pow2(limit.min(size / 2));
            }
        }
        #[cfg(not(target_os = "macos"))]
        let _ = entries;
        size
    }

    /// Compile `shader_source`'s `main` with one bind group of `entries`,
    /// setting its `WORKGROUP_SIZE` override if it has one.
    fn build_pipeline(
        &self,
        shader_source: &'static str,
        entries: &[wgpu::BindGroupLayoutEntry],
    ) -> CachedPipeline {
        // SAFETY: `relaxed_loop_bounding` shaders' loops all have finite
        // bounds; buffer and array accesses stay bounds-checked.
        let shader = unsafe {
            self.device.create_shader_module_trusted(
                wgpu::ShaderModuleDescriptor {
                    label: Some("compute_shader"),
                    source: wgpu::ShaderSource::Wgsl(Cow::Borrowed(shader_source)),
                },
                wgpu::ShaderRuntimeChecks {
                    bounds_checks: true,
                    force_loop_bounding: !relaxed_loop_bounding(shader_source),
                },
            )
        };
        let bind_group_layout =
            self.device
                .create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
                    label: Some("compute_layout"),
                    entries,
                });
        let pipeline_layout = self
            .device
            .create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
                label: Some("compute_pipeline_layout"),
                bind_group_layouts: &[&bind_group_layout],
                push_constant_ranges: &[],
            });
        let workgroup_size = self.workgroup_size(shader_source, entries);
        let constants: std::collections::HashMap<String, f64> = if workgroup_size > 0 {
            [("WORKGROUP_SIZE".to_string(), workgroup_size as f64)].into()
        } else {
            Default::default()
        };
        let pipeline = self
            .device
            .create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
                label: Some("compute_pipeline"),
                layout: Some(&pipeline_layout),
                module: &shader,
                entry_point: Some("main"),
                compilation_options: wgpu::PipelineCompilationOptions {
                    constants: &constants,
                    // naga zeroes workgroup memory from one invocation per
                    // workgroup, which made the tiled blurs several times
                    // slower. Every shader writes what it reads there first.
                    zero_initialize_workgroup_memory: false,
                },
                cache: self.disk_pipeline_cache.as_ref().map(|c| &c.cache),
            });
        if let Some(cache) = &self.disk_pipeline_cache {
            cache.mark_dirty();
        }
        CachedPipeline {
            bind_group_layout,
            pipeline,
            workgroup_size,
        }
    }

    /// Get or compile + cache a pipeline keyed by shader source pointer.
    /// All shader sources come from `include_str!` so the pointer is stable.
    fn get_or_compile_pipeline<F>(
        &self,
        shader_source: &'static str,
        layout_entries_fn: F,
    ) -> std::sync::MutexGuard<'_, std::collections::HashMap<usize, CachedPipeline>>
    where
        F: FnOnce() -> Vec<wgpu::BindGroupLayoutEntry>,
    {
        let key = shader_source.as_ptr() as usize;
        let mut cache = self.pipeline_cache.lock().unwrap();
        if !cache.contains_key(&key) {
            let pipeline = self.build_pipeline(shader_source, &layout_entries_fn());
            cache.insert(key, pipeline);
        }
        cache
    }

    /// Generic GPU compute dispatch helper.
    ///
    /// `shader_source` must be a `'static str` (typically from `include_str!`) so
    /// the cache can key by pointer identity.
    fn dispatch_compute(
        &self,
        shader_source: &'static str,
        bindings: &[GpuBuffer],
        n_pixels: u32,
        output_idx: usize,
    ) -> Vec<f32> {
        let t_start = web_time::Instant::now();
        let layout_entries: Vec<wgpu::BindGroupLayoutEntry> = bindings
            .iter()
            .enumerate()
            .map(|(i, b)| wgpu::BindGroupLayoutEntry {
                binding: i as u32,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty: b.binding_type,
                    has_dynamic_offset: false,
                    min_binding_size: None,
                },
                count: None,
            })
            .collect();
        let entries_for_compile = layout_entries.clone();
        let cache = self.get_or_compile_pipeline(shader_source, || entries_for_compile);
        let key = shader_source.as_ptr() as usize;
        let cached = cache.get(&key).expect("pipeline just inserted");
        let pipeline = &cached.pipeline;
        let bind_group_layout = &cached.bind_group_layout;
        let t_compile = t_start.elapsed();

        // Create GPU buffers
        let gpu_buffers: Vec<wgpu::Buffer> = bindings
            .iter()
            .map(|b| {
                self
                    .create_buffer_init(&wgpu::util::BufferInitDescriptor {
                        label: Some("buffer"),
                        contents: &b.data,
                        usage: b.usage,
                    })
            })
            .collect();

        let bind_entries: Vec<wgpu::BindGroupEntry> = gpu_buffers
            .iter()
            .enumerate()
            .map(|(i, buf)| wgpu::BindGroupEntry {
                binding: i as u32,
                resource: buf.as_entire_binding(),
            })
            .collect();

        let bind_group = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("compute_bind_group"),
            layout: &bind_group_layout,
            entries: &bind_entries,
        });

        // Readback buffer
        let output_size = bindings[output_idx].data.len() as u64;
        let readback = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("readback"),
            size: output_size,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        // Dispatch

        let mut encoder = self.device.create_command_encoder(&Default::default());
        {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("compute_pass"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&pipeline);
            pass.set_bind_group(0, &bind_group, &[]);
            dispatch_linear(&mut pass, n_pixels, cached.workgroup_size);
        }
        encoder.copy_buffer_to_buffer(&gpu_buffers[output_idx], 0, &readback, 0, output_size);
        self.queue.submit(Some(encoder.finish()));

        // Read back
        let slice = readback.slice(..);
        let (tx, rx) = std::sync::mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |r| {
            tx.send(r).unwrap();
        });
        self.device.poll(wgpu::Maintain::Wait);
        rx.recv().unwrap().unwrap();

        let data = slice.get_mapped_range();
        let result: Vec<f32> = bytemuck::cast_slice(&data).to_vec();
        drop(data);
        readback.unmap();
        let _t_total = t_start.elapsed();
        let _ = t_compile;
        result
    }

    /// Blur `img` with every sigma in `sigmas` on the GPU, like the CPU's
    /// `gaussian_blur` (`gaussian_blur_channel` per channel: FIR with
    /// `radius = int(3σ + 0.5)` below σ = 3, the recursive filter above).
    /// One upload, one command buffer, one readback per sigma.
    pub fn gaussian_blur_multi_gpu(&self, img: &ImageBuf, sigmas: &[f32]) -> Vec<ImageBuf> {
        assert!(!sigmas.is_empty(), "gaussian_blur_multi_gpu: empty sigmas");
        let (w, h) = (img.width, img.height);
        let img_bytes = (w as u64) * (h as u64) * 3 * 4;
        let make_buf = |label: &str| {
            self.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: img_bytes,
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::COPY_SRC,
                mapped_at_creation: false,
            })
        };
        let buf_in = make_buf("blur_multi_in");
        let buf_mid = make_buf("blur_multi_mid");
        let buf_out = make_buf("blur_multi_out");
        self.queue.write_buffer(&buf_in, 0, bytemuck::cast_slice(&scalars_to_f32(&img.data)));
        // One readback per sigma: a single combined buffer could exceed the
        // per-buffer limit at large sizes.
        let readbacks: Vec<_> = (0..sigmas.len())
            .map(|i| {
                self.device.create_buffer(&wgpu::BufferDescriptor {
                    label: Some(&format!("blur_multi_readback_{i}")),
                    size: img_bytes,
                    usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                    mapped_at_creation: false,
                })
            })
            .collect();
        let mut encoder = self.device.create_command_encoder(&Default::default());
        let mut blurs = Vec::with_capacity(sigmas.len());
        for (i, &sigma) in sigmas.iter().enumerate() {
            if sigma > 0.0 {
                let blur = build_ref_blur(&self.device, self, w, h, &buf_in, &buf_mid, &buf_out, [sigma; 3], [1.0; 3], false, "blur_multi");
                blur.encode(&mut encoder);
                blurs.push(blur);
                encoder.copy_buffer_to_buffer(&buf_out, 0, &readbacks[i], 0, img_bytes);
            } else {
                encoder.copy_buffer_to_buffer(&buf_in, 0, &readbacks[i], 0, img_bytes);
            }
        }
        self.queue.submit(Some(encoder.finish()));
        for rb in &readbacks {
            rb.slice(..).map_async(wgpu::MapMode::Read, |r| r.unwrap());
        }
        self.device.poll(wgpu::Maintain::Wait);
        readbacks
            .iter()
            .map(|rb| {
                let out: Vec<f32> = bytemuck::cast_slice(&rb.slice(..).get_mapped_range()).to_vec();
                rb.unmap();
                ImageBuf::from_data(w, h, f32_to_scalars(out))
            })
            .collect()
    }

    /// The grain passes alone on a density image (the film chain's step 3c),
    /// for tests that check the GPU grain's statistics against the CPU's.
    pub fn run_grain(&self, density: &ImageBuf, gp: &crate::GrainGpuParams) -> ImageBuf {
        let (w, h) = (density.width, density.height);
        let bytes = density.pixel_count() as u64 * 12;
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        let den = self.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("grain_density"),
            contents: bytemuck::cast_slice(&scalars_to_f32(&density.data)),
            usage,
        });
        let scratch: Vec<_> = (0..3)
            .map(|_| {
                self.device.create_buffer(&wgpu::BufferDescriptor {
                    label: Some("grain_scratch"),
                    size: bytes,
                    usage,
                    mapped_at_creation: false,
                })
            })
            .collect();
        let readback = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("grain_readback"),
            size: bytes,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let state = build_grain_state(&self.device, gp, w, h, None, None, &den, &scratch[0], &scratch[1], &scratch[2], self);
        let mut encoder = self.device.create_command_encoder(&Default::default());
        state.encode_passes(&mut encoder);
        encoder.copy_buffer_to_buffer(&den, 0, &readback, 0, bytes);
        self.queue.submit(Some(encoder.finish()));
        let slice = readback.slice(..);
        slice.map_async(wgpu::MapMode::Read, |r| r.unwrap());
        self.device.poll(wgpu::Maintain::Wait);
        let out: Vec<f32> = bytemuck::cast_slice(&slice.get_mapped_range()).to_vec();
        ImageBuf::from_data(w, h, f32_to_scalars(out))
    }

    /// GPU-resident pipeline: runs the front pass (tc LUT lookup),
    /// highlight boost, camera diffusion/lens blur,
    /// halation, density curves, DIR, grain, print spectral, enlarger
    /// diffusion, scan spectral, glare, gamut compression, scanner lens blur,
    /// and unsharp as a single command buffer with ping-pong image storage.
    /// Only one upload at the start and one readback at the end.
    pub fn run_film_chain(&self, p: &crate::FilmChainParams<'_>) -> ImageBuf {
        match self.start_film_chain(p, crate::ChainOutput::Scan, Box::new(|| {})).finish() {
            crate::ChainResult::Scan(image) => image,
            _ => unreachable!("a scan was asked for"),
        }
    }

    /// [`Self::run_film_chain`] up to the readback, made into `output`:
    /// submits the chain and starts mapping its output, calling `on_mapped`
    /// once [`FilmChainReadback::finish`] can read it without waiting.
    pub fn start_film_chain(
        &self,
        p: &crate::FilmChainParams<'_>,
        output: crate::ChainOutput,
        on_mapped: Box<dyn FnOnce() + Send>,
    ) -> FilmChainReadback {
        let t_start = web_time::Instant::now();
        // Pull all references into locals so the existing body below
        // doesn't need a rewrite — only the param sources change.
        let image = p.image;
        let film_log_exposure = p.film_log_exposure;
        let film_density_curves_normalized = p.film_density_curves_normalized;
        let film_channel_density = p.film_channel_density;
        let film_base_density = p.film_base_density;
        let print_illuminant = p.print_illuminant;
        let print_sensitivity = p.print_sensitivity;
        let print_normalization_factor = p.print_normalization_factor;
        let print_log_exposure = p.print_log_exposure;
        let print_density_curves = p.print_density_curves;
        let preflash = p.preflash;
        let print_channel_density = p.print_channel_density;
        let print_base_density = p.print_base_density;
        let viewing_illuminant = p.viewing_illuminant;
        let scan_normalization = p.scan_normalization;
        let scan_xyz_to_rgb = p.scan_xyz_to_rgb;

        let n_pixels = image.pixel_count() as u32;
        let img_bytes = n_pixels as usize * 3 * 4;

        // The film side kept from an earlier chain with the same inputs
        // (`kept_film`): the stages up to grain are skipped and print spectral
        // (or the film scan) reads it instead of buf_a. Otherwise `film_store`
        // is where this chain's film side is kept, copied from buf_a.
        let (kept_film, film_store) = self.film_cache_lookup(p, img_bytes as u64);
        let film_side = kept_film.is_none();

        // Effects share up to two full-image scratch buffers. Plan these
        // before taking the pool: a render already too large to retain must
        // evict old sizes BEFORE allocating its buffers, not after its peak.
        let skip_print = p.scan_film || p.lab_scan.is_some();
        let scratch_count = if film_side
            && (p.dir_couplers.is_some() || p.halation.is_some() || p.grain.is_some())
        {
            2
        } else if p.glare.is_some()
            || (film_side && p.diffusion.is_some())
            || (!skip_print && p.enlarger_diffusion.is_some())
        {
            1
        } else {
            0
        };
        // Ping-pong image buffers (each holds H*W*3 f32 values), the last
        // render's in browsers (see `ImagePool`).
        let minimum_bytes = img_bytes as u64 * (2 + scratch_count as u64);
        let mut images = self.image_pool.take((image.width, image.height), minimum_bytes);
        let mut make_img_buf = |label: &str| {
            images.buffer(
                &self.device,
                label,
                img_bytes as u64,
                wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::COPY_SRC,
            )
        };
        let mappable = self
            .device
            .features()
            .contains(wgpu::Features::MAPPABLE_PRIMARY_BUFFERS);

        // buf_a is the input/ping-pong buffer. The dominant per-frame cost was
        // the input upload: `queue.write_buffer` stages CPU→GPU through a slow
        // (~0.5 GB/s) blit on this unified-memory GPU. With
        // MAPPABLE_PRIMARY_BUFFERS we create buf_a already mapped (MAP_WRITE)
        // and memcpy the input straight into its (shared) memory — no staging.
        let input_f32 = || input_scalars_to_f32(&image.data, p.input_matrix);
        // A keyed input stays uploaded for the next chain with its key, and
        // is copied to buf_a on the GPU first thing (see `input_copy`).
        let mut resident_input = None;
        let buf_a = if !film_side {
            // A kept film side needs no input.
            make_img_buf("img_a")
        } else if mappable {
            let buf = self.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some("img_a"),
                size: img_bytes as u64,
                usage: wgpu::BufferUsages::STORAGE
                    | wgpu::BufferUsages::COPY_DST
                    | wgpu::BufferUsages::COPY_SRC
                    | wgpu::BufferUsages::MAP_WRITE,
                mapped_at_creation: true,
            });
            {
                let mut mapped = buf.slice(..).get_mapped_range_mut();
                write_input_f32(
                    bytemuck::cast_slice_mut(&mut mapped),
                    &image.data,
                    p.input_matrix,
                );
            }
            buf.unmap();
            buf
        } else if let Some(key) = p.image_key {
            resident_input = Some(self.resident_input(key, img_bytes as u64, || input_f32()));
            make_img_buf("img_a")
        } else {
            let buf = make_img_buf("img_a");
            self.queue
                .write_buffer(&buf, 0, bytemuck::cast_slice(&input_f32()));
            buf
        };

        // buf_b holds the final RGB. With MAPPABLE_PRIMARY_BUFFERS we add
        // MAP_READ only when reading back Scan directly; Rgba8/Present use
        // their own compact readback/canvas path and let buf_b stay unmapped.
        let buf_b = if mappable && output == crate::ChainOutput::Scan {
            self.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some("img_b"),
                size: img_bytes as u64,
                usage: wgpu::BufferUsages::STORAGE
                    | wgpu::BufferUsages::COPY_DST
                    | wgpu::BufferUsages::COPY_SRC
                    | wgpu::BufferUsages::MAP_READ,
                mapped_at_creation: false,
            })
        } else {
            make_img_buf("img_b")
        };

        // Static (LUT) buffers — uploaded once.
        let mk_storage = |label: &str, bytes: &[u8]| {
            self
                .create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(label),
                    contents: bytes,
                    usage: wgpu::BufferUsages::STORAGE,
                })
        };
        let mk_uniform = |label: &str, bytes: &[u8]| {
            self
                .create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some(label),
                    contents: bytes,
                    usage: wgpu::BufferUsages::UNIFORM,
                })
        };

        // ── Pre-compute every static GPU-side buffer ─────────────────────
        // Filming density curves — already normalized by caller.
        let film_log_exp_f32: Vec<f32> = film_log_exposure.iter().map(|&v| v as f32).collect();
        let film_curves_f32: Vec<f32> = film_density_curves_normalized
            .iter()
            .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
            .collect();
        let film_log_exp_buf = mk_storage("film_log_exp", bytemuck::cast_slice(&film_log_exp_f32));
        let film_curves_buf = mk_storage("film_curves", bytemuck::cast_slice(&film_curves_f32));

        // Film spectral data (for printing pass), pre-folded into uniform taps.
        let n_print_wl = film_channel_density
            .len()
            .min(print_illuminant.len())
            .min(print_sensitivity.len());
        let print_taps = build_spectral_taps(
            film_channel_density,
            film_base_density,
            print_illuminant,
            |wl| print_sensitivity[wl],
            n_print_wl,
        );

        // Print density curves (RAW, no normalization for print path).
        let print_log_exp_f32: Vec<f32> = print_log_exposure.iter().map(|&v| v as f32).collect();
        let print_curves_f32: Vec<f32> = print_density_curves
            .iter()
            .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
            .collect();
        let print_log_exp_buf =
            mk_storage("print_log_exp", bytemuck::cast_slice(&print_log_exp_f32));
        let print_curves_buf = mk_storage("print_curves", bytemuck::cast_slice(&print_curves_f32));

        // Spectral dye-density data for the scanning pass. For scan_film we
        // scan the developed film directly, so feed the film's spectral
        // densities; otherwise the print's. (print_spectral uses
        // sensitivity, not these — this buffer feeds only scan_spectral.)
        let use_film_for_scan =
            p.scan_film || p.lab_scan.as_ref().is_some_and(|l| l.is_slide);
        let (scan_cd_src, scan_bd_src): (&[[f64; 3]], &[f64]) = if use_film_for_scan {
            (film_channel_density, film_base_density)
        } else {
            (print_channel_density, print_base_density)
        };
        let n_scan_wl = scan_cd_src
            .len()
            .min(viewing_illuminant.len())
            .min(spektrafilm_math::spectral::N_WAVELENGTHS);
        let scan_taps = build_spectral_taps(
            scan_cd_src,
            scan_bd_src,
            viewing_illuminant,
            |wl| [
                spektrafilm_math::spectral::CMF_X_F64[wl],
                spektrafilm_math::spectral::CMF_Y_F64[wl],
                spektrafilm_math::spectral::CMF_Z_F64[wl],
            ],
            n_scan_wl,
        );

        // ── Param structs ────────────────────────────────────────────────
        // Front pass (tc LUT lookup).
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct FrontParams {
            width: u32,
            height: u32,
            lut_size: u32,
            _pad: u32,
            col0: [f32; 4],
            col1: [f32; 4],
            col2: [f32; 4],
        }
        let (m, front_lut_size, guard) = match &p.front {
            crate::FrontPass::Hanatos2025 {
                tc_lut,
                rgb_to_adapted_xyz,
                guard,
            } => (rgb_to_adapted_xyz, tc_lut.size as u32, *guard),
            // The convert pass has its own params (below).
            crate::FrontPass::ConvertFilm(_) => (&IDENTITY3, 0, false),
        };
        let front_params = FrontParams {
            width: image.width,
            height: image.height,
            lut_size: front_lut_size,
            _pad: 0,
            col0: [m[0][0] as f32, m[1][0] as f32, m[2][0] as f32, 0.0],
            col1: [m[0][1] as f32, m[1][1] as f32, m[2][1] as f32, 0.0],
            col2: [m[0][2] as f32, m[1][2] as f32, m[2][2] as f32, 0.0],
        };
        let front_params_buf = mk_uniform("front_params", bytemuck::bytes_of(&front_params));
        // The spectral boundary guard rewrites input outside the xy triangle
        // in place on buf_a before the front pass, which stays upstream's
        // arithmetic.
        let guard_params_buf = guard.then(|| {
            mk_uniform("guard_params", bytemuck::bytes_of(&SpectralGuardParams::new(n_pixels, m)))
        });

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct DensityParams {
            width: u32,
            height: u32,
            k: u32,
            uniform_grid: u32,
            gamma_inv: [f32; 3],
            _pad: f32,
        }

        let has_enlarger_diffusion = p.enlarger_diffusion.is_some();
        let print_exposure_scale = p.print_exposure_scale as f32;
        // CPU order: (raw × factor + preflash) × print_exposure × bw. Without
        // enlarger diffusion the exposure scale is folded into the shader's
        // normalization, so the preflash must carry it too.
        let (print_norm_for_shader, preflash_scale) =
            if has_enlarger_diffusion && print_exposure_scale != 0.0 {
                ((print_normalization_factor / p.print_exposure_scale) as f32, 1.0)
            } else {
                (print_normalization_factor as f32, p.print_exposure_scale)
            };
        let print_params_bytes = pack_print_params(
            image.width,
            image.height,
            print_norm_for_shader,
            preflash.map(|v| (v * preflash_scale) as f32),
            p.light_mask.is_some() && !skip_print,
            &print_taps,
        );
        let print_params_buf = mk_uniform("print_params", &print_params_bytes);
        // Dodging and burning: one multiplier per pixel, or a placeholder
        // the shaders don't read.
        if let Some(light) = p.light_mask {
            assert_eq!(light.len(), n_pixels as usize, "one light value per pixel");
        }
        let light_buf = mk_storage("light_mask", bytemuck::cast_slice(p.light_mask.unwrap_or(&[1.0])));

        let print_density_params = DensityParams {
            width: image.width,
            height: image.height,
            k: print_log_exposure.len() as u32,
            uniform_grid: density_grid_mode(print_log_exposure, [1.0; 3]),
            gamma_inv: [1.0; 3],
            _pad: 0.0,
        };
        let print_density_params_buf = mk_uniform(
            "print_dens_params",
            bytemuck::bytes_of(&print_density_params),
        );

        let s = scan_xyz_to_rgb;
        // B&W/slide luminance remap (m, q); z=1 enables it in the shader.
        // w=1 skips the shader's [0,1] clamp: glare, gamut compression and
        // the scanner unsharp mask see the unclamped scan RGB, as on the CPU
        // and upstream, and the output stays unclamped like theirs.
        let bw = match p.bw_xyz_remap {
            Some((m, q)) => [m as f32, q as f32, 1.0, 1.0],
            None => [1.0, 0.0, 0.0, 1.0],
        };
        let scan_params_bytes = pack_scan_params(
            image.width,
            image.height,
            scan_normalization as f32,
            [s[0][0] as f32, s[1][0] as f32, s[2][0] as f32, 0.0],
            [s[0][1] as f32, s[1][1] as f32, s[2][1] as f32, 0.0],
            [s[0][2] as f32, s[1][2] as f32, s[2][2] as f32, 0.0],
            bw,
            &scan_taps,
        );
        let scan_params_buf = mk_uniform("scan_params", &scan_params_bytes);

        // ── Pre-compile pipelines (cached after first call) ──────────────
        // Each shader's bindings layout is fixed and known here.
        let density_pipe = self.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let print_pipe = self.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Storage { read_only: true },
            ],
        );
        let scan_pipe = self.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );

        // ── Build bind groups (per dispatch, but no buffer creation) ─────

        // Front pass: params + rgb_in + tc_lut + raw_out. The tc_lut buffer
        // rides along in the tuple to outlive the encoder.
        let (front_pipe, bg_front, _front_tc_lut) = match &p.front {
            crate::FrontPass::Hanatos2025 { tc_lut, .. } => {
                let tc_lut_buf = self.tc_lut_buffer(tc_lut);
                let pipe = self.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
                    &[
                        wgpu::BufferBindingType::Uniform,
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: false },
                    ],
                );
                let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
                    label: Some("bg_hanatos"),
                    layout: &pipe.layout,
                    entries: &[
                        wgpu::BindGroupEntry {
                            binding: 0,
                            resource: front_params_buf.as_entire_binding(),
                        },
                        wgpu::BindGroupEntry {
                            binding: 1,
                            resource: buf_a.as_entire_binding(),
                        }, // rgb_in
                        wgpu::BindGroupEntry {
                            binding: 2,
                            resource: tc_lut_buf.as_entire_binding(),
                        },
                        wgpu::BindGroupEntry {
                            binding: 3,
                            resource: buf_b.as_entire_binding(),
                        }, // raw_out
                    ],
                });
                (pipe, bg, tc_lut_buf)
            }
            crate::FrontPass::ConvertFilm(convert) => {
                let spectra = convert_spectra_f32(convert);
                let spectra_buf = mk_storage("convert_spectra", bytemuck::cast_slice(&spectra));
                let params_buf = mk_uniform(
                    "convert_params",
                    bytemuck::bytes_of(&ConvertParams::new(n_pixels, convert)),
                );
                let pipe = self.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/convert_film.wgsl"),
                    &[
                        wgpu::BufferBindingType::Uniform,
                        wgpu::BufferBindingType::Storage { read_only: true },
                        wgpu::BufferBindingType::Storage { read_only: false },
                    ],
                );
                // In place on buf_a: scan RGB in, film density out, where
                // the film side leaves its density for print spectral.
                let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
                    label: Some("bg_convert_film"),
                    layout: &pipe.layout,
                    entries: &[
                        wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 1, resource: spectra_buf.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 2, resource: buf_a.as_entire_binding() },
                    ],
                });
                (pipe, bg, spectra_buf)
            }
        };
        let converting = matches!(p.front, crate::FrontPass::ConvertFilm(_));
        let guard_pass = guard_params_buf.as_ref().map(|params| {
            let pipe = self.cached_pipeline(
                SPECTRAL_GUARD_WGSL,
                &[wgpu::BufferBindingType::Uniform, wgpu::BufferBindingType::Storage { read_only: false }],
            );
            let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("bg_spectral_guard"),
                layout: &pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: buf_a.as_entire_binding() },
                ],
            });
            (pipe, bg)
        });
        // The developed film density, the print's (or the film scan's) input.
        let film_density = kept_film.as_ref().unwrap_or(&buf_a);
        let bg_print = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("bg_print"),
            layout: &print_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: print_params_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: film_density.as_entire_binding(),
                }, // density_cmy
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: buf_b.as_entire_binding(),
                }, // log_raw_print
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: light_buf.as_entire_binding(),
                }, // dodging and burning
            ],
        });
        let bg_density_print = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("bg_density_print"),
            layout: &density_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: print_density_params_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: buf_b.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: print_log_exp_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: print_curves_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 4,
                    resource: buf_a.as_entire_binding(),
                },
            ],
        });
        let bg_scan = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("bg_scan"),
            layout: &scan_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: scan_params_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: if use_film_for_scan { film_density } else { &buf_a }.as_entire_binding(),
                }, // density_print, or the film's
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: buf_b.as_entire_binding(),
                }, // final rgb
            ],
        });


        // Effects execute sequentially in separate compute passes. Share their
        // full-image storage, but keep every input/output of a dispatch distinct.
        // See docs/memory-scratch-reuse.md for the pass/lifetime table.
        // This pool is per-render: no full images enter the backend cache.
        let scratch: Vec<_> = (0..scratch_count)
            .map(|i| make_img_buf(&format!("effect_scratch_{i}")))
            .collect();

        // Readback buffer (for the final image only) — only needed when we
        // can't map buf_b directly. Skipping it on the mappable path also
        // avoids allocating a second full-image buffer per frame.
        let readback = (!mappable && output == crate::ChainOutput::Scan).then(|| {
            images.buffer(
                &self.device,
                "readback",
                img_bytes as u64,
                wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            )
        });

        // ── Halation auxiliary buffers + bind groups (only if active) ────
        // The two ping-pong buffers are reused as blur input/mid; shared
        // `buf_c` and `buf_d` hold the scatter outputs and the halation
        // accumulator. None of this is touched when `p.halation` is `None`.
        let halation_state = p.halation.as_ref().filter(|_| film_side).map(|hp| {
            build_halation_state(
                &self.device,
                hp,
                image.width,
                image.height,
                &buf_a,
                &buf_b,
                &scratch,
                self,
            )
        });

        // ── Highlight boost state ────────────────────────────────────────
        // Runs on raw film exposure immediately after the front pass.
        let highlight_state = p
            .highlight_boost
            .as_ref()
            .filter(|_| film_side)
            .map(|hp| build_highlight_boost_state(&self.device, hp, n_pixels, &buf_b, self));

        // ── Camera diffusion filter state ────────────────────────────────
        // Applied on the raw film exposure (buf_b) right after hanatos and
        // before halation, matching the CPU filming order.
        let diffusion_state = p.diffusion.as_ref().filter(|_| film_side).map(|plan| {
            build_diffusion_state(
                &self.device,
                plan,
                image.width,
                image.height,
                &buf_b,
                &scratch,
                &mut |label, bytes| images.buffer(&self.device, &format!("camera_{label}"), bytes, wgpu::BufferUsages::STORAGE),
                self,
            )
        });

        let camera_lens_blur_state = p.camera_lens_blur_px.filter(|_| film_side).and_then(|sigma| {
            (sigma > 0.0).then(|| {
                build_simple_blur_state(
                    &self.device,
                    sigma,
                    image.width,
                    image.height,
                    &buf_b,
                    &buf_a,
                    "camera_lens",
                    self,
                )
            })
        });

        let usm_sums_crop = match output {
            crate::ChainOutput::GrainUsmSums { crop_x, crop_y, crop_w, crop_h } => {
                Some((crop_x, crop_y, crop_w, crop_h))
            }
            _ => None,
        };
        let sums_only = usm_sums_crop.is_some();

        // ── Unsharp mask state ───────────────────────────────────────────
        // Blurs buf_b → buf_a (rows) and folds `(1+amount)*buf_b - amount*blur`
        // into the vertical pass in place on buf_b (Row #6b) — zero scratch buffers.
        let unsharp_state = p.unsharp.as_ref().filter(|_| !sums_only).map(|up| {
            build_unsharp_state(
                &self.device,
                up,
                image.width,
                image.height,
                &buf_a,
                &buf_b,
                self,
            )
        });

        // ── Glare state ──────────────────────────────────────────────────
        // Applied in place on buf_b (the scan_spectral output) just before
        // readback. Generates per-pixel lognormal noise into a scratch
        // buffer, optionally blurs it, then adds `g * rgb_offset[c]` to
        // the image. When output gamut compression follows, the additive
        // apply is fused directly into `gamut_compress.wgsl` (saving one
        // full-frame read/write of buf_b).
        let fuse_glare_into_gamut = !sums_only && p.glare.is_some() && p.gamut.is_some();
        let glare_state = p.glare.as_ref().filter(|_| !sums_only).map(|gp| {
            build_glare_state_fused(
                &self.device,
                gp,
                image.width,
                image.height,
                p.tile_origin,
                &buf_a,
                &buf_b,
                &scratch,
                fuse_glare_into_gamut,
                self,
            )
        });

        // ── Output gamut compression state ───────────────────────────────
        // Single per-pixel dispatch in place on buf_b, after glare and
        // before unsharp (the CPU scanning order). The C_max table is
        // baked once at pipeline construction; only the upload happens here.
        let gamut_state = p
            .gamut
            .as_ref()
            .filter(|_| !sums_only)
            .map(|gp| {
                let fused_glare = glare_state.as_ref().and_then(GlareState::fused_apply_source);
                build_gamut_state_fused(&self.device, gp, &buf_b, n_pixels, fused_glare, self)
            });

        let scanner_lens_blur_state = p.scanner_lens_blur_px.filter(|_| !sums_only).and_then(|sigma| {
            (sigma > 0.0).then(|| {
                build_simple_blur_state(
                    &self.device,
                    sigma,
                    image.width,
                    image.height,
                    &buf_b,
                    &buf_a,
                    "scanner_lens",
                    self,
                )
            })
        });

        // ── Colour noise reduction state ─────────────────────────────────
        // In place on buf_b after the scanner lens blur, before unsharp.
        // Its two grids are a fraction of the image (see ChromaDenoiseParams).
        let chroma_denoise_state = p.chroma_denoise.as_ref().filter(|_| !sums_only).map(|cp| {
            build_chroma_denoise_state(
                &self.device,
                cp,
                image.width,
                image.height,
                &buf_b,
                &mut |label, bytes| images.buffer(&self.device, label, bytes, wgpu::BufferUsages::STORAGE),
                self,
            )
        });

        // ── Grain state ──────────────────────────────────────────────────
        // Applied to buf_a (density_cmy) after DIR couplers, before
        // print_spectral. Uses buf_b (log_raw_corrected is no longer needed
        // after DIR's final density_curve_0) and both scratch buffers.
        let grain_state = p.grain.as_ref().filter(|_| film_side).map(|gp| {
            build_grain_state(
                &self.device,
                gp,
                image.width,
                image.height,
                p.tile_origin,
                usm_sums_crop,
                &buf_a,
                &buf_b,
                &scratch[0],
                &scratch[1],
                self,
            )
        });

        // ── Fused film log10 + density curve (+ optional DIR matmul) ─────
        // When DIR couplers are active, writes `log_raw` back to buf_b and
        // computes `dir_matmul(density)` directly into `scratch[0]` without
        // touching `buf_a` (which DIR's diffusion blur immediately reuses as
        // scratch). Without DIR, skips the dead write-back to buf_b and writes
        // film `density_cmy` into `buf_a`.
        let film_log10_density_job = (film_side && !converting).then(|| {
            let dir_dp = p.dir_couplers.as_ref();
            let dst = if dir_dp.is_some() { &scratch[0] } else { &buf_a };
            build_film_log10_density_job(
                &self.device,
                image.width,
                image.height,
                film_log_exposure,
                &film_log_exp_buf,
                &film_curves_buf,
                &buf_b,
                dst,
                dir_dp,
                self,
            )
        });

        // ── DIR couplers state ────────────────────────────────────────────
        // Allocated lazily when the DIR stage is active. Its matmul is fused
        // into `film_log10_density_job` above (`scratch[0]` already holds the
        // pre-diffused correction) and its subtraction is fused into the final
        // `density_curves_0` interpolation into `buf_a`.
        let dir_state = p.dir_couplers.as_ref().filter(|_| film_side).map(|dp| {
            build_dir_state_fused(
                &self.device,
                dp,
                image.width,
                image.height,
                &buf_a,
                &buf_b,
                &scratch,
                true,
                self,
            )
        });

        let enlarger_log_to_linear_state = p.enlarger_diffusion.as_ref().filter(|_| !sums_only).map(|_| {
            build_log_to_linear_state(&self.device, n_pixels, print_exposure_scale, &buf_b, self)
        });
        let enlarger_diffusion_state =
            p.enlarger_diffusion
                .as_ref()
                .filter(|_| !sums_only && !skip_print)
                .map(|plan| {
                    build_diffusion_state(
                        &self.device,
                        plan,
                        image.width,
                        image.height,
                        &buf_b,
                        &scratch,
                        &mut |label, bytes| images.buffer(&self.device, &format!("enlarger_{label}"), bytes, wgpu::BufferUsages::STORAGE),
                        self,
                    )
                });
        let enlarger_linear_to_log_state = p
            .enlarger_diffusion
            .as_ref()
            .filter(|_| !sums_only)
            .map(|_| build_linear_to_log_state(&self.device, n_pixels, &buf_b, self));
        let lab_scan_state = p.lab_scan.as_ref().filter(|_| !sums_only).map(|ls| {
            let src_buf = if ls.is_slide { &buf_a } else { film_density };
            build_lab_scan_state(
                &self.device,
                image.width,
                image.height,
                ls,
                p.gamut.is_none() && p.light_mask.is_none(),
                src_buf,
                &buf_b,
                self,
            )
        });
        // Dodging and burning with no paper: the scan's light, in place on
        // buf_b, clipped where the lab scan would have clipped.
        let scan_light_state = p.light_mask.filter(|_| !sums_only && skip_print).map(|_| {
            build_scan_light_state(&self.device, &light_buf, &buf_b, n_pixels, p.lab_scan.is_some() && p.gamut.is_none(), self)
        });
        // For `ChainOutput::Rgba8`, `buf_b` is never read again after packing
        // display bytes, so fold `post_scan`'s `delta` + sRGB OETF directly
        // into `display_rgba8.wgsl` (saving one full-frame read/write of buf_b).
        let fuse_post_scan = !sums_only
            && p.output_cctf_encoding
            && matches!(output, crate::ChainOutput::Rgba8 { encoded: true, .. });
        let post_scan_state = (!sums_only && p.output_cctf_encoding && !fuse_post_scan).then(|| {
            build_post_scan_state(
                &self.device,
                n_pixels,
                p.output_cctf_encoding,
                p.output_encode_delta(),
                &buf_b,
                self,
            )
        });

        // ── Single command buffer chaining everything ────────────────────
        #[cfg(target_os = "android")]
        const ANDROID_FLUSH_MIN_PIXELS: u32 = 6_000_000;
        let mut encoder = self.device.create_command_encoder(&Default::default());
        let dispatch = |encoder: &mut wgpu::CommandEncoder,
                        pipe: &CachedPipelineRef,
                        bg: &wgpu::BindGroup,
                        n: u32| {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: None,
                timestamp_writes: None,
            });
            pass.set_pipeline(&pipe.pipeline);
            pass.set_bind_group(0, bg, &[]);
            dispatch_linear(&mut pass, n, pipe.workgroup_size);
        };

        if let Some(input) = &resident_input {
            encoder.copy_buffer_to_buffer(input, 0, &buf_a, 0, img_bytes as u64);
        }
        let mut profiler = GpuStageProfiler::new(&self.device, &self.queue);
        profiler.mark("upload", &mut encoder);
        if film_side && converting {
            // The convert front pass reads the scanned negative back to film
            // density in buf_a; the film's own stages don't apply.
            dispatch(&mut encoder, &front_pipe, &bg_front, n_pixels);
            profiler.mark("convert_film", &mut encoder);
            if let Some(entry) = film_store.as_ref() {
                encoder.copy_buffer_to_buffer(&buf_a, 0, &entry.buffer, 0, img_bytes as u64);
                profiler.mark("film_cache_store", &mut encoder);
            }
        } else if film_side {
            // 1. Front pass (tc LUT lookup): buf_a (rgb in) → buf_b (raw), after
            // the spectral boundary guard in place on buf_a.
            if let Some((pipe, bg)) = guard_pass.as_ref() {
                dispatch(&mut encoder, pipe, bg, n_pixels);
            }
            dispatch(&mut encoder, &front_pipe, &bg_front, n_pixels);
            profiler.mark("front", &mut encoder);
            // 1a. Highlight boost on raw, before optical scatter.
            if let Some(hs) = highlight_state.as_ref() {
                hs.encode_passes(&mut encoder);
                profiler.mark("highlight_boost", &mut encoder);
            }
            // 1a. Camera diffusion filter in-place on buf_b (raw), before
            //     halation — mirrors the CPU filming order.
            if let Some(ds) = diffusion_state.as_ref() {
                ds.encode_passes(&mut encoder, &buf_b);
                profiler.mark("camera_diffusion", &mut encoder);
            }
            // 1b. Camera lens blur on raw, after camera diffusion and before halation.
            if let Some(bs) = camera_lens_blur_state.as_ref() {
                bs.encode_passes(&mut encoder);
                profiler.mark("camera_lens_blur", &mut encoder);
            }
            // 1b. Halation in-place on buf_b. Uses buf_a as blur scratch (the
            //     input RGB image is no longer needed), buf_c / buf_d for the
            //     scatter outputs and halation accumulator.
            #[cfg(target_os = "android")]
            let flush_android = |encoder: &mut wgpu::CommandEncoder| {
                if n_pixels >= ANDROID_FLUSH_MIN_PIXELS {
                    let finished = std::mem::replace(
                        encoder,
                        self.device.create_command_encoder(&Default::default()),
                    )
                    .finish();
                    self.queue.submit(Some(finished));
                }
            };
            #[cfg(target_os = "android")]
            flush_android(&mut encoder);
            if let Some(hs) = halation_state.as_ref() {
                hs.encode_passes(&mut encoder, n_pixels);
                profiler.mark("halation", &mut encoder);
                #[cfg(target_os = "android")]
                flush_android(&mut encoder);
            }
            // 2 + 3 (+ 3a). Fused log10 + film density curve (+ DIR matmul when active).
            if let Some(job) = film_log10_density_job.as_ref() {
                dispatch(&mut encoder, &job.pipeline, &job.bg, n_pixels);
            }
            profiler.mark("log10_density", &mut encoder);
            // 3b. DIR couplers (diffuses scratch[0] → scratch[1], then fused
            //     subtract + density_curve_0 into buf_a).
            if let Some(ds) = dir_state.as_ref() {
                ds.encode_passes(&mut encoder, n_pixels);
                profiler.mark("dir_couplers", &mut encoder);
            }
            // On Android Vulkan (notably Adreno 610 KGSL), a single multi-second
            // command buffer on large stills (≥ 6 MP) can trip the kernel
            // hangcheck watchdog (~2 s) and permanently invalidate the context
            // (`EDEADLK`). Flush large frames into per-stage submits while
            // keeping clip frames (~3.15 MP, ~300 ms) in one command buffer.
            #[cfg(target_os = "android")]
            flush_android(&mut encoder);
            // 3c. Grain (buf_a in and out, via buf_b and both scratch buffers).
            if let Some(gs) = grain_state.as_ref() {
                gs.encode_passes(&mut encoder);
                profiler.mark("grain", &mut encoder);
            }
            // 3d. Keep the film side for the next chain with these inputs.
            if let Some(entry) = film_store.as_ref() {
                encoder.copy_buffer_to_buffer(&buf_a, 0, &entry.buffer, 0, img_bytes as u64);
                profiler.mark("film_cache_store", &mut encoder);
            }
            #[cfg(target_os = "android")]
            flush_android(&mut encoder);
        }
        // 4 + 5. Printing: print_spectral (buf_a → buf_b) then the print
        //     density curve (buf_b → buf_a). Skipped for scan_film — the
        //     scan pass consumes the film density already in buf_a.
        //     Also skipped when `sums_only` (tiled export Pass 1).
        if !sums_only && !skip_print {
            // 4. Print spectral: buf_a → buf_b (log_raw_print)
            dispatch(&mut encoder, &print_pipe, &bg_print, n_pixels);
            profiler.mark("print_spectral", &mut encoder);
            #[cfg(target_os = "android")]
            if n_pixels >= ANDROID_FLUSH_MIN_PIXELS {
                let finished = std::mem::replace(
                    &mut encoder,
                    self.device.create_command_encoder(&Default::default()),
                )
                .finish();
                self.queue.submit(Some(finished));
            }
            if let (Some(l2l), Some(ds), Some(l2g)) = (
                enlarger_log_to_linear_state.as_ref(),
                enlarger_diffusion_state.as_ref(),
                enlarger_linear_to_log_state.as_ref(),
            ) {
                l2l.encode_passes(&mut encoder, n_pixels);
                ds.encode_passes(&mut encoder, &buf_b);
                l2g.encode_passes(&mut encoder, n_pixels);
                profiler.mark("enlarger_diffusion", &mut encoder);
            }
            // 5. Density curve (print, raw curves): buf_b → buf_a (density_print)
            dispatch(
                &mut encoder,
                &density_pipe,
                &bg_density_print,
                n_pixels,
            );
            profiler.mark("print_density", &mut encoder);
        }
        if !sums_only {
            // 6. Scanning: either lab scan (direct from film CMY, or after
            //    colorimetric `scan_spectral` on slides) or standard `scan_spectral`.
            if let Some(ls_state) = lab_scan_state.as_ref() {
                if p.lab_scan.as_ref().is_some_and(|l| l.is_slide) {
                    dispatch(&mut encoder, &scan_pipe, &bg_scan, n_pixels);
                    profiler.mark("scan_spectral", &mut encoder);
                    encoder.copy_buffer_to_buffer(&buf_b, 0, &buf_a, 0, img_bytes as u64);
                }
                ls_state.encode_passes(&mut encoder, n_pixels);
                profiler.mark("lab_scan", &mut encoder);
            } else {
                // 6. Scan spectral: buf_a → buf_b (linear rgb, unclamped)
                dispatch(&mut encoder, &scan_pipe, &bg_scan, n_pixels);
                profiler.mark("scan_spectral", &mut encoder);
            }
            // 6a. Dodging and burning a scan with no paper (in place on buf_b).
            if let Some(ls) = scan_light_state.as_ref() {
                dispatch(&mut encoder, &ls.pipeline, &ls.bg, n_pixels);
                profiler.mark("scan_light", &mut encoder);
            }
            #[cfg(target_os = "android")]
            if n_pixels >= ANDROID_FLUSH_MIN_PIXELS {
                let finished = std::mem::replace(
                    &mut encoder,
                    self.device.create_command_encoder(&Default::default()),
                )
                .finish();
                self.queue.submit(Some(finished));
            }
            // 6b. Glare (field gen/blur/keep; apply fused into gamut when active).
            if let Some(gs) = glare_state.as_ref() {
                gs.encode_passes(&mut encoder, n_pixels);
                profiler.mark("glare", &mut encoder);
            }
            // 6c. Output gamut compression (in place on buf_b) — after glare,
            //     before unsharp, mirroring the CPU scanning order.
            if let Some(gs) = gamut_state.as_ref() {
                gs.encode_passes(&mut encoder, n_pixels);
                profiler.mark("gamut", &mut encoder);
            }
            // 6d. Scanner lens blur — after glare/gamut, before unsharp.
            if let Some(bs) = scanner_lens_blur_state.as_ref() {
                bs.encode_passes(&mut encoder);
                profiler.mark("scanner_lens_blur", &mut encoder);
            }
            // 6d. Colour noise reduction (in place on buf_b), before unsharp.
            if let Some(cs) = chroma_denoise_state.as_ref() {
                cs.encode_passes(&mut encoder);
                profiler.mark("chroma_denoise", &mut encoder);
            }
            // 6d. Unsharp mask — in place on buf_b (Row #6b).
            if let Some(us) = unsharp_state.as_ref() {
                us.encode_passes(&mut encoder);
                profiler.mark("unsharp", &mut encoder);
            }
            // 6e. The sRGB encoding, unclipped, when the output is encoded. This
            // mirrors Pipeline::apply_post_scan so the resident WGSL path needs no
            // CPU full-frame post pass (skipped when fused into `display_rgba8`).
            if let Some(ps) = post_scan_state.as_ref() {
                ps.encode_passes(&mut encoder, n_pixels);
                profiler.mark("post_scan", &mut encoder);
            }
        }

        // Zero-copy path: when buf_b is mappable, skip the blit and map it
        // directly below. Otherwise stage it into the MAP_READ readback buffer.
        if let Some(rb) = readback.as_ref() {
            encoder.copy_buffer_to_buffer(&buf_b, 0, rb, 0, img_bytes as u64);
        }
        // Display output: drawn on the canvas, or made into bytes and read
        // back. Without a canvas, a present reads the bytes back instead.
        let mut output = output;
        let mut frame = None;
        if let crate::ChainOutput::Present { encoded, post } = output.clone() {
            let scan = ShownScan { generation: images.generation, encoded };
            frame = self.encode_present(&mut encoder, &buf_b, image.width, image.height, scan, post.as_deref());
            if frame.is_none() {
                output = crate::ChainOutput::Rgba8 { encoded, post };
            }
        }
        let rgba_readback = match output {
            // A presented frame is done when the GPU is: four bytes of it
            // read back say when (wgpu's `on_submitted_work_done` isn't
            // there in browsers).
            crate::ChainOutput::Present { .. } => {
                let fence = images.buffer(&self.device, "fence", 4, wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST);
                encoder.copy_buffer_to_buffer(&buf_b, 0, &fence, 0, 4);
                Some(fence)
            }
            crate::ChainOutput::Rgba8 { encoded, ref post } => {
                let bytes = n_pixels as u64 * 4;
                let rgba = images.buffer(&self.device, "rgba", bytes, wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC);
                let rgba_readback =
                    images.buffer(&self.device, "rgba_readback", bytes, wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST);
                let post_scan_delta = fuse_post_scan.then(|| p.output_encode_delta());
                self.encode_display_rgba8(&mut encoder, &buf_b, &rgba, n_pixels, encoded, post.as_deref(), post_scan_delta);
                encoder.copy_buffer_to_buffer(&rgba, 0, &rgba_readback, 0, bytes);
                Some(rgba_readback)
            }
            crate::ChainOutput::GrainUsmSums { .. } => {
                let sums_rb = self.device.create_buffer(&wgpu::BufferDescriptor {
                    label: Some("grain_usm_sums_readback"),
                    size: 48,
                    usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                    mapped_at_creation: false,
                });
                if let Some(src) = grain_state.as_ref().and_then(|g| g.sums_buf.as_ref()) {
                    encoder.copy_buffer_to_buffer(src, 0, &sums_rb, 0, 48);
                }
                Some(sums_rb)
            }
            _ => None,
        };
        // Everything since function entry: CPU-side param prep, buffer
        // creation/uploads, and command encoding.
        let cpu_setup_ms = t_start.elapsed().as_secs_f32() * 1000.0;
        self.queue.submit(Some(encoder.finish()));
        self.release_transient();
        if let Some(entry) = film_store {
            self.film_cache.lock().unwrap().push(entry);
        }
        if let Some(field) = glare_state.and_then(|g| g.store) {
            self.keep_glare_field(field);
        }

        profiler.report();
        // Persist only when new pipelines were compiled. The helper can be
        // terminated by its UI, so also save after a successful resident render
        // rather than relying solely on Drop at a graceful process exit.
        if let Some(cache) = &self.disk_pipeline_cache {
            cache.flush();
        }

        if let Some(frame) = frame {
            frame.present();
        }

        // Single sync point at the end. Map buf_b directly on the zero-copy
        // path, or the staging buffer otherwise.
        let buffer = rgba_readback.or(readback).unwrap_or_else(|| buf_b.clone());
        let (tx, rx) = std::sync::mpsc::channel();
        buffer.slice(..).map_async(wgpu::MapMode::Read, move |r| {
            // The receiver is gone when a browser caller gave up on the render.
            let _ = tx.send(r);
            on_mapped();
        });
        FilmChainReadback {
            device: self.device.clone(),
            device_lost: self.device_lost.clone(),
            buffer,
            output,
            mapped: rx,
            pool: self.image_pool.clone(),
            images,
            width: image.width,
            height: image.height,
            t_start,
            cpu_setup_ms,
        }
    }

    /// Encode `rgb`'s display bytes into `rgba`, packed RGBA8
    /// (`ChainOutput::Rgba8`), optionally folding `post_scan`'s `delta` + sRGB
    /// OETF directly into the pass when `post_scan_delta` is `Some`.
    #[allow(clippy::too_many_arguments)]
    fn encode_display_rgba8(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        rgb: &wgpu::Buffer,
        rgba: &wgpu::Buffer,
        n_pixels: u32,
        encoded: bool,
        post: Option<&crate::DisplayPost>,
        post_scan_delta: Option<[[f32; 4]; 3]>,
    ) {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n_pixels: u32,
            encoded: u32,
            apply_post_scan: u32,
            _pad: u32,
            delta: [[f32; 4]; 3],
        }
        let pipe = self.cached_pipeline(
            concat!(
                include_str!("../../spektrafilm-shaders/wgsl/display_rgba8.wgsl"),
                include_str!("../../spektrafilm-shaders/wgsl/display_post.wgsl"),
            ),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
            ],
        );
        let (post, tables) = self.post_buffers(post);
        let (apply_post_scan, delta) = match post_scan_delta {
            Some(d) => (1u32, d),
            None => (0u32, [[0.0; 4]; 3]),
        };
        let params = self.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("display_rgba8_params"),
            contents: bytemuck::bytes_of(&Params {
                n_pixels,
                encoded: encoded as u32,
                apply_post_scan,
                _pad: 0,
                delta,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("bg_display_rgba8"),
            layout: &pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: rgb.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: rgba.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: post.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 4, resource: tables.as_entire_binding() },
            ],
        });
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("display_rgba8"), timestamp_writes: None });
        pass.set_pipeline(&pipe.pipeline);
        pass.set_bind_group(0, &bg, &[]);
        dispatch_linear(&mut pass, n_pixels, pipe.workgroup_size);
    }

    /// The display shaders' `post` uniform and `post_tables` for `post`;
    /// inactive, with a placeholder table, for none.
    fn post_buffers(&self, post: Option<&crate::DisplayPost>) -> (wgpu::Buffer, wgpu::Buffer) {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Post {
            on: u32,
            encoded: u32,
            saturation: f32,
            _pad: u32,
            luma: [f32; 4],
        }
        let uniform = match post {
            Some(p) => Post {
                on: 1,
                encoded: p.encoded as u32,
                saturation: p.saturation,
                _pad: 0,
                luma: [p.luma[0], p.luma[1], p.luma[2], 0.0],
            },
            None => Post { on: 0, encoded: 0, saturation: 0.0, _pad: 0, luma: [0.0; 4] },
        };
        let tables: Vec<f32> = match post {
            Some(p) => [&p.decode, &p.encode, &p.tone].into_iter().flatten().copied().collect(),
            None => vec![0.0; 4],
        };
        let uniform = self.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("display_post"),
            contents: bytemuck::bytes_of(&uniform),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let tables = self.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("display_post_tables"),
            contents: bytemuck::cast_slice(&tables),
            usage: wgpu::BufferUsages::STORAGE,
        });
        (uniform, tables)
    }

    /// Without a canvas there's nothing to present on.
    #[cfg(not(target_arch = "wasm32"))]
    fn encode_present(
        &self,
        _encoder: &mut wgpu::CommandEncoder,
        _rgb: &wgpu::Buffer,
        _width: u32,
        _height: u32,
        _scan: ShownScan,
        _post: Option<&crate::DisplayPost>,
    ) -> Option<wgpu::SurfaceTexture> {
        None
    }

    /// The kept film side for `p`, if its inputs are the ones it was made
    /// from; otherwise where to keep `p`'s, when it fits the budget. The
    /// slot's old film side is let go either way (its buffer reused when it
    /// is the same size), so a failed chain leaves nothing stale behind.
    fn film_cache_lookup(&self, p: &crate::FilmChainParams<'_>, bytes: u64) -> (Option<wgpu::Buffer>, Option<FilmCacheEntry>) {
        let Some(request) = p.film_cache.as_ref().filter(|_| self.film_cache_budget > 0) else {
            return (None, None);
        };
        let grid_budget = self.diffusion_grid_budget.load(std::sync::atomic::Ordering::Relaxed);
        let signature = film_side_signature(p, &request.image, grid_budget);
        let mut kept = self.film_cache.lock().unwrap();
        let old = kept.iter().position(|e| e.slot == request.slot).map(|i| kept.remove(i));
        if let Some(entry) = old.as_ref()
            && entry.signature == signature
            && entry.buffer.size() == bytes
        {
            let buffer = entry.buffer.clone();
            kept.extend(old);
            self.film_cache_hits.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            tracing::debug!(slot = request.slot, "film cache hit");
            return (Some(buffer), None);
        }
        let others: u64 = kept.iter().map(|e| e.buffer.size()).sum();
        if bytes + others > self.film_cache_budget {
            if let Some(old) = old {
                release(&old.buffer);
            }
            tracing::debug!(slot = request.slot, bytes, "film cache: over budget, not kept");
            return (None, None);
        }
        let buffer = match old {
            Some(old) if old.buffer.size() == bytes => old.buffer,
            old => {
                if let Some(old) = old {
                    release(&old.buffer);
                }
                // Only ever a copy destination, so wgpu doesn't clear it.
                self.device.create_buffer(&wgpu::BufferDescriptor {
                    label: Some("film_cache"),
                    size: bytes,
                    usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
                    mapped_at_creation: false,
                })
            }
        };
        tracing::debug!(slot = request.slot, "film cache miss");
        (None, Some(FilmCacheEntry { slot: request.slot, signature, buffer }))
    }

    /// How many chains reused a kept film side (ticket 41).
    pub fn film_cache_hits(&self) -> u64 {
        self.film_cache_hits.load(std::sync::atomic::Ordering::Relaxed)
    }

    /// The bytes the kept film sides hold now, against `film_cache_budget`.
    pub fn film_cache_bytes(&self) -> u64 {
        self.film_cache.lock().unwrap().iter().map(|e| e.buffer.size()).sum()
    }

    /// Silvr: the kept glare field made from `key`, if there is one, now the
    /// newest.
    fn kept_glare_field(&self, key: &GlareKey) -> Option<wgpu::Buffer> {
        let mut kept = self.glare_cache.lock().unwrap();
        let i = kept.iter().position(|f| f.key == *key)?;
        let field = kept.remove(i);
        let buffer = field.buffer.clone();
        kept.insert(0, field);
        self.glare_cache_hits.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        Some(buffer)
    }

    /// Keeps `field` as the newest, once the chain that fills it is
    /// submitted: a later chain's reads then queue after its writes.
    fn keep_glare_field(&self, field: GlareField) {
        let mut kept = self.glare_cache.lock().unwrap();
        kept.insert(0, field);
        let n = kept.len().min(2);
        for old in kept.drain(n..) {
            release(&old.buffer);
        }
    }

    /// Silvr: how many chains reused a kept glare field.
    pub fn glare_cache_hits(&self) -> u64 {
        self.glare_cache_hits.load(std::sync::atomic::Ordering::Relaxed)
    }

    /// Silvr: the bytes the kept glare fields hold now.
    pub fn glare_cache_bytes(&self) -> u64 {
        self.glare_cache.lock().unwrap().iter().map(|f| f.buffer.size()).sum()
    }

    /// Silvr: the most one kept glare field may take, in bytes; 0 keeps
    /// none (tests compare against the chain without it).
    pub fn set_glare_cache_budget(&self, bytes: u64) {
        self.glare_cache_budget.store(bytes, std::sync::atomic::Ordering::Relaxed);
    }

    /// Admits a working set of `bytes` (`capacity`), first letting the kept
    /// film sides go if it fits only without them, so they never send a
    /// large render or export to the CPU. A side this render keeps is at
    /// most `film_cache_budget`, an eighth of the admission budget, which
    /// leaves a fifth of the VRAM besides.
    #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
    fn admit(&self, bytes: u64) -> Result<(), String> {
        self.capacity.working_set(bytes)?;
        let kept = self.film_cache_bytes();
        if kept > 0 && self.capacity.working_set(bytes.saturating_add(kept)).is_err() {
            tracing::debug!(bytes, kept, "film cache released to admit a render");
            crate::ComputeBackend::release_film_cache(self);
        }
        Ok(())
    }

    /// The input with `key` on the GPU, uploaded from `data` if it isn't
    /// there. The last two keys stay: a slider's interactive frames and the
    /// settled frame after it.
    fn resident_input<'a>(&self, key: u64, bytes: u64, data: impl FnOnce() -> Cow<'a, [f32]>) -> wgpu::Buffer {
        let mut inputs = self.resident_inputs.lock().unwrap();
        if let Some(i) = inputs.iter().position(|(k, b)| *k == key && b.size() == bytes) {
            let entry = inputs.remove(i);
            inputs.insert(0, entry);
        } else {
            // Storage too: the canvas shows the input as the original.
            let buffer = self.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some("resident_input"),
                size: bytes,
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            self.queue.write_buffer(&buffer, 0, bytemuck::cast_slice(&data()));
            inputs.insert(0, (key, buffer));
            let kept = inputs.len().min(2);
            for (_, old) in inputs.drain(kept..) {
                release(&old);
            }
        }
        inputs[0].1.clone()
    }

    /// `tc_lut` on the GPU in f32, uploaded again only when it changes: a
    /// slider that keeps the film keeps its LUT.
    fn tc_lut_buffer(&self, tc_lut: &spektrafilm_math::spectral::TcLut) -> wgpu::Buffer {
        let mut cached = self.tc_lut_cache.lock().unwrap();
        if let Some((data, buffer)) = cached.as_ref()
            && *data == tc_lut.data
        {
            return buffer.clone();
        }
        let tc_lut_f32: Vec<f32> = tc_lut.data.iter().map(|&v| v as f32).collect();
        let buffer = self.new_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("tc_lut"),
            contents: bytemuck::cast_slice(&tc_lut_f32),
            usage: wgpu::BufferUsages::STORAGE,
        });
        if let Some((_, old)) = cached.replace((tc_lut.data.clone(), buffer.clone())) {
            release(&old);
        }
        buffer
    }

    /// A buffer holding `desc.contents` for the chain being encoded only
    /// (see `transient`).
    fn create_buffer_init(&self, desc: &wgpu::util::BufferInitDescriptor<'_>) -> wgpu::Buffer {
        self.transient(self.new_buffer_init(desc))
    }

    /// `buffer`, which the chain being encoded made for itself, freed once
    /// the chain is submitted (`release_transient`; see `release`).
    fn transient(&self, buffer: wgpu::Buffer) -> wgpu::Buffer {
        #[cfg(target_arch = "wasm32")]
        self.transient.lock().unwrap().push(buffer.clone());
        buffer
    }

    fn release_transient(&self) {
        #[cfg(target_arch = "wasm32")]
        for buffer in self.transient.lock().unwrap().drain(..) {
            release(&buffer);
        }
    }

    /// A buffer holding `desc.contents`. In browsers, a buffer mapped at
    /// creation costs a shared-memory allocation, about 0.3 ms each in
    /// Chrome, and a render makes dozens of small ones; writing through the
    /// queue costs a few µs.
    fn new_buffer_init(&self, desc: &wgpu::util::BufferInitDescriptor<'_>) -> wgpu::Buffer {
        #[cfg(not(target_arch = "wasm32"))]
        {
            use wgpu::util::DeviceExt;
            self.device.create_buffer_init(desc)
        }
        #[cfg(target_arch = "wasm32")]
        {
            let size = (desc.contents.len() as u64).next_multiple_of(wgpu::COPY_BUFFER_ALIGNMENT);
            let buffer = self.device.create_buffer(&wgpu::BufferDescriptor {
                label: desc.label,
                size,
                usage: desc.usage | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            if size as usize == desc.contents.len() {
                self.queue.write_buffer(&buffer, 0, desc.contents);
            } else {
                let mut padded = desc.contents.to_vec();
                padded.resize(size as usize, 0);
                self.queue.write_buffer(&buffer, 0, &padded);
            }
            buffer
        }
    }

    /// Get-or-compile a pipeline by shader source + binding layout. Cached by
    /// shader source pointer.
    fn cached_pipeline(
        &self,
        shader_source: &'static str,
        binding_types: &[wgpu::BufferBindingType],
    ) -> CachedPipelineRef {
        let entries: Vec<wgpu::BindGroupLayoutEntry> = binding_types
            .iter()
            .enumerate()
            .map(|(i, &ty)| wgpu::BindGroupLayoutEntry {
                binding: i as u32,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer {
                    ty,
                    has_dynamic_offset: false,
                    min_binding_size: None,
                },
                count: None,
            })
            .collect();
        let entries_for_compile = entries;
        let mut cache = self.pipeline_cache.lock().unwrap();
        let key = shader_source.as_ptr() as usize;
        if !cache.contains_key(&key) {
            let pipeline = self.build_pipeline(shader_source, &entries_for_compile);
            cache.insert(key, pipeline);
        }
        // Drop the guard but the underlying Arc keeps the entries alive.
        // Return cloned handles.
        let cached = cache.get(&key).unwrap();
        CachedPipelineRef {
            pipeline: cached.pipeline.clone(),
            layout: cached.bind_group_layout.clone(),
            workgroup_size: cached.workgroup_size,
        }
    }
}

/// A browser canvas the backend draws display output on.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
struct Canvas {
    surface: wgpu::Surface<'static>,
    size: (u32, u32),
    /// `display_present.wgsl`'s passes: a scan's bytes into the shown image
    /// (with Post adjustments), a mip level from the one above it, and the
    /// view on the canvas.
    make_shown: wgpu::ComputePipeline,
    mip: wgpu::RenderPipeline,
    draw: wgpu::RenderPipeline,
    sampler: wgpu::Sampler,
    /// Where the page shows the photograph, once it has said.
    view: Option<View>,
    /// The shown image first, and the one before it if it was another size:
    /// a slider's interactive frames and the settled frame take turns.
    shown: Vec<Shown>,
    /// The photograph before any film (`set_original`), which a view with
    /// `original` draws in the shown image's place.
    original: Option<Shown>,
    /// The border's texture (`set_border_texture`), with its mip levels, and
    /// the transparent texel drawn without one.
    border_texture: Option<wgpu::Texture>,
    blank: wgpu::Texture,
}

/// A frame's display bytes, kept in a texture with mip levels so that a new
/// view draws it again without the film chain.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
struct Shown {
    texture: wgpu::Texture,
    /// Whether its mip levels hold it: made when a view first shrinks it.
    mipped: bool,
    /// The film chain's scan it was made from, for a Post edit to make it
    /// again from ([`WgpuBackend::repost`]); none for bytes made elsewhere.
    scan: Option<ShownScan>,
}

/// Which pooled scan a shown image was made from, and how it's encoded.
#[cfg(feature = "wgpu-backend")]
#[derive(Clone, Copy, Debug)]
#[cfg_attr(not(target_arch = "wasm32"), allow(dead_code))]
struct ShownScan {
    /// Its render's [`ImageSet::generation`].
    generation: u64,
    encoded: bool,
}

/// Where the canvas shows the photograph.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct View {
    /// The canvas's size in device pixels.
    pub width: u32,
    pub height: u32,
    /// The finished photograph's rectangle on it, in device pixels: left,
    /// top, width, height. A frame rendered smaller fills it too.
    pub rect: [f32; 4],
    /// The canvas around the photograph, RGB from 0 to 1, stored as is.
    pub background: [f32; 3],
    /// Draw the original instead of the developed frame, when there is one.
    pub original: bool,
    /// The border around the photograph, if any.
    pub border: BorderView,
    /// Inverse normalized affine rows, output/source extents, clip and filter.
    /// The page's crop.js maps crop, leveling and rotation without a render.
    pub transform: [f32; 12],
    /// Post-crop vignette `[amount, midpoint, roundness, feather]`; amount 0 is off.
    pub vignette: [f32; 4],
}

/// A presentation border as the view draws it around the photograph
/// (`Border` in `display_present.wgsl`; the page's `web/border.js` lays it
/// out as `spektrafilm-io::border` does). Rectangles are left, top, width,
/// height in the photograph's own pixels, from its top-left corner; colours
/// are RGB from 0 to 1, stored as is.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, bytemuck::Pod, bytemuck::Zeroable)]
pub struct BorderView {
    /// The photograph's width and height; zero for no border.
    pub photo: [f32; 4],
    /// The whole canvas: with Instagram's extension, the 3:4 one.
    pub canvas: [f32; 4],
    /// The bordered canvas, in `mat`; outside it, `fill`.
    pub frame: [f32; 4],
    /// The keyline's ring, in `line_color`, inside the mat.
    pub line: [f32; 4],
    pub fill: [f32; 4],
    pub mat: [f32; 4],
    pub line_color: [f32; 4],
    /// Where the texture lies over everything.
    pub texture: [f32; 4],
    /// The texture's kind (0 none, 1 the 120 frame's nine-patch, 2 the 35mm
    /// strip), whether it's turned a quarter, and the nine-patch's corner
    /// size and scale (canvas pixels per texel).
    pub texture_fit: [f32; 4],
}

/// Where a view draws a shown image: its top-left corner on the canvas,
/// device pixels per texel, the mip level it samples, and whether it's
/// drawn 1:1.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
struct Placement {
    origin: [f32; 2],
    scale: [f32; 2],
    lod: f32,
    exact: bool,
}

#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
impl View {
    /// An image within a pixel of the rectangle's size is drawn 1:1, centred
    /// on it at whole pixels: the settled frame at fit, rendered to that
    /// size, and a full-size frame at 100%. Any other is sampled.
    fn place(&self, width: u32, height: u32) -> Placement {
        let [x, y, w, h] = self.rect;
        let (iw, ih) = (width as f32 * self.transform[8], height as f32 * self.transform[9]);
        if self.transform[11] == 0.0 && (w - iw).abs() <= 1.0 && (h - ih).abs() <= 1.0 {
            let origin = [(x + (w - iw) / 2.0).round(), (y + (h - ih) / 2.0).round()];
            return Placement { origin, scale: [1.0; 2], lod: 0.0, exact: true };
        }
        let scale = [w / iw, h / ih];
        let lod = (-scale[0].min(scale[1]).log2()).max(0.0);
        Placement { origin: [x, y], scale, lod, exact: false }
    }
}

/// Canvases are 8-bit and unencoded: a pixel holds the display bytes as
/// they are, and RGBA bytes can be written straight in. Every browser
/// supports it, if not always as its preferred format. Shown images are
/// kept in it too.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
const CANVAS_FORMAT: wgpu::TextureFormat = wgpu::TextureFormat::Rgba8Unorm;

/// At most this much of shown images stays on the GPU; the older one goes
/// first.
#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
const MAX_SHOWN_BYTES: u64 = 256 << 20;

#[cfg(all(feature = "wgpu-backend", target_arch = "wasm32"))]
impl WgpuBackend {
    /// Present display output on `target` from now on (`ChainOutput::Present`).
    pub fn set_canvas(&self, target: wgpu::SurfaceTarget<'static>) -> Result<(), String> {
        let surface = self.instance.create_surface(target).map_err(|e| e.to_string())?;
        if !surface.get_capabilities(&self.adapter).formats.contains(&CANVAS_FORMAT) {
            return Err("the canvas has no RGBA8 format".into());
        }
        let module = self.device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("display_present"),
            source: wgpu::ShaderSource::Wgsl(Cow::Borrowed(concat!(
                include_str!("../../spektrafilm-shaders/wgsl/display_present.wgsl"),
                include_str!("../../spektrafilm-shaders/wgsl/display_post.wgsl"),
            ))),
        });
        let make_shown = self.device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("make_shown"),
            layout: None,
            module: &module,
            entry_point: Some("make_shown"),
            compilation_options: Default::default(),
            cache: None,
        });
        let render = |entry_point: &str| {
            self.device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
                label: Some(entry_point),
                layout: None,
                vertex: wgpu::VertexState {
                    module: &module,
                    entry_point: Some("vs_main"),
                    compilation_options: Default::default(),
                    buffers: &[],
                },
                primitive: Default::default(),
                depth_stencil: None,
                multisample: Default::default(),
                fragment: Some(wgpu::FragmentState {
                    module: &module,
                    entry_point: Some(entry_point),
                    compilation_options: Default::default(),
                    targets: &[Some(wgpu::ColorTargetState {
                        format: CANVAS_FORMAT,
                        blend: None,
                        write_mask: wgpu::ColorWrites::ALL,
                    })],
                }),
                multiview: None,
                cache: None,
            })
        };
        let (mip, draw) = (render("fs_mip"), render("fs_view"));
        let sampler = self.device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("shown"),
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            mipmap_filter: wgpu::FilterMode::Linear,
            ..Default::default()
        });
        let blank = self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("no_border"),
            size: wgpu::Extent3d { width: 1, height: 1, depth_or_array_layers: 1 },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: CANVAS_FORMAT,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });
        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &blank,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            &[0; 4],
            wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(4), rows_per_image: Some(1) },
            wgpu::Extent3d { width: 1, height: 1, depth_or_array_layers: 1 },
        );
        let canvas = Canvas {
            surface,
            size: (0, 0),
            make_shown,
            mip,
            draw,
            sampler,
            view: None,
            shown: Vec::new(),
            original: None,
            border_texture: None,
            blank,
        };
        if let Some(old) = self.canvas.lock().unwrap().replace(canvas) {
            for shown in old.shown.into_iter().chain(old.original) {
                shown.texture.destroy();
            }
            for texture in old.border_texture.into_iter().chain([old.blank]) {
                texture.destroy();
            }
        }
        Ok(())
    }

    /// Keep straight-alpha sRGB RGBA8 `rgba` as the border's texture, with
    /// its mip levels, for views with a border texture to draw; none clears
    /// it. Nothing is drawn now. False without a canvas or when a texture
    /// can't be that large.
    pub fn set_border_texture(&self, texture: Option<(u32, u32, &[u8])>) -> bool {
        let mut canvas = self.canvas.lock().unwrap();
        let Some(canvas) = canvas.as_mut() else {
            return false;
        };
        if let Some(old) = canvas.border_texture.take() {
            old.destroy();
        }
        let Some((width, height, rgba)) = texture else {
            return true;
        };
        if width.max(height) > self.device.limits().max_texture_dimension_2d {
            return false;
        }
        let texture = self.shown_image(width, height);
        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            rgba,
            wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(width * 4), rows_per_image: Some(height) },
            wgpu::Extent3d { width, height, depth_or_array_layers: 1 },
        );
        let mut encoder = self.device.create_command_encoder(&Default::default());
        self.encode_mips(&mut encoder, canvas, &texture);
        self.queue.submit(Some(encoder.finish()));
        canvas.border_texture = Some(texture);
        true
    }

    /// Keep RGBA8 display bytes of the photograph before any film, for views
    /// with `original` to draw in place of the developed frame; nothing is
    /// drawn now. False without a canvas or when a texture can't be that
    /// large.
    pub fn set_original(&self, width: u32, height: u32, rgba: &[u8]) -> bool {
        let mut canvas = self.canvas.lock().unwrap();
        let Some(canvas) = canvas.as_mut() else {
            return false;
        };
        let Some(texture) = self.original_texture(canvas, width, height) else {
            return false;
        };
        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            rgba,
            wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(width * 4), rows_per_image: Some(height) },
            wgpu::Extent3d { width, height, depth_or_array_layers: 1 },
        );
        canvas.original = Some(Shown { texture, mipped: false, scan: None });
        Self::trim_shown(canvas);
        true
    }

    /// [`Self::set_original`] from a linear (or, with `encoded`, sRGB-encoded)
    /// sRGB `image` on the GPU: the input uploaded under `key`, as the film
    /// chain keeps it (uploaded now if it isn't there), made into display
    /// bytes by the pass a presented frame's scan takes. Those equal
    /// `preview::display_rgba` of the image for an sRGB display.
    pub fn set_original_from_input(&self, key: u64, image: &ImageBuf, encoded: bool) -> bool {
        let (width, height) = (image.width, image.height);
        let mut canvas = self.canvas.lock().unwrap();
        let Some(canvas) = canvas.as_mut() else {
            return false;
        };
        let Some(texture) = self.original_texture(canvas, width, height) else {
            return false;
        };
        let input = self.resident_input(key, u64::from(width) * u64::from(height) * 12, || scalars_to_f32(&image.data));
        let mut encoder = self.device.create_command_encoder(&Default::default());
        self.encode_make_shown(&mut encoder, canvas, &input, &texture, encoded, None);
        self.queue.submit(Some(encoder.finish()));
        self.release_transient();
        canvas.original = Some(Shown { texture, mipped: false, scan: None });
        Self::trim_shown(canvas);
        true
    }

    /// The texture for a `width` × `height` original: the last one if it's
    /// that size. None when a texture can't be that large.
    fn original_texture(&self, canvas: &mut Canvas, width: u32, height: u32) -> Option<wgpu::Texture> {
        if width.max(height) > self.device.limits().max_texture_dimension_2d {
            return None;
        }
        Some(match canvas.original.take() {
            Some(old) if (old.texture.width(), old.texture.height()) == (width, height) => old.texture,
            old => {
                if let Some(old) = old {
                    old.texture.destroy();
                }
                self.shown_image(width, height)
            }
        })
    }

    /// Draw RGBA8 display bytes on the canvas, for frames made elsewhere
    /// (the CPU engine). False without a canvas.
    pub fn present_rgba(&self, width: u32, height: u32, rgba: &[u8]) -> bool {
        let mut canvas = self.canvas.lock().unwrap();
        let Some(canvas) = canvas.as_mut() else {
            return false;
        };
        let Some(texture) = self.shown_texture(canvas, width, height) else {
            return false;
        };
        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            rgba,
            wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(width * 4), rows_per_image: Some(height) },
            wgpu::Extent3d { width, height, depth_or_array_layers: 1 },
        );
        canvas.shown[0].scan = None;
        let mut encoder = self.device.create_command_encoder(&Default::default());
        let frame = self.encode_view(&mut encoder, canvas);
        self.queue.submit(Some(encoder.finish()));
        self.release_transient();
        frame.map(|frame| frame.present()).is_some()
    }

    /// Show the photograph where `view` says from now on, and draw the shown
    /// image there now: a display pass, without the film chain. `on_drawn`
    /// runs once the GPU has drawn it. False with nothing to draw, though
    /// the next frame presented takes the view.
    pub fn show(&self, view: View, on_drawn: Box<dyn FnOnce()>) -> bool {
        let mut canvas = self.canvas.lock().unwrap();
        let Some(canvas) = canvas.as_mut() else {
            return false;
        };
        canvas.view = Some(view);
        let mut encoder = self.device.create_command_encoder(&Default::default());
        let (Some(frame), Some(drawn)) = (self.encode_view(&mut encoder, canvas), Self::drawn(canvas)) else {
            return false;
        };
        let texture = drawn.texture.clone();
        self.submit_drawn(encoder, &texture, frame, on_drawn);
        true
    }

    /// Make the shown image again from the scan it was made from, with
    /// `post`, and draw it: a Post edit's display pass, without the film
    /// chain. `on_drawn` runs once the GPU has drawn it. The image's size, or
    /// None when that scan is gone (a render has taken its buffers, or the
    /// pool let them go) or there's no canvas: then render instead.
    pub fn repost(&self, post: Option<&crate::DisplayPost>, on_drawn: Box<dyn FnOnce()>) -> Option<(u32, u32)> {
        let mut canvas = self.canvas.lock().unwrap();
        let canvas = canvas.as_mut()?;
        let shown = canvas.shown.first()?;
        let scan = shown.scan?;
        let texture = shown.texture.clone();
        let (width, height) = (texture.width(), texture.height());
        let buffer = self.image_pool.scan(scan.generation, (width, height))?;
        let mut encoder = self.device.create_command_encoder(&Default::default());
        self.encode_make_shown(&mut encoder, canvas, &buffer, &texture, scan.encoded, post);
        canvas.shown[0].mipped = false;
        let Some(frame) = self.encode_view(&mut encoder, canvas) else {
            self.queue.submit(Some(encoder.finish()));
            self.release_transient();
            return None;
        };
        let drawn = Self::drawn(canvas).map_or(texture, |d| d.texture.clone());
        self.submit_drawn(encoder, &drawn, frame, on_drawn);
        Some((width, height))
    }

    /// Submit a display pass that drew `texture` on `frame`, present it, and
    /// run `on_drawn` once the GPU is done.
    fn submit_drawn(
        &self,
        mut encoder: wgpu::CommandEncoder,
        texture: &wgpu::Texture,
        frame: wgpu::SurfaceTexture,
        on_drawn: Box<dyn FnOnce()>,
    ) {
        // One texel copied after the drawing says when the GPU is done, as a
        // presented frame's fence does.
        let fence = self.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("view_fence"),
            size: 4,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        encoder.copy_texture_to_buffer(
            wgpu::TexelCopyTextureInfo {
                texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            wgpu::TexelCopyBufferInfo {
                buffer: &fence,
                layout: wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: None, rows_per_image: None },
            },
            wgpu::Extent3d { width: 1, height: 1, depth_or_array_layers: 1 },
        );
        self.queue.submit(Some(encoder.finish()));
        self.release_transient();
        frame.present();
        let mapped = fence.clone();
        fence.slice(..).map_async(wgpu::MapMode::Read, move |_| {
            release(&mapped);
            on_drawn();
        });
    }

    /// The shown image's size and where its view draws it, in the canvas's
    /// device pixels: `[width, height, left, top, drawn width, drawn height]`.
    pub fn shown(&self) -> Option<[f32; 6]> {
        let mut canvas = self.canvas.lock().unwrap();
        let canvas = canvas.as_mut()?;
        let texture = &Self::drawn(canvas)?.texture;
        let (width, height) = (texture.width(), texture.height());
        let view = self.view_of(canvas, width, height);
        let place = view.place(width, height);
        let (iw, ih) = (width as f32 * view.transform[8], height as f32 * view.transform[9]);
        let (w, h) = (iw * place.scale[0], ih * place.scale[1]);
        Some([iw, ih, place.origin[0], place.origin[1], w, h])
    }

    /// Limit a diffusion filter's FFT grid to `bytes` (0: no limit). A
    /// larger one convolves the image shrunk by the smallest whole factor
    /// that fits and blends the glow back at full size: for a device short
    /// of memory, where the exact grid, several times the image, doesn't fit.
    /// The narrowest parts of the glow soften a little.
    pub fn set_diffusion_grid_budget(&self, bytes: u64) {
        self.diffusion_grid_budget.store(bytes, std::sync::atomic::Ordering::Relaxed);
    }

    /// Release render scratch and uploaded inputs before a separate decoder
    /// starts. Keep display textures so a failed decode can still show the
    /// old photograph; the engine also keeps its CPU source for recovery.
    pub fn release_render_buffers(&self) {
        self.image_pool.clear();
        for (_, input) in self.resident_inputs.lock().unwrap().drain(..) {
            release(&input);
        }
    }

    /// Free the photograph's shown images, original, inputs AND pooled
    /// render buffers before another opens (see `release`).
    pub fn forget_photograph(&self) {
        self.release_render_buffers();
        if let Some(canvas) = self.canvas.lock().unwrap().as_mut() {
            for shown in canvas.shown.drain(..).chain(canvas.original.take()) {
                shown.texture.destroy();
            }
        }
    }

    /// Tear down the underlying WebGPU device immediately (used by short-lived
    /// export workers so Safari releases Metal heaps before the worker exits).
    pub fn destroy_device(&self) {
        self.forget_photograph();
        self.device.destroy();
    }

    /// The largest frame this GPU renders and shows: the longest side a
    /// texture may have, and the pixels an image buffer may hold.
    pub fn image_limits(&self) -> (u32, u64) {
        let pixels = self.capacity.max_binding.min(self.capacity.max_buffer) / 12;
        (self.device.limits().max_texture_dimension_2d, pixels)
    }

    /// The canvas's view, or by default the image 1:1 on a canvas of its size.
    fn view_of(&self, canvas: &Canvas, width: u32, height: u32) -> View {
        canvas.view.unwrap_or(View {
            width,
            height,
            rect: [0.0, 0.0, width as f32, height as f32],
            background: [0.0; 3],
            original: false,
            border: BorderView::default(),
            transform: [1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0],
            vignette: [0.0, 50.0, 0.0, 50.0],
        })
    }

    /// The image the canvas's view draws: the original when the view asks
    /// for it and there is one, otherwise the shown image.
    fn drawn(canvas: &mut Canvas) -> Option<&mut Shown> {
        match &mut canvas.original {
            Some(original) if canvas.view.is_some_and(|v| v.original) => Some(original),
            _ => canvas.shown.first_mut(),
        }
    }

    /// The shown image for a `width` × `height` frame, the last of that size
    /// or a new one, now first. None when a texture can't be that large.
    fn shown_texture(&self, canvas: &mut Canvas, width: u32, height: u32) -> Option<wgpu::Texture> {
        if width.max(height) > self.device.limits().max_texture_dimension_2d {
            return None;
        }
        let same = canvas.shown.iter().position(|s| (s.texture.width(), s.texture.height()) == (width, height));
        let shown = match same {
            Some(i) => canvas.shown.remove(i),
            None => Shown { texture: self.shown_image(width, height), mipped: false, scan: None },
        };
        let texture = shown.texture.clone();
        canvas.shown.insert(0, Shown { mipped: false, scan: None, ..shown });
        Self::trim_shown(canvas);
        Some(texture)
    }

    /// A texture for a shown image of `width` × `height`, with its mip levels.
    fn shown_image(&self, width: u32, height: u32) -> wgpu::Texture {
        self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("shown"),
            size: wgpu::Extent3d { width, height, depth_or_array_layers: 1 },
            mip_level_count: width.max(height).ilog2() + 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: CANVAS_FORMAT,
            usage: wgpu::TextureUsages::TEXTURE_BINDING
                | wgpu::TextureUsages::STORAGE_BINDING
                | wgpu::TextureUsages::RENDER_ATTACHMENT
                | wgpu::TextureUsages::COPY_DST
                | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
        })
    }

    /// Keep the shown image before the first only while it, the first and
    /// the original fit `MAX_SHOWN_BYTES`.
    fn trim_shown(canvas: &mut Canvas) {
        // With its mip levels, a third more than its bytes.
        let bytes = |s: &Shown| u64::from(s.texture.width()) * u64::from(s.texture.height()) * 16 / 3;
        let total = canvas.shown.iter().take(2).chain(&canvas.original).map(bytes).sum::<u64>();
        let kept = if total <= MAX_SHOWN_BYTES { 2 } else { 1 };
        for old in canvas.shown.drain(kept.min(canvas.shown.len())..) {
            old.texture.destroy();
        }
    }

    /// Encode making `rgb`'s display bytes the shown image and drawing it on
    /// the canvas; the frame to present once submitted. `None` without a
    /// canvas.
    fn encode_present(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        rgb: &wgpu::Buffer,
        width: u32,
        height: u32,
        scan: ShownScan,
        post: Option<&crate::DisplayPost>,
    ) -> Option<wgpu::SurfaceTexture> {
        let mut canvas = self.canvas.lock().unwrap();
        let canvas = canvas.as_mut()?;
        let texture = self.shown_texture(canvas, width, height)?;
        self.encode_make_shown(encoder, canvas, rgb, &texture, scan.encoded, post);
        canvas.shown[0].scan = Some(scan);
        self.encode_view(encoder, canvas)
    }

    /// Encode making `rgb` (linear, or with `encoded` sRGB-encoded, RGB
    /// floats of `texture`'s size) display bytes in `texture`'s first level,
    /// adjusted by `post`.
    fn encode_make_shown(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        canvas: &Canvas,
        rgb: &wgpu::Buffer,
        texture: &wgpu::Texture,
        encoded: bool,
        post: Option<&crate::DisplayPost>,
    ) {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            encoded: u32,
            _pad: u32,
        }
        let (width, height) = (texture.width(), texture.height());
        let params = self.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("make_shown_params"),
            contents: bytemuck::bytes_of(&Params { width, height, encoded: encoded as u32, _pad: 0 }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let target = texture.create_view(&wgpu::TextureViewDescriptor { mip_level_count: Some(1), ..Default::default() });
        let (post, tables) = self.post_buffers(post);
        let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("bg_make_shown"),
            layout: &canvas.make_shown.get_bind_group_layout(0),
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: rgb.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: wgpu::BindingResource::TextureView(&target) },
                wgpu::BindGroupEntry { binding: 7, resource: post.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 8, resource: tables.as_entire_binding() },
            ],
        });
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("make_shown"), timestamp_writes: None });
        pass.set_pipeline(&canvas.make_shown);
        pass.set_bind_group(0, &bg, &[]);
        pass.dispatch_workgroups(width.div_ceil(16), height.div_ceil(16), 1);
    }

    /// Encode drawing the shown image where the view says, its mip levels
    /// first if the view shrinks it and they don't hold it yet; the frame to
    /// present once submitted. `None` with nothing shown.
    fn encode_view(&self, encoder: &mut wgpu::CommandEncoder, canvas: &mut Canvas) -> Option<wgpu::SurfaceTexture> {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            origin: [f32; 2],
            scale: [f32; 2],
            size: [f32; 2],
            lod: f32,
            exact: u32,
            background: [f32; 4],
            border: BorderView,
            source: [f32; 4],
            map_x: [f32; 4],
            map_y: [f32; 4],
            vignette_a: [f32; 4],
            vignette_b: [f32; 4],
        }
        let texture = Self::drawn(canvas)?.texture.clone();
        let (width, height) = (texture.width(), texture.height());
        let view = self.view_of(canvas, width, height);
        let place = view.place(width, height);
        if place.lod > 0.0 && !Self::drawn(canvas)?.mipped {
            self.encode_mips(encoder, canvas, &texture);
            Self::drawn(canvas)?.mipped = true;
        }
        let frame = self.canvas_frame(canvas, view.width, view.height)?;
        let [r, g, b] = view.background;
        let out_w = (width as f32 * view.transform[8]).max(1.0);
        let out_h = (height as f32 * view.transform[9]).max(1.0);
        let (vignette_a, vignette_b) = if view.original || view.vignette[0].abs() < 1e-6 {
            ([0.0; 4], [0.0; 4])
        } else {
            let amount = (view.vignette[0] / 100.0).clamp(-1.0, 1.0);
            let m = (view.vignette[1] / 100.0).clamp(0.0, 1.0);
            let rnd = (view.vignette[2] / 100.0).clamp(-1.0, 1.0);
            let f = (view.vignette[3] / 100.0).clamp(0.0, 1.0);
            let r_mid = 0.25 + 0.71 * m;
            let r_inner = r_mid * (1.0 - f);
            let r_outer = (r_mid + 0.75 * f).max(r_inner + 1e-3);
            let inv_span = 1.0 / (r_outer - r_inner);
            if rnd >= 0.0 {
                let long_side = out_w.max(out_h);
                let sx = 1.0 + (out_w / long_side - 1.0) * rnd;
                let sy = 1.0 + (out_h / long_side - 1.0) * rnd;
                let inv_norm = 1.0 / (sx * sx + sy * sy).sqrt();
                ([amount, r_inner, inv_span, 0.0], [sx, sy, inv_norm, 0.0])
            } else {
                let t = -rnd;
                let p = 2.0 + 14.0 * t * t;
                let inv_p = 1.0 / p;
                let inv_norm = 2.0_f32.powf(-inv_p);
                ([amount, r_inner, inv_span, p], [1.0, 1.0, inv_norm, inv_p])
            }
        };
        let params = self.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("view_params"),
            contents: bytemuck::bytes_of(&Params {
                origin: place.origin,
                scale: place.scale,
                size: [width as f32 * view.transform[8], height as f32 * view.transform[9]],
                lod: place.lod,
                exact: place.exact as u32,
                background: [r, g, b, 1.0],
                border: view.border,
                source: [width as f32, height as f32, view.transform[10], 0.0],
                map_x: view.transform[0..4].try_into().unwrap(),
                map_y: view.transform[4..8].try_into().unwrap(),
                vignette_a,
                vignette_b,
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let shown = texture.create_view(&Default::default());
        let border = canvas.border_texture.as_ref().unwrap_or(&canvas.blank).create_view(&Default::default());
        let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("bg_view"),
            layout: &canvas.draw.get_bind_group_layout(0),
            entries: &[
                wgpu::BindGroupEntry { binding: 3, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 4, resource: wgpu::BindingResource::TextureView(&shown) },
                wgpu::BindGroupEntry { binding: 5, resource: wgpu::BindingResource::Sampler(&canvas.sampler) },
                wgpu::BindGroupEntry { binding: 9, resource: wgpu::BindingResource::TextureView(&border) },
            ],
        });
        let target = frame.texture.create_view(&Default::default());
        let background = wgpu::Color { r: r as f64, g: g as f64, b: b as f64, a: 1.0 };
        let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
            label: Some("view"),
            color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                view: &target,
                resolve_target: None,
                ops: wgpu::Operations { load: wgpu::LoadOp::Clear(background), store: wgpu::StoreOp::Store },
            })],
            depth_stencil_attachment: None,
            timestamp_writes: None,
            occlusion_query_set: None,
        });
        pass.set_pipeline(&canvas.draw);
        pass.set_bind_group(0, &bg, &[]);
        pass.draw(0..3, 0..1);
        drop(pass);
        Some(frame)
    }

    /// Encode filling `texture`'s mip levels, each from the one above.
    fn encode_mips(&self, encoder: &mut wgpu::CommandEncoder, canvas: &Canvas, texture: &wgpu::Texture) {
        let layout = canvas.mip.get_bind_group_layout(0);
        let level = |base_mip_level| {
            texture.create_view(&wgpu::TextureViewDescriptor {
                base_mip_level,
                mip_level_count: Some(1),
                ..Default::default()
            })
        };
        for i in 1..texture.mip_level_count() {
            let (finer, target) = (level(i - 1), level(i));
            let bg = self.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("bg_mip"),
                layout: &layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 5, resource: wgpu::BindingResource::Sampler(&canvas.sampler) },
                    wgpu::BindGroupEntry { binding: 6, resource: wgpu::BindingResource::TextureView(&finer) },
                ],
            });
            let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("mip"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &target,
                    resolve_target: None,
                    ops: wgpu::Operations { load: wgpu::LoadOp::Clear(wgpu::Color::BLACK), store: wgpu::StoreOp::Store },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            pass.set_pipeline(&canvas.mip);
            pass.set_bind_group(0, &bg, &[]);
            pass.draw(0..3, 0..1);
        }
    }

    /// The canvas's next frame, sized `width` × `height`.
    fn canvas_frame(&self, canvas: &mut Canvas, width: u32, height: u32) -> Option<wgpu::SurfaceTexture> {
        if canvas.size != (width, height) {
            canvas.surface.configure(
                &self.device,
                &wgpu::SurfaceConfiguration {
                    usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_DST,
                    format: CANVAS_FORMAT,
                    width,
                    height,
                    present_mode: wgpu::PresentMode::Fifo,
                    desired_maximum_frame_latency: 2,
                    alpha_mode: wgpu::CompositeAlphaMode::Opaque,
                    view_formats: Vec::new(),
                },
            );
            canvas.size = (width, height);
        }
        canvas.surface.get_current_texture().ok()
    }
}

/// A submitted resident film chain whose output is being mapped.
#[cfg(feature = "wgpu-backend")]
pub struct FilmChainReadback {
    device: wgpu::Device,
    device_lost: std::sync::Arc<std::sync::atomic::AtomicBool>,
    buffer: wgpu::Buffer,
    output: crate::ChainOutput,
    mapped: std::sync::mpsc::Receiver<Result<(), wgpu::BufferAsyncError>>,
    /// The render's full-image buffers, back to the pool once read.
    pool: ImagePool,
    images: ImageSet,
    width: u32,
    height: u32,
    t_start: web_time::Instant,
    cpu_setup_ms: f32,
}

#[cfg(feature = "wgpu-backend")]
impl FilmChainReadback {
    /// The chain's output. Waits for the GPU natively; a browser maps buffers
    /// only between tasks, so there call it after `on_mapped` has run.
    pub fn finish(self) -> crate::ChainResult {
        self.try_finish().expect("GPU film chain readback failed")
    }

    /// Fallible version of [`Self::finish`]: detects device loss or driver
    /// hangs instead of blocking indefinitely or panicking.
    pub fn try_finish(self) -> Result<crate::ChainResult, String> {
        let (width, height, buffer) = (self.width, self.height, &self.buffer);
        #[cfg(target_os = "android")]
        let map_result = {
            let deadline = web_time::Instant::now() + std::time::Duration::from_secs(30);
            let mut sleep_us = 250u64;
            loop {
                self.device.poll(wgpu::Maintain::Poll);
                match self.mapped.try_recv() {
                    Ok(res) => break res,
                    Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                        self.device_lost.store(true, std::sync::atomic::Ordering::Release);
                        return Err("GPU readback channel disconnected (device lost)".into());
                    }
                    Err(std::sync::mpsc::TryRecvError::Empty) => {}
                }
                if self.device_lost.load(std::sync::atomic::Ordering::Acquire) {
                    return Err("GPU device lost during render".into());
                }
                if web_time::Instant::now() >= deadline {
                    self.device_lost.store(true, std::sync::atomic::Ordering::Release);
                    tracing::error!("GPU readback timed out after 30 s; marking device lost");
                    return Err("GPU readback timed out".into());
                }
                std::thread::sleep(std::time::Duration::from_micros(sleep_us));
                sleep_us = (sleep_us * 2).min(2000);
            }
        };
        #[cfg(not(target_os = "android"))]
        let map_result = {
            self.device.poll(wgpu::Maintain::Wait);
            self.mapped.recv().map_err(|_| {
                self.device_lost.store(true, std::sync::atomic::Ordering::Release);
                "GPU readback channel disconnected".to_string()
            })?
        };
        map_result.map_err(|e| {
            self.device_lost.store(true, std::sync::atomic::Ordering::Release);
            format!("GPU buffer map failed: {e}")
        })?;
        let gpu_wait_ms = self.t_start.elapsed().as_secs_f32() * 1000.0 - self.cpu_setup_ms;
        let data = buffer.slice(..).get_mapped_range();
        let out = match self.output {
            crate::ChainOutput::Scan => {
                let out_f32: Vec<f32> = bytemuck::cast_slice(&data).to_vec();
                crate::ChainResult::Scan(ImageBuf::from_data(width, height, f32_to_scalars(out_f32)))
            }
            crate::ChainOutput::Rgba8 { .. } => crate::ChainResult::Rgba8 { width, height, rgba: data.to_vec() },
            crate::ChainOutput::Present { .. } => crate::ChainResult::Presented { width, height },
            crate::ChainOutput::GrainUsmSums { .. } => {
                let vals: &[u32] = bytemuck::cast_slice(&data);
                let mut sums = [0u64; 6];
                for c in 0..6 {
                    sums[c] = (vals[c] as u64) | ((vals[c + 6] as u64) << 32);
                }
                crate::ChainResult::GrainUsmSums(sums)
            }
        };
        drop(data);
        buffer.unmap();
        self.pool.put(self.images);
        tracing::debug!(
            cpu_setup_ms = format!("{:.1}", self.cpu_setup_ms),
            gpu_wait_ms = format!("{gpu_wait_ms:.1}"),
            readback_ms = format!(
                "{:.1}",
                self.t_start.elapsed().as_secs_f32() * 1000.0 - self.cpu_setup_ms - gpu_wait_ms
            ),
            "film chain timings"
        );
        Ok(out)
    }
}

/// The resident chain's full-image buffers, kept from one render to the next
/// of the same size in browsers, for the last two sizes: a slider's
/// interactive frames and the settled frame after it. There a new buffer
/// costs a few ms (the browser clears it) and a new readback buffer more,
/// which at preview sizes is a good part of a frame. Native renders make
/// them per render, so no full images stay on the GPU between renders
/// (docs/memory-scratch-reuse.md).
#[cfg(feature = "wgpu-backend")]
#[derive(Clone, Default)]
struct ImagePool(std::sync::Arc<std::sync::Mutex<Vec<ImageSet>>>);

/// At most this much stays pooled: preview frames on a large display, not an
/// export. Android keeps 192 MiB while active so a 2048×1536 clip frame's full
/// working set (`img_a`, `img_b`, two scratch buffers, `rgba`, `rgba_readback`)
/// stays pooled between consecutive clip frames, and `release_image_pool` drops
/// it to 0 MiB when the clip or editor finishes.
#[cfg(all(feature = "wgpu-backend", target_os = "android"))]
const MAX_POOLED_BYTES: u64 = 192 << 20;
#[cfg(all(feature = "wgpu-backend", not(target_os = "android")))]
const MAX_POOLED_BYTES: u64 = 512 << 20;

/// The pool's budget: `MAX_POOLED_BYTES`, or (Silvr, for timing runs)
/// `SPEKTRAFILM_POOL_MIB` mebibytes, read once.
#[cfg(feature = "wgpu-backend")]
fn max_pooled_bytes() -> u64 {
    static BYTES: std::sync::OnceLock<u64> = std::sync::OnceLock::new();
    *BYTES.get_or_init(|| {
        std::env::var("SPEKTRAFILM_POOL_MIB").ok().and_then(|v| v.parse::<u64>().ok()).map_or(MAX_POOLED_BYTES, |mib| mib << 20)
    })
}

/// Sets up to this size (a stock preview's, the brightness match's ≤ 256 px
/// trials) are pooled beside the frames'.
#[cfg(feature = "wgpu-backend")]
const SMALL_POOLED_PIXELS: u64 = 512 * 512;

#[cfg(feature = "wgpu-backend")]
impl ImagePool {
    /// The pooled buffers for an image of `size`, which a render in flight
    /// doesn't hold, since it took them.
    fn take(&self, size: (u32, u32), minimum_bytes: u64) -> ImageSet {
        static GENERATIONS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let mut sets = self.0.lock().unwrap();
        let free = match sets.iter().position(|set| set.size == size) {
            Some(i) => sets.remove(i).used,
            None => Vec::new(),
        };
        // Reuse this size's partial set even when the complete render would
        // exceed the pool budget. Only other sizes go before a large render.
        if minimum_bytes > max_pooled_bytes() {
            for set in sets.drain(..) {
                for (_, buffer) in set.used.iter().chain(&set.free) {
                    release(buffer);
                }
            }
        }
        let generation = GENERATIONS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) + 1;
        ImageSet { size, generation, free, used: Vec::new() }
    }

    /// Explicitly destroy pooled buffers and return the total bytes released.
    fn clear_counting(&self) -> u64 {
        let mut bytes = 0u64;
        for set in self.0.lock().unwrap().drain(..) {
            for (_, buffer) in set.used.iter().chain(&set.free) {
                bytes += buffer.size();
                release(buffer);
            }
        }
        bytes
    }

    /// Explicitly destroy buffers rather than waiting for worker-side JS GC.
    /// Includes unused buffers defensively, even though put() drains those.
    #[cfg_attr(not(target_arch = "wasm32"), allow(dead_code))]
    fn clear(&self) {
        let _ = self.clear_counting();
    }

    /// The scan (`img_b`) of render `generation`, of `size`, while the pool
    /// still holds that render's buffers unchanged: no later render has
    /// taken them, and they weren't let go.
    #[cfg_attr(not(target_arch = "wasm32"), allow(dead_code))]
    fn scan(&self, generation: u64, size: (u32, u32)) -> Option<wgpu::Buffer> {
        let sets = self.0.lock().unwrap();
        let set = sets.iter().find(|set| set.generation == generation && set.size == size)?;
        set.used.iter().find(|(label, _)| label == "img_b").map(|(_, buffer)| buffer.clone())
    }

    fn put(&self, mut set: ImageSet) {
        if !cfg!(any(target_arch = "wasm32", target_os = "android")) {
            return;
        }
        // What this render didn't reuse, and the sets that no longer fit,
        // are freed now (see `release`).
        let unused = std::mem::take(&mut set.free);
        let mut sets = self.0.lock().unwrap();
        sets.insert(0, set);
        // The last two frame sizes (a slider's and the settled one) and, on
        // the side, the last few small ones: the stock previews' and the
        // brightness match's renders then don't push out a frame's.
        let (mut frames, mut small) = (0, 0);
        let (kept, evicted): (Vec<_>, Vec<_>) = std::mem::take(&mut *sets).into_iter().partition(|set| {
            let (count, most) = if u64::from(set.size.0) * u64::from(set.size.1) <= SMALL_POOLED_PIXELS {
                (&mut small, 3)
            } else {
                (&mut frames, 2)
            };
            *count += 1;
            *count <= most
        });
        *sets = kept;
        Self::trim(&mut sets, max_pooled_bytes());
        for (_, buffer) in unused.iter().chain(evicted.iter().flat_map(|set| &set.used)) {
            release(buffer);
        }
    }

    /// Keep partial sets, newest first, within the SAME byte budget. A 12 MP
    /// frame's four RGB buffers alone exceed 512 MiB: evicting the entire set
    /// made every zoom edit allocate all four again before Safari reclaimed
    /// the old ones. Keep the buffers that fit (including img_b for Post).
    fn trim(sets: &mut Vec<ImageSet>, mut bytes: u64) {
        for set in sets.iter_mut() {
            set.used.retain(|(_, buffer)| {
                if buffer.size() <= bytes {
                    bytes -= buffer.size();
                    true
                } else {
                    release(buffer);
                    false
                }
            });
        }
        sets.retain(|set| !set.used.is_empty());
    }
}

/// One render's full-image buffers, from the [`ImagePool`].
#[cfg(feature = "wgpu-backend")]
struct ImageSet {
    size: (u32, u32),
    /// Which render took it, counting up.
    generation: u64,
    free: Vec<(String, wgpu::Buffer)>,
    used: Vec<(String, wgpu::Buffer)>,
}

#[cfg(feature = "wgpu-backend")]
impl ImageSet {
    /// The last render's buffer `label`, or a new one.
    fn buffer(&mut self, device: &wgpu::Device, label: &str, size: u64, usage: wgpu::BufferUsages) -> wgpu::Buffer {
        let pooled = self.free.iter().position(|(l, _)| l == label).map(|i| self.free.swap_remove(i).1);
        let buffer = match pooled {
            Some(buffer) if buffer.size() == size && buffer.usage() == usage => buffer,
            old => {
                // E.g. an FFT grid whose radius changed: free the old grid
                // before allocating its replacement, not at render completion.
                if let Some(old) = old { release(&old); }
                device.create_buffer(&wgpu::BufferDescriptor { label: Some(label), size, usage, mapped_at_creation: false })
            }
        };
        self.used.push((label.to_owned(), buffer.clone()));
        buffer
    }
}

#[cfg(feature = "wgpu-backend")]
impl crate::PendingFilmChain for FilmChainReadback {
    fn finish(self: Box<Self>) -> crate::ChainResult {
        FilmChainReadback::finish(*self)
    }

    fn try_finish(self: Box<Self>) -> Result<crate::ChainResult, String> {
        FilmChainReadback::try_finish(*self)
    }
}

/// Per-stage GPU timing for the resident chain, enabled with
/// `SPEKTRAFILM_GPU_PROFILE=1`: each `mark` submits the work encoded since
/// the previous mark and waits for it, so the stage's wall time is mostly GPU
/// time (plus ~0.1 ms of submit overhead). Changes nothing when disabled.
#[cfg(feature = "wgpu-backend")]
struct GpuStageProfiler<'a> {
    device: &'a wgpu::Device,
    queue: &'a wgpu::Queue,
    enabled: bool,
    last: web_time::Instant,
    rows: Vec<(&'static str, f64)>,
}

#[cfg(feature = "wgpu-backend")]
impl<'a> GpuStageProfiler<'a> {
    fn new(device: &'a wgpu::Device, queue: &'a wgpu::Queue) -> Self {
        let enabled = std::env::var_os("SPEKTRAFILM_GPU_PROFILE").is_some();
        Self { device, queue, enabled, last: web_time::Instant::now(), rows: Vec::new() }
    }

    fn mark(&mut self, name: &'static str, encoder: &mut wgpu::CommandEncoder) {
        if !self.enabled {
            return;
        }
        let done = std::mem::replace(encoder, self.device.create_command_encoder(&Default::default()));
        self.queue.submit(Some(done.finish()));
        self.device.poll(wgpu::Maintain::Wait);
        let now = web_time::Instant::now();
        self.rows.push((name, (now - self.last).as_secs_f64() * 1e3));
        self.last = now;
    }

    fn report(&self) {
        if !self.enabled {
            return;
        }
        let total: f64 = self.rows.iter().skip(1).map(|r| r.1).sum();
        for (name, ms) in &self.rows {
            eprintln!("gpu stage {name:<20} {ms:8.1} ms");
        }
        eprintln!("gpu stages total (without upload) {total:.1} ms");
    }
}

#[cfg(feature = "wgpu-backend")]
#[derive(Clone)]
struct CachedPipelineRef {
    pipeline: wgpu::ComputePipeline,
    layout: wgpu::BindGroupLayout,
    /// See [`CachedPipeline::workgroup_size`].
    workgroup_size: u32,
}

#[cfg(feature = "wgpu-backend")]
struct GpuBuffer {
    data: Vec<u8>,
    binding_type: wgpu::BufferBindingType,
    usage: wgpu::BufferUsages,
}

#[cfg(feature = "wgpu-backend")]
impl GpuBuffer {
    fn uniform(data: &[u8]) -> Self {
        Self {
            data: data.to_vec(),
            binding_type: wgpu::BufferBindingType::Uniform,
            usage: wgpu::BufferUsages::UNIFORM,
        }
    }
    fn storage_ro(data: &[u8]) -> Self {
        Self {
            data: data.to_vec(),
            binding_type: wgpu::BufferBindingType::Storage { read_only: true },
            usage: wgpu::BufferUsages::STORAGE,
        }
    }
    fn storage_rw(data: &[u8]) -> Self {
        Self {
            data: data.to_vec(),
            binding_type: wgpu::BufferBindingType::Storage { read_only: false },
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        }
    }
}

#[cfg(feature = "wgpu-backend")]
impl ComputeBackend for WgpuBackend {
    fn colorspace_convert(&self, img: &ImageBuf, matrix: &[[f32; 3]; 3]) -> ImageBuf {
        cpu_backend::CpuBackend.colorspace_convert(img, matrix)
    }
    fn cctf_encode_srgb(&self, img: &ImageBuf) -> ImageBuf {
        cpu_backend::CpuBackend.cctf_encode_srgb(img)
    }
    fn cctf_decode_srgb(&self, img: &ImageBuf) -> ImageBuf {
        cpu_backend::CpuBackend.cctf_decode_srgb(img)
    }
    fn gaussian_blur(&self, img: &ImageBuf, sigma: f32) -> ImageBuf {
        if sigma <= 0.0 {
            return img.clone();
        }
        self.gaussian_blur_multi_gpu(img, &[sigma]).pop().unwrap()
    }
    fn gaussian_blur_multi(&self, img: &ImageBuf, sigmas: &[f32]) -> Vec<ImageBuf> {
        if sigmas.is_empty() {
            return Vec::new();
        }
        self.gaussian_blur_multi_gpu(img, sigmas)
    }
    fn table_lookup(&self, img: &ImageBuf, table_x: &[f32], table_y: &[[f32; 3]]) -> ImageBuf {
        cpu_backend::CpuBackend.table_lookup(img, table_x, table_y)
    }
    fn lut3d_interp(&self, img: &ImageBuf, lut: &Lut3D) -> ImageBuf {
        cpu_backend::CpuBackend.lut3d_interp(img, lut)
    }

    fn scan_spectral(
        &self,
        density_cmy: &ImageBuf,
        channel_density: &[[f64; 3]],
        base_density: &[f64],
        illuminant: &[f64],
        normalization: f64,
        cat: &[[f64; 3]; 3],
        xyz_to_rgb: &[[f64; 3]; 3],
    ) -> ImageBuf {
        // GPU live-preview path collapses CAT and XYZ→RGB into a single
        // matrix — small precision drop acceptable for preview, matches
        // the same trade-off as `hanatos2025_rgb_to_raw`.
        let combined: [[f64; 3]; 3] = {
            let mut out = [[0.0f64; 3]; 3];
            for i in 0..3 {
                for j in 0..3 {
                    out[i][j] = xyz_to_rgb[i][0] * cat[0][j]
                        + xyz_to_rgb[i][1] * cat[1][j]
                        + xyz_to_rgb[i][2] * cat[2][j];
                }
            }
            out
        };
        let xyz_to_rgb = &combined;
        let n_wl = channel_density
            .len()
            .min(illuminant.len())
            .min(spektrafilm_math::spectral::N_WAVELENGTHS);
        let n_pixels = density_cmy.pixel_count() as u32;

        let taps = build_spectral_taps(
            channel_density,
            base_density,
            illuminant,
            |wl| [
                spektrafilm_math::spectral::CMF_X_F64[wl],
                spektrafilm_math::spectral::CMF_Y_F64[wl],
                spektrafilm_math::spectral::CMF_Z_F64[wl],
            ],
            n_wl,
        );
        // Standalone scan path carries no B&W remap (the resident chain
        // is the only caller that sets it). Identity / disabled.
        // w=1: skip the shader clamp — the per-stage CPU callers
        // (glare, gamut compression, blur/unsharp) expect the
        // unclamped scan RGB, exactly like `scan_spectral_cpu` returns;
        // the final encoding happens at the end of the scanning stage.
        let params_bytes = pack_scan_params(
            density_cmy.width,
            density_cmy.height,
            normalization as f32,
            [xyz_to_rgb[0][0] as f32, xyz_to_rgb[1][0] as f32, xyz_to_rgb[2][0] as f32, 0.0],
            [xyz_to_rgb[0][1] as f32, xyz_to_rgb[1][1] as f32, xyz_to_rgb[2][1] as f32, 0.0],
            [xyz_to_rgb[0][2] as f32, xyz_to_rgb[1][2] as f32, xyz_to_rgb[2][2] as f32, 0.0],
            [1.0, 0.0, 0.0, 1.0],
            &taps,
        );
        let input_f32 = scalars_to_f32(&density_cmy.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let result = self.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),
            &[
                GpuBuffer::uniform(&params_bytes),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            2, // output buffer index
        );

        ImageBuf::from_data(
            density_cmy.width,
            density_cmy.height,
            f32_to_scalars(result),
        )
    }

    fn print_spectral(
        &self,
        density_cmy: &ImageBuf,
        channel_density: &[[f64; 3]],
        base_density: &[f64],
        illuminant: &[f64],
        sensitivity: &[[f64; 3]],
        normalization_factor: f64,
        preflash: [f64; 3],
    ) -> ImageBuf {
        let n_wl = channel_density
            .len()
            .min(illuminant.len())
            .min(sensitivity.len());
        let n_pixels = density_cmy.pixel_count() as u32;

        let taps = build_spectral_taps(
            channel_density,
            base_density,
            illuminant,
            |wl| sensitivity[wl],
            n_wl,
        );
        let params_bytes = pack_print_params(
            density_cmy.width,
            density_cmy.height,
            normalization_factor as f32,
            [preflash[0] as f32, preflash[1] as f32, preflash[2] as f32],
            false,
            &taps,
        );
        let input_f32 = scalars_to_f32(&density_cmy.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let result = self.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),
            &[
                GpuBuffer::uniform(&params_bytes),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_rw(&output_bytes),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&[1.0f32])),
            ],
            n_pixels,
            2, // output buffer index
        );

        ImageBuf::from_data(
            density_cmy.width,
            density_cmy.height,
            f32_to_scalars(result),
        )
    }

    fn hanatos2025_rgb_to_raw(
        &self,
        image: &ImageBuf,
        tc_lut: &spektrafilm_math::spectral::TcLut,
        color_space: &str,
        ref_illuminant: &[f32],
        cat16: bool,
        guard: bool,
    ) -> ImageBuf {
        // GPU live-preview path collapses the two-step CAT02 adaptation
        // into a single matmul — small visible-spectrum precision drop
        // that's acceptable for preview. The CPU path keeps the two-step
        // for export bit-parity with Python.
        let rgb_to_adapted_xyz = spektrafilm_math::spectral::build_rgb_to_adapted_xyz(
            color_space,
            ref_illuminant,
            cat16,
        );
        let rgb_to_adapted_xyz = &rgb_to_adapted_xyz;
        let n_pixels = image.pixel_count() as u32;
        let lut_size = tc_lut.size as u32;

        // Pack uniform: mat3x3 in std140 = 3 vec4 columns. f32 only on GPU.
        // WGSL columns are read as columns of the matrix; storing row-major as
        // [col[0], col[1], col[2]] where col[j][i] = mat[i][j].
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            lut_size: u32,
            _pad: u32,
            col0: [f32; 4],
            col1: [f32; 4],
            col2: [f32; 4],
        }

        let m = rgb_to_adapted_xyz;
        let params = Params {
            width: image.width,
            height: image.height,
            lut_size,
            _pad: 0,
            col0: [m[0][0] as f32, m[1][0] as f32, m[2][0] as f32, 0.0],
            col1: [m[0][1] as f32, m[1][1] as f32, m[2][1] as f32, 0.0],
            col2: [m[0][2] as f32, m[1][2] as f32, m[2][2] as f32, 0.0],
        };

        // TC LUT data is f64 on disk; narrow to f32 at the GPU boundary.
        let tc_lut_f32: Vec<f32> = tc_lut.data.iter().map(|&v| v as f32).collect();
        let mut input_f32 = scalars_to_f32(&image.data);
        if guard {
            let guard_params = SpectralGuardParams::new(n_pixels, m);
            input_f32 = std::borrow::Cow::Owned(self.dispatch_compute(
                SPECTRAL_GUARD_WGSL,
                &[
                    GpuBuffer::uniform(bytemuck::bytes_of(&guard_params)),
                    GpuBuffer::storage_rw(bytemuck::cast_slice(&input_f32)),
                ],
                n_pixels,
                1,
            ));
        }
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let result = self.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/hanatos2025_rgb_to_raw.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&tc_lut_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            3, // output buffer index
        );

        ImageBuf::from_data(image.width, image.height, f32_to_scalars(result))
    }

    fn density_curve_interp(
        &self,
        log_raw: &ImageBuf,
        log_exposure: &[f64],
        density_curves: &[[f64; 3]],
        gamma_factor: f64,
    ) -> ImageBuf {
        let n_pixels = log_raw.pixel_count() as u32;
        let k = log_exposure.len() as u32;

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            k: u32,
            uniform_grid: u32,
            gamma_inv: [f32; 3],
            _pad: f32,
        }
        let gamma_inv = if gamma_factor.abs() > 1e-12 {
            (1.0 / gamma_factor) as f32
        } else {
            1.0
        };
        let params = Params {
            width: log_raw.width,
            height: log_raw.height,
            k,
            uniform_grid: density_grid_mode(log_exposure, [gamma_inv; 3]),
            gamma_inv: [gamma_inv; 3],
            _pad: 0.0,
        };

        let log_exp_f32: Vec<f32> = log_exposure.iter().map(|&v| v as f32).collect();
        let curves_f32: Vec<f32> = density_curves
            .iter()
            .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
            .collect();
        let input_f32 = scalars_to_f32(&log_raw.data);
        let output_bytes = vec![0u8; n_pixels as usize * 3 * 4];

        let result = self.dispatch_compute(
            include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
            &[
                GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&input_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&log_exp_f32)),
                GpuBuffer::storage_ro(bytemuck::cast_slice(&curves_f32)),
                GpuBuffer::storage_rw(&output_bytes),
            ],
            n_pixels,
            4, // output buffer index
        );

        ImageBuf::from_data(log_raw.width, log_raw.height, f32_to_scalars(result))
    }

    fn try_run_film_chain(&self, params: &crate::FilmChainParams<'_>) -> Option<ImageBuf> {
        if self.is_device_lost() {
            return None;
        }
        self.film_chain_capacity(params).ok()?;
        match self.start_film_chain(params, crate::ChainOutput::Scan, Box::new(|| {})).try_finish() {
            Ok(crate::ChainResult::Scan(image)) => Some(image),
            Ok(_) => unreachable!("a scan was asked for"),
            Err(err) => {
                tracing::warn!(%err, "GPU film chain failed; falling back to CPU");
                None
            }
        }
    }

    fn submit_film_chain(
        &self,
        params: &crate::FilmChainParams<'_>,
        output: crate::ChainOutput,
        on_mapped: Box<dyn FnOnce() + Send>,
    ) -> Option<Box<dyn crate::PendingFilmChain>> {
        if self.is_device_lost() {
            return None;
        }
        self.film_chain_capacity(params).ok()?;
        Some(Box::new(self.start_film_chain(params, output, on_mapped)))
    }

    #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
    fn image_capacity(&self, width: u32, height: u32) -> Result<(), String> {
        if self.is_device_lost() {
            return Err("GPU device lost".into());
        }
        let bytes = self.capacity.image(width, height)?;
        self.admit(bytes)
    }

    #[cfg(any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32"))]
    fn film_chain_capacity(&self, params: &crate::FilmChainParams<'_>) -> Result<(), String> {
        if self.is_device_lost() {
            return Err("GPU device lost".into());
        }
        let mut bytes = self.capacity.image(params.image.width, params.image.height)?;
        // Camera and enlarger FFT states are prepared together and remain
        // alive through readback, even though their passes run sequentially.
        for plan in params.diffusion.iter().chain(
            params.enlarger_diffusion.iter().filter(|_| !params.scan_film && params.lab_scan.is_none()),
        ) {
            let radius2 = plan.psf.radius.checked_mul(2).ok_or("FFT radius overflow")?;
            let padded = |dimension: u32| -> Result<u32, String> {
                let target = dimension.checked_add(radius2).ok_or("FFT dimension overflow")?;
                // Check before searching for a smooth length; this also keeps
                // fft_size's u32 increments far away from overflow.
                self.capacity.buffer(u64::from(target) * 8, "FFT dimension")?;
                Ok(fft_size(target))
            };
            let grid = u64::from(padded(params.image.width)?)
                * u64::from(padded(params.image.height)?);
            self.capacity.buffer(grid.checked_mul(8).ok_or("FFT buffer overflow")?, "FFT grid")?;
            bytes = grid.checked_mul(20).and_then(|n| bytes.checked_add(n))
                .ok_or("FFT working-set overflow")?;
        }
        if let Some(cp) = params.chroma_denoise.as_ref() {
            let grid = cp.grid_bytes(params.image.width, params.image.height);
            self.capacity.buffer(grid / 2, "colour noise grid")?;
            bytes = bytes.checked_add(grid).ok_or("colour noise working-set overflow")?;
        }
        self.admit(bytes)
    }

    fn release_film_cache(&self) -> u64 {
        let mut bytes = 0;
        for entry in self.film_cache.lock().unwrap().drain(..) {
            bytes += entry.buffer.size();
            release(&entry.buffer);
        }
        bytes
    }

    fn release_glare_cache(&self) -> u64 {
        let mut bytes = 0;
        for field in self.glare_cache.lock().unwrap().drain(..) {
            bytes += field.buffer.size();
            release(&field.buffer);
        }
        bytes
    }

    fn release_image_pool(&self) -> u64 {
        self.image_pool.clear_counting()
    }

    fn resident_chain_applies_post_scan(&self) -> bool {
        true
    }

    fn is_gpu(&self) -> bool {
        true
    }

    fn is_healthy(&self) -> bool {
        !self.is_device_lost()
    }

    fn name(&self) -> &str {
        "wgpu (GPU)"
    }
}

/// Pre-built halation passes — owns the per-sigma kernel buffers, params
/// buffers, and bind groups so they live long enough for the encoder.
///
/// The CPU equivalent is `spektrafilm_model::diffusion::apply_halation_um`.
/// All passes operate on the resident image buffer (passed in as `buf_b`),
/// using `buf_a` as blur intermediate and two shared scratch buffers
/// `buf_c` / `buf_d` for scatter outputs and the halation accumulator.
#[cfg(feature = "wgpu-backend")]
struct HalationState {
    // Owns all the auxiliary buffers + bind groups; only `encode_passes` is
    // called from the hot path.
    buf_c: wgpu::Buffer,
    buf_d: wgpu::Buffer,
    scatter_blurs: Vec<RefBlur>,         // core + full-res tail components
    scatter_reduced: Vec<ReducedBlurGroup>, // downsampled broad scatter tail components
    scatter_mix: DispatchJob,
    halation_blurs: Vec<RefBlur>,        // full-res fallback when small/narrow
    halation_reduced: Option<ReducedBlurGroup>, // downsampled bounces + fused a_tot add & renorm
    halation_final_add: Option<DispatchJob>,
}

#[cfg(feature = "wgpu-backend")]
struct DispatchJob {
    _params_buf: wgpu::Buffer,
    pipeline: CachedPipelineRef,
    bg: wgpu::BindGroup,
}

/// One dispatch of a [`RefBlur`].
#[cfg(feature = "wgpu-backend")]
struct RefBlurPass {
    _params_buf: wgpu::Buffer,
    _kernel_buf: Option<wgpu::Buffer>,
    pipeline: CachedPipelineRef,
    bg: wgpu::BindGroup,
    workgroups: (u32, u32),
}

/// Per-channel separable Gaussian that reproduces the CPU reference
/// `spektrafilm_math::gaussian::gaussian_blur_channel`: FIR with
/// `radius = int(3σ + 0.5)` below σ = 3, Young–van Vliet IIR from σ = 3 on.
/// Writes `out[c] = scale[c] * blur(src[c], σ[c])`, or adds it to `out` when
/// `accumulate` is set. `mid` must differ from `src` and `out`; `out` may be
/// `src` (an in-place blur), since each dispatch binds only the buffers it
/// uses and every pass reads `src` before the last one writes `out`.
#[cfg(feature = "wgpu-backend")]
struct RefBlur {
    passes: Vec<RefBlurPass>,
}

/// Output store operation performed by the vertical pass of [`RefBlur`].
#[cfg(feature = "wgpu-backend")]
#[derive(Clone, Copy)]
#[repr(u32)]
enum RefBlurStoreMode {
    /// `output = scale * blur`
    Store = 0,
    /// `output += scale * blur`
    Add = 1,
    /// `output = max(scale * blur, 0.0)` (Row #4a: fused grain USM clamp)
    ClampZero = 2,
    /// `output = (1.0 + scale) * output - scale * blur` (Row #6b: fused in-place unsharp)
    UnsharpCombine = 3,
}

/// Amplitude and σ/λ ratio of the three Gaussians that approximate an
/// exponential PSF. Same table as `exponential_filter_channel` (Python
/// `_EXPONENTIAL_GAUSSIAN_FITS[3]`).
#[cfg(feature = "wgpu-backend")]
const EXPONENTIAL_GAUSSIAN_FIT: [(f64, f64); 3] = [(0.1633, 0.5360), (0.6496, 1.5236), (0.1870, 2.7684)];

/// True when `build_ref_blur_channels` produces at least a 3-tap filter on
/// `sigma`. For `0 < sigma < 1/6`, `(3.0 * sigma + 0.5) as u32 == 0`, so the
/// FIR kernel is the 1-tap identity `[1.0]` and dispatching the blur shrinks to
/// nothing.
#[cfg(feature = "wgpu-backend")]
fn ref_blur_effective(sigma: f32) -> bool {
    let s = sigma as f64;
    s >= 3.0 || (s > 0.0 && ((3.0 * s + 0.5) as u32) > 0)
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_ref_blur(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    src: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    out: &wgpu::Buffer,
    sigma: [f32; 3],
    scale: [f32; 3],
    accumulate: bool,
    label: &str,
) -> RefBlur {
    build_ref_blur_channels(device, backend, width, height, src, mid, out, sigma, scale, accumulate, [true; 3], label)
}

/// [`build_ref_blur`] for the channels set in `active` only; the others are
/// left as they are in `out`.
#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_ref_blur_channels(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    src: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    out: &wgpu::Buffer,
    sigma: [f32; 3],
    scale: [f32; 3],
    accumulate: bool,
    active: [bool; 3],
    label: &str,
) -> RefBlur {
    let mode = if accumulate { RefBlurStoreMode::Add } else { RefBlurStoreMode::Store };
    build_ref_blur_mode(device, backend, width, height, src, mid, out, sigma, scale, mode, active, label)
}

/// [`build_ref_blur_channels`] with an explicit vertical store mode (`Store`,
/// `Add`, `ClampZero`, or in-place `UnsharpCombine`).
#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_ref_blur_mode(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    src: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    out: &wgpu::Buffer,
    sigma: [f32; 3],
    scale: [f32; 3],
    store_mode: RefBlurStoreMode,
    active: [bool; 3],
    label: &str,
) -> RefBlur {
    let fir_layout = [
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    // Separate shaders per direction, so the row pass reserves only the
    // workgroup memory it needs.
    let fir_rows_pipe = backend.cached_pipeline(include_str!("../../spektrafilm-shaders/wgsl/ref_blur_fir_rows.wgsl"), &fir_layout);
    let fir_cols_pipe = backend.cached_pipeline(include_str!("../../spektrafilm-shaders/wgsl/ref_blur_fir_cols.wgsl"), &fir_layout);
    let iir_layout = [
        wgpu::BufferBindingType::Uniform,
        wgpu::BufferBindingType::Storage { read_only: true },
        wgpu::BufferBindingType::Storage { read_only: false },
        wgpu::BufferBindingType::Storage { read_only: false },
    ];
    // Rows: segmented (ref_blur_iir_rows.wgsl). Columns: one invocation per
    // channel of a column.
    let iir_rows_pipe = backend.cached_pipeline(include_str!("../../spektrafilm-shaders/wgsl/ref_blur_iir_rows.wgsl"), &iir_layout);
    let iir_cols_pipe = backend.cached_pipeline(include_str!("../../spektrafilm-shaders/wgsl/ref_blur_iir_cols.wgsl"), &iir_layout);
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct FirParams {
        width: u32,
        height: u32,
        accumulate: u32,
        radius: u32,
        mask: [u32; 4],
        scale: [f32; 4],
    }
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct IirParams {
        width: u32,
        height: u32,
        vertical: u32,
        accumulate: u32,
        mask: [u32; 4],
        scale: [f32; 4],
        g1: [f32; 4],
        g2: [f32; 4],
        c2: [f32; 4],
    }
    // Channels at σ ≥ 3 share one IIR job (one thread per line filters all of
    // them); the rest share one FIR job per direction.
    let mut iir = IirParams {
        width,
        height,
        vertical: 0,
        accumulate: store_mode as u32,
        mask: [0; 4],
        scale: [scale[0], scale[1], scale[2], 0.0],
        g1: [0.0; 4],
        g2: [0.0; 4],
        c2: [0.0; 4],
    };
    let mut passes = Vec::with_capacity(4);
    // Channels below σ = 3 share one FIR job per direction, each with its
    // own kernel (`fir_kernels`, padded to the largest radius below).
    let mut fir = FirParams {
        width,
        height,
        accumulate: 0,
        radius: 0,
        mask: [0; 4],
        scale: [1.0; 4],
    };
    let mut fir_kernels: [Vec<f32>; 3] = Default::default();
    for c in 0..3u32 {
        if !active[c as usize] {
            continue;
        }
        let s = sigma[c as usize] as f64;
        if s < 3.0 {
            // Same kernel as `make_gaussian_kernel`, built in f64.
            // σ ≤ 0 is the identity (the CPU's `gaussian_blur_channel`
            // copies), so one channel can stay unblurred among others.
            let radius = if s > 0.0 { (3.0 * s + 0.5) as u32 } else { 0 };
            let s2 = 2.0 * s * s;
            let kernel: Vec<f64> = (0..=2 * radius)
                .map(|i| {
                    let x = i as f64 - radius as f64;
                    if s > 0.0 { (-x * x / s2).exp() } else { 1.0 }
                })
                .collect();
            let sum: f64 = kernel.iter().sum();
            let ci = c as usize;
            fir.mask[ci] = 1;
            fir.radius = fir.radius.max(radius);
            fir.scale[ci] = scale[ci];
            fir_kernels[ci] = kernel.iter().map(|v| (v / sum) as f32).collect();
        } else {
            // The same filter as `iir_blur_1d`, factored into a first- and a
            // second-order section (see `IirCascade`).
            let k = IirCascade::young_van_vliet(s);
            let ci = c as usize;
            iir.mask[ci] = 1;
            iir.g1[ci] = k.g1 as f32;
            iir.g2[ci] = k.g2 as f32;
            iir.c2[ci] = k.c2 as f32;
        }
    }
    if fir.mask.iter().any(|&m| m != 0) {
        // Rows of 2·r_max + 1 taps, each kernel centred, zeros around it.
        let taps = 2 * fir.radius as usize + 1;
        let mut padded = vec![0.0f32; 3 * taps];
        for (c, k) in fir_kernels.iter().enumerate() {
            let start = c * taps + (taps - k.len()) / 2;
            padded[start..start + k.len()].copy_from_slice(k);
        }
        let kernel_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("{label}_fir_kernels")),
            contents: bytemuck::cast_slice(&padded),
            usage: wgpu::BufferUsages::STORAGE,
        });
        for vertical in [0u32, 1] {
            let (input, output) = if vertical == 0 { (src, mid) } else { (mid, out) };
            let params = FirParams {
                accumulate: if vertical == 0 { 0 } else { store_mode as u32 },
                scale: if vertical == 0 { [1.0; 4] } else { fir.scale },
                ..fir
            };
            let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(&format!("{label}_fir_params_{vertical}")),
                contents: bytemuck::bytes_of(&params),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let pipeline = if vertical == 0 { &fir_rows_pipe } else { &fir_cols_pipe };
            let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some(&format!("{label}_fir_bg_{vertical}")),
                layout: &pipeline.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: input.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: kernel_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: output.as_entire_binding() },
                ],
            });
            // 256-pixel row segments (numbered row by row, wrapped into
            // y), or 16 × 32 blocks.
            let workgroups = if vertical == 0 {
                linear_dispatch_grid(width.div_ceil(256) * height, 1)
            } else {
                (width.div_ceil(16), height.div_ceil(32))
            };
            passes.push(RefBlurPass {
                _params_buf: params_buf,
                _kernel_buf: Some(kernel_buf.clone()),
                pipeline: pipeline.clone(),
                bg,
                workgroups,
            });
        }
    }
    if iir.mask.iter().any(|&m| m != 0) {
        // The row passes read src and write mid; the column pass filters mid
        // and writes out. The column pass binds a placeholder for src, so out
        // may alias src.
        let placeholder = backend.transient(device.create_buffer(&wgpu::BufferDescriptor {
            label: Some(&format!("{label}_iir_unused")),
            size: 16,
            usage: wgpu::BufferUsages::STORAGE,
            mapped_at_creation: false,
        }));
        // Rows: six dispatches of the segmented recursion (zero-state runs,
        // scan over segments, final runs; forward then backward).
        let segments = width.div_ceil(IIR_ROW_SEGMENT).clamp(1, 64);
        let seg_len = width.div_ceil(segments);
        let segments = width.div_ceil(seg_len);
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct RowParams {
            width: u32,
            height: u32,
            segments: u32,
            seg_len: u32,
            mode: u32,
            _pad: [u32; 3],
            mask: [u32; 4],
            g1: [f32; 4],
            g2: [f32; 4],
            c2: [f32; 4],
            a: [[f32; 4]; 9],
        }
        let mut a = [[0.0f32; 4]; 9];
        for c in 0..3 {
            if iir.mask[c] != 0 {
                let m = iir_step_matrix(iir.g1[c], iir.g2[c], iir.c2[c]);
                let p = mat3_pow(m, seg_len);
                for r in 0..3 {
                    a[3 * c + r] = [p[r][0] as f32, p[r][1] as f32, p[r][2] as f32, 0.0];
                }
            }
        }
        let state_buf = backend.transient(device.create_buffer(&wgpu::BufferDescriptor {
            label: Some(&format!("{label}_iir_row_state")),
            size: (height as u64) * (segments as u64) * 9 * 4,
            usage: wgpu::BufferUsages::STORAGE,
            mapped_at_creation: false,
        }));
        for mode in 0..6u32 {
            let params = RowParams {
                width,
                height,
                segments,
                seg_len,
                mode,
                _pad: [0; 3],
                mask: iir.mask,
                g1: iir.g1,
                g2: iir.g2,
                c2: iir.c2,
                a,
            };
            let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(&format!("{label}_iir_row_params_{mode}")),
                contents: bytemuck::bytes_of(&params),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some(&format!("{label}_iir_row_bg_{mode}")),
                layout: &iir_rows_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: src.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: mid.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: state_buf.as_entire_binding() },
                ],
            });
            // Phase 1: one invocation per row and channel; phases 0 and 2:
            // one workgroup per segment of 32 rows.
            let workgroups = if mode % 3 == 1 {
                linear_dispatch_grid(3 * height, 96)
            } else {
                linear_dispatch_grid(segments * height.div_ceil(32), 1)
            };
            passes.push(RefBlurPass {
                _params_buf: params_buf,
                _kernel_buf: Some(state_buf.clone()),
                pipeline: iir_rows_pipe.clone(),
                bg,
                workgroups,
            });
        }
        // Columns: mid filtered in place, written to out.
        let params = IirParams { vertical: 1, ..iir };
        let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("{label}_iir_params_1")),
            contents: bytemuck::bytes_of(&params),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some(&format!("{label}_iir_bg_1")),
            layout: &iir_cols_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: placeholder.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: mid.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: out.as_entire_binding() },
            ],
        });
        passes.push(RefBlurPass {
            _params_buf: params_buf,
            _kernel_buf: Some(placeholder.clone()),
            pipeline: iir_cols_pipe.clone(),
            bg,
            workgroups: linear_dispatch_grid(3 * width, iir_cols_pipe.workgroup_size),
        });
    }
    RefBlur { passes }
}

/// [`build_ref_blur`] with a true Gaussian kernel at every σ, reproducing the
/// CPU's `gaussian_blur_channel_exact`; all channels share σ. Beyond σ = 16 it
/// blurs in steps, and then `src` is left overwritten.
#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_exact_blur(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    src: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    out: &wgpu::Buffer,
    sigma: f32,
    scale: [f32; 3],
    accumulate: bool,
    label: &str,
) -> RefBlur {
    if sigma < 3.0 {
        return build_ref_blur(device, backend, width, height, src, mid, out, [sigma; 3], scale, accumulate, label);
    }
    let pipeline = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/ref_blur_fir_wide.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        width: u32,
        height: u32,
        vertical: u32,
        accumulate: u32,
        radius: u32,
        _pad: [u32; 3],
        scale: [f32; 4],
    }
    let (steps, s) = spektrafilm_math::gaussian::exact_blur_steps(sigma as f64);
    let radius = (3.0 * s + 0.5) as u32;
    assert!(radius <= 48, "the wide blur's kernel ends at 48 pixels");
    let kernel: Vec<f64> = (0..=2 * radius)
        .map(|i| {
            let x = i as f64 - radius as f64;
            (-x * x / (2.0 * s * s)).exp()
        })
        .collect();
    let sum: f64 = kernel.iter().sum();
    let kernel: Vec<f32> = kernel.iter().map(|v| (v / sum) as f32).collect();
    let kernel_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some(&format!("{label}_wide_kernel")),
        contents: bytemuck::cast_slice(&kernel),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let mut passes = Vec::with_capacity(2 * steps);
    for step in 0..steps {
        let last = step + 1 == steps;
        for vertical in [false, true] {
            let (input, output) = match (vertical, last) {
                (false, _) => (src, mid),
                (true, false) => (mid, src),
                (true, true) => (mid, out),
            };
            let params = Params {
                width,
                height,
                vertical: vertical as u32,
                accumulate: (vertical && last && accumulate) as u32,
                radius,
                _pad: [0; 3],
                scale: if vertical && last { [scale[0], scale[1], scale[2], 0.0] } else { [1.0; 4] },
            };
            let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(&format!("{label}_wide_params")),
                contents: bytemuck::bytes_of(&params),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some(&format!("{label}_wide_bg")),
                layout: &pipeline.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: input.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: kernel_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: output.as_entire_binding() },
                ],
            });
            // Groups of 128 pixels along the blur × 4 lines.
            let (along, lines) = if vertical { (height, width) } else { (width, height) };
            passes.push(RefBlurPass {
                _params_buf: params_buf,
                _kernel_buf: Some(kernel_buf.clone()),
                pipeline: pipeline.clone(),
                bg,
                workgroups: (along.div_ceil(128), lines.div_ceil(4)),
            });
        }
    }
    RefBlur { passes }
}

/// The third-order Young–van Vliet recursion of `iir_blur_1d`,
/// `w = a·x + b1·w₁ + b2·w₂ + b3·w₃`, factored into a first-order section
/// (its real pole p) and a second-order section (its complex pole pair),
/// each normalized to unit DC gain:
///
/// ```text
/// u  = u₁ + g1·(x − u₁)                       g1 = 1 − p
/// d  = −c2·d₁ + g2·(u − y₁),  y = y₁ + d      g2 = 1 − c1 − c2
/// ```
///
/// The direct form is ill-conditioned in f32: its poles crowd towards 1 as σ
/// grows (a = 1 − Σb is 1.3e-6 at σ = 150), so each step's rounding error is
/// amplified by up to 1/a. In a numpy simulation on image rows its f32 error
/// relative to f64 was 4e-3 at σ = 20 and 0.3 at σ = 150; the cascade stays
/// at 7e-6 for every σ. With every state set to the first sample, the cascade
/// starts exactly like the CPU's direct form does with w₁ = w₂ = w₃ = x₀.
#[cfg(feature = "wgpu-backend")]
#[derive(Clone, Copy, Debug)]
struct IirCascade {
    g1: f64,
    g2: f64,
    c2: f64,
    /// For tests: the second section's other coefficient and the real pole.
    #[cfg_attr(not(test), allow(dead_code))]
    c1: f64,
    #[cfg_attr(not(test), allow(dead_code))]
    p: f64,
}

#[cfg(feature = "wgpu-backend")]
impl IirCascade {
    /// Coefficients for σ ≥ 3, from the same b's as `iir_blur_1d`, in f64.
    fn young_van_vliet(sigma: f64) -> Self {
        let (b1, b2, b3) = young_van_vliet_b(sigma);
        // f(z) = z³ − b1·z² − b2·z − b3 has f(0) = −b3 < 0 and
        // f(1) = 1 − Σb = a > 0, and its one real root lies in between.
        let f = |z: f64| ((z - b1) * z - b2) * z - b3;
        let (mut lo, mut hi) = (0.0f64, 1.0f64);
        for _ in 0..200 {
            let mid = 0.5 * (lo + hi);
            if f(mid) < 0.0 { lo = mid } else { hi = mid }
        }
        let p = 0.5 * (lo + hi);
        // (z − p)(z² − c1·z − c2) = z³ − b1·z² − b2·z − b3
        let c1 = b1 - p;
        let c2 = -b3 / p;
        assert!(c1 * c1 + 4.0 * c2 < 0.0, "σ = {sigma}: expected one real pole and a complex pair");
        Self { g1: 1.0 - p, g2: 1.0 - c1 - c2, c2, c1, p }
    }
}

/// b1, b2, b3 of `iir_blur_1d` (σ ≥ 2.5 branch), in f64.
#[cfg(feature = "wgpu-backend")]
fn young_van_vliet_b(sigma: f64) -> (f64, f64, f64) {
    let q = 0.98711 * sigma - 0.96330;
    let (q2, q3) = (q * q, q * q * q);
    let b0 = 1.57825 + 2.44413 * q + 1.4281 * q2 + 0.422205 * q3;
    (
        (2.44413 * q + 2.85619 * q2 + 1.26661 * q3) / b0,
        -(1.4281 * q2 + 1.26661 * q3) / b0,
        (0.422205 * q3) / b0,
    )
}

/// Target samples per segment of the segmented row recursion.
#[cfg(feature = "wgpu-backend")]
const IIR_ROW_SEGMENT: u32 = 256;

/// One step of the cascade recursion as a matrix on the state (u, y, d)
/// without the input term, in f64 for the f32 coefficients the shader uses:
/// u' = (1−g1)·u, d' = g2·u' − g2·y − c2·d, y' = y + d'.
#[cfg(feature = "wgpu-backend")]
fn iir_step_matrix(g1: f32, g2: f32, c2: f32) -> [[f64; 3]; 3] {
    let (g1, g2, c2) = (g1 as f64, g2 as f64, c2 as f64);
    [
        [1.0 - g1, 0.0, 0.0],
        [g2 * (1.0 - g1), 1.0 - g2, -c2],
        [g2 * (1.0 - g1), -g2, -c2],
    ]
}

#[cfg(feature = "wgpu-backend")]
fn mat3_pow(m: [[f64; 3]; 3], mut e: u32) -> [[f64; 3]; 3] {
    let mul = |a: [[f64; 3]; 3], b: [[f64; 3]; 3]| {
        std::array::from_fn(|i| std::array::from_fn(|j| (0..3).map(|k| a[i][k] * b[k][j]).sum()))
    };
    let mut result = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
    let mut base = m;
    while e > 0 {
        if e & 1 == 1 {
            result = mul(result, base);
        }
        base = mul(base, base);
        e >>= 1;
    }
    result
}

/// Blurs for `scale · exponential_filter(src, λ)` per channel: the three
/// Gaussians of [`EXPONENTIAL_GAUSSIAN_FIT`] accumulated into `out`.
#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_ref_exponential_blur(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    src: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    out: &wgpu::Buffer,
    lambda: [f32; 3],
    scale: [f32; 3],
    accumulate: bool,
    label: &str,
) -> Vec<RefBlur> {
    EXPONENTIAL_GAUSSIAN_FIT
        .iter()
        .enumerate()
        .map(|(k, &(amp, ratio))| {
            let sigma = lambda.map(|l| (ratio * l as f64) as f32);
            let s = [0, 1, 2].map(|c| (amp * scale[c] as f64) as f32);
            build_ref_blur(
                device,
                backend,
                width,
                height,
                src,
                mid,
                out,
                sigma,
                s,
                accumulate || k > 0,
                &format!("{label}_exp{k}"),
            )
        })
        .collect()
}

#[cfg(feature = "wgpu-backend")]
impl RefBlur {
    fn encode(&self, encoder: &mut wgpu::CommandEncoder) {
        for p in &self.passes {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("ref_blur"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&p.pipeline.pipeline);
            pass.set_bind_group(0, &p.bg, &[]);
            pass.dispatch_workgroups(p.workgroups.0, p.workgroups.1, 1);
        }
    }
}

#[cfg(feature = "wgpu-backend")]
struct LinearJob {
    job: DispatchJob,
    n_pixels: u32,
}

#[cfg(feature = "wgpu-backend")]
impl LinearJob {
    fn encode(&self, encoder: &mut wgpu::CommandEncoder, label: &str) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some(label),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.job.pipeline.pipeline);
        pass.set_bind_group(0, &self.job.bg, &[]);
        dispatch_linear(&mut pass, self.n_pixels, self.job.pipeline.workgroup_size);
    }
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn make_linear_job<P: bytemuck::Pod>(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    label: &str,
    shader: &'static str,
    params: &P,
    src: &wgpu::Buffer,
    dst: &wgpu::Buffer,
    n_pixels: u32,
) -> LinearJob {
    let pipe = backend.cached_pipeline(
        shader,
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some(&format!("{label}_params")),
        contents: bytemuck::bytes_of(params),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some(&format!("{label}_bg")),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 1, resource: src.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 2, resource: dst.as_entire_binding() },
        ],
    });
    LinearJob {
        job: DispatchJob { _params_buf: params_buf, pipeline: pipe, bg },
        n_pixels,
    }
}

/// Blurs that run on a `scale`× box-downsampled copy of `src` and bilinearly
/// upsample back into `out` (`accumulate` adds to `out` scaled by `out_scale`).
///
/// Only broad Gaussians (where `min_active_sigma >= 1.4 * scale`) use this;
/// narrow optical cores and short-range couplers stay at full resolution so
/// edge acuity is preserved.
#[cfg(feature = "wgpu-backend")]
struct ReducedBlurGroup {
    downsample: LinearJob,
    blurs: Vec<RefBlur>,
    upsample: LinearJob,
    _buffers: Vec<wgpu::Buffer>,
}

#[cfg(feature = "wgpu-backend")]
impl ReducedBlurGroup {
    fn encode(&self, encoder: &mut wgpu::CommandEncoder) {
        self.downsample.encode(encoder, "downsample_area");
        for blur in &self.blurs {
            blur.encode(encoder);
        }
        self.upsample.encode(encoder, "upsample_bilinear_add");
    }
}

#[cfg(feature = "wgpu-backend")]
fn reduced_blur_scale(
    width: u32,
    height: u32,
    sigmas: &[f32; 3],
    active: [bool; 3],
    max_scale: u32,
) -> u32 {
    let min_sigma = (0..3)
        .filter(|&c| active[c])
        .map(|c| sigmas[c])
        .reduce(f32::min);
    let Some(min_sigma) = min_sigma else {
        return 1;
    };
    let min_dim = width.min(height);
    for &scale in &[8u32, 4, 2] {
        if scale <= max_scale && min_sigma >= 1.4 * scale as f32 && min_dim >= 4 * scale {
            return scale;
        }
    }
    1
}

/// Adjusts a full-res Gaussian `sigma` for `scale`× box downsample + bilinear
/// upsample, whose combined phase-averaged variance is `scale² / 4` px².
#[cfg(feature = "wgpu-backend")]
fn reduced_sigma(sigma: f32, scale: u32) -> f32 {
    if scale <= 1 || sigma <= 0.0 {
        return sigma;
    }
    let k = scale as f32;
    (sigma * sigma - 0.25 * k * k).max(0.0).sqrt() / k
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_reduced_blur_group(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    scale: u32,
    src: &wgpu::Buffer,
    out: &wgpu::Buffer,
    out_scale: [f32; 3],
    accumulate: bool,
    label: &str,
    build_blurs: impl FnOnce(u32, u32, &wgpu::Buffer, &wgpu::Buffer, &wgpu::Buffer) -> Vec<RefBlur>,
) -> ReducedBlurGroup {
    build_reduced_blur_group_scaled(
        device,
        backend,
        width,
        height,
        scale,
        src,
        out,
        out_scale,
        [1.0; 3],
        accumulate,
        label,
        build_blurs,
    )
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_reduced_blur_group_scaled(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    width: u32,
    height: u32,
    scale: u32,
    src: &wgpu::Buffer,
    out: &wgpu::Buffer,
    out_scale: [f32; 3],
    post_scale: [f32; 3],
    accumulate: bool,
    label: &str,
    build_blurs: impl FnOnce(u32, u32, &wgpu::Buffer, &wgpu::Buffer, &wgpu::Buffer) -> Vec<RefBlur>,
) -> ReducedBlurGroup {
    let small_w = width.div_ceil(scale).max(1);
    let small_h = height.div_ceil(scale).max(1);
    let small_pixels = small_w * small_h;
    let small_bytes = (small_pixels as u64) * 3 * 4;
    let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
    let make_small = |suffix: &str| {
        backend.transient(device.create_buffer(&wgpu::BufferDescriptor {
            label: Some(&format!("{label}_{suffix}")),
            size: small_bytes,
            usage,
            mapped_at_creation: false,
        }))
    };
    let small_src = make_small("small_src");
    let small_mid = make_small("small_mid");
    let small_acc = make_small("small_acc");

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct DownsampleParams {
        in_w: u32,
        in_h: u32,
        out_w: u32,
        out_h: u32,
        scale: u32,
        _pad: [u32; 3],
    }
    let downsample = make_linear_job(
        device,
        backend,
        &format!("{label}_down"),
        include_str!("../../spektrafilm-shaders/wgsl/downsample_area.wgsl"),
        &DownsampleParams {
            in_w: width,
            in_h: height,
            out_w: small_w,
            out_h: small_h,
            scale,
            _pad: [0; 3],
        },
        src,
        &small_src,
        small_pixels,
    );

    let blurs = build_blurs(small_w, small_h, &small_src, &small_mid, &small_acc);

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct UpsampleParams {
        in_w: u32,
        in_h: u32,
        out_w: u32,
        out_h: u32,
        scale: f32,
        clear_first: u32,
        _pad: [u32; 2],
        channel_scale: [f32; 4],
        post_scale: [f32; 4],
    }
    let upsample = make_linear_job(
        device,
        backend,
        &format!("{label}_up"),
        include_str!("../../spektrafilm-shaders/wgsl/upsample_bilinear_add.wgsl"),
        &UpsampleParams {
            in_w: small_w,
            in_h: small_h,
            out_w: width,
            out_h: height,
            scale: scale as f32,
            clear_first: (!accumulate) as u32,
            _pad: [0; 2],
            channel_scale: [out_scale[0], out_scale[1], out_scale[2], 0.0],
            post_scale: [post_scale[0], post_scale[1], post_scale[2], 0.0],
        },
        &small_acc,
        out,
        width * height,
    );

    ReducedBlurGroup {
        downsample,
        blurs,
        upsample,
        _buffers: vec![small_src, small_mid, small_acc],
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_halation_state(
    device: &wgpu::Device,
    hp: &crate::HalationGpuParams,
    width: u32,
    height: u32,
    buf_a: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    scratch: &[wgpu::Buffer],
    backend: &WgpuBackend,
) -> HalationState {
    let n_pixels = (width as usize) * (height as usize);
    let buf_c = scratch[0].clone();
    let buf_d = scratch[1].clone();

    // ── Scatter: core → buf_c, exponential tail → buf_d, per channel ──
    // CPU: `scattered = (1-w)·G(σ_core) + w·exp_filter(λ_tail)`, skipped
    // entirely when scatter_amount is 0. When every core channel has radius 0
    // (`!ref_blur_effective`), `scatter_core` is the 1-tap identity: skip it
    // and let `scatter_mix.wgsl` read `result` directly (Row #7b).
    let core_effective = hp.scatter_core_px.iter().any(|&s| ref_blur_effective(s));
    let (scatter_blurs, scatter_reduced) = if hp.scatter_amount > 0.0 {
        let mut full = Vec::new();
        if core_effective {
            full.push(build_ref_blur(
                device,
                backend,
                width,
                height,
                buf_b,
                buf_a,
                &buf_c,
                hp.scatter_core_px,
                [1.0; 3],
                false,
                "scatter_core",
            ));
        }
        let mut reduced = Vec::new();
        let mut buf_d_written = false;
        let mut grouped: [(u32, Vec<(usize, f64, [f32; 3])>); 2] = [(2, Vec::new()), (4, Vec::new())];
        for (k, &(amp, ratio)) in EXPONENTIAL_GAUSSIAN_FIT.iter().enumerate() {
            let sigma = hp.scatter_tail_px.map(|l| (ratio * l as f64) as f32);
            let r_scale = reduced_blur_scale(width, height, &sigma, [true; 3], 4);
            if r_scale == 2 {
                grouped[0].1.push((k, amp, sigma));
            } else if r_scale == 4 {
                grouped[1].1.push((k, amp, sigma));
            } else {
                full.push(build_ref_blur(
                    device,
                    backend,
                    width,
                    height,
                    buf_b,
                    buf_a,
                    &buf_d,
                    sigma,
                    [amp as f32; 3],
                    buf_d_written,
                    &format!("scatter_tail_exp{k}"),
                ));
                buf_d_written = true;
            }
        }
        for (r_scale, items) in grouped {
            if items.is_empty() {
                continue;
            }
            let accumulate_out = buf_d_written;
            buf_d_written = true;
            let group_label = if items.len() == 1 {
                format!("scatter_tail_exp{}", items[0].0)
            } else {
                format!("scatter_tail_s{r_scale}")
            };
            let (out_scale, per_blur_amp) = if items.len() == 1 {
                ([items[0].1 as f32; 3], false)
            } else {
                ([1.0; 3], true)
            };
            reduced.push(build_reduced_blur_group(
                device,
                backend,
                width,
                height,
                r_scale,
                buf_b,
                &buf_d,
                out_scale,
                accumulate_out,
                &group_label,
                |sw, sh, s_src, s_mid, s_out| {
                    items
                        .iter()
                        .enumerate()
                        .map(|(i, &(k, amp, sigma))| {
                            let adj = sigma.map(|s| reduced_sigma(s, r_scale));
                            let w_vec = if per_blur_amp { [amp as f32; 3] } else { [1.0; 3] };
                            build_ref_blur(
                                device,
                                backend,
                                sw,
                                sh,
                                s_src,
                                s_mid,
                                s_out,
                                adj,
                                w_vec,
                                i > 0,
                                &format!("scatter_tail_exp{k}"),
                            )
                        })
                        .collect()
                },
            ));
        }
        (full, reduced)
    } else {
        (Vec::new(), Vec::new())
    };

    // ── Scatter mix: result = (1-sa)*result + sa*((1-atw)*core + atw*tail)
    let scatter_mix_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/scatter_mix.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct ScatterMixParams {
        n_pixels: u32,
        scatter_amount: f32,
        core_from_result: u32,
        _pad1: u32,
        // vec4<f32>: per-channel tail weights, .w padding for 16-byte alignment
        tail_weight: [f32; 4],
    }
    let scatter_mix_params = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("halation_scatter_mix_params"),
        contents: bytemuck::bytes_of(&ScatterMixParams {
            n_pixels: n_pixels as u32,
            scatter_amount: hp.scatter_amount,
            core_from_result: (!core_effective) as u32,
            _pad1: 0,
            tail_weight: [
                hp.scatter_tail_weight[0],
                hp.scatter_tail_weight[1],
                hp.scatter_tail_weight[2],
                0.0,
            ],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    // When `core_effective` is false, bind `buf_d` as dummy read-only core_buf
    // (never selected by `scatter_mix.wgsl`) to avoid aliasing `buf_b`.
    let core_binding = if core_effective { &buf_c } else { &buf_d };
    let scatter_mix_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("halation_scatter_mix_bg"),
        layout: &scatter_mix_pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: scatter_mix_params.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: core_binding.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 2,
                resource: buf_d.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 3,
                resource: buf_b.as_entire_binding(),
            },
        ],
    });
    let scatter_mix_job = DispatchJob {
        _params_buf: scatter_mix_params,
        pipeline: scatter_mix_pipe,
        bg: scatter_mix_bg,
    };

    // ── Halation bounces ──────────────────────────────────────────────
    // CPU: `hb = Σ_k decay_k · G(σ_first·√(k+1))` per channel, with decay
    // normalized to sum to 1, computed in f64. Each bounce blur writes its
    // weighted result straight into the accumulator buf_d. Skipped when no
    // channel has any strength. Per-channel renormalization (`1 / (1 + a_tot)`)
    // is folded directly into the final bounce add/upsample pass (Row #7a).
    let n = hp.halation_n_bounces as usize;
    let active = n >= 1 && hp.halation_a_tot.iter().any(|&a| a > 0.0);
    let mut decay: Vec<f64> = (0..n).map(|k| (hp.halation_bounce_decay as f64).powi(k as i32)).collect();
    let decay_sum: f64 = decay.iter().sum();
    for d in &mut decay {
        *d /= decay_sum;
    }
    let active_ch = hp.halation_a_tot.map(|a| a > 0.0);
    let renorm_scale = if hp.halation_renormalize {
        [
            1.0 / (1.0 + hp.halation_a_tot[0]),
            1.0 / (1.0 + hp.halation_a_tot[1]),
            1.0 / (1.0 + hp.halation_a_tot[2]),
        ]
    } else {
        [1.0; 3]
    };
    let bounce0_sigma = hp.halation_first_sigma_px.map(|s| s.max(1e-6) as f32);
    let hal_scale = if active {
        reduced_blur_scale(width, height, &bounce0_sigma, active_ch, 4)
    } else {
        1
    };
    let (halation_blurs, halation_reduced, halation_final_add) = if active && hal_scale > 1 {
        let reduced = build_reduced_blur_group_scaled(
            device,
            backend,
            width,
            height,
            hal_scale,
            buf_b,
            buf_b,
            hp.halation_a_tot,
            renorm_scale,
            true,
            "halation",
            |sw, sh, s_src, s_mid, s_out| {
                decay
                    .iter()
                    .enumerate()
                    .map(|(k, &wk)| {
                        let sigma = hp.halation_first_sigma_px.map(|s| {
                            let full_s = (s * ((k as f64) + 1.0).sqrt()).max(1e-6) as f32;
                            reduced_sigma(full_s, hal_scale)
                        });
                        build_ref_blur_channels(
                            device,
                            backend,
                            sw,
                            sh,
                            s_src,
                            s_mid,
                            s_out,
                            sigma,
                            [wk as f32; 3],
                            k > 0,
                            active_ch,
                            &format!("halation_bounce_{k}"),
                        )
                    })
                    .collect()
            },
        );
        (Vec::new(), Some(reduced), None)
    } else if active {
        let blurs: Vec<RefBlur> = decay
            .iter()
            .enumerate()
            .map(|(k, &wk)| {
                let sigma = hp
                    .halation_first_sigma_px
                    .map(|s| (s * ((k as f64) + 1.0).sqrt()).max(1e-6) as f32);
                build_ref_blur_channels(
                    device,
                    backend,
                    width,
                    height,
                    buf_b,
                    buf_a,
                    &buf_d,
                    sigma,
                    [wk as f32; 3],
                    k > 0,
                    active_ch,
                    &format!("halation_bounce_{k}"),
                )
            })
            .collect();

        // Final add + optional renormalization:
        // `result[c] = (result[c] + a_tot[c] * accumulator[c]) * renorm_scale[c]`.
        let final_add_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/add_scaled_per_channel.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct AddScaledPerChannelParams {
            n_pixels: u32,
            _pad0: u32,
            _pad1: u32,
            _pad2: u32,
            scale: [f32; 4],
            post_scale: [f32; 4],
        }
        let final_add_params = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("halation_final_add_params"),
            contents: bytemuck::bytes_of(&AddScaledPerChannelParams {
                n_pixels: n_pixels as u32,
                _pad0: 0,
                _pad1: 0,
                _pad2: 0,
                scale: [
                    hp.halation_a_tot[0],
                    hp.halation_a_tot[1],
                    hp.halation_a_tot[2],
                    0.0,
                ],
                post_scale: [renorm_scale[0], renorm_scale[1], renorm_scale[2], 0.0],
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let final_add_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("halation_final_add_bg"),
            layout: &final_add_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: final_add_params.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: buf_d.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: buf_b.as_entire_binding(),
                },
            ],
        });
        let final_add = DispatchJob {
            _params_buf: final_add_params,
            pipeline: final_add_pipe,
            bg: final_add_bg,
        };
        (blurs, None, Some(final_add))
    } else {
        (Vec::new(), None, None)
    };

    HalationState {
        buf_c,
        buf_d,
        scatter_blurs,
        scatter_reduced,
        scatter_mix: scatter_mix_job,
        halation_blurs,
        halation_reduced,
        halation_final_add,
    }
}

#[cfg(feature = "wgpu-backend")]
impl HalationState {
    fn encode_passes(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        n_pixels: u32,
    ) {
        let _ = (&self.buf_c, &self.buf_d); // owned, just keepalive
        let dispatch_linear = |enc: &mut wgpu::CommandEncoder, job: &DispatchJob| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("halation_linear"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            dispatch_linear(&mut pass, n_pixels, job.pipeline.workgroup_size);
        };

        // Scatter
        for blur in &self.scatter_blurs {
            blur.encode(encoder);
        }
        for group in &self.scatter_reduced {
            group.encode(encoder);
        }
        if !self.scatter_blurs.is_empty() || !self.scatter_reduced.is_empty() {
            dispatch_linear(encoder, &self.scatter_mix);
        }

        // Halation bounces (renormalization fused into upsample / final_add)
        for blur in &self.halation_blurs {
            blur.encode(encoder);
        }
        if let Some(group) = &self.halation_reduced {
            group.encode(encoder);
        }
        if let Some(final_add) = &self.halation_final_add {
            dispatch_linear(encoder, final_add);
        }
    }
}

/// Smallest n ≥ `target` whose only prime factors are 2, 3 and 5 (the
/// radices `fft_stage.wgsl` implements).
#[cfg(feature = "wgpu-backend")]
fn fft_size(target: u32) -> u32 {
    let mut n = target.max(1);
    loop {
        let mut m = n;
        for p in [2, 3, 5] {
            while m % p == 0 {
                m /= p;
            }
        }
        if m == 1 {
            return n;
        }
        n += 1;
    }
}

/// Radices for an n-point Stockham FFT, 4 first.
#[cfg(feature = "wgpu-backend")]
fn fft_radices(mut n: u32) -> Vec<u32> {
    let mut out = Vec::new();
    for p in [4, 2, 3, 5] {
        while n % p == 0 {
            out.push(p);
            n /= p;
        }
    }
    assert_eq!(n, 1, "FFT length must be 2·3·5-smooth");
    out
}

/// A 2D complex FFT over an `n1 × n2` grid held in one of two ping-pong
/// buffers: rows (length n2) then columns (length n1), all stages
/// pre-built. [`Self::encode`] returns which buffer holds the result.
#[cfg(feature = "wgpu-backend")]
struct Fft2d {
    /// (pipeline bind group, workgroups) per stage; `from_a` stages read A.
    stages: Vec<(wgpu::BindGroup, (u32, u32), bool)>,
    pipeline: CachedPipelineRef,
    _owned: Vec<wgpu::Buffer>,
}

#[cfg(feature = "wgpu-backend")]
impl Fft2d {
    /// Stages for a transform starting in A (`start_in_a`) or B.
    #[allow(clippy::too_many_arguments)]
    fn new(
        device: &wgpu::Device,
        backend: &WgpuBackend,
        n1: u32,
        n2: u32,
        a: &wgpu::Buffer,
        b: &wgpu::Buffer,
        tw1: &wgpu::Buffer,
        tw2: &wgpu::Buffer,
        inverse: bool,
        start_in_a: bool,
    ) -> Self {
        let pipeline = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/fft_stage.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
                wgpu::BufferBindingType::Storage { read_only: true },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            n: u32,
            radix: u32,
            ns: u32,
            lines: u32,
            elem_stride: u32,
            line_stride: u32,
            inverse: u32,
            line_fastest: u32,
        }
        let mut stages = Vec::new();
        let mut owned = Vec::new();
        let mut in_a = start_in_a;
        // Rows: n2-point transforms, n1 lines. Columns: n1-point, n2 lines.
        for (n, lines, elem_stride, line_stride, line_fastest, tw) in
            [(n2, n1, 1u32, n2, 0u32, tw2), (n1, n2, n2, 1u32, 1u32, tw1)]
        {
            let mut ns = 1;
            for radix in fft_radices(n) {
                let params = Params { n, radix, ns, lines, elem_stride, line_stride, inverse: inverse as u32, line_fastest };
                let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: Some("fft_stage_params"),
                    contents: bytemuck::bytes_of(&params),
                    usage: wgpu::BufferUsages::UNIFORM,
                });
                let (src, dst) = if in_a { (a, b) } else { (b, a) };
                let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
                    label: Some("fft_stage_bg"),
                    layout: &pipeline.layout,
                    entries: &[
                        wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 1, resource: src.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 2, resource: dst.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 3, resource: tw.as_entire_binding() },
                    ],
                });
                stages.push((bg, linear_dispatch_grid((n / radix) * lines, pipeline.workgroup_size), in_a));
                owned.push(params_buf);
                in_a = !in_a;
                ns *= radix;
            }
        }
        Self { stages, pipeline, _owned: owned }
    }

    /// Encodes the stages; true if the result is in A.
    fn encode(&self, encoder: &mut wgpu::CommandEncoder) -> bool {
        for (bg, (x, y), _) in &self.stages {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("fft_stage"), timestamp_writes: None });
            pass.set_pipeline(&self.pipeline.pipeline);
            pass.set_bind_group(0, bg, &[]);
            pass.dispatch_workgroups(*x, *y, 1);
        }
        // The last stage read from `from_a` and wrote the other buffer.
        !self.stages.last().map_or(false, |s| s.2)
    }
}

/// Pre-built diffusion-filter passes (camera or enlarger) for the resident
/// chain, in place on `buf_b`. Reproduces `apply_diffusion_filter_um`: each
/// channel is reflect-padded by the PSF radius r, convolved with the exact
/// exponential PSF (normalized to unit sum over its (2r+1)² square) by FFT,
/// cropped, and mixed `(1 − p_s)·x + p_s·blurred`. The FFT runs in f32 on an
/// n1 × n2 grid (2·3·5-smooth, ≥ h + 2r by ≥ w + 2r), so the circular
/// convolution equals the linear one on the output window. An earlier
/// version blurred a copy downsampled by up to 10× with three Gaussians per
/// exponential (worst pixel ΔE00 7–16 against the reference).
#[cfg(feature = "wgpu-backend")]
struct DiffusionState {
    /// Per channel: PSF fill, kernel FFT, spectrum, pad, image FFT,
    /// multiply, inverse FFT, extract. Built for the buffer each lands in.
    channels: Vec<DiffusionChannel>,
    pipeline: CachedPipelineRef,
    n_full: u32,
    buf_mix: wgpu::Buffer,
    _owned: Vec<wgpu::Buffer>,
}

#[cfg(feature = "wgpu-backend")]
struct DiffusionChannel {
    psf: (wgpu::BindGroup, (u32, u32)),
    kernel_fft: Fft2d,
    kspec: (wgpu::BindGroup, (u32, u32)),
    pad: (wgpu::BindGroup, (u32, u32)),
    image_fft: Fft2d,
    mul: (wgpu::BindGroup, (u32, u32)),
    inverse_fft: Fft2d,
    extract: (wgpu::BindGroup, (u32, u32)),
}

/// Discrete 2D exponential's mass relative to its continuum integral.
/// Reducing lambda without this correction overweights subpixel cores:
/// their central sample stays 1 while a broad component loses k² samples.
#[cfg(feature = "wgpu-backend")]
fn exponential_sampling_moments(lambda: f64) -> (f64, f64) {
    if lambda >= 8.0 {
        // Poisson summation: first lattice correction, residual O(lambda^-5).
        // Broad components have negligible response at the pixel Nyquist.
        return (1.0 + 0.036414 / lambda.powi(3), 0.0);
    }
    let r = (20.0 * lambda).ceil() as i32;
    let (mut sum, mut nyquist) = (0.0, 0.0);
    for y in -r..=r {
        for x in -r..=r {
            let v = (-((x * x + y * y) as f64).sqrt() / lambda).exp();
            sum += v;
            nyquist += if x % 2 == 0 { v } else { -v };
        }
    }
    (sum / (2.0 * std::f64::consts::PI * lambda * lambda), nyquist)
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_diffusion_state(
    device: &wgpu::Device,
    plan: &crate::DiffusionGpuPlan,
    width: u32,
    height: u32,
    buf_b: &wgpu::Buffer,
    scratch: &[wgpu::Buffer],
    grid: &mut dyn FnMut(&str, u64) -> wgpu::Buffer,
    backend: &WgpuBackend,
) -> DiffusionState {
    let psf = &plan.psf;
    let (full_w, full_h) = (width, height);
    // Its grid two complex planes and a real one: 20 bytes a cell. Past the
    // backend's budget, the image is shrunk k times for the convolution and
    // the glow drawn back at full size (fft_conv.wgsl's modes 5 and 6).
    let size_at = |k: u32| {
        let (w, h) = (full_w.div_ceil(k), full_h.div_ceil(k));
        let r = psf.radius.div_ceil(k).min(w.min(h).saturating_sub(1));
        (w, h, r, fft_size(h + 2 * r), fft_size(w + 2 * r))
    };
    let budget = backend.diffusion_grid_budget.load(std::sync::atomic::Ordering::Relaxed);
    let fits = |k: u32| {
        let (.., n1, n2) = size_at(k);
        budget == 0 || n1 as u64 * n2 as u64 * 20 <= budget
    };
    let k = (1..=16).find(|&k| fits(k)).unwrap_or(16);
    let (width, height, r, n1, n2) = size_at(k);
    let n_grid = n1 as u64 * n2 as u64;
    let buf_mix = scratch[0].clone();
    // The FFT grids, several times the image, from the render's pooled
    // buffers (`grid`): iOS Safari holds a destroyed buffer's memory until
    // the garbage collector takes it, so new ones each render added up until
    // the tab was killed.
    let grid_a = grid("diffusion_fft_a", n_grid * 8);
    let grid_b = grid("diffusion_fft_b", n_grid * 8);
    let kspec = grid("diffusion_kspec", n_grid * 4);
    // exp(−2πi·m/n), m < n, in f64 then rounded.
    let twiddles = |n: u32| -> Vec<f32> {
        (0..n)
            .flat_map(|m| {
                let a = -2.0 * std::f64::consts::PI * m as f64 / n as f64;
                [a.cos() as f32, a.sin() as f32]
            })
            .collect()
    };
    let storage = |label: &str, data: &[f32]| {
        backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(label),
            contents: bytemuck::cast_slice(data),
            usage: wgpu::BufferUsages::STORAGE,
        })
    };
    let tw1 = storage("diffusion_tw1", &twiddles(n1));
    let tw2 = storage("diffusion_tw2", &twiddles(n2));
    // Decay lengths in grid pixels. Preserve each component's discrete
    // mass when reducing, rather than overweighting the subpixel cores.
    let mut comps = vec![0.0f32; 3 * 16 * 2];
    let mut masses = std::collections::HashMap::new();
    let mut moments = |lambda: f64| *masses.entry(lambda.to_bits()).or_insert_with(|| exponential_sampling_moments(lambda));
    let mut detail = [0.0f32; 3];
    for c in 0..3 {
        assert!(psf.components[c].len() <= 16, "diffusion PSF has more than 16 exponentials");
        let (mut total_mass, mut nyquist_mass) = (0.0, 0.0);
        for (i, &(lambda, amp)) in psf.components[c].iter().enumerate() {
            let reduced = lambda / k as f64;
            let correction = if k > 1 {
                let (mass, nyquist) = moments(lambda);
                total_mass += amp * mass * 2.0 * std::f64::consts::PI * lambda * lambda;
                nyquist_mass += amp * nyquist;
                mass / moments(reduced).0
            } else { 1.0 };
            comps[(c * 16 + i) * 2] = reduced as f32;
            comps[(c * 16 + i) * 2 + 1] = (amp * correction) as f32;
        }
        if total_mass > 0.0 {
            detail[c] = (nyquist_mass / total_mass).clamp(0.0, 1.0) as f32;
        }
    }
    let comps_buf = storage("diffusion_psf_components", &comps);

    let pipeline = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/fft_conv.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: true },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        mode: u32,
        n1: u32,
        n2: u32,
        h: u32,
        w: u32,
        r: u32,
        channel: u32,
        n_comp: u32,
        p_s: f32,
        k: u32,
        full_h: u32,
        full_w: u32,
        detail: f32,
        _pad: [f32; 3],
    }
    let mut owned = vec![grid_a.clone(), grid_b.clone(), kspec.clone(), tw1.clone(), tw2.clone(), comps_buf.clone()];
    let mut job = |mode: u32, channel: u32, grid: &wgpu::Buffer| {
        let params = Params {
            mode,
            n1,
            n2,
            h: height,
            w: width,
            r,
            channel,
            n_comp: psf.components[channel as usize].len() as u32,
            p_s: plan.p_s,
            k,
            full_h,
            full_w,
            detail: detail[channel as usize],
            _pad: [0.0; 3],
        };
        let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("diffusion_fft_conv_params"),
            contents: bytemuck::bytes_of(&params),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("diffusion_fft_conv_bg"),
            layout: &pipeline.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: grid.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: kspec.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: buf_b.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 4, resource: buf_mix.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 5, resource: comps_buf.as_entire_binding() },
            ],
        });
        owned.push(params_buf);
        let threads = match mode {
            4 => width * height,
            6 => full_w * full_h,
            _ => n_grid as u32,
        };
        (bg, linear_dispatch_grid(threads, pipeline.workgroup_size))
    };
    let grid = |in_a: bool| if in_a { &grid_a } else { &grid_b };
    let mut channels = Vec::new();
    for c in 0..3u32 {
        // Each FFT starts in A; where its result lands is fixed by the
        // number of stages.
        let kernel_fft = Fft2d::new(device, backend, n1, n2, &grid_a, &grid_b, &tw1, &tw2, false, true);
        let k_in_a = kernel_fft.stages.len() % 2 == 0;
        let image_fft = Fft2d::new(device, backend, n1, n2, &grid_a, &grid_b, &tw1, &tw2, false, true);
        let x_in_a = image_fft.stages.len() % 2 == 0;
        let inverse_fft = Fft2d::new(device, backend, n1, n2, &grid_a, &grid_b, &tw1, &tw2, true, x_in_a);
        let y_in_a = x_in_a == (inverse_fft.stages.len() % 2 == 0);
        channels.push(DiffusionChannel {
            psf: job(0, c, &grid_a),
            kernel_fft,
            kspec: job(1, c, grid(k_in_a)),
            pad: job(if k > 1 { 5 } else { 2 }, c, &grid_a),
            image_fft,
            mul: job(3, c, grid(x_in_a)),
            inverse_fft,
            extract: job(if k > 1 { 6 } else { 4 }, c, grid(y_in_a)),
        });
    }
    DiffusionState {
        channels,
        pipeline,
        n_full: full_w * full_h,
        buf_mix,
        _owned: owned,
    }
}

#[cfg(feature = "wgpu-backend")]
impl DiffusionState {
    /// Encode the diffusion onto `buf_b` (in place: result copied back).
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder, buf_b: &wgpu::Buffer) {
        let run = |encoder: &mut wgpu::CommandEncoder, job: &(wgpu::BindGroup, (u32, u32))| {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("diffusion_fft_conv"), timestamp_writes: None });
            pass.set_pipeline(&self.pipeline.pipeline);
            pass.set_bind_group(0, &job.0, &[]);
            pass.dispatch_workgroups(job.1 .0, job.1 .1, 1);
        };
        for ch in &self.channels {
            run(encoder, &ch.psf);
            ch.kernel_fft.encode(encoder);
            run(encoder, &ch.kspec);
            run(encoder, &ch.pad);
            ch.image_fft.encode(encoder);
            run(encoder, &ch.mul);
            ch.inverse_fft.encode(encoder);
            run(encoder, &ch.extract);
        }
        encoder.copy_buffer_to_buffer(&self.buf_mix, 0, buf_b, 0, (self.n_full as u64) * 3 * 4);
    }
}

/// Camera or scanner lens blur, in place on the image buffer. CPU
/// equivalent: `backend.gaussian_blur` (`gaussian_blur_channel` per channel).
#[cfg(feature = "wgpu-backend")]
struct SimpleBlurState {
    blur: RefBlur,
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_simple_blur_state(
    device: &wgpu::Device,
    sigma: f32,
    width: u32,
    height: u32,
    img: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    label: &str,
    backend: &WgpuBackend,
) -> SimpleBlurState {
    SimpleBlurState {
        blur: build_ref_blur(device, backend, width, height, img, mid, img, [sigma; 3], [1.0; 3], false, label),
    }
}

#[cfg(feature = "wgpu-backend")]
impl SimpleBlurState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder) {
        self.blur.encode(encoder);
    }
}

#[cfg(feature = "wgpu-backend")]
struct HighlightBoostState {
    _buffers: Vec<wgpu::Buffer>,
    reductions: Vec<(DispatchJob, u32)>,
    boost: DispatchJob,
    n_values: u32,
}

#[cfg(feature = "wgpu-backend")]
fn build_highlight_boost_state(
    device: &wgpu::Device,
    hp: &crate::HighlightBoostGpuParams,
    n_pixels: u32,
    img: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> HighlightBoostState {
    let n_values = n_pixels * 3;
    let mut counts = Vec::new();
    let mut values = n_values;
    loop {
        let blocks = values.div_ceil(2048).max(1);
        counts.push(blocks);
        if blocks == 1 {
            break;
        }
        values = blocks;
    }

    let reduce_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/max_reduce.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let boost_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/highlight_boost.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );

    let buffers: Vec<wgpu::Buffer> = counts
        .iter()
        .enumerate()
        .map(|(i, &c)| {
            backend.transient(device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(&format!("highlight_reduce_{i}")),
                size: (c as u64) * 4,
                usage: wgpu::BufferUsages::STORAGE,
                mapped_at_creation: false,
            }))
        })
        .collect();

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct ReduceParams {
        n_values: u32,
        _pad: [u32; 7],
    }

    let mut reductions = Vec::with_capacity(counts.len());
    for (i, &blocks) in counts.iter().enumerate() {
        let pass_values = if i == 0 { n_values } else { counts[i - 1] };
        let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(&format!("highlight_reduce_params_{i}")),
            contents: bytemuck::bytes_of(&ReduceParams {
                n_values: pass_values,
                _pad: [0; 7],
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let input = if i == 0 { img } else { &buffers[i - 1] };
        let output = &buffers[i];
        let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some(&format!("highlight_reduce_bg_{i}")),
            layout: &reduce_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: params_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: input.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: output.as_entire_binding(),
                },
            ],
        });
        reductions.push((
            DispatchJob {
                _params_buf: params_buf,
                pipeline: reduce_pipe.clone(),
                bg,
            },
            blocks,
        ));
    }

    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct BoostParams {
        n_values: u32,
        boost_ev: f32,
        boost_range: f32,
        protect_ev: f32,
    }
    let boost_params = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("highlight_boost_params"),
        contents: bytemuck::bytes_of(&BoostParams {
            n_values,
            boost_ev: hp.boost_ev,
            boost_range: hp.boost_range,
            protect_ev: hp.protect_ev,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let final_max = buffers.last().expect("highlight reduction has output");
    let boost_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("highlight_boost_bg"),
        layout: &boost_pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: boost_params.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: final_max.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 2,
                resource: img.as_entire_binding(),
            },
        ],
    });

    HighlightBoostState {
        _buffers: buffers,
        reductions,
        boost: DispatchJob {
            _params_buf: boost_params,
            pipeline: boost_pipe,
            bg: boost_bg,
        },
        n_values,
    }
}

#[cfg(feature = "wgpu-backend")]
impl HighlightBoostState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder) {
        for (job, blocks) in &self.reductions {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("highlight_reduce"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            // One 256-thread workgroup per 2048-value block.
            let (x, y) = linear_dispatch_grid(*blocks, 1);
            pass.dispatch_workgroups(x, y, 1);
        }
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("highlight_boost"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.boost.pipeline.pipeline);
        pass.set_bind_group(0, &self.boost.bg, &[]);
        dispatch_linear(&mut pass, self.n_values, self.boost.pipeline.workgroup_size);
    }
}

#[cfg(feature = "wgpu-backend")]
struct InplaceUnaryState {
    job: DispatchJob,
}

#[cfg(feature = "wgpu-backend")]
impl InplaceUnaryState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder, n_pixels: u32) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("inplace_unary"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.job.pipeline.pipeline);
        pass.set_bind_group(0, &self.job.bg, &[]);
        dispatch_linear(&mut pass, n_pixels, self.job.pipeline.workgroup_size);
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_log_to_linear_state(
    device: &wgpu::Device,
    n_pixels: u32,
    scale: f32,
    img: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> InplaceUnaryState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        n_pixels: u32,
        scale: f32,
        _pad: [u32; 2],
    }
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/log_to_linear_scaled.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("print_log_to_linear_params"),
        contents: bytemuck::bytes_of(&Params {
            n_pixels,
            scale,
            _pad: [0; 2],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("print_log_to_linear_bg"),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: img.as_entire_binding(),
            },
        ],
    });
    InplaceUnaryState {
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_linear_to_log_state(
    device: &wgpu::Device,
    n_pixels: u32,
    img: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> InplaceUnaryState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        n_pixels: u32,
        _pad: [u32; 7],
    }
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/linear_to_log10_outer.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("print_linear_to_log_params"),
        contents: bytemuck::bytes_of(&Params {
            n_pixels,
            _pad: [0; 7],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("print_linear_to_log_bg"),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: img.as_entire_binding(),
            },
        ],
    });
    InplaceUnaryState {
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

#[cfg(feature = "wgpu-backend")]
fn build_post_scan_state(
    device: &wgpu::Device,
    n_pixels: u32,
    output_cctf_encoding: bool,
    delta: [[f32; 4]; 3],
    img: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> InplaceUnaryState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        n_pixels: u32,
        output_cctf_encoding: u32,
        _pad: [u32; 2],
        delta: [[f32; 4]; 3],
    }
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/post_scan.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("post_scan_params"),
        contents: bytemuck::bytes_of(&Params {
            n_pixels,
            output_cctf_encoding: u32::from(output_cctf_encoding),
            _pad: [0; 2],
            delta,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("post_scan_bg"),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: img.as_entire_binding(),
            },
        ],
    });
    InplaceUnaryState {
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

#[cfg(feature = "wgpu-backend")]
struct LabScanState {
    _lut_buf: wgpu::Buffer,
    _guide_buf: wgpu::Buffer,
    _color_lut_buf: wgpu::Buffer,
    job: DispatchJob,
}

#[cfg(feature = "wgpu-backend")]
impl LabScanState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder, n_pixels: u32) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("lab_scan"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.job.pipeline.pipeline);
        pass.set_bind_group(0, &self.job.bg, &[]);
        dispatch_linear(&mut pass, n_pixels, self.job.pipeline.workgroup_size);
    }
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_lab_scan_state(
    device: &wgpu::Device,
    width: u32,
    height: u32,
    ls: &crate::LabScanGpuParams<'_>,
    clamp_output: bool,
    src: &wgpu::Buffer,
    dst: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> LabScanState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct LabScanUniform {
        dims: [u32; 4],
        tile_flags: [u32; 4],
        guide_dims: [u32; 4],
        lut_min_mid: [f32; 4],
        lut_inv_ht: [f32; 4],
        offset_gamma: [f32; 4],
        curve: [f32; 4],
        // [midtone_contrast, white, black, subtractive_sat]
        tone_sat: [f32; 4],
        // [sat_damping, skin_protect, blue_protect, shadow_desat]
        protect_drain: [f32; 4],
        // [highlight_desat, 0, 0, 0]
        extra: [f32; 4],
        matrix: [[f32; 4]; 3],
        shadow_tint: [f32; 4],
        midtone_tint: [f32; 4],
        highlight_tint: [f32; 4],
        bw_tint: [f32; 4],
        to_output: [[f32; 4]; 3],
    }
    let pad3 = |v: [f32; 3]| [v[0], v[1], v[2], 0.0];
    let flags = u32::from(ls.is_slide)
        | (u32::from(clamp_output) << 1)
        | (u32::from(ls.sat_in_film) << 2)
        | (u32::from(ls.is_bw) << 3)
        | (u32::from(ls.has_color_lut) << 4);
    let color_lut_steps = ls.color_lut_steps.max(2);
    let color_lut_emax = ls.color_lut_emax.max(1e-6);
    let color_lut_scale = (color_lut_steps - 1) as f32 / color_lut_emax;
    let uniform = LabScanUniform {
        dims: [width, height, ls.full_w, ls.full_h],
        tile_flags: [ls.tile_ox, ls.tile_oy, ls.lut_steps.max(2), flags],
        guide_dims: [ls.guide_w, ls.guide_h, color_lut_steps, 0],
        lut_min_mid: [ls.lut_min[0], ls.lut_min[1], ls.lut_min[2], ls.guide_mid],
        lut_inv_ht: [ls.lut_inv[0], ls.lut_inv[1], ls.lut_inv[2], ls.hypertone],
        offset_gamma: [ls.total_offset[0], ls.total_offset[1], ls.total_offset[2], ls.gamma],
        curve: [ls.s_white, ls.s_black, ls.p_s, ls.p_t],
        tone_sat: [ls.midtone_contrast, ls.white, ls.black, ls.subtractive_sat],
        protect_drain: [ls.sat_damping, ls.skin_protect, ls.blue_protect, ls.shadow_desat],
        extra: [ls.highlight_desat, color_lut_emax, color_lut_scale, 0.0],
        matrix: [pad3(ls.matrix[0]), pad3(ls.matrix[1]), pad3(ls.matrix[2])],
        shadow_tint: pad3(ls.shadow_tint),
        midtone_tint: pad3(ls.midtone_tint),
        highlight_tint: pad3(ls.highlight_tint),
        bw_tint: pad3(ls.bw_tint),
        to_output: [pad3(ls.to_output[0]), pad3(ls.to_output[1]), pad3(ls.to_output[2])],
    };

    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/lab_scan.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
        ],
    );
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("lab_scan_params"),
        contents: bytemuck::bytes_of(&uniform),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let lut_slice = if ls.lut_rgba.is_empty() { &[0.0f32; 4][..] } else { ls.lut_rgba };
    let lut_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("lab_scan_lut"),
        contents: bytemuck::cast_slice(lut_slice),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let guide_slice = if ls.guide.is_empty() { &[0.0f32; 1][..] } else { ls.guide };
    let guide_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("lab_scan_guide"),
        contents: bytemuck::cast_slice(guide_slice),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let color_lut_slice = if ls.color_lut_rgba.is_empty() { &[0.0f32; 4][..] } else { ls.color_lut_rgba };
    let color_lut_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("lab_scan_color_lut"),
        contents: bytemuck::cast_slice(color_lut_slice),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("lab_scan_bg"),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 1, resource: src.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 2, resource: dst.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 3, resource: lut_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 4, resource: guide_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 5, resource: color_lut_buf.as_entire_binding() },
        ],
    });
    LabScanState {
        _lut_buf: lut_buf,
        _guide_buf: guide_buf,
        _color_lut_buf: color_lut_buf,
        job: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

/// Pre-built DIR coupler passes — owns scratch buffers, kernel buffers,
/// and bind groups so they live for the encoder.
///
/// CPU equivalent: `spektrafilm_model::couplers::apply_density_correction`.
/// Encodes per-pixel donor saturation and matmul → the Gaussian and
/// Fused film log10 + normalized density curve (+ optional DIR matmul) job.
/// Reads raw film exposure from `buf_b`; when `dir_dp` is `Some`, writes
/// `log_raw` back to `buf_b` and writes `dir_matmul(density)` straight into
/// `dst` (`scratch[0]`). When `dir_dp` is `None`, skips the dead write-back to
/// `buf_b` and writes film `density_cmy` into `dst` (`buf_a`).
#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_film_log10_density_job(
    device: &wgpu::Device,
    width: u32,
    height: u32,
    film_log_exposure: &[f64],
    film_log_exp_buf: &wgpu::Buffer,
    film_curves_buf: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    dst: &wgpu::Buffer,
    dir_dp: Option<&crate::DirCouplersGpuParams<'_>>,
    backend: &WgpuBackend,
) -> DispatchJob {
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/film_log10_density.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct FilmLog10DensityParams {
        width: u32,
        height: u32,
        k: u32,
        uniform_grid: u32,
        gamma_inv: [f32; 3],
        store_log_raw: u32,
        write_dir: u32,
        positive: u32,
        _pad0: u32,
        _pad1: u32,
        density_max: [f32; 4],
        m_row0: [f32; 4],
        m_row1: [f32; 4],
        m_row2: [f32; 4],
        donor: LangmuirUniform,
    }
    let (store_log_raw, write_dir, positive, density_max, m_row0, m_row1, m_row2, donor) =
        if let Some(dp) = dir_dp {
            let m = &dp.couplers_matrix_scaled;
            (
                1u32,
                1u32,
                u32::from(dp.is_positive),
                [dp.density_max[0], dp.density_max[1], dp.density_max[2], 0.0],
                [m[0][0], m[0][1], m[0][2], 0.0],
                [m[1][0], m[1][1], m[1][2], 0.0],
                [m[2][0], m[2][1], m[2][2], 0.0],
                LangmuirUniform::new(dp.donor.as_ref()),
            )
        } else {
            (0u32, 0u32, 0u32, [0.0; 4], [0.0; 4], [0.0; 4], [0.0; 4], LangmuirUniform::new(None))
        };
    let params = FilmLog10DensityParams {
        width,
        height,
        k: film_log_exposure.len() as u32,
        uniform_grid: density_grid_mode(film_log_exposure, [1.0; 3]),
        gamma_inv: [1.0; 3],
        store_log_raw,
        write_dir,
        positive,
        _pad0: 0,
        _pad1: 0,
        density_max,
        m_row0,
        m_row1,
        m_row2,
        donor,
    };
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("film_log10_density_params"),
        contents: bytemuck::bytes_of(&params),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("film_log10_density_bg"),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 1, resource: buf_b.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 2, resource: film_log_exp_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 3, resource: film_curves_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 4, resource: dst.as_entire_binding() },
        ],
    });
    DispatchJob { _params_buf: params_buf, pipeline: pipe, bg }
}

/// exponential blurs of the correction, weighted → fused subtract (plain or
/// receiver saturation for positives) + re-interpolation of `density_curves_0`
/// via `dir_subtract_density.wgsl`.
#[cfg(feature = "wgpu-backend")]
struct DirState {
    _buf_correction: wgpu::Buffer, // matmul output (S0)
    _buf_diffused: wgpu::Buffer,   // diffused correction (S1)
    matmul: Option<DispatchJob>,
    blurs: Vec<RefBlur>,                 // S0 → S1: (1-w)·Gaussian (+ full-res tail fallback)
    tail_reduced: Option<ReducedBlurGroup>, // S0 → S1: w·exponential tail at reduced resolution
    subtract_density: DispatchJob,       // buf_b - correction → density_curves_0 → buf_a
    /// Buffers we own that the bind groups reference (log_exp, curves) —
    /// kept alive for the encoder's lifetime.
    _owned: Vec<wgpu::Buffer>,
}

#[cfg(all(feature = "wgpu-backend", test))]
fn build_dir_state(
    device: &wgpu::Device,
    dp: &crate::DirCouplersGpuParams<'_>,
    width: u32,
    height: u32,
    buf_a: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    scratch: &[wgpu::Buffer],
    backend: &WgpuBackend,
) -> DirState {
    build_dir_state_fused(device, dp, width, height, buf_a, buf_b, scratch, false, backend)
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_dir_state_fused(
    device: &wgpu::Device,
    dp: &crate::DirCouplersGpuParams<'_>,
    width: u32,
    height: u32,
    buf_a: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    scratch: &[wgpu::Buffer],
    matmul_fused: bool,
    backend: &WgpuBackend,
) -> DirState {
    let n_pixels = (width as usize) * (height as usize);
    let buf_correction = scratch[0].clone();
    let buf_diffused = scratch[1].clone();

    // ── 1. dir_matmul (skipped when fused into `film_log10_density`) ──
    let matmul = (!matmul_fused).then(|| {
        let matmul_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/dir_matmul.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct DirMatmulParams {
            n_pixels: u32,
            positive: u32,
            _pad0: u32,
            _pad1: u32,
            density_max: [f32; 4],
            m_row0: [f32; 4],
            m_row1: [f32; 4],
            m_row2: [f32; 4],
            donor: LangmuirUniform,
        }
        let m = &dp.couplers_matrix_scaled;
        let matmul_params = DirMatmulParams {
            n_pixels: n_pixels as u32,
            positive: if dp.is_positive { 1 } else { 0 },
            _pad0: 0,
            _pad1: 0,
            density_max: [dp.density_max[0], dp.density_max[1], dp.density_max[2], 0.0],
            m_row0: [m[0][0], m[0][1], m[0][2], 0.0],
            m_row1: [m[1][0], m[1][1], m[1][2], 0.0],
            m_row2: [m[2][0], m[2][1], m[2][2], 0.0],
            donor: LangmuirUniform::new(dp.donor.as_ref()),
        };
        let matmul_params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("dir_matmul_params"),
            contents: bytemuck::bytes_of(&matmul_params),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let matmul_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("dir_matmul_bg"),
            layout: &matmul_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: matmul_params_buf.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: buf_a.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: buf_correction.as_entire_binding(),
                },
            ],
        });
        DispatchJob {
            _params_buf: matmul_params_buf,
            pipeline: matmul_pipe,
            bg: matmul_bg,
        }
    });

    // ── 2. Diffuse the correction (S0) into S1 ───────────────────────
    // CPU: `(1-w)·G(σ_size) + w·exp_filter(λ_tail)` per channel, only when
    // σ_size > 0; otherwise the correction is used undiffused. A is the
    // blur intermediate now that the matmul has consumed the density.
    // `dir_size` (~2 px) stays at full resolution to preserve edge contrast;
    // the broad `dir_tail` (~200 µm) runs downsampled once when its sharpest
    // exponential component permits.
    let w = dp.diffusion_tail_weight;
    let diffuse = dp.diffusion_size_px > 0.0;
    let (blurs, tail_reduced) = if diffuse {
        let mut blurs = vec![build_ref_blur(
            device,
            backend,
            width,
            height,
            &buf_correction,
            buf_a,
            &buf_diffused,
            [dp.diffusion_size_px; 3],
            [1.0 - w; 3],
            false,
            "dir_size",
        )];
        let tail_reduced = if w != 0.0 {
            let exp0_sigma =
                [(EXPONENTIAL_GAUSSIAN_FIT[0].1 * dp.diffusion_tail_px as f64) as f32; 3];
            let tail_scale = reduced_blur_scale(width, height, &exp0_sigma, [true; 3], 8);
            if tail_scale > 1 {
                Some(build_reduced_blur_group(
                    device,
                    backend,
                    width,
                    height,
                    tail_scale,
                    &buf_correction,
                    &buf_diffused,
                    [w; 3],
                    true,
                    "dir_tail",
                    |sw, sh, s_src, s_mid, s_out| {
                        EXPONENTIAL_GAUSSIAN_FIT
                            .iter()
                            .enumerate()
                            .map(|(k, &(amp, ratio))| {
                                let s = reduced_sigma(
                                    (ratio * dp.diffusion_tail_px as f64) as f32,
                                    tail_scale,
                                );
                                build_ref_blur(
                                    device,
                                    backend,
                                    sw,
                                    sh,
                                    s_src,
                                    s_mid,
                                    s_out,
                                    [s; 3],
                                    [amp as f32; 3],
                                    k > 0,
                                    &format!("dir_tail_exp{k}"),
                                )
                            })
                            .collect()
                    },
                ))
            } else {
                blurs.extend(build_ref_exponential_blur(
                    device,
                    backend,
                    width,
                    height,
                    &buf_correction,
                    buf_a,
                    &buf_diffused,
                    [dp.diffusion_tail_px; 3],
                    [w; 3],
                    true,
                    "dir_tail",
                ));
                None
            }
        } else {
            None
        };
        (blurs, tail_reduced)
    } else {
        (Vec::new(), None)
    };
    let correction = if diffuse { &buf_diffused } else { &buf_correction };

    // ── 3 + 4. Fused subtract + final density curve re-interp ────────
    // `buf_b` is never read after DIR's final density curve, so compute
    // `log_raw - arrived` in registers and write `density_curves_0` straight
    // into `buf_a` (saving a full-frame write + read of `buf_b`).
    let sub_dens_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/dir_subtract_density.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let log_exp_f32: Vec<f32> = dp.log_exposure.iter().map(|&v| v as f32).collect();
    let curves_f32: Vec<f32> = dp
        .density_curves_0
        .iter()
        .flat_map(|r| r.iter().map(|&v| if v.is_nan() { 0.0 } else { v as f32 }))
        .collect();
    let log_exp_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("dir_density_log_exp"),
        contents: bytemuck::cast_slice(&log_exp_f32),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let curves_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("dir_density_curves_0"),
        contents: bytemuck::cast_slice(&curves_f32),
        usage: wgpu::BufferUsages::STORAGE,
    });
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct DirSubtractDensityParams {
        width: u32,
        height: u32,
        k: u32,
        uniform_grid: u32,
        gamma_inv: [f32; 3],
        has_receiver: u32,
        receiver: LangmuirUniform,
    }
    let sub_dens_params = DirSubtractDensityParams {
        width,
        height,
        k: dp.log_exposure.len() as u32,
        uniform_grid: density_grid_mode(dp.log_exposure, [1.0; 3]),
        gamma_inv: [1.0; 3],
        has_receiver: u32::from(dp.receiver.is_some()),
        receiver: LangmuirUniform::new(dp.receiver.as_ref()),
    };
    let sub_dens_params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("dir_sub_density_params"),
        contents: bytemuck::bytes_of(&sub_dens_params),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let sub_dens_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("dir_sub_density_bg"),
        layout: &sub_dens_pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: sub_dens_params_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: buf_b.as_entire_binding(),
            }, // input: log_raw
            wgpu::BindGroupEntry {
                binding: 2,
                resource: correction.as_entire_binding(),
            }, // input: correction
            wgpu::BindGroupEntry {
                binding: 3,
                resource: log_exp_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 4,
                resource: curves_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 5,
                resource: buf_a.as_entire_binding(),
            }, // output: corrected density_cmy
        ],
    });
    let subtract_density = DispatchJob {
        _params_buf: sub_dens_params_buf,
        pipeline: sub_dens_pipe,
        bg: sub_dens_bg,
    };

    DirState {
        _buf_correction: buf_correction,
        _buf_diffused: buf_diffused,
        matmul,
        blurs,
        tail_reduced,
        subtract_density,
        _owned: vec![log_exp_buf, curves_buf],
    }
}

/// A Langmuir term as `dir_matmul.wgsl` and `dir_receiver_subtract.wgsl`
/// read it: `k`, `x_ref` and the per-channel on/off flag, each a vec4.
/// Linear channels get `k = 1` so the unused saturated value stays finite.
#[cfg(feature = "wgpu-backend")]
#[repr(C)]
#[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
struct LangmuirUniform {
    k: [f32; 4],
    x_ref: [f32; 4],
    saturating: [u32; 4],
}

#[cfg(feature = "wgpu-backend")]
impl LangmuirUniform {
    fn new(langmuir: Option<&crate::LangmuirGpuParams>) -> Self {
        let mut u = Self { k: [1.0; 4], x_ref: [0.0; 4], saturating: [0; 4] };
        if let Some(l) = langmuir {
            for c in 0..3 {
                if l.saturating[c] {
                    u.k[c] = l.k[c];
                    u.x_ref[c] = l.x_ref[c];
                    u.saturating[c] = 1;
                }
            }
        }
        u
    }
}

#[cfg(feature = "wgpu-backend")]
impl DirState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder, n_pixels: u32) {
        let dispatch_linear = |enc: &mut wgpu::CommandEncoder, job: &DispatchJob| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("dir_linear"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            dispatch_linear(&mut pass, n_pixels, job.pipeline.workgroup_size);
        };

        if let Some(matmul) = &self.matmul {
            dispatch_linear(encoder, matmul); // buf_a → S0
        }
        for blur in &self.blurs {
            blur.encode(encoder); // S0 → S1
        }
        if let Some(tail) = &self.tail_reduced {
            tail.encode(encoder); // S0 → S1 (+= w·tail)
        }
        dispatch_linear(encoder, &self.subtract_density); // buf_b - correction → buf_a
    }
}

/// Pre-built scanner colour noise reduction: block means, the joint
/// bilateral filter on the grid and the full-resolution joint bilateral
/// upsampling, one dispatch each.
///
/// CPU reference: `crate::chroma_denoise::apply`.
#[cfg(feature = "wgpu-backend")]
struct ChromaDenoiseState {
    passes: Vec<(DispatchJob, u32)>,
}

#[cfg(feature = "wgpu-backend")]
fn build_chroma_denoise_state(
    device: &wgpu::Device,
    cp: &crate::chroma_denoise::ChromaDenoiseParams,
    width: u32,
    height: u32,
    buf_b: &wgpu::Buffer,
    make_buffer: &mut dyn FnMut(&str, u64) -> wgpu::Buffer,
    backend: &WgpuBackend,
) -> ChromaDenoiseState {
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct Params {
        width: u32,
        height: u32,
        gw: u32,
        gh: u32,
        factor: u32,
        radius: u32,
        n: u32,
        radius_cells: f32,
        strength: f32,
        range_k: f32,
        upsample_k: f32,
        log_offset: f32,
        luma: [f32; 4],
    }
    let (gw, gh) = cp.grid(width, height);
    let cells = gw * gh;
    let grid_bytes = u64::from(cells) * 3 * 4;
    let means = make_buffer("chroma_means", grid_bytes);
    let filtered = make_buffer("chroma_filtered", grid_bytes);
    let rw = wgpu::BufferBindingType::Storage { read_only: false };
    let ro = wgpu::BufferBindingType::Storage { read_only: true };
    let uniform = wgpu::BufferBindingType::Uniform;
    let job = |source: &'static str, n: u32, src: &wgpu::Buffer, dst: &wgpu::Buffer| {
        let pipeline = backend.cached_pipeline(source, &[uniform, ro, rw]);
        let params = Params {
            width,
            height,
            gw,
            gh,
            factor: cp.factor,
            radius: cp.radius,
            n,
            radius_cells: cp.radius_cells,
            strength: cp.strength,
            range_k: cp.range_k,
            upsample_k: cp.upsample_k,
            log_offset: crate::chroma_denoise::LOG_OFFSET,
            luma: [cp.luma[0], cp.luma[1], cp.luma[2], 0.0],
        };
        let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("chroma_denoise_params"),
            contents: bytemuck::bytes_of(&params),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("chroma_denoise_bg"),
            layout: &pipeline.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: src.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: dst.as_entire_binding() },
            ],
        });
        (DispatchJob { _params_buf: params_buf, pipeline, bg }, n)
    };
    ChromaDenoiseState {
        passes: vec![
            job(include_str!("../../spektrafilm-shaders/wgsl/chroma_denoise_down.wgsl"), cells, buf_b, &means),
            job(include_str!("../../spektrafilm-shaders/wgsl/chroma_denoise_bilateral.wgsl"), cells, &means, &filtered),
            job(include_str!("../../spektrafilm-shaders/wgsl/chroma_denoise_apply.wgsl"), width * height, &filtered, buf_b),
        ],
    }
}

#[cfg(feature = "wgpu-backend")]
impl ChromaDenoiseState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("chroma_denoise"),
            timestamp_writes: None,
        });
        for (job, n) in &self.passes {
            pass.set_pipeline(&job.pipeline.pipeline);
            pass.set_bind_group(0, &job.bg, &[]);
            dispatch_linear(&mut pass, *n, job.pipeline.workgroup_size);
        }
    }
}

/// Pre-built unsharp mask pass — folds `(1 + amount) * orig - amount * blur`
/// directly into the vertical `RefBlur` pass in place on `buf_b` (Row #6b),
/// eliminating the separate `unsharp_combine` dispatch, `copy_buffer_to_buffer`,
/// and both full-frame scratch buffers.
///
/// CPU equivalent: `spektrafilm_model::diffusion::apply_unsharp_mask`.
#[cfg(feature = "wgpu-backend")]
struct UnsharpState {
    blur: RefBlur,
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_unsharp_state(
    device: &wgpu::Device,
    up: &crate::UnsharpGpuParams,
    width: u32,
    height: u32,
    buf_a: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> UnsharpState {
    // Row pass reads buf_b → writes buf_a; col pass reads buf_a and updates
    // buf_b in place: `buf_b = (1 + amount) * buf_b - amount * blur`.
    let blur = build_ref_blur_mode(
        device,
        backend,
        width,
        height,
        buf_b,
        buf_a,
        buf_b,
        [up.sigma_px; 3],
        [up.amount; 3],
        RefBlurStoreMode::UnsharpCombine,
        [true; 3],
        "unsharp",
    );
    UnsharpState { blur }
}

#[cfg(feature = "wgpu-backend")]
impl UnsharpState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder) {
        self.blur.encode(encoder);
    }
}

/// Pre-built glare pass — owns the noise-gen dispatch, optional blur,
/// and the additive RGB apply.
///
/// CPU equivalent:
/// `spektrafilm_model::glare::{compute_random_glare_amount,
/// add_glare_with_amount}`. Operates on buf_b (the RGB output of
/// scan_spectral) in place; the lognormal noise is held in a shared
/// scratch buffer, blurred via the existing 3-channel separable
/// Gaussian. Silvr: an untiled chain up to `glare_cache_budget` keeps its
/// field (`GlareField`), and the next chains of that size and glare apply
/// the kept field instead of making it again.
#[cfg(feature = "wgpu-backend")]
struct GlareState {
    _scratch: wgpu::Buffer,
    /// None when a kept field is applied.
    gen_dispatch: Option<DispatchJob>,
    blur: Option<RefBlur>,
    /// Copies the new field's channel 0 into the field to keep.
    keep_dispatch: Option<DispatchJob>,
    /// None when fused into `gamut_compress.wgsl`.
    apply_dispatch: Option<DispatchJob>,
    /// `(glare_amount_buf, stride, rgb_offset)` handed to `gamut_compress.wgsl`
    /// when `apply` is fused into gamut compression.
    fused_apply: Option<(wgpu::Buffer, u32, [f32; 3])>,
    /// The field this chain makes for the next ones, kept once submitted.
    store: Option<GlareField>,
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_glare_state_fused(
    device: &wgpu::Device,
    gp: &crate::GlareGpuParams,
    width: u32,
    height: u32,
    tile_origin: Option<(u32, u32, u32)>,
    buf_a: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    scratch: &[wgpu::Buffer],
    fuse_apply: bool,
    backend: &WgpuBackend,
) -> GlareState {
    let n_pixels = (width as usize) * (height as usize);
    let (tile_origin_x, tile_origin_y, full_width) = tile_origin.unwrap_or((0, 0, width));
    let scratch = scratch[0].clone();

    // ── Silvr: a kept field, or one to keep ───────────────────────────
    let field_bytes = n_pixels as u64 * 4;
    let key = GlareKey {
        width,
        height,
        base_seed: gp.base_seed,
        mu: gp.mu.to_bits(),
        sigma: gp.sigma.to_bits(),
        blur_px: gp.blur_px.to_bits(),
    };
    let keep = tile_origin.is_none()
        && field_bytes <= backend.glare_cache_budget.load(std::sync::atomic::Ordering::Relaxed);
    if let Some(field) = keep.then(|| backend.kept_glare_field(&key)).flatten() {
        let (apply_dispatch, fused_apply) = if fuse_apply {
            (None, Some((field, 1, gp.rgb_offset)))
        } else {
            (Some(build_glare_apply(device, backend, gp, n_pixels, &field, 1, buf_b)), None)
        };
        return GlareState {
            _scratch: scratch,
            gen_dispatch: None,
            blur: None,
            keep_dispatch: None,
            apply_dispatch,
            fused_apply,
            store: None,
        };
    }

    // ── Noise generation ──────────────────────────────────────────────
    let gen_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/glare_gen.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct GenParams {
        n_pixels: u32,
        base_seed: u32,
        mu: f32,
        sigma: f32,
        tile_width: u32,
        tile_origin_x: u32,
        tile_origin_y: u32,
        full_width: u32,
    }
    let gen_params = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("glare_gen_params"),
        contents: bytemuck::bytes_of(&GenParams {
            n_pixels: n_pixels as u32,
            base_seed: gp.base_seed,
            mu: gp.mu,
            sigma: gp.sigma,
            tile_width: width,
            tile_origin_x,
            tile_origin_y,
            full_width,
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let gen_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("glare_gen_bg"),
        layout: &gen_pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: gen_params.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: scratch.as_entire_binding(),
            },
        ],
    });
    let gen_dispatch = DispatchJob {
        _params_buf: gen_params,
        pipeline: gen_pipe,
        bg: gen_bg,
    };

    // ── Optional blur, in place on scratch via buf_a ──────────────────
    // CPU: `gaussian_blur_channel` on the single glare field. The field is
    // broadcast to all three channels but the apply pass reads channel 0
    // only, so only that channel is blurred.
    let blur = (gp.blur_px > 0.0).then(|| {
        build_ref_blur_channels(
            device,
            backend,
            width,
            height,
            &scratch,
            buf_a,
            &scratch,
            [gp.blur_px; 3],
            [1.0; 3],
            false,
            [true, false, false],
            "glare",
        )
    });

    // ── Silvr: keep channel 0 of the field for the next chains ───────
    let kept = keep.then(|| {
        let field = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("glare_field"),
            size: field_bytes,
            usage: wgpu::BufferUsages::STORAGE,
            mapped_at_creation: false,
        });
        let pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/glare_keep.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let params = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("glare_keep_params"),
            contents: bytemuck::cast_slice(&[n_pixels as u32, 0, 0, 0]),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("glare_keep_bg"),
            layout: &pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: scratch.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: field.as_entire_binding() },
            ],
        });
        (DispatchJob { _params_buf: params, pipeline: pipe, bg }, field)
    });

    // ── Apply: image[c] += glare_amount * rgb_offset[c] ───────────────
    let (apply_dispatch, fused_apply) = if fuse_apply {
        let src = match &kept {
            Some((_, field)) => (field.clone(), 1, gp.rgb_offset),
            None => (scratch.clone(), 3, gp.rgb_offset),
        };
        (None, Some(src))
    } else {
        let job = match &kept {
            Some((_, field)) => build_glare_apply(device, backend, gp, n_pixels, field, 1, buf_b),
            None => build_glare_apply(device, backend, gp, n_pixels, &scratch, 3, buf_b),
        };
        (Some(job), None)
    };
    let (keep_dispatch, store) = match kept {
        Some((job, buffer)) => (Some(job), Some(GlareField { key, buffer })),
        None => (None, None),
    };

    GlareState {
        _scratch: scratch,
        gen_dispatch: Some(gen_dispatch),
        blur,
        keep_dispatch,
        apply_dispatch,
        fused_apply,
        store,
    }
}

/// The glare apply pass, reading the field from `glare_amount` every
/// `stride` floats: 3 for the field just made in scratch, 1 for a kept one.
#[cfg(feature = "wgpu-backend")]
fn build_glare_apply(
    device: &wgpu::Device,
    backend: &WgpuBackend,
    gp: &crate::GlareGpuParams,
    n_pixels: usize,
    glare_amount: &wgpu::Buffer,
    stride: u32,
    buf_b: &wgpu::Buffer,
) -> DispatchJob {
    let apply_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/glare_apply.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct ApplyParams {
        n_pixels: u32,
        stride: u32,
        _pad1: u32,
        _pad2: u32,
        offset: [f32; 4],
    }
    let apply_params = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("glare_apply_params"),
        contents: bytemuck::bytes_of(&ApplyParams {
            n_pixels: n_pixels as u32,
            stride,
            _pad1: 0,
            _pad2: 0,
            offset: [gp.rgb_offset[0], gp.rgb_offset[1], gp.rgb_offset[2], 0.0],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let apply_bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("glare_apply_bg"),
        layout: &apply_pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: apply_params.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: glare_amount.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 2,
                resource: buf_b.as_entire_binding(),
            },
        ],
    });
    DispatchJob {
        _params_buf: apply_params,
        pipeline: apply_pipe,
        bg: apply_bg,
    }
}

#[cfg(feature = "wgpu-backend")]
impl GlareState {
    fn fused_apply_source(&self) -> Option<(&wgpu::Buffer, u32, [f32; 3])> {
        self.fused_apply.as_ref().map(|(buf, stride, offset)| (buf, *stride, *offset))
    }

    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder, n_pixels: u32) {
        // 1. Noise generation (none for a kept field).
        if let Some(gen_dispatch) = &self.gen_dispatch {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("glare_gen"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&gen_dispatch.pipeline.pipeline);
            pass.set_bind_group(0, &gen_dispatch.bg, &[]);
            dispatch_linear(&mut pass, n_pixels, gen_dispatch.pipeline.workgroup_size);
        }
        // 2. Optional blur.
        if let Some(b) = &self.blur {
            b.encode(encoder);
        }
        // 2b. Silvr: keep the field's channel 0 for the next chains.
        if let Some(keep) = &self.keep_dispatch {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("glare_keep"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&keep.pipeline.pipeline);
            pass.set_bind_group(0, &keep.bg, &[]);
            dispatch_linear(&mut pass, n_pixels, keep.pipeline.workgroup_size);
        }
        // 3. Apply onto buf_b (skipped when fused into `gamut_compress.wgsl`).
        if let Some(apply) = &self.apply_dispatch {
            let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                label: Some("glare_apply"),
                timestamp_writes: None,
            });
            pass.set_pipeline(&apply.pipeline.pipeline);
            pass.set_bind_group(0, &apply.bg, &[]);
            dispatch_linear(&mut pass, n_pixels, apply.pipeline.workgroup_size);
        }
    }
}

/// Pre-built output gamut compression pass — a single per-pixel dispatch
/// in place on `buf_b` (the scan output), between glare and unsharp,
/// matching the CPU scanning order. Owns the uniform + `C_max` table
/// buffers so they outlive the encoder.
///
/// CPU equivalent: `OutputGamutCompress::compress`.
#[cfg(feature = "wgpu-backend")]
struct GamutState {
    _cmax_buf: wgpu::Buffer,
    _glare_dummy: Option<wgpu::Buffer>,
    dispatch: DispatchJob,
}

#[cfg(feature = "wgpu-backend")]
fn build_scan_light_state(
    device: &wgpu::Device,
    light: &wgpu::Buffer,
    buf_b: &wgpu::Buffer,
    n_pixels: u32,
    clamp_output: bool,
    backend: &WgpuBackend,
) -> DispatchJob {
    let pipeline = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/light_mask.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
        ],
    );
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("scan_light_params"),
        contents: bytemuck::cast_slice(&[n_pixels, u32::from(clamp_output), 0, 0]),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("scan_light_bg"),
        layout: &pipeline.layout,
        entries: &[
            wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 1, resource: light.as_entire_binding() },
            wgpu::BindGroupEntry { binding: 2, resource: buf_b.as_entire_binding() },
        ],
    });
    DispatchJob { _params_buf: params_buf, pipeline, bg }
}

#[cfg(feature = "wgpu-backend")]
fn build_gamut_state_fused(
    device: &wgpu::Device,
    gp: &crate::GamutGpuParams<'_>,
    buf_b: &wgpu::Buffer,
    n_pixels: u32,
    fused_glare: Option<(&wgpu::Buffer, u32, [f32; 3])>,
    backend: &WgpuBackend,
) -> GamutState {
    let pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/gamut_compress.wgsl"),
        &[
            wgpu::BufferBindingType::Uniform,
            wgpu::BufferBindingType::Storage { read_only: true },
            wgpu::BufferBindingType::Storage { read_only: false },
            wgpu::BufferBindingType::Storage { read_only: true },
        ],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct GamutParams {
        n_pixels: u32,
        mode: u32,
        n_l: u32,
        n_h: u32,
        knee: [f32; 4],
        lightness: [f32; 4],
        lspace: [f32; 4],
        rgb_to_xyz: [[f32; 4]; 3],
        xyz_to_rgb: [[f32; 4]; 3],
        cam16_white: [f32; 4],
        glare_offset: [f32; 4],
        glare_stride: u32,
        _glare_pad: [u32; 3],
    }
    let rows = |m: [[f32; 3]; 3]| m.map(|r| [r[0], r[1], r[2], 0.0]);
    let lightness = match gp.lightness {
        Some([t, l, p]) => [t, l, p, 1.0],
        None => [0.0, 1.0, 1.0, 0.0],
    };
    let (glare_offset, glare_stride) = match fused_glare {
        Some((_, stride, off)) => ([off[0], off[1], off[2], 0.0], stride),
        None => ([0.0; 4], 0),
    };
    let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("gamut_params"),
        contents: bytemuck::bytes_of(&GamutParams {
            n_pixels,
            mode: gp.mode,
            n_l: gp.n_l,
            n_h: gp.n_h,
            knee: [gp.knee[0], gp.knee[1], gp.knee[2], 0.0],
            lightness,
            lspace: [gp.l_white, gp.l_min, gp.l_max, 0.0],
            rgb_to_xyz: rows(gp.rgb_to_xyz),
            xyz_to_rgb: rows(gp.xyz_to_rgb),
            cam16_white: [gp.cam16_d_rgb[0], gp.cam16_d_rgb[1], gp.cam16_d_rgb[2], gp.cam16_a_w],
            glare_offset,
            glare_stride,
            _glare_pad: [0; 3],
        }),
        usage: wgpu::BufferUsages::UNIFORM,
    });
    // aces_rgc carries no table — bind a 1-element placeholder (the shader
    // never reads it on that mode; wgpu requires a non-empty binding).
    let cmax_f32: Vec<f32> = if gp.cmax.is_empty() {
        vec![0.0]
    } else {
        gp.cmax.iter().map(|&v| v as f32).collect()
    };
    let cmax_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("gamut_cmax"),
        contents: bytemuck::cast_slice(&cmax_f32),
        usage: wgpu::BufferUsages::STORAGE,
    });
    let glare_dummy = fused_glare.is_none().then(|| {
        backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("gamut_glare_dummy"),
            contents: bytemuck::cast_slice(&[0.0f32]),
            usage: wgpu::BufferUsages::STORAGE,
        })
    });
    let glare_binding = match fused_glare {
        Some((buf, _, _)) => buf,
        None => glare_dummy.as_ref().unwrap(),
    };
    let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
        label: Some("gamut_bg"),
        layout: &pipe.layout,
        entries: &[
            wgpu::BindGroupEntry {
                binding: 0,
                resource: params_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 1,
                resource: cmax_buf.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 2,
                resource: buf_b.as_entire_binding(),
            },
            wgpu::BindGroupEntry {
                binding: 3,
                resource: glare_binding.as_entire_binding(),
            },
        ],
    });
    GamutState {
        _cmax_buf: cmax_buf,
        _glare_dummy: glare_dummy,
        dispatch: DispatchJob {
            _params_buf: params_buf,
            pipeline: pipe,
            bg,
        },
    }
}

#[cfg(feature = "wgpu-backend")]
impl GamutState {
    fn encode_passes(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        n_pixels: u32,
    ) {
        let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
            label: Some("gamut_compress"),
            timestamp_writes: None,
        });
        pass.set_pipeline(&self.dispatch.pipeline.pipeline);
        pass.set_bind_group(0, &self.dispatch.bg, &[]);
        dispatch_linear(&mut pass, n_pixels, self.dispatch.pipeline.workgroup_size);
    }
}

/// Pre-built grain passes: upstream experimental's multilayer model.
///
/// CPU equivalent: `spektrafilm_model::grain::apply_grain`. Buffers: `den`
/// (buf_a) holds the density in and out, `layer` (buf_b, free after DIR's
/// final density curve) one sub-layer's draws, `mid` (scratch 0) the blurs'
/// intermediate and `acc` (scratch 1) the sum of the sub-layers. Passes:
///
/// 1. per sub-layer: draw (`grain.wgsl`), then the dye-cloud blur into `acc`
///    (accumulating after the first); without a blur the draw adds itself;
/// 2. micro-structure (`grain_micro.wgsl`), only at very small pixels;
/// 3. the pixel blur `acc` → `layer`;
/// 4. the multiplicative unsharp mask: clamp, blur, combine
///    (`grain_usm.wgsl`), the per-channel sums (`grain_sum_reduce.wgsl`);
/// 5. the renormalization and floor removal into `den` (`grain_finalize.wgsl`).
///
/// The renormalization sums the whole image, as upstream's does.
#[cfg(feature = "wgpu-backend")]
struct GrainState {
    _buffers: Vec<wgpu::Buffer>,
    passes: Vec<GrainPass>,
    /// Final 6-f32 USM `(sum_before_rgb, sum_after_rgb)` buffer when
    /// `usm_sums_crop` was requested (allocated with `COPY_SRC`).
    sums_buf: Option<wgpu::Buffer>,
}

#[cfg(feature = "wgpu-backend")]
enum GrainPass {
    /// A per-pixel dispatch over `n` threads at the pipeline's group size.
    Linear(DispatchJob, u32),
    /// One 256-thread workgroup per 2048-value block.
    Blocks(DispatchJob, u32),
    Blur(RefBlur),
}

/// Builds a 256-bin monotonic bracket table for `grain.wgsl`'s `locate_curve`:
/// for each channel `ch` and bin `b in 0..256`, stores `lo | (hi << 16)`
/// (packed via `f32::from_bits`) such that every `x` mapping to bin `b` via
/// `min(u32((x - x0) * inv_span), 255)` satisfies `xs[lo] <= x < xs[hi]`.
/// Widens `[lo, hi]` by 1 knot on each side so even GPU FMA vs non-FMA rounding
/// of `(x - x0) * inv_span` cannot violate the bracket invariant.
#[cfg(feature = "wgpu-backend")]
fn build_grain_curve_lut(interp_x: &[[f32; 3]]) -> ([f32; 4], Vec<f32>) {
    const BINS: usize = 256;
    let k = interp_x.len();
    if k < 2 || k > 65535 {
        return ([0.0; 4], Vec::new());
    }
    let mut inv_span = [0.0f32; 4];
    let mut lut = vec![0.0f32; BINS * 3];
    let mut any_valid = false;
    for ch in 0..3 {
        let x0 = interp_x[0][ch];
        let x_last = interp_x[k - 1][ch];
        let span = x_last - x0;
        let monotonic = x0.is_finite()
            && x_last.is_finite()
            && span.is_finite()
            && span > 0.0
            && interp_x.windows(2).all(|w| w[0][ch] <= w[1][ch]);
        if !monotonic {
            continue;
        }
        let inv = (BINS as f32) / span;
        if !inv.is_finite() || inv <= 0.0 {
            continue;
        }
        inv_span[ch] = inv;
        any_valid = true;
        let knot_t: Vec<f32> = interp_x.iter().map(|r| (r[ch] - x0) * inv).collect();
        for b in 0..BINS {
            let b_lo = b as f32;
            let b_hi = (b + 1) as f32;
            let mut lo = 0usize;
            for (i, &t) in knot_t.iter().enumerate().take(k - 1) {
                if t < b_lo {
                    lo = i;
                } else {
                    break;
                }
            }
            let mut hi = k - 1;
            if b + 1 < BINS {
                for (j, &t) in knot_t.iter().enumerate().skip(1) {
                    if t >= b_hi {
                        hi = j;
                        break;
                    }
                }
            }
            // Widen by at least one distinct knot on each side so GPU FMA
            // rounding of `(x - x0) * inv_span` never lands inside a multi-knot
            // flat plateau.
            while lo > 0 && interp_x[lo - 1][ch] == interp_x[lo][ch] {
                lo -= 1;
            }
            lo = lo.saturating_sub(1);
            while lo > 0 && interp_x[lo - 1][ch] == interp_x[lo][ch] {
                lo -= 1;
            }
            while hi + 1 < k && interp_x[hi + 1][ch] == interp_x[hi][ch] {
                hi += 1;
            }
            hi = (hi + 1).min(k - 1);
            while hi + 1 < k && interp_x[hi + 1][ch] == interp_x[hi][ch] {
                hi += 1;
            }
            if hi <= lo {
                lo = 0;
                hi = k - 1;
            }
            let packed = (lo as u32) | ((hi as u32) << 16);
            lut[b * 3 + ch] = f32::from_bits(packed);
        }
    }
    if any_valid {
        (inv_span, lut)
    } else {
        ([0.0; 4], Vec::new())
    }
}

#[cfg(feature = "wgpu-backend")]
#[allow(clippy::too_many_arguments)]
fn build_grain_state(
    device: &wgpu::Device,
    gp: &crate::GrainGpuParams,
    width: u32,
    height: u32,
    tile_origin: Option<(u32, u32, u32)>,
    usm_sums_crop: Option<(u32, u32, u32, u32)>,
    den: &wgpu::Buffer,
    layer_buf: &wgpu::Buffer,
    mid: &wgpu::Buffer,
    acc: &wgpu::Buffer,
    backend: &WgpuBackend,
) -> GrainState {
    let n_pixels = width * height;
    let (tile_origin_x, tile_origin_y, full_width) = tile_origin.unwrap_or((0, 0, width));
    let n_layers = gp.n_layers();
    let n_samples = gp.interp_x.len();
    let storage = |read_only| wgpu::BufferBindingType::Storage { read_only };
    let uniform = wgpu::BufferBindingType::Uniform;
    let job = |pipe: &CachedPipelineRef, label: &str, params: &[u8], buffers: &[&wgpu::Buffer]| {
        let params_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(label),
            contents: params,
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let mut entries = vec![wgpu::BindGroupEntry { binding: 0, resource: params_buf.as_entire_binding() }];
        for (i, b) in buffers.iter().enumerate() {
            entries.push(wgpu::BindGroupEntry { binding: i as u32 + 1, resource: b.as_entire_binding() });
        }
        let bg = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some(label),
            layout: &pipe.layout,
            entries: &entries,
        });
        DispatchJob { _params_buf: params_buf, pipeline: pipe.clone(), bg }
    };
    let vec4 = |v: [f32; 3]| [v[0], v[1], v[2], 0.0];
    let mut buffers = Vec::new();
    let mut passes = Vec::new();

    // 1. Sub-layers.
    let draw_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/grain.wgsl"),
        &[uniform, storage(true), storage(true), storage(false)],
    );
    let (curve_inv_span, curve_lut) = build_grain_curve_lut(&gp.interp_x);
    let mut curves: Vec<f32> = Vec::with_capacity(n_samples * (6 + 3 * n_layers) + curve_lut.len());
    curves.extend(gp.interp_x.iter().flatten());
    curves.extend(gp.interp_inv_dx.iter().flatten());
    curves.extend(gp.curves_layers.iter().flatten());
    let curve_lut_offset = if curve_lut.is_empty() { 0u32 } else { curves.len() as u32 };
    curves.extend(curve_lut);
    let curves_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
        label: Some("grain_curves"),
        contents: bytemuck::cast_slice(&curves),
        usage: wgpu::BufferUsages::STORAGE,
    });
    const MAX_GRAIN_LAYERS: usize = 16;
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct LayerParams {
        density_min: [f32; 4],
        density_max: [f32; 4],
        n_particles_per_pixel: [f32; 4],
        grain_uniformity: [f32; 4],
    }
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct DrawParams {
        n_pixels: u32,
        n_samples: u32,
        n_layers: u32,
        layer_start: u32,
        layer_count: u32,
        base_seed: u32,
        monochrome: u32,
        accumulate: u32,
        positive: u32,
        tile_width: u32,
        tile_origin_x: u32,
        tile_origin_y: u32,
        full_width: u32,
        luma_grain: f32,
        curve_lut_offset: u32,
        _pad1: u32,
        curve_inv_span: [f32; 4],
        layers: [LayerParams; MAX_GRAIN_LAYERS],
    }
    let layer_params = |l: usize| LayerParams {
        density_min: vec4(gp.density_min_layers[l]),
        density_max: vec4(gp.density_max_layers[l]),
        n_particles_per_pixel: vec4(gp.n_particles_per_pixel[l]),
        grain_uniformity: vec4(gp.grain_uniformity),
    };
    let mut l = 0;
    while l < n_layers {
        let sigma = gp.dye_cloud_sigma_px[l];
        let blurred = sigma.iter().any(|&s| ref_blur_effective(s));
        let accumulate = l > 0;
        if blurred {
            let mut layers: [LayerParams; MAX_GRAIN_LAYERS] = bytemuck::Zeroable::zeroed();
            layers[0] = layer_params(l);
            let params = DrawParams {
                n_pixels,
                n_samples: n_samples as u32,
                n_layers: n_layers as u32,
                layer_start: l as u32,
                layer_count: 1,
                base_seed: gp.base_seed,
                monochrome: gp.monochrome as u32,
                accumulate: 0,
                positive: gp.positive as u32,
                tile_width: width,
                tile_origin_x,
                tile_origin_y,
                full_width,
                luma_grain: gp.luma_grain,
                curve_lut_offset,
                _pad1: 0,
                curve_inv_span,
                layers,
            };
            passes.push(GrainPass::Linear(
                job(&draw_pipe, "grain_draw", bytemuck::bytes_of(&params), &[den, &curves_buf, layer_buf]),
                n_pixels,
            ));
            passes.push(GrainPass::Blur(build_ref_blur(
                device, backend, width, height, layer_buf, mid, acc, sigma, [1.0; 3], accumulate, "grain_dye",
            )));
            l += 1;
        } else {
            let start = l;
            while l < n_layers
                && l - start < MAX_GRAIN_LAYERS
                && !gp.dye_cloud_sigma_px[l].iter().any(|&s| ref_blur_effective(s))
            {
                l += 1;
            }
            let count = l - start;
            let mut layers: [LayerParams; MAX_GRAIN_LAYERS] = bytemuck::Zeroable::zeroed();
            for (i, slot) in layers.iter_mut().take(count).enumerate() {
                *slot = layer_params(start + i);
            }
            let params = DrawParams {
                n_pixels,
                n_samples: n_samples as u32,
                n_layers: n_layers as u32,
                layer_start: start as u32,
                layer_count: count as u32,
                base_seed: gp.base_seed,
                monochrome: gp.monochrome as u32,
                accumulate: accumulate as u32,
                positive: gp.positive as u32,
                tile_width: width,
                tile_origin_x,
                tile_origin_y,
                full_width,
                luma_grain: gp.luma_grain,
                curve_lut_offset,
                _pad1: 0,
                curve_inv_span,
                layers,
            };
            passes.push(GrainPass::Linear(
                job(&draw_pipe, "grain_draw", bytemuck::bytes_of(&params), &[den, &curves_buf, acc]),
                n_pixels,
            ));
        }
    }
    // 1b. Grain texture mods (sparkle, strength scaling, multi-scale clumping)
    // before `_finalize_grain` (micro-structure, pixel blur, multiplicative
    // USM). Uses `curves_buf` for the exact noise-free sub-layer sum (and
    // per-pixel variance when sparkle is on). Skipped completely at defaults.
    let mods_active = gp.sparkle > 0.0 || gp.amount != 1.0 || gp.clump.is_some();
    if mods_active {
        let clump_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain_clump.wgsl"),
            &[uniform, storage(true), storage(true), storage(false), storage(false)],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct ClumpParams {
            n_pixels: u32,
            mode: u32,
            n_samples: u32,
            n_layers: u32,
            tile_width: u32,
            tile_origin_x: u32,
            tile_origin_y: u32,
            full_width: u32,
            positive: u32,
            base_seed: u32,
            write_band: u32,
            _pad0: u32,
            amount: f32,
            sparkle: f32,
            sparkle_lam: f32,
            _pad1: f32,
            density_min: [f32; 4],
            grain_uniformity: [f32; 4],
            k: [f32; 4],
            layer_dmin: [[f32; 4]; 4],
            layer_dmax: [[f32; 4]; 4],
            layer_npp: [[f32; 4]; 4],
            layer_dye_share: [[f32; 4]; 4],
        }
        let s0 = 1.0_f32 / (4.0 * std::f32::consts::PI);
        let mut layer_dmin = [[0.0_f32; 4]; 4];
        let mut layer_dmax = [[0.0_f32; 4]; 4];
        let mut layer_npp = [[0.0_f32; 4]; 4];
        let mut layer_dye_share = [[0.0_f32; 4]; 4];
        for l in 0..n_layers.min(4) {
            layer_dmin[l] = vec4(gp.density_min_layers[l]);
            layer_dmax[l] = vec4(gp.density_max_layers[l]);
            layer_npp[l] = vec4(gp.n_particles_per_pixel[l]);
            let ds = gp.dye_cloud_sigma_px[l];
            layer_dye_share[l] = vec4([
                s0 / (s0 + ds[0] * ds[0]),
                s0 / (s0 + ds[1] * ds[1]),
                s0 / (s0 + ds[2] * ds[2]),
            ]);
        }
        let k0 = gp.clump.map_or([1.0; 3], |c| [c.weights[0][0], c.weights[1][0], c.weights[2][0]]);
        let clump_params = |mode, write_band: bool, k| ClumpParams {
            n_pixels,
            mode,
            n_samples: n_samples as u32,
            n_layers: n_layers as u32,
            tile_width: width,
            tile_origin_x,
            tile_origin_y,
            full_width,
            positive: gp.positive as u32,
            base_seed: gp.base_seed,
            write_band: write_band as u32,
            _pad0: 0,
            amount: gp.amount,
            sparkle: gp.sparkle,
            sparkle_lam: gp.sparkle_lam,
            _pad1: 0.0,
            density_min: vec4(gp.density_min),
            grain_uniformity: vec4(gp.grain_uniformity),
            k: vec4(k),
            layer_dmin,
            layer_dmax,
            layer_npp,
            layer_dye_share,
        };
        passes.push(GrainPass::Linear(
            job(
                &clump_pipe,
                "grain_clump_init",
                bytemuck::bytes_of(&clump_params(0, gp.clump.is_some(), k0)),
                &[den, &curves_buf, acc, layer_buf],
            ),
            n_pixels,
        ));
        if let Some(clump) = gp.clump {
            let k1 = [clump.weights[0][1], clump.weights[1][1], clump.weights[2][1]];
            let k2 = [clump.weights[0][2], clump.weights[1][2], clump.weights[2][2]];
            passes.push(GrainPass::Blur(build_exact_blur(
                device, backend, width, height, layer_buf, mid, layer_buf, clump.medium_sigma_px, [1.0; 3], false, "grain_clump_med",
            )));
            passes.push(GrainPass::Linear(
                job(
                    &clump_pipe,
                    "grain_clump_med_add",
                    bytemuck::bytes_of(&clump_params(1, false, k1)),
                    &[den, &curves_buf, acc, layer_buf],
                ),
                n_pixels,
            ));
            passes.push(GrainPass::Blur(build_exact_blur(
                device, backend, width, height, layer_buf, mid, acc, clump.coarse_step_sigma_px, k2, true, "grain_clump_coarse",
            )));
        }
    }
    buffers.push(curves_buf);

    // 2. Micro-structure.
    if let Some([sigma2, blur_px]) = gp.micro_structure {
        let pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain_micro.wgsl"),
            &[uniform, storage(false), storage(false)],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct MicroParams {
            n_pixels: u32,
            base_seed: u32,
            mode: u32,
            monochrome: u32,
            sigma2: f32,
            tile_width: u32,
            tile_origin_x: u32,
            tile_origin_y: u32,
            full_width: u32,
            _pad: [u32; 3],
        }
        let params = |mode| MicroParams {
            n_pixels,
            base_seed: gp.base_seed,
            mode,
            monochrome: gp.monochrome as u32,
            sigma2,
            tile_width: width,
            tile_origin_x,
            tile_origin_y,
            full_width,
            _pad: [0; 3],
        };
        if blur_px > 0.0 {
            passes.push(GrainPass::Linear(job(&pipe, "grain_micro", bytemuck::bytes_of(&params(0)), &[acc, layer_buf]), n_pixels));
            passes.push(GrainPass::Blur(build_ref_blur(
                device, backend, width, height, layer_buf, mid, layer_buf, [blur_px; 3], [1.0; 3], false, "grain_micro",
            )));
            passes.push(GrainPass::Linear(job(&pipe, "grain_micro", bytemuck::bytes_of(&params(1)), &[acc, layer_buf]), n_pixels));
        } else {
            passes.push(GrainPass::Linear(job(&pipe, "grain_micro", bytemuck::bytes_of(&params(2)), &[acc, layer_buf]), n_pixels));
        }
    }

    // 3. Pixel blur. When the multiplicative USM follows, fold its `max(x, 0)`
    // clamp into the vertical blur store (Row #4a) and drop `grain_usm_clamp`.
    let (cur, other, clamped) = if ref_blur_effective(gp.blur_px) {
        let store_mode = if gp.mult_usm.is_some() {
            RefBlurStoreMode::ClampZero
        } else {
            RefBlurStoreMode::Store
        };
        passes.push(GrainPass::Blur(build_ref_blur_mode(
            device, backend, width, height, acc, mid, layer_buf, [gp.blur_px; 3], [1.0; 3], store_mode, [true; 3], "grain",
        )));
        (layer_buf, acc, gp.mult_usm.is_some())
    } else {
        (acc, layer_buf, false)
    };

    // 4. Multiplicative unsharp mask.
    let finalize_pipe = backend.cached_pipeline(
        include_str!("../../spektrafilm-shaders/wgsl/grain_finalize.wgsl"),
        &[uniform, storage(true), storage(true), storage(false)],
    );
    #[repr(C)]
    #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
    struct FinalizeParams {
        n_pixels: u32,
        use_ratio: u32,
        _pad: [u32; 2],
        density_min: [f32; 4],
    }
    let finalize = |use_ratio: bool, src: &wgpu::Buffer, sums: &wgpu::Buffer| {
        let params = FinalizeParams {
            n_pixels,
            use_ratio: use_ratio as u32,
            _pad: [0; 2],
            density_min: vec4(gp.density_min),
        };
        GrainPass::Linear(job(&finalize_pipe, "grain_finalize", bytemuck::bytes_of(&params), &[src, sums, den]), n_pixels)
    };
    let mut sums_buf = None;
    if let Some([sigma, amount]) = gp.mult_usm {
        let usm_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain_usm.wgsl"),
            &[uniform, storage(false), storage(false)],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct UsmParams {
            n_pixels: u32,
            mode: u32,
            amount: f32,
            _pad: u32,
        }
        let usm = |mode| UsmParams { n_pixels, mode, amount, _pad: 0 };
        if !clamped {
            passes.push(GrainPass::Linear(job(&usm_pipe, "grain_usm_clamp", bytemuck::bytes_of(&usm(0)), &[cur, other]), n_pixels));
        }
        passes.push(GrainPass::Blur(build_ref_blur(
            device, backend, width, height, cur, mid, other, [sigma; 3], [1.0; 3], false, "grain_usm",
        )));

        if let (None, Some(sums_override)) = (usm_sums_crop, gp.mult_usm_sums_override) {
            // Tiled export Pass 2: run combine, then pass the exact whole-frame
            // [Σbefore, Σafter] f32 sums so `grain_finalize.wgsl` divides
            // `sums[ch] / sums[3+ch]` identically to whole-frame.
            passes.push(GrainPass::Linear(job(&usm_pipe, "grain_usm_combine", bytemuck::bytes_of(&usm(1)), &[cur, other]), n_pixels));
            let ratio_buf = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("grain_usm_sums_override"),
                contents: bytemuck::cast_slice(&sums_override),
                usage: wgpu::BufferUsages::STORAGE,
            });
            passes.push(finalize(true, other, &ratio_buf));
            buffers.push(ratio_buf);
        } else {
            // Untiled renders (Row #4b): fuse `grain_usm_combine` directly into
            // level-0 `grain_sum_reduce` so `cur` and `other` are read once.
            let fuse_combine_reduce = usm_sums_crop.is_none();
            if !fuse_combine_reduce {
                passes.push(GrainPass::Linear(job(&usm_pipe, "grain_usm_combine", bytemuck::bytes_of(&usm(1)), &[cur, other]), n_pixels));
            }
            let combine_reduce_pipe = fuse_combine_reduce.then(|| {
                backend.cached_pipeline(
                    include_str!("../../spektrafilm-shaders/wgsl/grain_usm_combine_reduce.wgsl"),
                    &[uniform, storage(true), storage(false), storage(false)],
                )
            });
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct CombineReduceParams {
                n_values: u32,
                amount: f32,
                final_to_f32: u32,
                _pad: u32,
            }
            // Sums of `cur` (before) and `other` (after), level by level.
            let reduce_pipe = backend.cached_pipeline(
                include_str!("../../spektrafilm-shaders/wgsl/grain_sum_reduce.wgsl"),
                &[uniform, storage(true), storage(true), storage(false)],
            );
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct ReduceParams {
                n_values: u32,
                mode: u32,
                tile_width: u32,
                crop_x: u32,
                crop_y: u32,
                crop_w: u32,
                final_to_f32: u32,
                _pad1: u32,
            }
            let (mut values, crop_x, crop_y, crop_w) = match usm_sums_crop {
                Some((cx, cy, cw, ch)) => (cw * ch, cx, cy, cw),
                None => (n_pixels, 0, 0, 0),
            };
            let mut level = 0;
            loop {
                let blocks = values.div_ceil(2048).max(1);
                let is_last = blocks == 1;
                let final_to_f32 = is_last && usm_sums_crop.is_none();
                let usage = if is_last && usm_sums_crop.is_some() {
                    wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC
                } else {
                    wgpu::BufferUsages::STORAGE
                };
                let out = backend.transient(device.create_buffer(&wgpu::BufferDescriptor {
                    label: Some(&format!("grain_sums_{level}")),
                    size: blocks as u64 * 12 * 4,
                    usage,
                    mapped_at_creation: false,
                }));
                let reduce = if level == 0 && fuse_combine_reduce {
                    let cr_params = CombineReduceParams {
                        n_values: values,
                        amount,
                        final_to_f32: final_to_f32 as u32,
                        _pad: 0,
                    };
                    job(
                        combine_reduce_pipe.as_ref().unwrap(),
                        "grain_usm_combine_reduce",
                        bytemuck::bytes_of(&cr_params),
                        &[cur, other, &out],
                    )
                } else {
                    let params = ReduceParams {
                        n_values: values,
                        mode: (level > 0) as u32,
                        tile_width: width,
                        crop_x: if level == 0 { crop_x } else { 0 },
                        crop_y: if level == 0 { crop_y } else { 0 },
                        crop_w: if level == 0 { crop_w } else { 0 },
                        final_to_f32: final_to_f32 as u32,
                        _pad1: 0,
                    };
                    if level == 0 {
                        job(&reduce_pipe, "grain_sum_reduce", bytemuck::bytes_of(&params), &[cur, other, &out])
                    } else {
                        let prev = buffers.last().expect("previous level");
                        job(&reduce_pipe, "grain_sum_reduce", bytemuck::bytes_of(&params), &[prev, prev, &out])
                    }
                };
                passes.push(GrainPass::Blocks(reduce, blocks));
                if is_last && usm_sums_crop.is_some() {
                    sums_buf = Some(out.clone());
                }
                buffers.push(out);
                if is_last {
                    break;
                }
                values = blocks;
                level += 1;
            }
            // 5. Renormalize and remove the floor (skipped in Pass 1 sums-only).
            if usm_sums_crop.is_none() {
                passes.push(finalize(true, other, buffers.last().expect("sums")));
            }
        }
    } else if usm_sums_crop.is_none() {
        let unused = backend.transient(device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("grain_sums_unused"),
            size: 32,
            usage: wgpu::BufferUsages::STORAGE,
            mapped_at_creation: false,
        }));
        passes.push(finalize(false, cur, &unused));
        buffers.push(unused);
    }

    GrainState { _buffers: buffers, passes, sums_buf }
}

#[cfg(feature = "wgpu-backend")]
impl GrainState {
    fn encode_passes(&self, encoder: &mut wgpu::CommandEncoder) {
        for p in &self.passes {
            match p {
                GrainPass::Blur(b) => b.encode(encoder),
                GrainPass::Linear(job, n) | GrainPass::Blocks(job, n) => {
                    let mut pass = encoder.begin_compute_pass(&wgpu::ComputePassDescriptor {
                        label: Some("grain"),
                        timestamp_writes: None,
                    });
                    pass.set_pipeline(&job.pipeline.pipeline);
                    pass.set_bind_group(0, &job.bg, &[]);
                    let wg = if matches!(p, GrainPass::Blocks(..)) { 1 } else { job.pipeline.workgroup_size };
                    let (x, y) = linear_dispatch_grid(*n, wg);
                    pass.dispatch_workgroups(x, y, 1);
                }
            }
        }
    }
}

/// `density_curve_interp.wgsl`'s lookup for the knots `xs` scaled by
/// `gamma_inv`: 1 when evenly spaced, 0 for the bisect, and (Silvr) 2 to
/// guess from the mean step and walk, which finds the bisect's knot whenever
/// the knots never fall and every gamma is positive. negs' profiles are all
/// evenly spaced to within 2e-5 of a step, which `is_uniform` rejects.
#[cfg(feature = "wgpu-backend")]
fn density_grid_mode(xs: &[f64], gamma_inv: [f32; 3]) -> u32 {
    if is_uniform(xs) {
        1
    } else if xs.windows(2).all(|w| w[0] <= w[1]) && gamma_inv.iter().all(|g| g.is_finite() && *g > 0.0) {
        2
    } else {
        0
    }
}

/// Detects whether a 1D sequence is uniformly spaced (within tight tolerance).
#[cfg(feature = "wgpu-backend")]
fn is_uniform(xs: &[f64]) -> bool {
    if xs.len() < 3 {
        return true;
    }
    let step = (xs[xs.len() - 1] - xs[0]) / (xs.len() as f64 - 1.0);
    let tol = step.abs() * 1e-9 + 1e-12;
    for i in 1..xs.len() {
        let expected = xs[0] + (i as f64) * step;
        if (xs[i] - expected).abs() > tol {
            return false;
        }
    }
    true
}

#[cfg(all(test, feature = "wgpu-backend"))]
mod reduced_blur_tests {
    use super::*;
    use crate::HalationGpuParams;
    use wgpu::util::DeviceExt;

    fn gpu_backend() -> Option<WgpuBackend> {
        WgpuBackend::new()
    }

    fn make_rw_buf(backend: &WgpuBackend, label: &str, data: &[f32]) -> wgpu::Buffer {
        let usage =
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some(label),
            contents: bytemuck::cast_slice(data),
            usage,
        })
    }

    fn zero_rw_buf(backend: &WgpuBackend, label: &str, floats: usize) -> wgpu::Buffer {
        backend.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some(label),
            size: (floats * 4) as u64,
            usage: wgpu::BufferUsages::STORAGE
                | wgpu::BufferUsages::COPY_SRC
                | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        })
    }

    fn read_buf(backend: &WgpuBackend, buf: &wgpu::Buffer, floats: usize) -> Vec<f32> {
        let bytes = (floats * 4) as u64;
        let staging = backend.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("test_readback"),
            size: bytes,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let mut enc = backend.device.create_command_encoder(&Default::default());
        enc.copy_buffer_to_buffer(buf, 0, &staging, 0, bytes);
        backend.queue.submit(Some(enc.finish()));
        staging.slice(..).map_async(wgpu::MapMode::Read, |r| r.unwrap());
        backend.device.poll(wgpu::Maintain::Wait);
        let slice = staging.slice(..);
        let mapped = slice.get_mapped_range();
        let out: Vec<f32> = bytemuck::cast_slice(&mapped).to_vec();
        drop(mapped);
        staging.unmap();
        out
    }

    fn diff_stats(a: &[f32], b: &[f32]) -> (f32, f32) {
        let mut max_abs = 0.0f32;
        let mut sum_sq = 0.0f64;
        for (&x, &y) in a.iter().zip(b.iter()) {
            let d = (x - y).abs();
            max_abs = max_abs.max(d);
            sum_sq += (d as f64) * (d as f64);
        }
        let rmse = (sum_sq / a.len().max(1) as f64).sqrt() as f32;
        (max_abs, rmse)
    }

    fn test_pattern(w: u32, h: u32) -> Vec<f32> {
        let mut data = vec![0.0f32; (w * h * 3) as usize];
        for y in 0..h {
            for x in 0..w {
                let idx = ((y * w + x) * 3) as usize;
                // Sharp vertical edge + bright 2×2 highlight + gradient
                let step = if x >= w / 2 { 1.2f32 } else { 0.1f32 };
                let spot = if (w / 4..w / 4 + 2).contains(&x) && (h / 3..h / 3 + 2).contains(&y) {
                    8.0f32
                } else {
                    0.0
                };
                data[idx] = step + spot;
                data[idx + 1] = step * 0.7 + 0.05 * (y as f32 / h as f32) + spot * 0.8;
                data[idx + 2] = step * 0.4 + spot * 0.5;
            }
        }
        data
    }

    #[test]
    fn downsample_upsample_preserves_dc_and_symmetry() {
        let Some(backend) = gpu_backend() else { return };
        for &(w, h, scale) in &[(64u32, 48u32, 4u32), (101, 75, 4), (96, 64, 8), (103, 79, 8)] {
            let floats = (w * h * 3) as usize;
            let mut input = Vec::with_capacity(floats);
            for _ in 0..(w * h) {
                input.extend_from_slice(&[0.25f32, 0.5, 0.75]);
            }
            let src = make_rw_buf(&backend, "dc_src", &input);
            let out = zero_rw_buf(&backend, "dc_out", floats);
            let group = build_reduced_blur_group(
                &backend.device,
                &backend,
                w,
                h,
                scale,
                &src,
                &out,
                [1.0; 3],
                false,
                "dc_test",
                |sw, sh, s_src, s_mid, s_out| {
                    vec![build_ref_blur(
                        &backend.device,
                        &backend,
                        sw,
                        sh,
                        s_src,
                        s_mid,
                        s_out,
                        [1.5; 3],
                        [1.0; 3],
                        false,
                        "dc_blur",
                    )]
                },
            );
            let mut enc = backend.device.create_command_encoder(&Default::default());
            group.encode(&mut enc);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let got = read_buf(&backend, &out, floats);
            let (max_err, _) = diff_stats(&got, &input);
            assert!(max_err < 1e-5, "{w}×{h} scale {scale}: DC err {max_err}");
        }

        // Exact left-right symmetry on divisible dimensions.
        let (w, h, scale) = (64u32, 48u32, 4u32);
        let floats = (w * h * 3) as usize;
        let mut sym = vec![0.0f32; floats];
        for y in 0..h {
            for x in 0..w {
                let d = ((2 * x as i32 - (w as i32 - 1)).abs() + (2 * y as i32 - (h as i32 - 1)).abs()) as f32 * 0.5;
                let v = if x >= 16 && x < 48 { 1.0 } else { 0.2 } + (-0.01 * d * d).exp();
                let i = ((y * w + x) * 3) as usize;
                sym[i] = v;
                sym[i + 1] = v * 0.5;
                sym[i + 2] = v * 0.25;
            }
        }
        let src = make_rw_buf(&backend, "sym_src", &sym);
        let out = zero_rw_buf(&backend, "sym_out", floats);
        let group = build_reduced_blur_group(
            &backend.device,
            &backend,
            w,
            h,
            scale,
            &src,
            &out,
            [1.0; 3],
            false,
            "sym",
            |sw, sh, s_src, s_mid, s_out| {
                vec![build_ref_blur(
                    &backend.device,
                    &backend,
                    sw,
                    sh,
                    s_src,
                    s_mid,
                    s_out,
                    [reduced_sigma(7.4, scale); 3],
                    [1.0; 3],
                    false,
                    "sym_b",
                )]
            },
        );
        let mut enc = backend.device.create_command_encoder(&Default::default());
        group.encode(&mut enc);
        backend.queue.submit(Some(enc.finish()));
        backend.device.poll(wgpu::Maintain::Wait);
        let got = read_buf(&backend, &out, floats);
        for y in 0..h {
            for x in 0..w / 2 {
                let l = ((y * w + x) * 3) as usize;
                let r = ((y * w + (w - 1 - x)) * 3) as usize;
                for c in 0..3 {
                    assert!(
                        (got[l + c] - got[r + c]).abs() < 1e-5,
                        "asymmetry at ({x},{y}) ch {c}: {} vs {}",
                        got[l + c],
                        got[r + c]
                    );
                }
            }
        }
    }

    #[test]
    fn reduced_gaussian_matches_full_res_on_sharp_edge() {
        let Some(backend) = gpu_backend() else { return };
        let (w, h) = (192u32, 144u32);
        let floats = (w * h * 3) as usize;
        let input = test_pattern(w, h);
        for &(sigma, scale, max_limit, rmse_limit) in &[
            (2.92f32, 2u32, 0.06f32, 0.003f32),
            (5.67f32, 2u32, 0.03f32, 0.005f32),
            (5.67f32, 4u32, 0.05f32, 0.008f32),
            (7.37f32, 4u32, 0.04f32, 0.007f32),
            (12.15f32, 4u32, 0.03f32, 0.006f32),
            (12.15f32, 8u32, 0.04f32, 0.008f32),
            (34.54f32, 8u32, 0.03f32, 0.007f32),
        ] {
            let src = make_rw_buf(&backend, "rg_src", &input);
            let mid = zero_rw_buf(&backend, "rg_mid", floats);
            let out_full = zero_rw_buf(&backend, "rg_full", floats);
            let out_red = zero_rw_buf(&backend, "rg_red", floats);

            let full = build_ref_blur(
                &backend.device,
                &backend,
                w,
                h,
                &src,
                &mid,
                &out_full,
                [sigma; 3],
                [1.0; 3],
                false,
                "rg_full",
            );
            let red = build_reduced_blur_group(
                &backend.device,
                &backend,
                w,
                h,
                scale,
                &src,
                &out_red,
                [1.0; 3],
                false,
                "rg_red",
                |sw, sh, s_src, s_mid, s_out| {
                    vec![build_ref_blur(
                        &backend.device,
                        &backend,
                        sw,
                        sh,
                        s_src,
                        s_mid,
                        s_out,
                        [reduced_sigma(sigma, scale); 3],
                        [1.0; 3],
                        false,
                        "rg_red_b",
                    )]
                },
            );
            let mut enc = backend.device.create_command_encoder(&Default::default());
            full.encode(&mut enc);
            red.encode(&mut enc);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let full_vec = read_buf(&backend, &out_full, floats);
            let red_vec = read_buf(&backend, &out_red, floats);
            let (max_err, rmse) = diff_stats(&full_vec, &red_vec);
            eprintln!("gaussian sigma {sigma:.2} scale {scale}: max_err={max_err:.5} rmse={rmse:.6}");
            assert!(max_err < max_limit, "sigma {sigma} scale {scale}: max_err={max_err}");
            assert!(rmse < rmse_limit, "sigma {sigma} scale {scale}: rmse={rmse}");
        }
    }

    #[test]
    fn halation_and_dir_tail_parity_12mp_params() {
        let Some(backend) = gpu_backend() else { return };
        let (w, h) = (192u32, 144u32);
        let floats = (w * h * 3) as usize;
        let input = test_pattern(w, h);
        // Test full HalationState on Portra & CineStill params directly against full-res steps
        // (scatter_core + full-res scatter_tail + scatter_mix + full-res bounces + final_add + renorm).
        let cases = [
            (
                "portra_still",
                HalationGpuParams {
                    scatter_amount: 0.25,
                    scatter_core_px: [0.25, 0.23, 0.18],
                    scatter_tail_px: [1.054, 1.099, 1.031],
                    scatter_tail_weight: [0.78, 0.65, 0.67],
                    halation_amount: 0.25,
                    halation_n_bounces: 3,
                    halation_bounce_decay: 0.5,
                    halation_first_sigma_px: [7.37, 7.37, 0.0],
                    halation_a_tot: [0.35, 0.12, 0.0],
                    halation_renormalize: true,
                },
            ),
            (
                "cinestill_cine",
                HalationGpuParams {
                    scatter_amount: 0.20,
                    scatter_core_px: [0.25, 0.23, 0.18],
                    scatter_tail_px: [1.054, 1.099, 1.031],
                    scatter_tail_weight: [0.78, 0.65, 0.67],
                    halation_amount: 0.65,
                    halation_n_bounces: 3,
                    halation_bounce_decay: 0.5,
                    halation_first_sigma_px: [5.67, 5.67, 5.67],
                    halation_a_tot: [0.65, 0.25, 0.04],
                    halation_renormalize: true,
                },
            ),
        ];

        for (name, hp) in &cases {
            // Reduced build_halation_state output
            let r_a = zero_rw_buf(&backend, "hr_a", floats);
            let r_b = make_rw_buf(&backend, "hr_b", &input);
            let r_scratch = [zero_rw_buf(&backend, "hr_s0", floats), zero_rw_buf(&backend, "hr_s1", floats)];
            let state = build_halation_state(&backend.device, hp, w, h, &r_a, &r_b, &r_scratch, &backend);
            let mut enc = backend.device.create_command_encoder(&Default::default());
            state.encode_passes(&mut enc, w * h);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let red_out = read_buf(&backend, &r_b, floats);

            // Full-res reference via identical passes on full-res buffers
            let f_a = zero_rw_buf(&backend, "hf_a", floats);
            let f_b = make_rw_buf(&backend, "hf_b", &input);
            let f_c = zero_rw_buf(&backend, "hf_c", floats);
            let f_d = zero_rw_buf(&backend, "hf_d", floats);
            // Scatter full-res
            let sc = build_ref_blur(
                &backend.device,
                &backend,
                w,
                h,
                &f_b,
                &f_a,
                &f_c,
                hp.scatter_core_px,
                [1.0; 3],
                false,
                "f_sc",
            );
            let st = build_ref_exponential_blur(
                &backend.device,
                &backend,
                w,
                h,
                &f_b,
                &f_a,
                &f_d,
                hp.scatter_tail_px,
                [1.0; 3],
                false,
                "f_st",
            );
            // Force scale=1 for bounces via tiny hp copy won't trigger reduced if we run full-res bounces explicitly:
            let n = hp.halation_n_bounces as usize;
            let mut decay: Vec<f64> = (0..n).map(|k| (hp.halation_bounce_decay as f64).powi(k as i32)).collect();
            let decay_sum: f64 = decay.iter().sum();
            for d in &mut decay {
                *d /= decay_sum;
            }
            // Build scatter_mix, final_add, renorm
            let scatter_mix_pipe = backend.cached_pipeline(
                include_str!("../../spektrafilm-shaders/wgsl/scatter_mix.wgsl"),
                &[
                    wgpu::BufferBindingType::Uniform,
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: true },
                    wgpu::BufferBindingType::Storage { read_only: false },
                ],
            );
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct MixP { n: u32, sa: f32, p0: u32, p1: u32, tw: [f32; 4] }
            let sm_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("f_sm_p"),
                contents: bytemuck::bytes_of(&MixP {
                    n: w * h,
                    sa: hp.scatter_amount,
                    p0: 0,
                    p1: 0,
                    tw: [hp.scatter_tail_weight[0], hp.scatter_tail_weight[1], hp.scatter_tail_weight[2], 0.0],
                }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let sm_bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("f_sm_bg"),
                layout: &scatter_mix_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: sm_p.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: f_c.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: f_d.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: f_b.as_entire_binding() },
                ],
            });
            let bounces: Vec<_> = decay
                .iter()
                .enumerate()
                .map(|(k, &wk)| {
                    let sigma = hp.halation_first_sigma_px.map(|s| (s * ((k as f64) + 1.0).sqrt()).max(1e-6) as f32);
                    build_ref_blur(&backend.device, &backend, w, h, &f_b, &f_a, &f_d, sigma, [wk as f32; 3], k > 0, "f_hb")
                })
                .collect();
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct AddScaleP { n: u32, p0: u32, p1: u32, p2: u32, scale: [f32; 4], post_scale: [f32; 4] }
            let fa_job = make_linear_job(
                &backend.device,
                &backend,
                "f_add",
                include_str!("../../spektrafilm-shaders/wgsl/add_scaled_per_channel.wgsl"),
                &AddScaleP {
                    n: w * h,
                    p0: 0,
                    p1: 0,
                    p2: 0,
                    scale: [hp.halation_a_tot[0], hp.halation_a_tot[1], hp.halation_a_tot[2], 0.0],
                    post_scale: [1.0, 1.0, 1.0, 0.0],
                },
                &f_d,
                &f_b,
                w * h,
            );
            #[repr(C)]
            #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
            struct ScaleP { n: u32, p0: u32, p1: u32, p2: u32, scale: [f32; 4] }
            let rn_pipe = backend.cached_pipeline(
                include_str!("../../spektrafilm-shaders/wgsl/halation_renormalize.wgsl"),
                &[wgpu::BufferBindingType::Uniform, wgpu::BufferBindingType::Storage { read_only: false }],
            );
            let rn_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("f_rn_p"),
                contents: bytemuck::bytes_of(&ScaleP {
                    n: w * h,
                    p0: 0,
                    p1: 0,
                    p2: 0,
                    scale: [1.0 / (1.0 + hp.halation_a_tot[0]), 1.0 / (1.0 + hp.halation_a_tot[1]), 1.0 / (1.0 + hp.halation_a_tot[2]), 0.0],
                }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let rn_bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("f_rn_bg"),
                layout: &rn_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: rn_p.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: f_b.as_entire_binding() },
                ],
            });

            let mut fenc = backend.device.create_command_encoder(&Default::default());
            sc.encode(&mut fenc);
            for b in &st { b.encode(&mut fenc); }
            {
                let mut p = fenc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("f_sm"), timestamp_writes: None });
                p.set_pipeline(&scatter_mix_pipe.pipeline);
                p.set_bind_group(0, &sm_bg, &[]);
                dispatch_linear(&mut p, w * h, scatter_mix_pipe.workgroup_size);
            }
            for b in &bounces { b.encode(&mut fenc); }
            fa_job.encode(&mut fenc, "f_add");
            {
                let mut p = fenc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("f_rn"), timestamp_writes: None });
                p.set_pipeline(&rn_pipe.pipeline);
                p.set_bind_group(0, &rn_bg, &[]);
                dispatch_linear(&mut p, w * h, rn_pipe.workgroup_size);
            }
            backend.queue.submit(Some(fenc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let full_out = read_buf(&backend, &f_b, floats);
            let (max_err, rmse) = diff_stats(&full_out, &red_out);
            eprintln!("halation {name}: max_err={max_err:.5} rmse={rmse:.6}");
            assert!(max_err < 0.02, "halation {name} max_err={max_err}");
            assert!(rmse < 0.002, "halation {name} rmse={rmse}");
        }

        // DIR diffusion parity: (1-w)*dir_size(2.27) + w*dir_tail(22.67)
        for &w_tail in &[0.03f32, 0.10f32] {
            let s0 = make_rw_buf(&backend, "d_s0", &input);
            let mid = zero_rw_buf(&backend, "d_mid", floats);
            let out_full = zero_rw_buf(&backend, "d_full", floats);
            let out_red = zero_rw_buf(&backend, "d_red", floats);

            let full_size = build_ref_blur(&backend.device, &backend, w, h, &s0, &mid, &out_full, [2.27; 3], [1.0 - w_tail; 3], false, "df_size");
            let full_tail = build_ref_exponential_blur(&backend.device, &backend, w, h, &s0, &mid, &out_full, [22.67; 3], [w_tail; 3], true, "df_tail");

            let red_size = build_ref_blur(&backend.device, &backend, w, h, &s0, &mid, &out_red, [2.27; 3], [1.0 - w_tail; 3], false, "dr_size");
            let tail_scale = reduced_blur_scale(w, h, &[(EXPONENTIAL_GAUSSIAN_FIT[0].1 * 22.67) as f32; 3], [true; 3], 8);
            let red_tail = build_reduced_blur_group(&backend.device, &backend, w, h, tail_scale, &s0, &out_red, [w_tail; 3], true, "dr_tail", |sw, sh, s_src, s_mid, s_out| {
                EXPONENTIAL_GAUSSIAN_FIT
                    .iter()
                    .enumerate()
                    .map(|(k, &(amp, ratio))| {
                        let s = reduced_sigma((ratio * 22.67) as f32, tail_scale);
                        build_ref_blur(&backend.device, &backend, sw, sh, s_src, s_mid, s_out, [s; 3], [amp as f32; 3], k > 0, "dr_t")
                    })
                    .collect()
            });

            let mut enc = backend.device.create_command_encoder(&Default::default());
            full_size.encode(&mut enc);
            for b in &full_tail { b.encode(&mut enc); }
            red_size.encode(&mut enc);
            red_tail.encode(&mut enc);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let f_vec = read_buf(&backend, &out_full, floats);
            let r_vec = read_buf(&backend, &out_red, floats);
            let (max_err, rmse) = diff_stats(&f_vec, &r_vec);
            eprintln!("dir diffusion w={w_tail:.2} tail_scale={tail_scale}: max_err={max_err:.6} rmse={rmse:.6}");
            assert!(max_err < 2e-3, "dir w={w_tail} max_err={max_err}");
            assert!(rmse < 1e-3, "dir w={w_tail} rmse={rmse}");
        }
    }

    #[test]
    fn dir_state_end_to_end_preserves_flat_field_negative_and_positive() {
        let Some(backend) = gpu_backend() else { return };
        let (w, h) = (64u32, 64u32);
        let floats = (w * h * 3) as usize;
        let curve_x = [0.0f64, 1.0, 2.0, 3.0];
        let curve_y = [[0.0; 3], [1.0; 3], [2.0; 3], [3.0; 3]];
        let receiver = crate::LangmuirGpuParams { k: [0.5; 3], x_ref: [2.0; 3], saturating: [true; 3] };

        for is_positive in [false, true] {
            let density = vec![0.8f32; floats];
            let log_raw = vec![1.2f32; floats];
            let buf_a = make_rw_buf(&backend, "ds_a", &density);
            let buf_b = make_rw_buf(&backend, "ds_b", &log_raw);
            let scratch = [zero_rw_buf(&backend, "ds_s0", floats), zero_rw_buf(&backend, "ds_s1", floats)];
            let dp = crate::DirCouplersGpuParams {
                couplers_matrix_scaled: [[0.4, -0.1, 0.0], [-0.1, 0.4, -0.1], [0.0, -0.1, 0.4]],
                diffusion_size_px: 2.27,
                diffusion_tail_px: 22.67, // triggers reduced tail at 64×64 (scale=8)
                diffusion_tail_weight: 0.03,
                is_positive,
                density_max: [2.0; 3],
                donor: None,
                receiver: if is_positive { Some(receiver.clone()) } else { None },
                log_exposure: &curve_x,
                density_curves_0: &curve_y,
            };
            let state = build_dir_state(&backend.device, &dp, w, h, &buf_a, &buf_b, &scratch, &backend);
            let mut enc = backend.device.create_command_encoder(&Default::default());
            state.encode_passes(&mut enc, w * h);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let out_a = read_buf(&backend, &buf_a, floats);
            // Flat field should stay spatially constant and finite (DC preserved across downsample+upsample).
            let c0 = [out_a[0], out_a[1], out_a[2]];
            assert!(c0.iter().all(|v| v.is_finite()), "pos={is_positive} non-finite {c0:?}");
            for p in out_a.chunks_exact(3) {
                for c in 0..3 {
                    assert!((p[c] - c0[c]).abs() < 1e-5, "pos={is_positive} flat drift {} vs {}", p[c], c0[c]);
                }
            }
        }
    }

    #[test]
    #[ignore = "12 MP GPU timing benchmark; run with --ignored --nocapture"]
    fn bench_halation_and_dir_12mp() {
        let Some(backend) = gpu_backend() else { return };
        let (w, h) = (4080u32, 3056u32);
        let floats = (w * h * 3) as usize;
        let bytes = (floats * 4) as u64;
        let usage =
            wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        let make = |lbl: &str| {
            backend.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(lbl),
                size: bytes,
                usage,
                mapped_at_creation: false,
            })
        };
        let buf_a = make("b_a");
        let buf_b = make("b_b");
        let scratch = [make("b_s0"), make("b_s1")];
        let mut rng = 0x12345678u32;
        let mut init = Vec::with_capacity(floats);
        for _ in 0..floats {
            rng = rng.wrapping_mul(1664525).wrapping_add(1013904223);
            init.push((rng >> 8) as f32 / (1u32 << 24) as f32);
        }
        backend.queue.write_buffer(&buf_a, 0, bytemuck::cast_slice(&init));
        backend.queue.write_buffer(&buf_b, 0, bytemuck::cast_slice(&init));

        let hp = HalationGpuParams {
            scatter_amount: 0.25,
            scatter_core_px: [0.25, 0.23, 0.18],
            scatter_tail_px: [1.054, 1.099, 1.031],
            scatter_tail_weight: [0.78, 0.65, 0.67],
            halation_amount: 0.35,
            halation_n_bounces: 3,
            halation_bounce_decay: 0.5,
            halation_first_sigma_px: [7.37, 7.37, 7.37],
            halation_a_tot: [0.35, 0.12, 0.0],
            halation_renormalize: true,
        };
        let curve_x = [0.0f64, 1.0, 2.0, 3.0];
        let curve_y = [[0.1; 3], [0.5; 3], [1.0; 3], [1.5; 3]];
        let dp = crate::DirCouplersGpuParams {
            couplers_matrix_scaled: [[1.0, -0.2, -0.1], [-0.2, 1.0, -0.2], [-0.1, -0.2, 1.0]],
            diffusion_size_px: 2.27,
            diffusion_tail_px: 22.67,
            diffusion_tail_weight: 0.03,
            is_positive: false,
            density_max: [2.0; 3],
            donor: None,
            receiver: None,
            log_exposure: &curve_x,
            density_curves_0: &curve_y,
        };

        // Warmup pipeline cache
        {
            let h_state = build_halation_state(&backend.device, &hp, w, h, &buf_a, &buf_b, &scratch, &backend);
            let d_state = build_dir_state(&backend.device, &dp, w, h, &buf_a, &buf_b, &scratch, &backend);
            let mut enc = backend.device.create_command_encoder(&Default::default());
            h_state.encode_passes(&mut enc, w * h);
            d_state.encode_passes(&mut enc, w * h);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            backend.release_transient();
        }

        for round in 0..3 {
            let t0 = web_time::Instant::now();
            let h_state = build_halation_state(&backend.device, &hp, w, h, &buf_a, &buf_b, &scratch, &backend);
            let mut enc = backend.device.create_command_encoder(&Default::default());
            h_state.encode_passes(&mut enc, w * h);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let t_hal = t0.elapsed().as_secs_f64() * 1e3;
            backend.release_transient();

            let t1 = web_time::Instant::now();
            let d_state = build_dir_state(&backend.device, &dp, w, h, &buf_a, &buf_b, &scratch, &backend);
            let mut enc = backend.device.create_command_encoder(&Default::default());
            d_state.encode_passes(&mut enc, w * h);
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let t_dir = t1.elapsed().as_secs_f64() * 1e3;
            backend.release_transient();
            eprintln!("12MP round {round}: halation={t_hal:.1} ms, dir_couplers={t_dir:.1} ms");
        }
    }

    #[test]
    #[ignore = "12 MP GPU spectral + grain sub-pass timing benchmark"]
    fn bench_spectral_and_grain_12mp() {
        let Some(backend) = gpu_backend() else { return };
        let (w, h) = (4080u32, 3056u32);
        let n_pixels = w * h;
        let floats = (n_pixels * 3) as usize;
        let bytes = (floats * 4) as u64;
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        let make = |lbl: &str| {
            backend.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(lbl),
                size: bytes,
                usage,
                mapped_at_creation: false,
            })
        };
        let buf_a = make("sg_a");
        let buf_b = make("sg_b");
        let s0 = make("sg_s0");
        let s1 = make("sg_s1");
        let init: Vec<f32> = (0..floats).map(|i| 0.2 + 0.6 * ((i * 7919) % 1000) as f32 / 1000.0).collect();
        backend.queue.write_buffer(&buf_a, 0, bytemuck::cast_slice(&init));

        // 1. Realistic 3-layer Portra 400 grain params
        let gp = crate::GrainGpuParams {
            interp_x: (0..256).map(|i| [-3.0 + 7.0 * i as f32 / 255.0; 3]).collect(),
            positive: false,
            interp_inv_dx: (0..256).map(|_| [255.0 / 7.0; 3]).collect(),
            curves_layers: (0..256 * 3).map(|i| [0.05 + 0.7 * ((i / 3) as f32 / 255.0); 3]).collect(),
            density_min_layers: vec![[0.01; 3]; 3],
            density_max_layers: vec![[0.85; 3], [0.80; 3], [0.75; 3]],
            n_particles_per_pixel: vec![
                [214.0, 191.0, 256.0],
                [619.0, 524.0, 731.0],
                [1007.0, 839.0, 1189.0],
            ],
            dye_cloud_sigma_px: vec![[0.107; 3], [0.067; 3], [0.053; 3]],
            grain_uniformity: [0.97; 3],
            density_min: [0.03; 3],
            micro_structure: None,
            blur_px: 0.89,
            mult_usm: Some([0.7, 1.5]),
            mult_usm_sums_override: None,
            base_seed: 42,
            monochrome: false,
            amount: 1.0,
            luma_grain: 0.0,
            sparkle: 0.0,
            sparkle_lam: 0.01,
            clump: None,
        };

        // 2. Spectral setup matching 81 wavelengths (61 active after 20 NaNs)
        let n_wl = 81usize;
        let cd: Vec<[f64; 3]> = (0..n_wl)
            .map(|i| {
                [
                    0.1 + 1.2 * (((i * 3) % 19) as f64 / 19.0),
                    0.1 + 1.2 * (((i * 3 + 1) % 19) as f64 / 19.0),
                    0.1 + 1.2 * (((i * 3 + 2) % 19) as f64 / 19.0),
                ]
            })
            .collect();
        let bd_print: Vec<f64> = (0..n_wl).map(|i| if i < 20 { f64::NAN } else { 0.2 }).collect();
        let bd_scan: Vec<f64> = vec![0.15; n_wl];
        let illu: Vec<f64> = vec![100.0; n_wl];
        let sens: Vec<[f64; 3]> = (0..n_wl)
            .map(|i| {
                [
                    0.05 * (((i * 3) % 7) as f64 + 1.0),
                    0.05 * (((i * 3 + 1) % 7) as f64 + 1.0),
                    0.05 * (((i * 3 + 2) % 7) as f64 + 1.0),
                ]
            })
            .collect();
        let print_taps = build_spectral_taps(&cd, &bd_print, &illu, |wl| sens[wl], n_wl);
        let scan_taps = build_spectral_taps(&cd, &bd_scan, &illu, |_| [0.35; 3], n_wl);

        let pp_bytes = pack_print_params(w, h, 0.001, [0.0; 3], false, &print_taps);
        let pp_buf = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("pp"),
            contents: &pp_bytes,
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let light_buf = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("light"),
            contents: bytemuck::cast_slice(&[1.0f32]),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let storage_ro = wgpu::BufferBindingType::Storage { read_only: true };
        let storage_rw = wgpu::BufferBindingType::Storage { read_only: false };
        let uniform = wgpu::BufferBindingType::Uniform;
        let print_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/print_spectral.wgsl"),
            &[uniform, storage_ro, storage_rw, storage_ro],
        );
        let bg_print = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: None,
            layout: &print_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: pp_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: buf_a.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: buf_b.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: light_buf.as_entire_binding() },
            ],
        });

        let sp_bytes = pack_scan_params(
            w,
            h,
            100.0,
            [1.0, 0.0, 0.0, 0.0],
            [0.0, 1.0, 0.0, 0.0],
            [0.0, 0.0, 1.0, 0.0],
            [1.0, 0.0, 0.0, 1.0],
            &scan_taps,
        );
        let sp_buf = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("sp"),
            contents: &sp_bytes,
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let scan_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/scan_spectral.wgsl"),
            &[uniform, storage_ro, storage_rw],
        );
        let bg_scan = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: None,
            layout: &scan_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: sp_buf.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: buf_a.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: buf_b.as_entire_binding() },
            ],
        });

        let gs = build_grain_state(&backend.device, &gp, w, h, None, None, &buf_a, &buf_b, &s0, &s1, &backend);
        // Warmup
        {
            let mut enc = backend.device.create_command_encoder(&Default::default());
            gs.encode_passes(&mut enc);
            {
                let mut pass = enc.begin_compute_pass(&Default::default());
                pass.set_pipeline(&print_pipe.pipeline);
                pass.set_bind_group(0, &bg_print, &[]);
                dispatch_linear(&mut pass, n_pixels, print_pipe.workgroup_size);
            }
            {
                let mut pass = enc.begin_compute_pass(&Default::default());
                pass.set_pipeline(&scan_pipe.pipeline);
                pass.set_bind_group(0, &bg_scan, &[]);
                dispatch_linear(&mut pass, n_pixels, scan_pipe.workgroup_size);
            }
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
        }

        // Timed breakdown
        for round in 0..2 {
            // Restore buf_a so grain always sees clean densities
            backend.queue.write_buffer(&buf_a, 0, bytemuck::cast_slice(&init));
            backend.device.poll(wgpu::Maintain::Wait);
            let mut grain_total = 0.0;
            for (idx, p) in gs.passes.iter().enumerate() {
                let t = web_time::Instant::now();
                let mut enc = backend.device.create_command_encoder(&Default::default());
                let kind = match p {
                    GrainPass::Blur(b) => { b.encode(&mut enc); "blur" }
                    GrainPass::Linear(job, n) => {
                        let mut pass = enc.begin_compute_pass(&Default::default());
                        pass.set_pipeline(&job.pipeline.pipeline);
                        pass.set_bind_group(0, &job.bg, &[]);
                        dispatch_linear(&mut pass, *n, job.pipeline.workgroup_size);
                        "linear"
                    }
                    GrainPass::Blocks(job, n) => {
                        let mut pass = enc.begin_compute_pass(&Default::default());
                        pass.set_pipeline(&job.pipeline.pipeline);
                        pass.set_bind_group(0, &job.bg, &[]);
                        let (x, y) = linear_dispatch_grid(*n, 1);
                        pass.dispatch_workgroups(x, y, 1);
                        "blocks"
                    }
                };
                backend.queue.submit(Some(enc.finish()));
                backend.device.poll(wgpu::Maintain::Wait);
                let ms = t.elapsed().as_secs_f64() * 1e3;
                grain_total += ms;
                if round == 1 {
                    eprintln!("  grain pass[{idx:02}] ({kind:<6}): {ms:7.1} ms");
                }
            }
            let tp = web_time::Instant::now();
            let mut enc = backend.device.create_command_encoder(&Default::default());
            {
                let mut pass = enc.begin_compute_pass(&Default::default());
                pass.set_pipeline(&print_pipe.pipeline);
                pass.set_bind_group(0, &bg_print, &[]);
                dispatch_linear(&mut pass, n_pixels, print_pipe.workgroup_size);
            }
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let t_print = tp.elapsed().as_secs_f64() * 1e3;

            let ts = web_time::Instant::now();
            let mut enc = backend.device.create_command_encoder(&Default::default());
            {
                let mut pass = enc.begin_compute_pass(&Default::default());
                pass.set_pipeline(&scan_pipe.pipeline);
                pass.set_bind_group(0, &bg_scan, &[]);
                dispatch_linear(&mut pass, n_pixels, scan_pipe.workgroup_size);
            }
            backend.queue.submit(Some(enc.finish()));
            backend.device.poll(wgpu::Maintain::Wait);
            let t_scan = ts.elapsed().as_secs_f64() * 1e3;
            eprintln!("12MP round {round}: grain={grain_total:.1} ms (wg {}), print_spectral={t_print:.1} ms (wg {}), scan_spectral={t_scan:.1} ms (wg {})",
                backend.max_workgroup_size, print_pipe.workgroup_size, scan_pipe.workgroup_size);
        }
        backend.release_transient();
    }
}

#[cfg(all(test, feature = "wgpu-backend"))]
mod grain_tests {
    use super::*;
    use wgpu::util::DeviceExt;

    #[test]
    fn preferred_workgroup_size_tunes_mali_without_breaking_override_or_desktop() {
        let mk = |name: &str, vendor: u32| wgpu::AdapterInfo {
            name: name.to_string(),
            vendor,
            device: 0,
            device_type: wgpu::DeviceType::IntegratedGpu,
            driver: String::new(),
            driver_info: String::new(),
            backend: wgpu::Backend::Vulkan,
        };
        let mali_by_name = mk("Mali-G720-Immortalis MC12", 0);
        let mali_by_vendor = mk("ARM GPU", 0x13B5);
        let adreno = mk("Adreno (TM) 750", 0x5143);
        assert_eq!(preferred_max_workgroup_size(&mali_by_name, 1024, None), 128);
        assert_eq!(preferred_max_workgroup_size(&mali_by_vendor, 1024, None), 128);
        assert_eq!(preferred_max_workgroup_size(&mali_by_name, 64, None), 64);
        assert_eq!(preferred_max_workgroup_size(&mali_by_name, 1024, Some(256)), 256);
        assert_eq!(preferred_max_workgroup_size(&adreno, 1024, None), 1024);
    }

    #[test]
    fn image_pool_preserves_small_reuse_but_evicts_before_oversized_renders() {
        let pool = ImagePool::default();
        let set = |size, generation| ImageSet { size, generation, free: Vec::new(), used: Vec::new() };
        pool.0.lock().unwrap().extend([set((100, 100), 1), set((200, 200), 2)]);
        let small = pool.take((100, 100), 100 * 100 * 48);
        assert_eq!(small.size, (100, 100));
        assert_eq!(pool.0.lock().unwrap().len(), 1, "other small size remains reusable");
        let large = pool.take((4242, 2828), 4242 * 2828 * 48);
        assert_eq!(large.size, (4242, 2828));
        assert!(pool.0.lock().unwrap().is_empty(), "old sizes gone before large buffers allocate");
        pool.0.lock().unwrap().push(set((200, 200), 3));
        pool.clear();
        assert!(pool.0.lock().unwrap().is_empty(), "forget clears the pool too");
    }

    #[test]
    fn image_pool_keeps_partial_oversized_sets_within_budget() {
        let Some(backend) = WgpuBackend::new() else { return };
        let buffer = |label: &str, size| (label.to_owned(), backend.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some(label), size, usage: wgpu::BufferUsages::STORAGE, mapped_at_creation: false,
        }));
        let large = ImageSet { size: (4242, 2828), generation: 9, free: Vec::new(),
            used: ["img_a", "img_b", "effect_scratch_0", "effect_scratch_1"].map(|l| buffer(l, 144)).into() };
        let small = ImageSet { size: (100, 100), generation: 10, free: Vec::new(), used: vec![buffer("img_b", 64)] };
        let pool = ImagePool::default();
        pool.0.lock().unwrap().extend([large, small]);
        ImagePool::trim(&mut pool.0.lock().unwrap(), 512);
        assert_eq!(pool.0.lock().unwrap().iter().flat_map(|s| &s.used).map(|(_, b)| b.size()).sum::<u64>(), 496);
        assert!(pool.scan(9, (4242, 2828)).is_some(), "retained scan still supports Post");
        let next = pool.take((4242, 2828), MAX_POOLED_BYTES + 1);
        assert_eq!(next.free.len(), 3, "large render reuses its partial set");
        assert!(pool.0.lock().unwrap().is_empty(), "other size evicted before allocating");
    }

    #[test]
    fn linear_dispatch_grid_covers_every_thread_within_limits() {
        // Up to 150 MP, and the 3-values-per-pixel highlight-boost pass at
        // 100 MP. The overshoot is less than one row of workgroups.
        for wg in [1, GRAIN_WORKGROUP_SIZE, LINEAR_WORKGROUP_SIZE] {
            for n in [0, 1, 255, 256, 257, 24_337_152, 60_318_720, 67_107_840, 67_108_865, 100_663_296, 150_000_000, 301_989_888] {
                let (x, y) = linear_dispatch_grid(n, wg);
                assert!((1..=65535).contains(&x) && (1..=65535).contains(&y), "{n}/{wg}: {x} × {y}");
                let threads = x as u64 * y as u64 * wg as u64;
                assert!(threads >= n as u64, "{n}/{wg}: {x} × {y}");
                assert!(threads < n as u64 + x as u64 * wg as u64 + wg as u64, "{n}/{wg}: {x} × {y}");
            }
        }
    }

    /// The Metal threadgroup query must agree with what Apple GPUs are known
    /// to run: each single-entry compute shader's default size. (The earlier single-pass grain shader
    /// could not run 1024 threads, hence grain's default of 256; the
    /// per-sub-layer shader that replaced it can, and keeps 256.)
    #[cfg(target_os = "macos")]
    #[test]
    fn metal_threadgroup_limits_match_apple_gpus() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let Some(device) = metal_threadgroups::raw_device(&backend.device) else { return };
        if !metal_threadgroups::is_apple_gpu(&device) {
            eprintln!("not an Apple GPU; skipping");
            return;
        }
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../spektrafilm-shaders/wgsl");
        let mut paths: Vec<_> = std::fs::read_dir(dir).unwrap().map(|e| e.unwrap().path()).collect();
        paths.sort();
        for path in paths {
            let mut source = std::fs::read_to_string(&path).unwrap();
            let name = path.file_name().unwrap().to_string_lossy().into_owned();
            // Post is a shared fragment, not a standalone shader. Assemble
            // its callers exactly as the production display pipelines do.
            if name == "display_post.wgsl" {
                continue;
            }
            if matches!(name.as_str(), "display_rgba8.wgsl" | "display_present.wgsl") {
                source.push_str(include_str!("../../spektrafilm-shaders/wgsl/display_post.wgsl"));
            }
            // This query mirrors the single `main` compute pipeline helper.
            // Display shaders also contain render/multiple named entries,
            // which use their own pipeline layouts and are not this helper.
            let module = wgpu::naga::front::wgsl::parse_str(&source).unwrap();
            if !matches!(module.entry_points.as_slice(), [entry] if entry.stage == wgpu::naga::ShaderStage::Compute && entry.name == "main") {
                continue;
            }
            let entries = layout_from_wgsl(&source);
            let declared = declared_workgroup_size(&source);
            let limit = metal_threadgroups::max_threads(&device, &source, &entries, declared)
                .unwrap_or_else(|e| panic!("{name}: {e}"));
            let threads = declared.or_else(|| fixed_workgroup_threads(&source)).unwrap();
            eprintln!("{name:32} {threads:5} threads, pipeline limit {limit}");
            assert!(threads <= limit, "{name}: {threads} threads > limit {limit}");
        }
    }

    /// One bind group of buffers as the shader declares them.
    #[cfg(target_os = "macos")]
    fn layout_from_wgsl(source: &str) -> Vec<wgpu::BindGroupLayoutEntry> {
        use wgpu::naga;
        let module = naga::front::wgsl::parse_str(source).unwrap();
        let mut bindings: Vec<_> = module
            .global_variables
            .iter()
            .filter_map(|(_, var)| {
                let ty = match var.space {
                    naga::AddressSpace::Uniform => wgpu::BufferBindingType::Uniform,
                    naga::AddressSpace::Storage { access } => wgpu::BufferBindingType::Storage {
                        read_only: !access.contains(naga::StorageAccess::STORE),
                    },
                    _ => return None,
                };
                Some((var.binding.as_ref()?.binding, ty))
            })
            .collect();
        bindings.sort_by_key(|&(binding, _)| binding);
        bindings
            .into_iter()
            .map(|(binding, ty)| wgpu::BindGroupLayoutEntry {
                binding,
                visibility: wgpu::ShaderStages::COMPUTE,
                ty: wgpu::BindingType::Buffer { ty, has_dynamic_offset: false, min_binding_size: None },
                count: None,
            })
            .collect()
    }

    /// The front pass agrees with the CPU at the spectral boundary: negative
    /// coordinates, x + y > 1, x > 1, no light and above-one values.
    #[test]
    fn front_pass_boundary_matches_cpu() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        use spektrafilm_math::precision::{from_f64, to_f64};
        // A smooth synthetic table, so the comparison tests the guard and not
        // the LUT's contents.
        let size = 33;
        let mut data = Vec::with_capacity(size * size * 3);
        for i in 0..size {
            for j in 0..size {
                let (u, v) = (i as f64 / 32.0, j as f64 / 32.0);
                data.extend([0.2 + 0.5 * u, 0.3 + 0.4 * v * u, 0.6 - 0.3 * v]);
            }
        }
        let lut = spektrafilm_math::spectral::TcLut { size, channels: 3, data };
        let pixels: [[f64; 3]; 9] = [
            [0.18, 0.18, 0.18],
            [4.0, 3.5, 2.0],
            [-0.2247, 1.0420, -0.0786],
            [1.0, -0.3, -0.4],
            [-0.05, -0.02, 0.9],
            [0.0, 0.0, 0.0],
            [-0.1, -0.1, -0.1],
            [0.9, 0.0, -0.5],
            [0.02, -0.01, 0.0],
        ];
        let image = ImageBuf::from_data(pixels.len() as u32, 1, pixels.iter().flatten().map(|&v| from_f64(v)).collect());
        let illuminant = spektrafilm_math::spectral::ILLUMINANT_D55.to_vec();
        for guard in [true, false] {
            let cpu = spektrafilm_math::spectral::hanatos2025_rgb_to_raw(&image, &lut, "sRGB", &illuminant, false, guard);
            let gpu = backend.hanatos2025_rgb_to_raw(&image, &lut, "sRGB", &illuminant, false, guard);
            for (i, (c, g)) in cpu.data.iter().zip(&gpu.data).enumerate() {
                let (c, g) = (to_f64(*c), to_f64(*g));
                assert!(g.is_finite(), "guard {guard}, pixel {}: {g}", i / 3);
                // f32 maths and the GPU's fused matrix against the CPU's f64.
                assert!((c - g).abs() <= 2e-4 * c.abs().max(1.0), "guard {guard}, pixel {}: cpu {c} gpu {g}", i / 3);
            }
        }
    }

    /// Render a cheap flat shader over a grid that is forced to wrap into y
    /// (as every pass does above 67 MP) and check each pixel is written
    /// exactly once: `dst += 1 · src` with src = 1 leaves 0 where a thread
    /// was missed and 2 where one ran twice.
    #[test]
    fn wrapped_linear_dispatch_writes_every_pixel_once() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let n_pixels = 10 * pipe.workgroup_size + 5; // 11 groups
        let (x, y) = linear_dispatch_grid_capped(n_pixels, pipe.workgroup_size, 4);
        assert_eq!((x, y), (4, 3), "test must exercise an overshooting 2D grid");
        let n_values = n_pixels as usize * 3;
        // One spare pixel past the end must stay untouched too.
        let ones = vec![1.0f32; n_values + 3];
        let src = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("wrap_src"),
            contents: bytemuck::cast_slice(&ones),
            usage: wgpu::BufferUsages::STORAGE,
        });
        let dst = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("wrap_dst"),
            contents: bytemuck::cast_slice(&vec![0.0f32; n_values + 3]),
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
        });
        let params: [u32; 4] = [n_pixels, 1.0f32.to_bits(), 0, 0];
        let params = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("wrap_params"),
            contents: bytemuck::cast_slice(&params),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("wrap_bg"),
            layout: &pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: src.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: dst.as_entire_binding() },
            ],
        });
        let out = run_and_read(&backend, &dst, (n_values + 3) * 4, |encoder| {
            let mut pass = encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(&pipe.pipeline);
            pass.set_bind_group(0, &bg, &[]);
            pass.dispatch_workgroups(x, y, 1);
        });
        let wrong: Vec<usize> = (0..n_values).filter(|&i| out[i] != 1.0).collect();
        assert!(wrong.is_empty(), "{} values not written exactly once, first at {:?}", wrong.len(), wrong.first());
        assert_eq!(&out[n_values..], &[0.0; 3], "wrote past n_pixels");
    }

    /// The highlight-boost max reduction over a wrapped grid of blocks (it
    /// wraps above 134 M values, i.e. 45 MP) must still find the maximum,
    /// wherever it sits.
    #[test]
    fn wrapped_max_reduce_finds_the_maximum() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let n_values: u32 = 2048 * 10 + 7; // 11 blocks
        let blocks = n_values.div_ceil(2048);
        let (x, y) = linear_dispatch_grid_capped(blocks, 1, 4);
        assert_eq!((x, y), (4, 3));
        let pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/max_reduce.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        for peak_at in [0, 2048 * 5 + 3, n_values - 1] {
            let data: Vec<f32> = (0..n_values).map(|i| if i == peak_at { 7.5 } else { (i % 97) as f32 * 0.01 }).collect();
            let input = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("reduce_in"),
                contents: bytemuck::cast_slice(&data),
                usage: wgpu::BufferUsages::STORAGE,
            });
            // One sentinel slot past the last block must survive.
            let output = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("reduce_out"),
                contents: bytemuck::cast_slice(&vec![-1.0f32; blocks as usize + 1]),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC,
            });
            let params: [u32; 8] = [n_values, 0, 0, 0, 0, 0, 0, 0];
            let params = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("reduce_params"),
                contents: bytemuck::cast_slice(&params),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("reduce_bg"),
                layout: &pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: params.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: input.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: output.as_entire_binding() },
                ],
            });
            let out = run_and_read(&backend, &output, (blocks as usize + 1) * 4, |encoder| {
                let mut pass = encoder.begin_compute_pass(&Default::default());
                pass.set_pipeline(&pipe.pipeline);
                pass.set_bind_group(0, &bg, &[]);
                pass.dispatch_workgroups(x, y, 1);
            });
            for b in 0..blocks as usize {
                let lo = b * 2048;
                let hi = (lo + 2048).min(n_values as usize);
                let expected = data[lo..hi].iter().cloned().fold(f32::MIN, f32::max);
                assert_eq!(out[b], expected, "block {b}, peak at {peak_at}");
            }
            assert_eq!(out[blocks as usize], -1.0, "wrote past the last block");
        }
    }

    /// The cascade multiplies back out to the direct form's polynomial for
    /// every σ the reference filters recursively.
    #[test]
    fn iir_cascade_factors_the_young_van_vliet_filter() {
        let mut sigma = 3.0f64;
        while sigma < 2000.0 {
            let (b1, b2, b3) = young_van_vliet_b(sigma);
            let k = IirCascade::young_van_vliet(sigma);
            // (z − p)(z² − c1·z − c2) = z³ − (p + c1)·z² + (p·c1 − c2)·z + p·c2
            assert!((k.p + k.c1 - b1).abs() < 1e-12, "σ {sigma}");
            assert!((-(k.p * k.c1 - k.c2) - b2).abs() < 1e-12, "σ {sigma}");
            assert!((-k.p * k.c2 - b3).abs() < 1e-12, "σ {sigma}");
            assert!((k.g1 * k.g2 - (1.0 - b1 - b2 - b3)).abs() < 1e-12, "σ {sigma}: gain");
            assert!(k.p > 0.0 && k.p < 1.0 && k.c2 < 0.0 && k.c2 > -1.0, "σ {sigma}: stable");
            sigma *= 1.07;
        }
    }

    /// `RefBlur` on the GPU against the CPU's recursion (`iir_filter_row`,
    /// rows then columns) run in f64, at a small, a medium and the largest
    /// σ the pipeline uses (the DIR tail on a 100 MP frame). Simulated in
    /// numpy, the f32 direct form drifted by up to 40% of the mean on image
    /// columns at σ = 190; the cascade measures about 1.5e-6 here.
    #[test]
    fn ref_blur_iir_matches_f64_recursion() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (2048usize, 700usize);
        let sigma = [3.0f32, 40.0, 190.0];
        // A smooth random walk plus edges, values 0.05..~2 like raw exposure.
        let mut state = 0x9e3779b97f4a7c15u64;
        let mut rnd = || {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            (state >> 11) as f64 / (1u64 << 53) as f64
        };
        let mut src = vec![0.0f64; w * h * 3];
        for c in 0..3 {
            for y in 0..h {
                let mut v = 0.5 + 0.3 * rnd();
                for x in 0..w {
                    v = (v + 0.02 * (rnd() - 0.5)).clamp(0.05, 1.5);
                    let edge = if (x / 300 + y / 200) % 2 == 0 { 0.4 } else { 0.0 };
                    src[(y * w + x) * 3 + c] = v + edge;
                }
            }
        }
        // f64 reference: direct form, exactly as iir_filter_row.
        let filter = |line: &mut Vec<f64>, b: (f64, f64, f64)| {
            let (b1, b2, b3) = b;
            let a = 1.0 - b1 - b2 - b3;
            let n = line.len();
            let (mut w1, mut w2, mut w3) = (line[0], line[0], line[0]);
            for j in 0..n {
                let v = a * line[j] + b1 * w1 + b2 * w2 + b3 * w3;
                line[j] = v;
                (w3, w2, w1) = (w2, w1, v);
            }
            let xn = line[n - 1];
            (w1, w2, w3) = (xn, xn, xn);
            for j in (0..n).rev() {
                let v = a * line[j] + b1 * w1 + b2 * w2 + b3 * w3;
                line[j] = v;
                (w3, w2, w1) = (w2, w1, v);
            }
        };
        let mut expected = src.clone();
        for c in 0..3 {
            let b = young_van_vliet_b(sigma[c] as f64);
            for y in 0..h {
                let mut line: Vec<f64> = (0..w).map(|x| expected[(y * w + x) * 3 + c]).collect();
                filter(&mut line, b);
                for x in 0..w {
                    expected[(y * w + x) * 3 + c] = line[x];
                }
            }
            for x in 0..w {
                let mut line: Vec<f64> = (0..h).map(|y| expected[(y * w + x) * 3 + c]).collect();
                filter(&mut line, b);
                for y in 0..h {
                    expected[(y * w + x) * 3 + c] = line[y];
                }
            }
        }
        let src_f32: Vec<f32> = src.iter().map(|&v| v as f32).collect();
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        let src_buf = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("iir_test_src"),
            contents: bytemuck::cast_slice(&src_f32),
            usage,
        });
        let mk = |label| {
            backend.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: (w * h * 3 * 4) as u64,
                usage,
                mapped_at_creation: false,
            })
        };
        let (mid, out) = (mk("iir_test_mid"), mk("iir_test_out"));
        let blur = build_ref_blur(&backend.device, &backend, w as u32, h as u32, &src_buf, &mid, &out, sigma, [1.0; 3], false, "iir_test");
        let got = run_and_read(&backend, &out, w * h * 3 * 4, |encoder| blur.encode(encoder));
        for c in 0..3 {
            let err = (0..w * h).map(|i| (got[i * 3 + c] as f64 - expected[i * 3 + c]).abs()).fold(0.0, f64::max);
            eprintln!("σ {}: max |GPU − f64| = {err:.2e}", sigma[c]);
            assert!(err < 2e-5, "σ {}: max error {err}", sigma[c]);
        }
    }

    /// In place (`out` = `src`) gives the same result as into a separate
    /// buffer, for FIR and IIR channels together, and inactive channels are
    /// left alone.
    #[test]
    fn ref_blur_in_place_and_channel_mask() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (300usize, 200usize);
        let data: Vec<f32> = (0..w * h * 3).map(|i| ((i * 7919) % 1000) as f32 / 1000.0).collect();
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        let mk = |label: &str, init: &[f32]| {
            backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor { label: Some(label), contents: bytemuck::cast_slice(init), usage })
        };
        let bytes = w * h * 3 * 4;
        let sigma = [1.3f32, 4.0, 0.7];
        let (src, mid, out) = (mk("src", &data), mk("mid", &data), mk("out", &data));
        let separate = build_ref_blur(&backend.device, &backend, w as u32, h as u32, &src, &mid, &out, sigma, [1.0; 3], false, "sep");
        let expected = run_and_read(&backend, &out, bytes, |e| separate.encode(e));
        let inplace_buf = mk("inplace", &data);
        let inplace = build_ref_blur(&backend.device, &backend, w as u32, h as u32, &inplace_buf, &mid, &inplace_buf, sigma, [1.0; 3], false, "inplace");
        let got = run_and_read(&backend, &inplace_buf, bytes, |e| inplace.encode(e));
        assert_eq!(got, expected);
        let masked_buf = mk("masked", &data);
        let masked = build_ref_blur_channels(&backend.device, &backend, w as u32, h as u32, &masked_buf, &mid, &masked_buf, sigma, [1.0; 3], false, [true, false, true], "masked");
        let got = run_and_read(&backend, &masked_buf, bytes, |e| masked.encode(e));
        for i in 0..w * h {
            assert_eq!(got[i * 3], expected[i * 3]);
            assert_eq!(got[i * 3 + 1], data[i * 3 + 1], "inactive channel changed");
            assert_eq!(got[i * 3 + 2], expected[i * 3 + 2]);
        }
    }

    /// `RefBlur` at the image borders against an f64 reference of the CPU
    /// blur: the FIR (σ < 3) reflected with the edge sample repeated (Python's
    /// `_reflect`), the IIR from the edge samples. Bright pixels sit on every
    /// edge and in the corners; the small fields are narrower than the FIR
    /// kernels, and 300 px spans two row segments of the row pass.
    #[test]
    fn ref_blur_borders_match_f64_reference() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        // Python `_reflect`, written out independently of `reflect_index`.
        let reflect = |i: isize, n: usize| -> usize {
            let n = n as isize;
            let mut i = i;
            while i < 0 || i >= n {
                i = if i < 0 { -i - 1 } else { 2 * n - 1 - i };
            }
            i as usize
        };
        let fir = |line: &mut Vec<f64>, s: f64| {
            let r = (3.0 * s + 0.5) as isize;
            let k: Vec<f64> = (-r..=r).map(|x| (-(x * x) as f64 / (2.0 * s * s)).exp()).collect();
            let sum: f64 = k.iter().sum();
            let src = line.clone();
            for (j, out) in line.iter_mut().enumerate() {
                *out = (-r..=r).map(|d| src[reflect(j as isize + d, src.len())] * k[(d + r) as usize]).sum::<f64>() / sum;
            }
        };
        let iir = |line: &mut Vec<f64>, s: f64| {
            let (b1, b2, b3) = young_van_vliet_b(s);
            let a = 1.0 - b1 - b2 - b3;
            let n = line.len();
            let (mut w1, mut w2, mut w3) = (line[0], line[0], line[0]);
            for j in 0..n {
                let v = a * line[j] + b1 * w1 + b2 * w2 + b3 * w3;
                line[j] = v;
                (w3, w2, w1) = (w2, w1, v);
            }
            let xn = line[n - 1];
            (w1, w2, w3) = (xn, xn, xn);
            for j in (0..n).rev() {
                let v = a * line[j] + b1 * w1 + b2 * w2 + b3 * w3;
                line[j] = v;
                (w3, w2, w1) = (w2, w1, v);
            }
        };
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        // FIR and IIR channels mixed in one blur, as halation and DIR do.
        let sigmas = [[0.75f32, 1.7, 2.99], [0.3, 2.5, 3.0], [4.5, 9.0, 1.0]];
        for (w, h) in [(300usize, 37usize), (23, 17), (5, 3), (1, 9), (9, 1)] {
            let mut src = vec![0.0f64; w * h * 3];
            for y in 0..h {
                for x in 0..w {
                    for c in 0..3 {
                        let v = 0.2 + 0.1 * (0.7 * x as f64 + 0.3 * y as f64 + c as f64).sin();
                        let edge = x == 0 || y == 0 || x == w - 1 || y == h - 1;
                        let corner = (x == 0 || x == w - 1) && (y == 0 || y == h - 1);
                        let bright = if corner { 6.0 } else if edge && (x + y) % 3 == 0 { 3.0 } else { 0.0 };
                        src[(y * w + x) * 3 + c] = v + bright;
                    }
                }
            }
            let src_f32: Vec<f32> = src.iter().map(|&v| v as f32).collect();
            let mk = |label: &str| {
                backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor { label: Some(label), contents: bytemuck::cast_slice(&src_f32), usage })
            };
            for sigma in sigmas {
                let mut expected = src.clone();
                for c in 0..3 {
                    let s = sigma[c] as f64;
                    let blur = |line: &mut Vec<f64>| if s < 3.0 { fir(line, s) } else { iir(line, s) };
                    for y in 0..h {
                        let mut line: Vec<f64> = (0..w).map(|x| expected[(y * w + x) * 3 + c]).collect();
                        blur(&mut line);
                        for x in 0..w {
                            expected[(y * w + x) * 3 + c] = line[x];
                        }
                    }
                    for x in 0..w {
                        let mut line: Vec<f64> = (0..h).map(|y| expected[(y * w + x) * 3 + c]).collect();
                        blur(&mut line);
                        for y in 0..h {
                            expected[(y * w + x) * 3 + c] = line[y];
                        }
                    }
                }
                let (src_buf, mid, out) = (mk("border_src"), mk("border_mid"), mk("border_out"));
                let blur = build_ref_blur(&backend.device, &backend, w as u32, h as u32, &src_buf, &mid, &out, sigma, [1.0; 3], false, "border_test");
                let got = run_and_read(&backend, &out, w * h * 3 * 4, |encoder| blur.encode(encoder));
                for c in 0..3 {
                    let err = (0..w * h).map(|i| (got[i * 3 + c] as f64 - expected[i * 3 + c]).abs()).fold(0.0, f64::max);
                    eprintln!("{w}×{h} σ {}: max |GPU − f64| = {err:.1e}", sigma[c]);
                    assert!(err < 5e-6, "{w}×{h} σ {}: max error {err}", sigma[c]);
                }
            }
        }
    }

    /// The clumps' blur matches the CPU's at every σ: below 3, at the widest
    /// single step, and where it takes several; in place and adding.
    #[test]
    fn exact_blur_matches_the_cpu() {
        use spektrafilm_math::precision::{from_f32, to_f32};
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        for (w, h) in [(300usize, 37usize), (131, 259), (5, 3)] {
            let src: Vec<f32> = (0..w * h * 3).map(|i| ((i as u64 * 7919) % 1000) as f32 / 1000.0 - 0.5).collect();
            let mk = || {
                backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor { label: None, contents: bytemuck::cast_slice(&src), usage })
            };
            for sigma in [1.78f32, 3.08, 13.8, 16.0, 40.0] {
                for accumulate in [false, true] {
                    let (buf, mid, other) = (mk(), mk(), mk());
                    let out = if accumulate { &other } else { &buf };
                    let blur = build_exact_blur(&backend.device, &backend, w as u32, h as u32, &buf, &mid, out, sigma, [0.5, 1.0, 2.0], accumulate, "exact_test");
                    let got = run_and_read(&backend, out, w * h * 3 * 4, |encoder| blur.encode(encoder));
                    for c in 0..3 {
                        let plane: Vec<_> = (0..w * h).map(|i| from_f32(src[i * 3 + c])).collect();
                        let blurred = spektrafilm_math::gaussian::gaussian_blur_channel_exact(&plane, w as u32, h as u32, sigma);
                        for i in 0..w * h {
                            let want = [0.5, 1.0, 2.0][c] * to_f32(blurred[i]) + if accumulate { src[i * 3 + c] } else { 0.0 };
                            let diff = (got[i * 3 + c] - want).abs();
                            assert!(diff < 2e-6, "{w}×{h} σ {sigma} accumulate {accumulate}: {diff}");
                        }
                    }
                }
            }
        }
    }

    /// Time of each blur pass at 24 MP with the default halation and DIR
    /// sizes; run with `cargo test --release -p spektrafilm-gpu
    /// bench_ref_blur_passes -- --ignored --nocapture`. Each pass is submitted
    /// ten times and waited for; the median of a few runs is printed. This is
    /// amortized wall time, and a pass repeated alone works on its own output
    /// rather than on what the passes before it would leave, so compare
    /// whole renders (`spektrafilm-native`) before trusting a gain.
    #[test]
    #[ignore]
    fn bench_ref_blur_passes() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (6048u32, 4024u32);
        let n = (w * h * 3) as usize;
        let data: Vec<f32> = (0..n).map(|i| ((i as u64 * 7919) % 1000) as f32 / 1000.0).collect();
        let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
        let mk = |label: &str| {
            backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor { label: Some(label), contents: bytemuck::cast_slice(&data), usage })
        };
        let (src, mid, out) = (mk("src"), mk("mid"), mk("out"));
        let time = |encode: &dyn Fn(&mut wgpu::CommandEncoder)| {
            let mut ms = Vec::new();
            for i in 0..7 {
                // Ten in one submission: waiting is only accurate to ~1.3 ms.
                let mut encoder = backend.device.create_command_encoder(&Default::default());
                for _ in 0..10 {
                    encode(&mut encoder);
                }
                let t = web_time::Instant::now();
                backend.queue.submit(Some(encoder.finish()));
                backend.device.poll(wgpu::Maintain::Wait);
                if i >= 2 {
                    ms.push(t.elapsed().as_secs_f64() * 1e2);
                }
            }
            ms.sort_by(f64::total_cmp);
            ms[ms.len() / 2]
        };
        // BLUR_BENCH_PASS=name:i runs only pass i of that blur, for about a
        // second (to sample GPU counters with Instruments).
        let only = std::env::var("BLUR_BENCH_PASS").ok();
        // The bandwidth floor: one read and one write of the image.
        const COPY: &str = "@group(0) @binding(0) var<storage, read> a: array<vec4<f32>>;
            @group(0) @binding(1) var<storage, read_write> b: array<vec4<f32>>;
            @compute @workgroup_size(256) fn main(@builtin(global_invocation_id) g: vec3<u32>, @builtin(num_workgroups) n: vec3<u32>) {
                let i = g.y * n.x * 256u + g.x;
                if i < arrayLength(&a) { b[i] = a[i]; }
            }";
        let copy = backend.cached_pipeline(COPY, &[wgpu::BufferBindingType::Storage { read_only: true }, wgpu::BufferBindingType::Storage { read_only: false }]);
        let copy_bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: None,
            layout: &copy.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: src.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: out.as_entire_binding() },
            ],
        });
        let ms = if only.is_some() { 0.0 } else { time(&|e| {
            let mut pass = e.begin_compute_pass(&Default::default());
            pass.set_pipeline(&copy.pipeline);
            pass.set_bind_group(0, &copy_bg, &[]);
            dispatch_linear(&mut pass, (n / 4) as u32, 256);
        }) };
        eprintln!("copy {:.0} MB: {ms:.1} ms", (n * 4) as f64 / 1e6);
        let configs: [(&str, [f32; 3], bool); 7] = [
            ("scatter core", [0.37, 0.34, 0.27], false),
            ("scatter tail 0", [0.84, 0.87, 0.82], false),
            ("scatter tail 1", [2.4, 2.5, 2.3], true),
            ("scatter tail 2", [4.3, 4.5, 4.2], true),
            ("bounce 0", [10.9; 3], false),
            ("bounce 2", [18.9; 3], true),
            ("dir tail 2", [93.0; 3], true),
        ];
        for (name, sigma, accumulate) in configs {
            let blur = build_ref_blur(&backend.device, &backend, w, h, &src, &mid, &out, sigma, [0.5; 3], accumulate, name);
            if let Some((only_name, i)) = only.as_deref().and_then(|o| o.split_once(':')) {
                if only_name != name {
                    continue;
                }
                let p = &blur.passes[i.parse::<usize>().unwrap()];
                for _ in 0..10 {
                    let mut e = backend.device.create_command_encoder(&Default::default());
                    for _ in 0..10 {
                        let mut pass = e.begin_compute_pass(&Default::default());
                        pass.set_pipeline(&p.pipeline.pipeline);
                        pass.set_bind_group(0, &p.bg, &[]);
                        pass.dispatch_workgroups(p.workgroups.0, p.workgroups.1, 1);
                    }
                    backend.queue.submit(Some(e.finish()));
                    backend.device.poll(wgpu::Maintain::Wait);
                }
                continue;
            }
            let total = time(&|e| blur.encode(e));
            let passes: Vec<String> = (0..blur.passes.len())
                .map(|i| {
                    let p = &blur.passes[i];
                    let ms = time(&|e| {
                        let mut pass = e.begin_compute_pass(&Default::default());
                        pass.set_pipeline(&p.pipeline.pipeline);
                        pass.set_bind_group(0, &p.bg, &[]);
                        pass.dispatch_workgroups(p.workgroups.0, p.workgroups.1, 1);
                    });
                    format!("{ms:.1}")
                })
                .collect();
            eprintln!("{name:<16} σ {:>5.2}: {total:6.1} ms, passes {} (wg {:?})", sigma[0], passes.join(" "), blur.passes.iter().map(|p| p.pipeline.workgroup_size).collect::<Vec<_>>());
        }
    }



    #[test]
    fn fft_sizes_are_smooth() {
        assert_eq!(fft_size(1), 1);
        assert_eq!(fft_size(7), 8);
        assert_eq!(fft_size(6624), 6750);
        for n in [97u32, 1000, 6061, 13540] {
            let m = fft_size(n);
            assert!(m >= n && fft_radices(m).iter().product::<u32>() == m);
        }
    }

    #[test]
    fn reduced_diffusion_preserves_component_mass_ratios() {
        let discrete_sum = |lambda: f64| {
            let r = (20.0 * lambda).ceil() as i32;
            let mut sum = 0.0;
            for y in -r..=r {
                for x in -r..=r {
                    sum += (-((x * x + y * y) as f64).sqrt() / lambda).exp();
                }
            }
            sum
        };
        for lambda in [0.2, 0.7, 3.0, 8.0, 16.0] {
            for k in [2.0, 3.0, 4.0] {
                let reduced = lambda / k;
                let corrected_mass = discrete_sum(reduced) * k * k
                    * exponential_sampling_moments(lambda).0 / exponential_sampling_moments(reduced).0;
                let exact_mass = discrete_sum(lambda);
                let error = (corrected_mass / exact_mass - 1.0).abs();
                assert!(error < 2e-7, "lambda {lambda}, k {k}: mass error {error}");
            }
        }
    }

    /// The GPU diffusion filter against the CPU's reflect-padded FFT
    /// convolution in f64 (`convolve2d_reflect`) and its mix, on odd sizes
    /// that need radix 2, 3, 4 and 5 stages, for each channel's own PSF.
    #[test]
    fn diffusion_fft_matches_cpu_reflect_convolution() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        for (w, h, r) in [(97usize, 61usize, 12usize), (230, 150, 70)] {
            let p_s = 0.37f32;
            let comps: [Vec<(f64, f64)>; 3] = std::array::from_fn(|c| {
                vec![(1.7, 0.05), (9.0 + c as f64, 0.002), (40.0, 0.0001 * (c + 1) as f64)]
            });
            let plan = crate::DiffusionGpuPlan {
                d: 1,
                small_w: w as u32,
                small_h: h as u32,
                p_s,
                sigmas: vec![],
                coeffs: vec![],
                psf: crate::DiffusionPsf { radius: r as u32, components: comps.clone() },
            };
            let data: Vec<f32> = (0..w * h * 3).map(|i| 0.05 + ((i * 7919 + i / 3 * 31) % 997) as f32 / 500.0).collect();
            let usage = wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST;
            let img = backend.device.create_buffer_init(&wgpu::util::BufferInitDescriptor { label: Some("img"), contents: bytemuck::cast_slice(&data), usage });
            let scratch = vec![backend.device.create_buffer(&wgpu::BufferDescriptor { label: Some("s"), size: (w * h * 12) as u64, usage, mapped_at_creation: false })];
            let mut grid = |label: &str, size| {
                backend.device.create_buffer(&wgpu::BufferDescriptor { label: Some(label), size, usage: wgpu::BufferUsages::STORAGE, mapped_at_creation: false })
            };
            let state = build_diffusion_state(&backend.device, &plan, w as u32, h as u32, &img, &scratch, &mut grid, &backend);
            let got = run_and_read(&backend, &img, w * h * 12, |e| state.encode_passes(e, &img));
            let k = 2 * r + 1;
            let mut worst = 0.0f64;
            for c in 0..3 {
                let mut psf: Vec<f64> = (0..k * k)
                    .map(|p| {
                        let (dx, dy) = ((p % k) as f64 - r as f64, (p / k) as f64 - r as f64);
                        let rr = (dx * dx + dy * dy).sqrt();
                        comps[c].iter().map(|&(l, a)| a * (-rr / l).exp()).sum::<f64>()
                    })
                    .collect();
                let sum: f64 = psf.iter().sum();
                psf.iter_mut().for_each(|v| *v /= sum);
                let chan: Vec<f64> = (0..w * h).map(|i| data[i * 3 + c] as f64).collect();
                let blurred = spektrafilm_math::fft_conv::convolve2d_reflect(&chan, h, w, &psf, k);
                for i in 0..w * h {
                    let expected = (1.0 - p_s as f64) * chan[i] + p_s as f64 * blurred[i];
                    worst = worst.max((got[i * 3 + c] as f64 - expected).abs());
                }
            }
            eprintln!("{w}x{h}, r {r}: max |GPU − f64| = {worst:.2e}");
            assert!(worst < 2e-6, "{w}x{h}: {worst}");
        }
    }

    /// A 100 MP frame needs 1.2 GB per 3-channel f32 image buffer, bound
    /// whole. Fails if the device can't bind that, rather than letting a
    /// large render fail later.
    #[test]
    fn device_can_bind_a_100_mp_image() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let limits = backend.device.limits();
        let bytes = 12_288u64 * 8_192 * 3 * 4;
        eprintln!(
            "max_buffer_size {} B, max_storage_buffer_binding_size {} B, 100 MP image {} B",
            limits.max_buffer_size, limits.max_storage_buffer_binding_size, bytes
        );
        if std::env::var_os("SPEKTRAFILM_ALLOW_CPU_GPU").is_some()
            && (limits.max_storage_buffer_binding_size as u64) < bytes
        {
            eprintln!("software Vulkan adapter caps storage bindings below 100 MP; skipping");
            return;
        }
        assert!(limits.max_buffer_size >= bytes);
        assert!(limits.max_storage_buffer_binding_size as u64 >= bytes);
    }

    pub(super) fn run_and_read(
        backend: &WgpuBackend,
        buf: &wgpu::Buffer,
        bytes: usize,
        encode: impl FnOnce(&mut wgpu::CommandEncoder),
    ) -> Vec<f32> {
        let readback = backend.device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("test_readback"),
            size: bytes as u64,
            usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let mut encoder = backend.device.create_command_encoder(&Default::default());
        encode(&mut encoder);
        encoder.copy_buffer_to_buffer(buf, 0, &readback, 0, bytes as u64);
        backend.queue.submit(Some(encoder.finish()));
        let slice = readback.slice(..);
        slice.map_async(wgpu::MapMode::Read, |r| r.unwrap());
        backend.device.poll(wgpu::Maintain::Wait);
        let out: Vec<f32> = bytemuck::cast_slice(&slice.get_mapped_range()).to_vec();
        out
    }

    /// Poisson(λ) thinned by Binomial(·, p) is Poisson(λp), so on a flat
    /// density the GPU grain has a known mean and variance. The three
    /// channels exercise every sampler branch: Poisson multiplication (λ < 10)
    /// and PTRS, binomial inversion, BTPE, and the p > 0.5 mirror. Catches
    /// samplers that are wrong or a dispatch the driver silently drops.
    #[test]
    fn grain_matches_poisson_binomial_moments() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (width, height) = (1024u32, 1024u32);
        let n = (width * height) as usize;
        let density = [0.3f32, 1.8, 1.0];
        let density_min = [0.03f32; 3];
        let density_max = [2.5f32 + 0.03; 3];
        let npp = [4.0f32, 40.0, 400.0];
        let uniformity = [0.97f32, 0.99, 0.97];
        // One sub-layer whose curve is the total, so it sees the density as is.
        let gp = crate::GrainGpuParams {
            interp_x: vec![[0.0; 3], [3.0; 3]],
            positive: false,
            interp_inv_dx: vec![[1.0 / 3.0; 3], [0.0; 3]],
            curves_layers: vec![[0.0; 3], [3.0; 3]],
            density_min_layers: vec![density_min],
            density_max_layers: vec![density_max],
            n_particles_per_pixel: vec![npp],
            dye_cloud_sigma_px: vec![[0.0; 3]],
            grain_uniformity: uniformity,
            density_min,
            micro_structure: None,
            blur_px: 0.0,
            mult_usm: None,
            mult_usm_sums_override: None,
            base_seed: 0,
            monochrome: false,
            amount: 1.0,
            luma_grain: 0.0,
            sparkle: 0.0,
            sparkle_lam: 0.1,
            clump: None,
        };
        let data: Vec<f32> = (0..n).flat_map(|_| density).collect();
        let out = backend.run_grain(&ImageBuf::from_data(width, height, f32_to_scalars(data)), &gp);
        let out: Vec<f32> = out.data.iter().map(|&v| v as f32).collect();

        for c in 0..3 {
            let d_in = (density[c] + density_min[c]) as f64;
            let dmax = density_max[c] as f64;
            let p = (d_in / dmax).clamp(1e-6, 1.0 - 1e-6);
            let sat = 1.0 - p * uniformity[c] as f64 * (1.0 - 1e-6);
            let lambda = npp[c] as f64 / sat;
            let od = dmax / npp[c] as f64;
            let expected_mean = lambda * p * od * sat - density_min[c] as f64;
            let expected_var = lambda * p * (od * sat).powi(2);
            let values: Vec<f64> = out.iter().skip(c).step_by(3).map(|&v| v as f64).collect();
            let mean = values.iter().sum::<f64>() / n as f64;
            let var = values.iter().map(|v| (v - mean).powi(2)).sum::<f64>() / (n - 1) as f64;
            let mean_tol = 5.0 * (expected_var / n as f64).sqrt() + 1e-5;
            assert!(
                (mean - expected_mean).abs() < mean_tol,
                "channel {c}: mean {mean} vs expected {expected_mean}"
            );
            assert!(
                (var / expected_var - 1.0).abs() < 0.02,
                "channel {c}: variance {var} vs expected {expected_var}"
            );
        }
    }

    #[test]
    fn spectral_print_and_scan_match_cpu() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (32u32, 24u32);
        let n = (w * h) as usize;
        let density_data: Vec<spektrafilm_math::precision::Scalar> = (0..n * 3)
            .map(|i| spektrafilm_math::precision::from_f64(0.05 + 2.4 * ((i * 37 % 251) as f64 / 250.0)))
            .collect();
        let img = ImageBuf::from_data(w, h, density_data);

        let n_wl = spektrafilm_math::spectral::N_WAVELENGTHS;
        let cd: Vec<[f64; 3]> = (0..n_wl)
            .map(|wl| {
                if wl < 10 || wl > 74 {
                    [f64::NAN, 0.2, 0.3]
                } else {
                    [
                        0.05 + 1.1 * ((-((wl as f64 - 20.0) / 14.0).powi(2))).exp(),
                        0.04 + 1.0 * ((-((wl as f64 - 38.0) / 14.0).powi(2))).exp(),
                        0.06 + 1.2 * ((-((wl as f64 - 56.0) / 14.0).powi(2))).exp(),
                    ]
                }
            })
            .collect();
        let bd: Vec<f64> = (0..n_wl)
            .map(|wl| if wl == 15 { f64::NAN } else { 0.1 + 0.01 * wl as f64 })
            .collect();
        let illu: Vec<f64> = (0..n_wl)
            .map(|wl| if wl == 25 { f64::NAN } else if wl == 26 { 0.0 } else { 80.0 + 0.5 * wl as f64 })
            .collect();
        let sens: Vec<[f64; 3]> = (0..n_wl)
            .map(|wl| [0.02 * (wl % 11) as f64, 0.03 * ((wl + 3) % 9) as f64, 0.025 * ((wl + 5) % 7) as f64])
            .collect();

        for bd_slice in [&bd[..], &[][..]] {
            let cpu_print = crate::cpu_backend::print_spectral_cpu(
                &img, &cd, bd_slice, &illu, &sens, 0.015, [0.004, 0.002, 0.006],
            );
            let gpu_print = backend.print_spectral(
                &img, &cd, bd_slice, &illu, &sens, 0.015, [0.004, 0.002, 0.006],
            );
            let max_print_err = cpu_print
                .data
                .iter()
                .zip(&gpu_print.data)
                .map(|(a, b)| (*a as f64 - *b as f64).abs())
                .fold(0.0, f64::max);
            eprintln!("print_spectral (bd len {}): max |gpu - cpu| = {max_print_err:.3e}", bd_slice.len());
            assert!(max_print_err < 1e-4, "print_spectral err {max_print_err}");

            let cat = [
                [1.02, -0.01, 0.005],
                [0.01, 0.99, -0.005],
                [-0.005, 0.01, 1.01],
            ];
            let xyz_to_rgb = [
                [3.2406, -1.5372, -0.4986],
                [-0.9689, 1.8758, 0.0415],
                [0.0557, -0.2040, 1.0570],
            ];
            let cpu_scan = crate::cpu_backend::scan_spectral_cpu(
                &img, &cd, bd_slice, &illu, 120.0, &cat, &xyz_to_rgb,
            );
            let gpu_scan = backend.scan_spectral(
                &img, &cd, bd_slice, &illu, 120.0, &cat, &xyz_to_rgb,
            );
            let max_scan_err = cpu_scan
                .data
                .iter()
                .zip(&gpu_scan.data)
                .map(|(a, b)| (*a as f64 - *b as f64).abs())
                .fold(0.0, f64::max);
            eprintln!("scan_spectral (bd len {}): max |gpu - cpu| = {max_scan_err:.3e}", bd_slice.len());
            assert!(max_scan_err < 1e-4, "scan_spectral err {max_scan_err}");
        }
    }

    #[test]
    fn grain_fused_multi_layer_matches_single_layers() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (width, height) = (64u32, 48u32);
        let n = (width * height) as usize;
        let data: Vec<f32> = (0..n * 3)
            .map(|i| 0.15 + 1.8 * ((i * 73 % 199) as f32 / 199.0))
            .collect();
        let img = ImageBuf::from_data(width, height, f32_to_scalars(data));

        let interp_x = vec![[0.0; 3], [1.0; 3], [3.0; 3]];
        let interp_inv_dx = vec![[1.0; 3], [0.5; 3], [0.0; 3]];
        let curves_layers = vec![
            [0.0; 3], [0.0; 3], [0.0; 3],
            [0.2, 0.3, 0.4], [0.3, 0.35, 0.25], [0.5, 0.35, 0.35],
            [0.8, 0.9, 1.0], [1.0, 1.1, 0.9], [1.2, 1.0, 1.1],
        ];
        let dmin_l = vec![[0.01; 3], [0.02; 3], [0.015; 3]];
        let dmax_l = vec![[0.95; 3], [1.15; 3], [1.25; 3]];
        let npp_l = vec![[40.0, 120.0, 250.0], [300.0, 180.0, 90.0], [500.0, 400.0, 350.0]];
        let total_dmin = [0.045; 3];

        // Sub-threshold dye-cloud sigmas (< 1/6 px) fuse just like sigma=0.
        let fused_gp = crate::GrainGpuParams {
            interp_x: interp_x.clone(),
            positive: false,
            interp_inv_dx: interp_inv_dx.clone(),
            curves_layers: curves_layers.clone(),
            density_min_layers: dmin_l.clone(),
            density_max_layers: dmax_l.clone(),
            n_particles_per_pixel: npp_l.clone(),
            dye_cloud_sigma_px: vec![[0.107; 3], [0.067; 3], [0.053; 3]],
            grain_uniformity: [0.97; 3],
            density_min: total_dmin,
            micro_structure: None,
            blur_px: 0.0,
            mult_usm: None,
            mult_usm_sums_override: None,
            base_seed: 7,
            monochrome: false,
            amount: 1.0,
            luma_grain: 0.0,
            sparkle: 0.0,
            sparkle_lam: 0.01,
            clump: None,
        };
        let fused = backend.run_grain(&img, &fused_gp);

        // Sum three single-layer dispatches whose base_seed reproduces layer_idx * 10 + 7.
        let mut sum = vec![0.0f64; n * 3];
        for l in 0..3 {
            let single_curves: Vec<[f32; 3]> = (0..3).map(|s| curves_layers[s * 3 + l]).collect();
            let single_gp = crate::GrainGpuParams {
                interp_x: interp_x.clone(),
                positive: false,
                interp_inv_dx: interp_inv_dx.clone(),
                curves_layers: single_curves,
                density_min_layers: vec![dmin_l[l]],
                density_max_layers: vec![dmax_l[l]],
                n_particles_per_pixel: vec![npp_l[l]],
                dye_cloud_sigma_px: vec![[0.0; 3]],
                grain_uniformity: [0.97; 3],
                density_min: [0.0; 3],
                micro_structure: None,
                blur_px: 0.0,
                mult_usm: None,
                mult_usm_sums_override: None,
                base_seed: 7 + (l as u32) * 10,
                monochrome: false,
                amount: 1.0,
                luma_grain: 0.0,
                sparkle: 0.0,
                sparkle_lam: 0.01,
                clump: None,
            };
            let single = backend.run_grain(&img, &single_gp);
            for i in 0..sum.len() {
                sum[i] += single.data[i] as f64;
            }
        }
        let max_err = fused
            .data
            .iter()
            .enumerate()
            .map(|(i, &v)| (v as f64 - (sum[i] - total_dmin[i % 3] as f64)).abs())
            .fold(0.0, f64::max);
        eprintln!("fused vs summed single layers max_err = {max_err:.3e}");
        assert!(max_err < 1e-5, "fused grain diverged from single layers: {max_err}");
    }
}

#[cfg(all(test, feature = "wgpu-backend"))]
mod film_cache_tests {
    use super::*;
    use spektrafilm_math::spectral::TcLut;

    fn leak<T>(v: T) -> &'static T {
        Box::leak(Box::new(v))
    }

    /// Every optional stage on, so each input has something to change.
    fn params() -> crate::FilmChainParams<'static> {
        let rows = |n: usize, x: f64| -> &'static [[f64; 3]] { leak(vec![[x, x + 0.1, x + 0.2]; n]).as_slice() };
        let values = |n: usize, x: f64| -> &'static [f64] { leak((0..n).map(|i| x + i as f64).collect::<Vec<_>>()).as_slice() };
        let langmuir = crate::LangmuirGpuParams { k: [1.0, 2.0, 3.0], x_ref: [0.5; 3], saturating: [true, true, false] };
        crate::FilmChainParams {
            image: leak(ImageBuf::new(4, 2)),
            input_matrix: None,
            image_key: None,
            film_cache: None,
            tile_origin: None,
            front: crate::FrontPass::Hanatos2025 {
                tc_lut: leak(TcLut { size: 2, channels: 3, data: vec![0.25; 12] }),
                rgb_to_adapted_xyz: [[1.0, 0.1, 0.2], [0.3, 1.0, 0.4], [0.5, 0.6, 1.0]],
                guard: false,
            },
            film_log_exposure: values(5, -2.0),
            film_density_curves_normalized: rows(5, 0.1),
            film_channel_density: rows(81, 0.3),
            film_base_density: values(81, 0.05),
            print_illuminant: values(81, 1.0),
            print_sensitivity: rows(81, 0.2),
            print_normalization_factor: 1.5,
            print_log_exposure: values(5, -1.0),
            print_density_curves: rows(5, 0.4),
            print_channel_density: rows(81, 0.6),
            print_base_density: values(81, 0.02),
            preflash: [0.0; 3],
            viewing_illuminant: values(81, 2.0),
            scan_normalization: 100.0,
            scan_xyz_to_rgb: leak([[3.2, -1.5, -0.5], [-1.0, 1.9, 0.0], [0.05, -0.2, 1.05]]),
            bw_xyz_remap: None,
            scan_film: false,
            lab_scan: None,
            halation: Some(crate::HalationGpuParams {
                scatter_amount: 1.0,
                scatter_core_px: [1.0, 1.1, 1.2],
                scatter_tail_px: [2.0, 2.1, 2.2],
                scatter_tail_weight: [0.7, 0.6, 0.6],
                halation_amount: 1.0,
                halation_a_tot: [0.03, 0.01, 0.0],
                halation_first_sigma_px: [10.0, 11.0, 12.0],
                halation_n_bounces: 3,
                halation_bounce_decay: 0.5,
                halation_renormalize: true,
            }),
            dir_couplers: Some(crate::DirCouplersGpuParams {
                couplers_matrix_scaled: [[0.3, 0.1, 0.0], [0.1, 0.3, 0.1], [0.0, 0.1, 0.3]],
                density_max: [2.0, 2.1, 2.2],
                is_positive: false,
                donor: Some(langmuir),
                receiver: None,
                diffusion_size_px: 5.0,
                diffusion_tail_px: 20.0,
                diffusion_tail_weight: 0.2,
                density_curves_0: rows(5, 0.15),
                log_exposure: values(5, -2.0),
            }),
            grain: Some(crate::GrainGpuParams {
                interp_x: vec![[0.0; 3], [1.0; 3]],
                positive: false,
                interp_inv_dx: vec![[1.0; 3], [0.0; 3]],
                curves_layers: vec![[0.5; 3]; 6],
                density_min_layers: vec![[0.0; 3]; 3],
                density_max_layers: vec![[1.0; 3]; 3],
                n_particles_per_pixel: vec![[100.0; 3]; 3],
                dye_cloud_sigma_px: vec![[0.5; 3]; 3],
                grain_uniformity: [0.98; 3],
                density_min: [0.03; 3],
                micro_structure: Some([0.1, 0.5]),
                blur_px: 0.6,
                mult_usm: None,
                mult_usm_sums_override: None,
                base_seed: 7,
                monochrome: false,
                amount: 1.0,
                luma_grain: 0.0,
                sparkle: 0.0,
                sparkle_lam: 0.1,
                clump: None,
            }),
            glare: Some(crate::GlareGpuParams { mu: -3.0, sigma: 0.5, blur_px: 0.5, base_seed: 42, rgb_offset: [0.01; 3] }),
            gamut: None,
            unsharp: Some(crate::UnsharpGpuParams { sigma_px: 0.7, amount: 0.7 }),
            chroma_denoise: None,
            camera_lens_blur_px: Some(1.5),
            scanner_lens_blur_px: None,
            highlight_boost: Some(crate::HighlightBoostGpuParams { boost_ev: 0.5, boost_range: 0.3, protect_ev: 1.0 }),
            diffusion: Some(crate::DiffusionGpuPlan {
                d: 2,
                small_w: 2,
                small_h: 1,
                p_s: 0.1,
                sigmas: vec![1.0, 2.0],
                coeffs: vec![[0.1; 3], [0.2; 3]],
                psf: crate::DiffusionPsf { radius: 4, components: [vec![(1.0, 0.5)], vec![(1.1, 0.5)], vec![(1.2, 0.5)]] },
            }),
            enlarger_diffusion: None,
            print_exposure_scale: 1.0,
            light_mask: None,
            output_cctf_encoding: true,
            output_encode_matrix: [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]],
        }
    }

    type Edit = fn(&mut crate::FilmChainParams<'static>);

    #[test]
    fn film_side_signature_changes_with_every_film_input_and_nothing_after() {
        let signature = |p: &crate::FilmChainParams<'_>| film_side_signature(p, b"frame 1", 0);
        let base = signature(&params());
        assert_eq!(base, signature(&params()), "the signature is deterministic");
        assert_ne!(base, film_side_signature(&params(), b"frame 2", 0), "the image's name");

        let film: &[(&str, Edit)] = &[
            ("image size", |p| p.image = leak(ImageBuf::new(2, 4))),
            ("tc LUT", |p| p.front = crate::FrontPass::Hanatos2025 {
                tc_lut: leak(TcLut { size: 2, channels: 3, data: vec![0.25000001; 12] }),
                rgb_to_adapted_xyz: [[1.0, 0.1, 0.2], [0.3, 1.0, 0.4], [0.5, 0.6, 1.0]],
                guard: false,
            }),
            ("exposure (front matrix)", |p| p.front = crate::FrontPass::Hanatos2025 {
                tc_lut: leak(TcLut { size: 2, channels: 3, data: vec![0.25; 12] }),
                rgb_to_adapted_xyz: [[1.0, 0.1, 0.2], [0.3, 1.0, 0.4], [0.5, 0.6, 1.0000001]],
                guard: false,
            }),
            ("spectral guard", |p| p.front = crate::FrontPass::Hanatos2025 {
                tc_lut: leak(TcLut { size: 2, channels: 3, data: vec![0.25; 12] }),
                rgb_to_adapted_xyz: [[1.0, 0.1, 0.2], [0.3, 1.0, 0.4], [0.5, 0.6, 1.0]],
                guard: true,
            }),
            ("film log exposure", |p| p.film_log_exposure = leak(vec![-2.0, -1.0, 0.0, 1.0, 2.5]).as_slice()),
            ("film curves", |p| p.film_density_curves_normalized = leak(vec![[0.1, 0.2, 0.3]; 6]).as_slice()),
            ("highlight boost off", |p| p.highlight_boost = None),
            ("highlight boost", |p| p.highlight_boost.as_mut().unwrap().protect_ev = 1.5),
            ("camera diffusion off", |p| p.diffusion = None),
            ("camera diffusion", |p| p.diffusion.as_mut().unwrap().psf.components[2][0].1 = 0.6),
            ("camera diffusion factor", |p| p.diffusion.as_mut().unwrap().d = 3),
            ("camera lens blur off", |p| p.camera_lens_blur_px = None),
            ("camera lens blur", |p| p.camera_lens_blur_px = Some(1.6)),
            ("halation off", |p| p.halation = None),
            ("scatter", |p| p.halation.as_mut().unwrap().scatter_amount = 0.9),
            ("scatter tail", |p| p.halation.as_mut().unwrap().scatter_tail_px[2] = 2.3),
            ("halation strength", |p| p.halation.as_mut().unwrap().halation_a_tot[0] = 0.04),
            ("halation sigma", |p| p.halation.as_mut().unwrap().halation_first_sigma_px[1] = 11.5),
            ("halation bounces", |p| p.halation.as_mut().unwrap().halation_n_bounces = 4),
            ("halation renormalize", |p| p.halation.as_mut().unwrap().halation_renormalize = false),
            ("DIR off", |p| p.dir_couplers = None),
            ("DIR matrix", |p| p.dir_couplers.as_mut().unwrap().couplers_matrix_scaled[1][0] = 0.2),
            ("DIR donor", |p| p.dir_couplers.as_mut().unwrap().donor = None),
            ("DIR receiver", |p| p.dir_couplers.as_mut().unwrap().receiver = Some(crate::LangmuirGpuParams { k: [1.0; 3], x_ref: [1.0; 3], saturating: [true; 3] })),
            ("DIR diffusion", |p| p.dir_couplers.as_mut().unwrap().diffusion_size_px = 6.0),
            ("DIR curves", |p| p.dir_couplers.as_mut().unwrap().density_curves_0 = leak(vec![[0.15, 0.25, 0.36]; 5]).as_slice()),
            ("grain off", |p| p.grain = None),
            ("grain seed", |p| p.grain.as_mut().unwrap().base_seed = 8),
            ("grain particles", |p| p.grain.as_mut().unwrap().n_particles_per_pixel[1][2] = 101.0),
            ("grain luma", |p| p.grain.as_mut().unwrap().luma_grain = 0.5),
            ("grain amount", |p| p.grain.as_mut().unwrap().amount = 0.7),
            ("grain sparkle", |p| p.grain.as_mut().unwrap().sparkle = 0.3),
            ("grain clump", |p| {
                p.grain.as_mut().unwrap().clump = Some(crate::GrainClumpGpuParams {
                    medium_sigma_px: 1.78,
                    coarse_step_sigma_px: 3.08,
                    weights: [[0.5, 1.0, 1.8]; 3],
                });
            }),
            ("grain blur", |p| p.grain.as_mut().unwrap().blur_px = 0.7),
            ("grain micro-structure", |p| p.grain.as_mut().unwrap().micro_structure = None),
            ("grain unsharp", |p| p.grain.as_mut().unwrap().mult_usm = Some([1.0, 0.2])),
            ("grain monochrome", |p| p.grain.as_mut().unwrap().monochrome = true),
            ("grain uniformity", |p| p.grain.as_mut().unwrap().grain_uniformity[0] = 0.97),
            ("grain layers", |p| p.grain.as_mut().unwrap().curves_layers.push([0.5; 3])),
        ];
        for (what, edit) in film {
            let mut p = params();
            edit(&mut p);
            assert_ne!(signature(&p), base, "{what} must change the film side's signature");
        }

        let after: &[(&str, Edit)] = &[
            ("upload key", |p| p.image_key = Some(3)),
            ("film spectral densities (print input)", |p| p.film_channel_density = leak(vec![[0.4; 3]; 81]).as_slice()),
            ("film base (print input)", |p| p.film_base_density = leak(vec![0.06; 81]).as_slice()),
            ("enlarger filters", |p| p.print_illuminant = leak(vec![1.5; 81]).as_slice()),
            ("paper", |p| p.print_sensitivity = leak(vec![[0.3; 3]; 81]).as_slice()),
            ("print exposure", |p| p.print_normalization_factor = 1.6),
            ("print exposure scale", |p| p.print_exposure_scale = 1.2),
            ("print curves", |p| p.print_density_curves = leak(vec![[0.5; 3]; 5]).as_slice()),
            ("paper densities", |p| p.print_channel_density = leak(vec![[0.7; 3]; 81]).as_slice()),
            ("preflash", |p| p.preflash = [0.01; 3]),
            ("viewing light", |p| p.viewing_illuminant = leak(vec![3.0; 81]).as_slice()),
            ("scan normalization", |p| p.scan_normalization = 101.0),
            ("output space", |p| p.scan_xyz_to_rgb = leak([[3.0, -1.5, -0.5], [-1.0, 1.9, 0.0], [0.05, -0.2, 1.05]])),
            ("B&W remap", |p| p.bw_xyz_remap = Some((1.1, 0.0))),
            ("scan the film", |p| p.scan_film = true),
            ("glare off", |p| p.glare = None),
            ("glare seed", |p| p.glare.as_mut().unwrap().base_seed = 43),
            ("unsharp", |p| p.unsharp = None),
            ("scanner lens blur", |p| p.scanner_lens_blur_px = Some(0.5)),
            ("enlarger diffusion", |p| p.enlarger_diffusion = p.diffusion.clone()),
            ("output encoding", |p| p.output_cctf_encoding = false),
            ("output matrix", |p| p.output_encode_matrix[0][0] = 1.00001),
            ("dodging and burning", |p| p.light_mask = Some(leak(vec![2.0; 16]).as_slice())),
        ];
        for (what, edit) in after {
            let mut p = params();
            edit(&mut p);
            assert_eq!(signature(&p), base, "{what} must not change the film side's signature");
        }

        // The diffusion grid budget matters only with camera diffusion on.
        assert_ne!(film_side_signature(&params(), b"frame 1", 1 << 20), base, "diffusion grid budget");
        let mut p = params();
        p.diffusion = None;
        assert_eq!(film_side_signature(&p, b"frame 1", 1 << 20), film_side_signature(&p, b"frame 1", 0));
    }
}

/// Silvr's speed-ups to the clip develop (2026-12-03): each must render the
/// bits upstream's code rendered.
#[cfg(all(test, feature = "wgpu-backend"))]
mod silvr_speed_tests {
    use super::*;

    /// The log exposure grid of every profile in `data/profiles`.
    fn profile_grids() -> Vec<(String, Vec<f64>)> {
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../data/profiles");
        let mut grids: Vec<(String, Vec<f64>)> = std::fs::read_dir(&dir)
            .unwrap()
            .map(|e| e.unwrap().path())
            .filter(|p| p.extension().is_some_and(|e| e == "json"))
            .map(|path| {
                let text = std::fs::read_to_string(&path).unwrap();
                let key = text.find("\"log_exposure\"").expect("a log_exposure grid");
                let open = key + text[key..].find('[').unwrap() + 1;
                let close = open + text[open..].find(']').unwrap();
                let grid = text[open..close].split(',').map(|v| v.trim().parse().unwrap()).collect();
                (path.file_name().unwrap().to_string_lossy().into_owned(), grid)
            })
            .collect();
        grids.sort_by(|a, b| a.0.cmp(&b.0));
        assert!(grids.len() >= 90, "{} profiles", grids.len());
        grids
    }

    /// `density_curve_interp.wgsl` on `values` (three a pixel) with lookup `mode`.
    fn density(backend: &WgpuBackend, values: &[f32], grid: &[f64], gamma_inv: [f32; 3], mode: u32) -> Vec<u32> {
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Params {
            width: u32,
            height: u32,
            k: u32,
            uniform_grid: u32,
            gamma_inv: [f32; 3],
            _pad: f32,
        }
        let n_pixels = (values.len() / 3) as u32;
        let params = Params { width: n_pixels, height: 1, k: grid.len() as u32, uniform_grid: mode, gamma_inv, _pad: 0.0 };
        let grid_f32: Vec<f32> = grid.iter().map(|&v| v as f32).collect();
        // A different density at every knot and channel, so any other knot shows.
        let curves: Vec<f32> =
            (0..grid.len()).flat_map(|i| (0..3).map(move |c| (i as f32 * 0.37 + c as f32).sin() * 2.0 + i as f32 * 0.01)).collect();
        let out = vec![0u8; values.len() * 4];
        backend
            .dispatch_compute(
                include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
                &[
                    GpuBuffer::uniform(bytemuck::bytes_of(&params)),
                    GpuBuffer::storage_ro(bytemuck::cast_slice(values)),
                    GpuBuffer::storage_ro(bytemuck::cast_slice(&grid_f32)),
                    GpuBuffer::storage_ro(bytemuck::cast_slice(&curves)),
                    GpuBuffer::storage_rw(&out),
                ],
                n_pixels,
                4,
            )
            .iter()
            .map(|v| v.to_bits())
            .collect()
    }

    /// Every knot as each channel's gamma places it on the GPU, the floats
    /// either side of it, midpoints, the ends and beyond, and a sweep.
    fn density_values(grid: &[f64], gamma_inv: [f32; 3]) -> Vec<f32> {
        let mut values = vec![f32::NEG_INFINITY, f32::INFINITY, 0.0, -0.0, f32::MAX, f32::MIN];
        for g in gamma_inv {
            for (i, &x) in grid.iter().enumerate() {
                let knot = x as f32 * g;
                values.extend([knot, knot.next_up(), knot.next_down()]);
                if let Some(&next) = grid.get(i + 1) {
                    values.push((x as f32 * g + next as f32 * g) * 0.5);
                }
            }
        }
        let (lo, hi) = (grid[0] as f32 - 0.5, grid[grid.len() - 1] as f32 + 0.5);
        let mut state = 0x2545_f491_u32;
        for _ in 0..30_000 {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            values.push(lo + (hi - lo) * (state as f32 / u32::MAX as f32));
        }
        // Each value in every channel.
        values.iter().flat_map(|&v| [v, v, v]).collect()
    }

    #[test]
    fn density_grid_mode_walks_only_where_the_bisect_agrees() {
        let even: Vec<f64> = (0..256).map(|i| -3.0 + i as f64 * 0.02745).collect();
        let uneven: Vec<f64> = even.iter().enumerate().map(|(i, x)| x + (i % 3) as f64 * 1e-6).collect();
        assert_eq!(density_grid_mode(&even, [1.0; 3]), 1, "evenly spaced");
        assert_eq!(density_grid_mode(&uneven, [1.0; 3]), 2, "nearly evenly spaced, rising");
        assert_eq!(density_grid_mode(&uneven, [1.0, 0.0, 1.0]), 0, "a zero gamma");
        assert_eq!(density_grid_mode(&uneven, [1.0, -1.0, 1.0]), 0, "a negative gamma");
        assert_eq!(density_grid_mode(&uneven, [1.0, f32::NAN, 1.0]), 0, "a NaN gamma");
        let mut falling = uneven.clone();
        falling.swap(10, 11);
        assert_eq!(density_grid_mode(&falling, [1.0; 3]), 0, "a grid that falls");
        let mut nan = uneven.clone();
        nan[20] = f64::NAN;
        assert_eq!(density_grid_mode(&nan, [1.0; 3]), 0, "a NaN knot");
        for (name, grid) in profile_grids() {
            assert_eq!(density_grid_mode(&grid, [1.0; 3]), 2, "{name}");
        }
    }

    #[test]
    fn density_walk_finds_the_bisects_knot_for_every_profile() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let mut uneven: Vec<f64> = (0..256).map(|i| -3.0 + i as f64 * 0.02745 + (i % 3) as f64 * 1e-6).collect();
        // A tie: equal knots, where the bisect takes the last.
        uneven[100] = uneven[99];
        let mut grids = profile_grids();
        grids.push(("ties".into(), uneven));
        for (name, grid) in grids {
            for gamma_inv in [[1.0; 3], [0.8, 1.0, 1.25]] {
                assert_eq!(density_grid_mode(&grid, gamma_inv), 2, "{name}");
                let values = density_values(&grid, gamma_inv);
                let walk = density(&backend, &values, &grid, gamma_inv, 2);
                let bisect = density(&backend, &values, &grid, gamma_inv, 0);
                for (i, (w, b)) in walk.iter().zip(&bisect).enumerate() {
                    assert_eq!(w, b, "{name}, gamma {gamma_inv:?}: value {} channel {}", values[i], i % 3);
                }
            }
        }
    }

    /// Row #6b: in-place `UnsharpState` (fusing `(1 + amount) * orig - amount * blur`
    /// into the vertical `RefBlur` pass) must match the separate blur +
    /// `unsharp_combine.wgsl` dispatch bit-for-bit for both FIR and IIR radii.
    #[test]
    fn unsharp_in_place_matches_separate_blur_and_combine_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (97u32, 61u32);
        let n = (w * h) as usize;
        let floats = n * 3;
        let bytes = (floats * 4) as usize;
        let mut input = Vec::with_capacity(floats);
        let mut s = 0x51a7_u32;
        for _ in 0..floats {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            input.push((s as f32 / u32::MAX as f32) * 1.4 - 0.1);
        }
        let mk_buf = |label: &str, data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(label),
                contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        let zeros = vec![0.0f32; floats];
        let combine_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/unsharp_combine.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct CombineP { n_pixels: u32, amount: f32, p0: u32, p1: u32 }

        for (sigma_px, amount) in [(0.7f32, 0.7f32), (1.8, 0.5), (4.0, 0.65)] {
            // Fused in-place UnsharpState on buf_b.
            let fused_a = mk_buf("usm_fused_a", &zeros);
            let fused_b = mk_buf("usm_fused_b", &input);
            let up = crate::UnsharpGpuParams { sigma_px, amount };
            let state = build_unsharp_state(&backend.device, &up, w, h, &fused_a, &fused_b, &backend);
            let fused = grain_tests::run_and_read(&backend, &fused_b, bytes, |enc| {
                state.encode_passes(enc);
            });

            // Reference: separate ref_blur + unsharp_combine.wgsl.
            let ref_a = mk_buf("usm_ref_a", &zeros);
            let ref_b = mk_buf("usm_ref_b", &input);
            let ref_blur_dst = mk_buf("usm_ref_blur", &zeros);
            let ref_out = mk_buf("usm_ref_out", &zeros);
            let blur = build_ref_blur(&backend.device, &backend, w, h, &ref_b, &ref_a, &ref_blur_dst, [sigma_px; 3], [1.0; 3], false, "usm_ref");
            let cp = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some("usm_ref_cp"),
                contents: bytemuck::bytes_of(&CombineP { n_pixels: n as u32, amount, p0: 0, p1: 0 }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("usm_ref_bg"),
                layout: &combine_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: cp.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: ref_b.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: ref_blur_dst.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: ref_out.as_entire_binding() },
                ],
            });
            let reference = grain_tests::run_and_read(&backend, &ref_out, bytes, |enc| {
                blur.encode(enc);
                let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("usm_ref_combine"), timestamp_writes: None });
                pass.set_pipeline(&combine_pipe.pipeline);
                pass.set_bind_group(0, &bg, &[]);
                dispatch_linear(&mut pass, n as u32, combine_pipe.workgroup_size);
            });
            for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "unsharp sigma={sigma_px} amount={amount} idx={i}: fused={a} ref={b}");
            }
        }
    }

    /// Row #4a: `RefBlurStoreMode::ClampZero` must match `Store` followed by
    /// `max(x, 0.0)` bit-for-bit across both FIR and IIR radii.
    #[test]
    fn ref_blur_clamp_zero_matches_separate_clamp_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (83u32, 53u32);
        let floats = (w * h * 3) as usize;
        let bytes = floats * 4;
        let mut input = Vec::with_capacity(floats);
        let mut s = 0x9e37_u32;
        for _ in 0..floats {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            input.push((s as f32 / u32::MAX as f32) * 2.0 - 1.0);
        }
        let mk_buf = |label: &str, data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(label),
                contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        let zeros = vec![0.0f32; floats];
        for sigma in [0.8f32, 3.5f32] {
            let src = mk_buf("cz_src", &input);
            let mid = mk_buf("cz_mid", &zeros);
            let out_fused = mk_buf("cz_out_fused", &zeros);
            let out_ref = mk_buf("cz_out_ref", &zeros);
            let blur_fused = build_ref_blur_mode(&backend.device, &backend, w, h, &src, &mid, &out_fused, [sigma; 3], [1.0; 3], RefBlurStoreMode::ClampZero, [true; 3], "cz_fused");
            let blur_ref = build_ref_blur(&backend.device, &backend, w, h, &src, &mid, &out_ref, [sigma; 3], [1.0; 3], false, "cz_ref");
            let fused = grain_tests::run_and_read(&backend, &out_fused, bytes, |enc| blur_fused.encode(enc));
            let reference = grain_tests::run_and_read(&backend, &out_ref, bytes, |enc| blur_ref.encode(enc));
            for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
                let expected = b.max(0.0);
                assert_eq!(a.to_bits(), expected.to_bits(), "clamp_zero sigma={sigma} idx={i}: fused={a} expected={expected}");
            }
        }
    }

    /// Rows #7a and #7b: halation with identity `scatter_core` skipped (via
    /// `core_from_result`), inactive bounce channels skipped, and renormalization
    /// folded into `add_scaled_per_channel` / `upsample_bilinear_add` must match
    /// the unfused sequence bit-for-bit.
    #[test]
    fn halation_fused_renorm_and_identity_core_skip_match_unfused_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (96u32, 64u32);
        let n = w * h;
        let floats = (n * 3) as usize;
        let bytes = floats * 4;
        let mut input = Vec::with_capacity(floats);
        let mut s = 0x1357_u32;
        for _ in 0..floats {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            input.push(s as f32 / u32::MAX as f32);
        }
        let mk_buf = |label: &str, data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(label),
                contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        let zeros = vec![0.0f32; floats];
        // Poison scratch buffers with NaNs so any accidental read of an inactive
        // channel or skipped scatter_core buffer would immediately fail.
        let nans = vec![f32::NAN; floats];
        let hp = crate::HalationGpuParams {
            scatter_core_px: [0.1, 0.1, 0.1], // < 1/6 px -> identity core!
            scatter_tail_px: [0.8, 0.8, 0.8], // all 3 exp components < 2.8 px -> full-res exact!
            scatter_tail_weight: [0.78, 0.65, 0.67],
            scatter_amount: 0.35,
            halation_first_sigma_px: [1.5, 1.5, 1.5], // full-res bounces (scale=1)
            halation_n_bounces: 2,
            halation_bounce_decay: 0.5,
            halation_a_tot: [0.05, 0.015, 0.0], // blue channel inactive
            halation_amount: 1.0,
            halation_renormalize: true,
        };

        // Fused HalationState (identity core skipped, blue bounce skipped, renorm fused).
        let a1 = mk_buf("hf_a", &zeros);
        let b1 = mk_buf("hf_b", &input);
        let s1 = [mk_buf("hf_s0", &nans), mk_buf("hf_s1", &nans)];
        let state = build_halation_state(&backend.device, &hp, w, h, &a1, &b1, &s1, &backend);
        let fused = grain_tests::run_and_read(&backend, &b1, bytes, |enc| {
            state.encode_passes(enc, n);
        });

        // Unfused reference (runs 1-tap scatter_core, all 3 bounce channels, separate add + renorm).
        let a2 = mk_buf("hr_a", &zeros);
        let b2 = mk_buf("hr_b", &input);
        let c2 = mk_buf("hr_c", &zeros);
        let d2 = mk_buf("hr_d", &zeros);
        let sc = build_ref_blur(&backend.device, &backend, w, h, &b2, &a2, &c2, hp.scatter_core_px, [1.0; 3], false, "hr_sc");
        let st = build_ref_exponential_blur(&backend.device, &backend, w, h, &b2, &a2, &d2, hp.scatter_tail_px, [1.0; 3], false, "hr_st");
        let sm_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/scatter_mix.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct MixP { n: u32, sa: f32, core_from_result: u32, p1: u32, tw: [f32; 4] }
        let sm_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("hr_sm_p"),
            contents: bytemuck::bytes_of(&MixP {
                n,
                sa: hp.scatter_amount,
                core_from_result: 0,
                p1: 0,
                tw: [hp.scatter_tail_weight[0], hp.scatter_tail_weight[1], hp.scatter_tail_weight[2], 0.0],
            }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let sm_bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("hr_sm_bg"),
            layout: &sm_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: sm_p.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: c2.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 2, resource: d2.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 3, resource: b2.as_entire_binding() },
            ],
        });
        let decay = [2.0 / 3.0, 1.0 / 3.0];
        let bounces: Vec<_> = decay
            .iter()
            .enumerate()
            .map(|(k, &wk)| {
                let sig = hp.halation_first_sigma_px.map(|s| (s * ((k as f64) + 1.0).sqrt()).max(1e-6) as f32);
                build_ref_blur(&backend.device, &backend, w, h, &b2, &a2, &d2, sig, [wk as f32; 3], k > 0, "hr_hb")
            })
            .collect();
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct AddP { n: u32, p0: u32, p1: u32, p2: u32, scale: [f32; 4], post_scale: [f32; 4] }
        let fa_job = make_linear_job(
            &backend.device,
            &backend,
            "hr_add",
            include_str!("../../spektrafilm-shaders/wgsl/add_scaled_per_channel.wgsl"),
            &AddP {
                n,
                p0: 0,
                p1: 0,
                p2: 0,
                scale: [hp.halation_a_tot[0], hp.halation_a_tot[1], hp.halation_a_tot[2], 0.0],
                post_scale: [1.0, 1.0, 1.0, 0.0],
            },
            &d2,
            &b2,
            n,
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct RnP { n: u32, p0: u32, p1: u32, p2: u32, inv: [f32; 4] }
        let rn_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/halation_renormalize.wgsl"),
            &[wgpu::BufferBindingType::Uniform, wgpu::BufferBindingType::Storage { read_only: false }],
        );
        let inv = [
            1.0 / (1.0 + hp.halation_a_tot[0]),
            1.0 / (1.0 + hp.halation_a_tot[1]),
            1.0 / (1.0 + hp.halation_a_tot[2]),
            0.0,
        ];
        let rn_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("hr_rn_p"),
            contents: bytemuck::bytes_of(&RnP { n, p0: 0, p1: 0, p2: 0, inv }),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let rn_bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("hr_rn_bg"),
            layout: &rn_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: rn_p.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: b2.as_entire_binding() },
            ],
        });
        let reference = grain_tests::run_and_read(&backend, &b2, bytes, |enc| {
            sc.encode(enc);
            for b in &st { b.encode(enc); }
            {
                let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("hr_sm"), timestamp_writes: None });
                p.set_pipeline(&sm_pipe.pipeline);
                p.set_bind_group(0, &sm_bg, &[]);
                dispatch_linear(&mut p, n, sm_pipe.workgroup_size);
            }
            for b in &bounces { b.encode(enc); }
            fa_job.encode(enc, "hr_add");
            {
                let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("hr_rn"), timestamp_writes: None });
                p.set_pipeline(&rn_pipe.pipeline);
                p.set_bind_group(0, &rn_bg, &[]);
                dispatch_linear(&mut p, n, rn_pipe.workgroup_size);
            }
        });
        for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
            assert_eq!(a.to_bits(), b.to_bits(), "halation full-res fused idx={i}: fused={a} ref={b}");
        }

        // Reduced-res bounce upsample with fused `post_scale` vs separate upsample + renorm.
        let ub1 = mk_buf("hru_b1", &input);
        let ub2 = mk_buf("hru_b2", &input);
        let active_ch = [true, true, false];
        let renorm = [inv[0], inv[1], inv[2]];
        let g_fused = build_reduced_blur_group_scaled(
            &backend.device, &backend, w, h, 2, &ub1, &ub1, hp.halation_a_tot, renorm, true, "hru_f",
            |sw, sh, ss, sm, so| vec![build_ref_blur_channels(&backend.device, &backend, sw, sh, ss, sm, so, [2.0; 3], [1.0; 3], false, active_ch, "hru_fb")],
        );
        let g_ref = build_reduced_blur_group(
            &backend.device, &backend, w, h, 2, &ub2, &ub2, hp.halation_a_tot, true, "hru_r",
            |sw, sh, ss, sm, so| vec![build_ref_blur_channels(&backend.device, &backend, sw, sh, ss, sm, so, [2.0; 3], [1.0; 3], false, active_ch, "hru_rb")],
        );
        let rn_bg2 = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("hru_rn_bg"),
            layout: &rn_pipe.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: rn_p.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: ub2.as_entire_binding() },
            ],
        });
        let red_fused = grain_tests::run_and_read(&backend, &ub1, bytes, |enc| g_fused.encode(enc));
        let red_ref = grain_tests::run_and_read(&backend, &ub2, bytes, |enc| {
            g_ref.encode(enc);
            let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: Some("hru_rn"), timestamp_writes: None });
            p.set_pipeline(&rn_pipe.pipeline);
            p.set_bind_group(0, &rn_bg2, &[]);
            dispatch_linear(&mut p, n, rn_pipe.workgroup_size);
        });
        for (i, (a, b)) in red_fused.iter().zip(&red_ref).enumerate() {
            assert_eq!(a.to_bits(), b.to_bits(), "halation reduced-res fused idx={i}: fused={a} ref={b}");
        }
    }

    /// Fused `film_log10_density.wgsl` (+ optional DIR matmul) and fused
    /// `dir_subtract_density.wgsl` must match the separate `log10_inplace` +
    /// `density_curve_interp` + `dir_matmul` + `add_scaled`/`dir_receiver_subtract`
    /// + `density_curve_interp` dispatches bit-for-bit across negative and
    /// positive Langmuir films.
    #[test]
    fn film_log10_density_and_dir_subtract_density_match_unfused_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (79u32, 53u32);
        let n = w * h;
        let floats = (n * 3) as usize;
        let bytes = floats * 4;
        let mut raw = Vec::with_capacity(floats);
        let mut s = 0x7a21_u32;
        for i in 0..floats {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            let u = s as f32 / u32::MAX as f32;
            // Include near-zero / negative raw values to cover the 1e-10 floor.
            raw.push(if i % 37 == 0 { -0.01 } else { 10f32.powf(-3.5 + 5.5 * u) });
        }
        let mk_buf = |label: &str, data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: Some(label),
                contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        let zeros = vec![0.0f32; floats];
        let grid: Vec<f64> = (0..128).map(|i| -3.0 + i as f64 * (6.0 / 127.0) + (i % 3) as f64 * 1e-6).collect();
        let curves_norm: Vec<[f64; 3]> = grid
            .iter()
            .enumerate()
            .map(|(i, &x)| [0.2 + 2.2 / (1.0 + (-1.2 * x).exp()), 0.15 + 2.1 / (1.0 + (-1.1 * (x - 0.1)).exp()), 0.1 + 2.0 / (1.0 + (-1.3 * (x + 0.1)).exp()) + (i % 2) as f64 * 1e-4])
            .collect();
        let curves_0: Vec<[f64; 3]> = curves_norm.iter().map(|r| [r[0] * 1.15, r[1] * 1.05, r[2] * 0.95]).collect();
        let log_exp_f32: Vec<f32> = grid.iter().map(|&v| v as f32).collect();
        let curves_norm_f32: Vec<f32> = curves_norm.iter().flatten().map(|&v| v as f32).collect();
        let curves_0_f32: Vec<f32> = curves_0.iter().flatten().map(|&v| v as f32).collect();
        let log_exp_buf = mk_buf("fld_lexp", &log_exp_f32);
        let curves_norm_buf = mk_buf("fld_cnorm", &curves_norm_f32);
        let curves_0_buf = mk_buf("fld_c0", &curves_0_f32);

        let log10_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/log10_inplace.wgsl"),
            &[wgpu::BufferBindingType::Uniform, wgpu::BufferBindingType::Storage { read_only: false }],
        );
        let dens_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/density_curve_interp.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let matmul_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/dir_matmul.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let add_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/add_scaled.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );
        let recv_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/dir_receiver_subtract.wgsl"),
            &[
                wgpu::BufferBindingType::Uniform,
                wgpu::BufferBindingType::Storage { read_only: true },
                wgpu::BufferBindingType::Storage { read_only: false },
            ],
        );

        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct Log10P { n: u32, pad: [u32; 7] }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct DensP { w: u32, h: u32, k: u32, mode: u32, g: [f32; 3], pad: f32 }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct MatmulP {
            n: u32, pos: u32, p0: u32, p1: u32,
            dmax: [f32; 4], m0: [f32; 4], m1: [f32; 4], m2: [f32; 4],
            donor: LangmuirUniform,
        }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct AddP { n: u32, scale: f32, clear: u32, pad: u32 }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct RecvP { n: u32, pad: [u32; 3], recv: LangmuirUniform }

        let dispatch_one = |enc: &mut wgpu::CommandEncoder, pipe: &CachedPipelineRef, bg: &wgpu::BindGroup| {
            let mut pass = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: None, timestamp_writes: None });
            pass.set_pipeline(&pipe.pipeline);
            pass.set_bind_group(0, bg, &[]);
            dispatch_linear(&mut pass, n, pipe.workgroup_size);
        };

        let log10_pb = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: None, contents: bytemuck::bytes_of(&Log10P { n, pad: [0; 7] }), usage: wgpu::BufferUsages::UNIFORM,
        });
        let dens_pb = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: None,
            contents: bytemuck::bytes_of(&DensP { w, h, k: grid.len() as u32, mode: density_grid_mode(&grid, [1.0; 3]), g: [1.0; 3], pad: 0.0 }),
            usage: wgpu::BufferUsages::UNIFORM,
        });

        // Case 1: no DIR couplers (`write_dir = 0`, `store_log_raw = 0`).
        {
            let fb = mk_buf("fld_nd_fb", &raw);
            let fa = mk_buf("fld_nd_fa", &zeros);
            let job = build_film_log10_density_job(&backend.device, w, h, &grid, &log_exp_buf, &curves_norm_buf, &fb, &fa, None, &backend);
            let fused = grain_tests::run_and_read(&backend, &fa, bytes, |enc| dispatch_one(enc, &job.pipeline, &job.bg));

            let rb = mk_buf("fld_nd_rb", &raw);
            let ra = mk_buf("fld_nd_ra", &zeros);
            let bg_l = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &log10_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: log10_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: rb.as_entire_binding() },
                ],
            });
            let bg_d = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &dens_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: dens_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: rb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: log_exp_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: curves_norm_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 4, resource: ra.as_entire_binding() },
                ],
            });
            let reference = grain_tests::run_and_read(&backend, &ra, bytes, |enc| {
                dispatch_one(enc, &log10_pipe, &bg_l);
                dispatch_one(enc, &dens_pipe, &bg_d);
            });
            for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "film_log10_density (no DIR) idx={i}: fused={a} ref={b}");
            }
        }

        // Case 2 & 3: DIR active (negative plain subtract AND positive donor+receiver Langmuir).
        let donor = crate::LangmuirGpuParams { k: [0.8, 1.2, 0.6], x_ref: [1.5, 1.4, 1.6], saturating: [true, false, true] };
        let receiver = crate::LangmuirGpuParams { k: [0.5, 0.7, 0.9], x_ref: [2.0, 1.8, 1.7], saturating: [true, true, false] };
        for (is_positive, use_langmuir) in [(false, false), (true, true)] {
            let dp = crate::DirCouplersGpuParams {
                couplers_matrix_scaled: [[0.35, -0.12, -0.04], [-0.1, 0.4, -0.08], [-0.05, -0.11, 0.38]],
                diffusion_size_px: 0.0, // undiffused isolates matmul + subtract + density_curve_0 exactly
                diffusion_tail_px: 0.0,
                diffusion_tail_weight: 0.0,
                is_positive,
                density_max: [2.4, 2.3, 2.2],
                donor: use_langmuir.then(|| donor.clone()),
                receiver: use_langmuir.then(|| receiver.clone()),
                log_exposure: &grid,
                density_curves_0: &curves_0,
            };
            // Fused chain: film_log10_density(write_dir=1) -> DirState(matmul_fused=true).
            let fa = mk_buf("fld_dir_fa", &zeros);
            let fb = mk_buf("fld_dir_fb", &raw);
            let fs = [mk_buf("fld_dir_fs0", &zeros), mk_buf("fld_dir_fs1", &zeros)];
            let job = build_film_log10_density_job(&backend.device, w, h, &grid, &log_exp_buf, &curves_norm_buf, &fb, &fs[0], Some(&dp), &backend);
            let dir = build_dir_state_fused(&backend.device, &dp, w, h, &fa, &fb, &fs, true, &backend);
            let fused = grain_tests::run_and_read(&backend, &fa, bytes, |enc| {
                dispatch_one(enc, &job.pipeline, &job.bg);
                dir.encode_passes(enc, n);
            });

            // Unfused reference: log10 -> density_norm -> dir_matmul -> subtract -> density_0.
            let ra = mk_buf("fld_dir_ra", &zeros);
            let rb = mk_buf("fld_dir_rb", &raw);
            let rs0 = mk_buf("fld_dir_rs0", &zeros);
            let bg_l = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &log10_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: log10_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: rb.as_entire_binding() },
                ],
            });
            let bg_dn = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &dens_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: dens_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: rb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: log_exp_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: curves_norm_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 4, resource: ra.as_entire_binding() },
                ],
            });
            let m = &dp.couplers_matrix_scaled;
            let mm_pb = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None,
                contents: bytemuck::bytes_of(&MatmulP {
                    n, pos: u32::from(dp.is_positive), p0: 0, p1: 0,
                    dmax: [dp.density_max[0], dp.density_max[1], dp.density_max[2], 0.0],
                    m0: [m[0][0], m[0][1], m[0][2], 0.0],
                    m1: [m[1][0], m[1][1], m[1][2], 0.0],
                    m2: [m[2][0], m[2][1], m[2][2], 0.0],
                    donor: LangmuirUniform::new(dp.donor.as_ref()),
                }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg_mm = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &matmul_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: mm_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: ra.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: rs0.as_entire_binding() },
                ],
            });
            let (sub_pipe, sub_pb) = if let Some(r) = dp.receiver.as_ref() {
                (
                    &recv_pipe,
                    backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                        label: None,
                        contents: bytemuck::bytes_of(&RecvP { n, pad: [0; 3], recv: LangmuirUniform::new(Some(r)) }),
                        usage: wgpu::BufferUsages::UNIFORM,
                    }),
                )
            } else {
                (
                    &add_pipe,
                    backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                        label: None,
                        contents: bytemuck::bytes_of(&AddP { n, scale: -1.0, clear: 0, pad: 0 }),
                        usage: wgpu::BufferUsages::UNIFORM,
                    }),
                )
            };
            let bg_sub = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &sub_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: sub_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: rs0.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: rb.as_entire_binding() },
                ],
            });
            let bg_d0 = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &dens_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: dens_pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: rb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: log_exp_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: curves_0_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 4, resource: ra.as_entire_binding() },
                ],
            });
            let reference = grain_tests::run_and_read(&backend, &ra, bytes, |enc| {
                dispatch_one(enc, &log10_pipe, &bg_l);
                dispatch_one(enc, &dens_pipe, &bg_dn);
                dispatch_one(enc, &matmul_pipe, &bg_mm);
                dispatch_one(enc, sub_pipe, &bg_sub);
                dispatch_one(enc, &dens_pipe, &bg_d0);
            });
            for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "dir fused pos={is_positive} idx={i}: fused={a} ref={b}");
            }
        }
    }

    /// Row #4b: fused `grain_usm_combine_reduce.wgsl` must produce the exact
    /// bit-for-bit `g` buffer and partial/final 64-bit fixed-point sums of
    /// separate `grain_usm.wgsl` (mode 1) + `grain_sum_reduce.wgsl` (mode 0),
    /// for both single-block (≤ 2048 px) and multi-block (> 2048 px) sizes.
    #[test]
    fn grain_usm_combine_reduce_matches_separate_combine_and_reduce_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let storage = |read_only| wgpu::BufferBindingType::Storage { read_only };
        let uniform = wgpu::BufferBindingType::Uniform;
        let fused_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain_usm_combine_reduce.wgsl"),
            &[uniform, storage(true), storage(false), storage(false)],
        );
        let usm_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain_usm.wgsl"),
            &[uniform, storage(false), storage(false)],
        );
        let red_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain_sum_reduce.wgsl"),
            &[uniform, storage(true), storage(true), storage(false)],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct CrP { n: u32, amount: f32, final_to_f32: u32, pad: u32 }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct UsmP { n: u32, mode: u32, amount: f32, pad: u32 }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct RedP { n: u32, mode: u32, tw: u32, cx: u32, cy: u32, cw: u32, final_to_f32: u32, pad: u32 }

        for &(n_pixels, amount) in &[(731u32, 0.85f32), (5123u32, 1.35f32)] {
            let floats = (n_pixels * 3) as usize;
            let bytes = floats * 4;
            let blocks = n_pixels.div_ceil(2048).max(1);
            let final_to_f32 = u32::from(blocks == 1);
            let out_floats = (blocks * 12) as usize;
            let out_bytes = out_floats * 4;
            let mut d_data = Vec::with_capacity(floats);
            let mut g_data = Vec::with_capacity(floats);
            let mut s = 0x314159u32 ^ n_pixels;
            for i in 0..floats {
                s ^= s << 13; s ^= s >> 17; s ^= s << 5;
                let u = s as f32 / u32::MAX as f32;
                d_data.push(if i % 19 == 0 { 0.0 } else { u * 3.0 });
                s ^= s << 13; s ^= s >> 17; s ^= s << 5;
                g_data.push((s as f32 / u32::MAX as f32) * 3.0);
            }
            let mk = |data: &[f32]| {
                backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                    label: None, contents: bytemuck::cast_slice(data),
                    usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
                })
            };
            let zeros = vec![0.0f32; out_floats];
            let d1 = mk(&d_data);
            let g1 = mk(&g_data);
            let o1 = mk(&zeros);
            let cr_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::bytes_of(&CrP { n: n_pixels, amount, final_to_f32, pad: 0 }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg1 = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &fused_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: cr_p.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: d1.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: g1.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: o1.as_entire_binding() },
                ],
            });
            let (gx, gy) = linear_dispatch_grid(blocks, 1);
            let fused_out = grain_tests::run_and_read(&backend, &o1, out_bytes, |enc| {
                let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: None, timestamp_writes: None });
                p.set_pipeline(&fused_pipe.pipeline);
                p.set_bind_group(0, &bg1, &[]);
                p.dispatch_workgroups(gx, gy, 1);
            });
            let fused_g = grain_tests::run_and_read(&backend, &g1, bytes, |_| {});

            let d2 = mk(&d_data);
            let g2 = mk(&g_data);
            let o2 = mk(&zeros);
            let usm_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::bytes_of(&UsmP { n: n_pixels, mode: 1, amount, pad: 0 }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let red_p = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::bytes_of(&RedP { n: n_pixels, mode: 0, tw: n_pixels, cx: 0, cy: 0, cw: 0, final_to_f32, pad: 0 }),
                usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg_u = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &usm_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: usm_p.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: d2.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: g2.as_entire_binding() },
                ],
            });
            let bg_r = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &red_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: red_p.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: d2.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: g2.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: o2.as_entire_binding() },
                ],
            });
            let ref_out = grain_tests::run_and_read(&backend, &o2, out_bytes, |enc| {
                {
                    let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: None, timestamp_writes: None });
                    p.set_pipeline(&usm_pipe.pipeline);
                    p.set_bind_group(0, &bg_u, &[]);
                    dispatch_linear(&mut p, n_pixels, usm_pipe.workgroup_size);
                }
                {
                    let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: None, timestamp_writes: None });
                    p.set_pipeline(&red_pipe.pipeline);
                    p.set_bind_group(0, &bg_r, &[]);
                    p.dispatch_workgroups(gx, gy, 1);
                }
            });
            let ref_g = grain_tests::run_and_read(&backend, &g2, bytes, |_| {});

            for (i, (a, b)) in fused_g.iter().zip(&ref_g).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "combine_reduce g n={n_pixels} idx={i}: fused={a} ref={b}");
            }
            for (i, (a, b)) in fused_out.iter().zip(&ref_out).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "combine_reduce sums n={n_pixels} idx={i}: fused={a:?} ref={b:?}");
            }
        }
    }

    /// Row #11b: `grain.wgsl` with the 256-bin monotonic curve bracket LUT must
    /// match the full `[0, n_samples - 1]` binary search bit-for-bit across
    /// non-uniform curves, ties, knots, neighbors, endpoints, and out-of-range
    /// inputs.
    #[test]
    fn grain_curve_lut_bracket_matches_full_bisect_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let k = 256usize;
        let mut interp_x = Vec::with_capacity(k);
        for i in 0..k {
            let t = i as f32 / (k - 1) as f32;
            // Strongly non-uniform monotonic curves with a flat tie at index 80..81.
            let x0 = 0.05 + 2.8 * t * t;
            let x1 = 0.02 + 2.5 * t.sqrt();
            let x2 = 0.1 + 3.0 * (0.3 * t + 0.7 * t * t * t);
            interp_x.push([x0, x1, x2]);
        }
        interp_x[81] = interp_x[80];
        let mut interp_inv_dx = vec![[0.0f32; 3]; k];
        for i in 0..k - 1 {
            for c in 0..3 {
                let dx = interp_x[i + 1][c] - interp_x[i][c];
                interp_inv_dx[i][c] = if dx > 0.0 { 1.0 / dx } else { 0.0 };
            }
        }
        let curves_layers: Vec<[f32; 3]> = (0..k)
            .map(|i| {
                let t = i as f32 / (k - 1) as f32;
                [t * 2.2, (t * t) * 2.0, t.sqrt() * 1.9]
            })
            .collect();

        // Build test pixel densities hitting every knot, next_up/down, midpoints, clamps, and random sweep.
        let mut vals = vec![-1.0f32, 0.0, 10.0, f32::NAN];
        for i in 0..k {
            for c in 0..3 {
                let x = interp_x[i][c];
                vals.extend([x, x.next_down(), x.next_up()]);
            }
        }
        let mut s = 0x55aa_1234u32;
        for _ in 0..4096 {
            s ^= s << 13; s ^= s >> 17; s ^= s << 5;
            vals.push(-0.1 + 3.4 * (s as f32 / u32::MAX as f32));
        }
        let n_pixels = vals.len() as u32;
        let den_data: Vec<f32> = vals.iter().flat_map(|&v| [v, v, v]).collect();
        let floats = den_data.len();
        let bytes = floats * 4;

        let (curve_inv_span, curve_lut) = build_grain_curve_lut(&interp_x);
        assert!(!curve_lut.is_empty());
        let mut curves: Vec<f32> = Vec::new();
        curves.extend(interp_x.iter().flatten());
        curves.extend(interp_inv_dx.iter().flatten());
        curves.extend(curves_layers.iter().flatten());
        let curve_lut_offset = curves.len() as u32;
        curves.extend(curve_lut);

        let storage = |read_only| wgpu::BufferBindingType::Storage { read_only };
        let draw_pipe = backend.cached_pipeline(
            include_str!("../../spektrafilm-shaders/wgsl/grain.wgsl"),
            &[wgpu::BufferBindingType::Uniform, storage(true), storage(true), storage(false)],
        );
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct LayerP { dmin: [f32; 4], dmax: [f32; 4], npart: [f32; 4], unif: [f32; 4] }
        #[repr(C)]
        #[derive(Copy, Clone, bytemuck::Pod, bytemuck::Zeroable)]
        struct DrawP {
            n_pixels: u32, n_samples: u32, n_layers: u32, layer_start: u32,
            layer_count: u32, base_seed: u32, monochrome: u32, accumulate: u32,
            positive: u32, tile_width: u32, tile_origin_x: u32, tile_origin_y: u32,
            full_width: u32, luma_grain: f32, curve_lut_offset: u32, pad1: u32,
            curve_inv_span: [f32; 4],
            layers: [LayerP; 16],
        }
        let mut layers: [LayerP; 16] = bytemuck::Zeroable::zeroed();
        layers[0] = LayerP {
            dmin: [0.05, 0.02, 0.1, 0.0],
            dmax: [2.2, 2.0, 1.9, 0.0],
            npart: [25.0, 30.0, 20.0, 0.0],
            unif: [0.85, 0.85, 0.85, 0.0],
        };
        let mk = |data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        let den_buf = mk(&den_data);
        let curves_buf = mk(&curves);
        let run_draw = |use_lut: bool| {
            let out_buf = mk(&vec![0.0f32; floats]);
            let params = DrawP {
                n_pixels, n_samples: k as u32, n_layers: 1, layer_start: 0,
                layer_count: 1, base_seed: 42, monochrome: 0, accumulate: 0,
                positive: 0, tile_width: n_pixels, tile_origin_x: 0, tile_origin_y: 0,
                full_width: n_pixels, luma_grain: 0.0,
                curve_lut_offset: if use_lut { curve_lut_offset } else { 0 },
                pad1: 0,
                curve_inv_span: if use_lut { curve_inv_span } else { [0.0; 4] },
                layers,
            };
            let pb = backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::bytes_of(&params), usage: wgpu::BufferUsages::UNIFORM,
            });
            let bg = backend.device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: None, layout: &draw_pipe.layout,
                entries: &[
                    wgpu::BindGroupEntry { binding: 0, resource: pb.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 1, resource: den_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 2, resource: curves_buf.as_entire_binding() },
                    wgpu::BindGroupEntry { binding: 3, resource: out_buf.as_entire_binding() },
                ],
            });
            grain_tests::run_and_read(&backend, &out_buf, bytes, |enc| {
                let mut p = enc.begin_compute_pass(&wgpu::ComputePassDescriptor { label: None, timestamp_writes: None });
                p.set_pipeline(&draw_pipe.pipeline);
                p.set_bind_group(0, &bg, &[]);
                dispatch_linear(&mut p, n_pixels, draw_pipe.workgroup_size);
            })
        };
        let with_lut = run_draw(true);
        let bisect = run_draw(false);
        for (i, (a, b)) in with_lut.iter().zip(&bisect).enumerate() {
            assert_eq!(a.to_bits(), b.to_bits(), "grain curve LUT idx={i} val={}: lut={a} bisect={b}", vals[i / 3]);
        }
    }

    /// Fusing `glare_apply` into `gamut_compress.wgsl` must match separate
    /// `glare_apply` + `gamut_compress` bit-for-bit for both kept (stride 1)
    /// and scratch (stride 3) fields.
    #[test]
    fn glare_fused_into_gamut_matches_separate_glare_and_gamut_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let (w, h) = (64u32, 48u32);
        let n = w * h;
        let floats = (n * 3) as usize;
        let bytes = floats * 4;
        let mut rgb = Vec::with_capacity(floats);
        let mut s = 0xdead_beefu32;
        for _ in 0..floats {
            s ^= s << 13; s ^= s >> 17; s ^= s << 5;
            rgb.push((s as f32 / u32::MAX as f32) * 1.6 - 0.2);
        }
        let mk = |data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        let zeros = vec![0.0f32; floats];
        let glare_p = crate::GlareGpuParams {
            mu: -1.2,
            sigma: 0.35,
            blur_px: 1.5,
            base_seed: 99,
            rgb_offset: [0.012, 0.011, 0.010],
        };
        let gamut_p = crate::GamutGpuParams {
            mode: 0, // ACES RGC
            knee: [0.815, 0.803, 0.88],
            lightness: None,
            l_white: 1.0,
            l_min: 0.0,
            l_max: 1.0,
            rgb_to_xyz: [[0.4124, 0.3576, 0.1805], [0.2126, 0.7152, 0.0722], [0.0193, 0.1192, 0.9505]],
            xyz_to_rgb: [[3.2406, -1.5372, -0.4986], [-0.9689, 1.8758, 0.0415], [0.0557, -0.2040, 1.0570]],
            cam16_d_rgb: [1.0; 3],
            cam16_a_w: 1.0,
            n_l: 0,
            n_h: 0,
            cmax: &[],
        };

        // Test both untiled (kept stride=1) and tiled (unkept scratch stride=3).
        for tile_origin in [None, Some((0u32, 0u32, w))] {
            let a1 = mk(&zeros);
            let b1 = mk(&rgb);
            let s1 = [mk(&zeros), mk(&zeros)];
            let gl1 = build_glare_state_fused(&backend.device, &glare_p, w, h, tile_origin, &a1, &b1, &s1, true, &backend);
            let gm1 = build_gamut_state_fused(&backend.device, &gamut_p, &b1, n, gl1.fused_apply_source(), &backend);
            let fused = grain_tests::run_and_read(&backend, &b1, bytes, |enc| {
                gl1.encode_passes(enc, n);
                gm1.encode_passes(enc, n);
            });

            let a2 = mk(&zeros);
            let b2 = mk(&rgb);
            let s2 = [mk(&zeros), mk(&zeros)];
            let gl2 = build_glare_state_fused(&backend.device, &glare_p, w, h, tile_origin, &a2, &b2, &s2, false, &backend);
            let gm2 = build_gamut_state_fused(&backend.device, &gamut_p, &b2, n, None, &backend);
            let reference = grain_tests::run_and_read(&backend, &b2, bytes, |enc| {
                gl2.encode_passes(enc, n);
                gm2.encode_passes(enc, n);
            });
            for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "glare+gamut tile={tile_origin:?} idx={i}: fused={a} ref={b}");
            }
        }
    }

    /// Fusing `post_scan.wgsl` (`delta` + sRGB OETF) into `display_rgba8.wgsl`
    /// must match separate `post_scan` + `display_rgba8` bit-for-bit with and
    /// without a `DisplayPost` tone/saturation adjustment.
    #[test]
    fn post_scan_fused_into_display_rgba8_matches_separate_post_scan_bit_for_bit() {
        let Some(backend) = WgpuBackend::new() else {
            eprintln!("no GPU adapter; skipping");
            return;
        };
        let n = 2048u32;
        let floats = (n * 3) as usize;
        let out_bytes = (n * 4) as usize;
        let mut rgb = Vec::with_capacity(floats);
        let mut s = 0x1234_abcd_u32;
        for i in 0..floats {
            s ^= s << 13; s ^= s >> 17; s ^= s << 5;
            rgb.push(if i % 53 == 0 {
                -0.05
            } else if i % 71 == 0 {
                1.35
            } else {
                (s as f32 / u32::MAX as f32) * 1.1
            });
        }
        let delta = [
            [1e-4, -4e-5, 2e-5, 0.0],
            [-3e-5, 8e-5, -1e-5, 0.0],
            [2e-5, -2e-5, 6e-5, 0.0],
        ];
        let post_some = crate::DisplayPost {
            luma: [0.2126, 0.7152, 0.0722],
            saturation: 0.25,
            encoded: true,
            decode: (0..256).map(|i| (i as f32 / 255.0).powf(2.2)).collect(),
            encode: (0..256).map(|i| (i as f32 / 255.0).powf(2.0 / 2.2)).collect(),
            tone: (0..256).map(|i| { let y = (i as f32 / 255.0).powi(2); (y * 1.1).min(1.0) }).collect(),
        };
        let mk = |data: &[f32]| {
            backend.create_buffer_init(&wgpu::util::BufferInitDescriptor {
                label: None, contents: bytemuck::cast_slice(data),
                usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_SRC | wgpu::BufferUsages::COPY_DST,
            })
        };
        for post in [None, Some(&post_some)] {
            let b1 = mk(&rgb);
            let r1 = mk(&vec![0.0f32; n as usize]);
            let fused = grain_tests::run_and_read(&backend, &r1, out_bytes, |enc| {
                backend.encode_display_rgba8(enc, &b1, &r1, n, true, post, Some(delta));
            });

            let b2 = mk(&rgb);
            let r2 = mk(&vec![0.0f32; n as usize]);
            let ps = build_post_scan_state(&backend.device, n, true, delta, &b2, &backend);
            let reference = grain_tests::run_and_read(&backend, &r2, out_bytes, |enc| {
                ps.encode_passes(enc, n);
                backend.encode_display_rgba8(enc, &b2, &r2, n, true, post, None);
            });
            for (i, (a, b)) in fused.iter().zip(&reference).enumerate() {
                assert_eq!(a.to_bits(), b.to_bits(), "post_scan+display_rgba8 post={} idx={i}", post.is_some());
            }
        }
    }

    /// Multi-knot flat plateaus (start, mid-bin-boundary, end, and adjacent
    /// plateaus) must produce the exact same binary-search `lo` index as full
    /// `[0, k - 1]` bisect even when GPU FMA perturbs `(x - x0) * inv_span`
    /// by ±2 ULPs across a bin boundary.
    #[test]
    fn grain_curve_lut_handles_multi_knot_plateaus_under_fma_rounding() {
        let k = 256usize;
        let mut interp_x: Vec<[f32; 3]> = (0..k)
            .map(|i| {
                let t = i as f32 / (k - 1) as f32;
                [t, t, t]
            })
            .collect();
        // Ch 0: 10-knot plateau right on a 256-bin boundary (0.5 -> bin 128).
        for row in interp_x.iter_mut().take(138).skip(128) {
            row[0] = 0.5;
        }
        // Ch 1: start plateau (0..12) + end plateau (244..256).
        for row in interp_x.iter_mut().take(12) {
            row[1] = 0.0;
        }
        for row in interp_x.iter_mut().skip(244) {
            row[1] = 1.0;
        }
        // Ch 2: back-to-back multi-knot plateaus spanning multiple bins.
        for row in interp_x.iter_mut().take(68).skip(60) {
            row[2] = 0.25;
        }
        for row in interp_x.iter_mut().take(76).skip(68) {
            row[2] = 0.250001;
        }

        let (inv_span, lut) = build_grain_curve_lut(&interp_x);
        assert!(!lut.is_empty());

        let bisect = |ch: usize, x: f32, mut lo: usize, mut hi: usize| -> usize {
            while hi - lo > 1 {
                let mid = (lo + hi) / 2;
                if interp_x[mid][ch] <= x {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            lo
        };

        for ch in 0..3 {
            let x0 = interp_x[0][ch];
            let x_last = interp_x[k - 1][ch];
            let inv = inv_span[ch];
            assert!(inv > 0.0);
            let mut probes = Vec::new();
            for i in 0..k {
                let x = interp_x[i][ch];
                probes.extend([x, x.next_down(), x.next_up()]);
            }
            for b in 1..256 {
                let edge = x0 + (b as f32) / inv;
                probes.extend([edge, edge.next_down(), edge.next_up()]);
            }
            for x in probes {
                if x <= x0 || x >= x_last {
                    continue;
                }
                let expected = bisect(ch, x, 0, k - 1);
                let base_t = (x - x0) * inv;
                // Simulate ±2 ULP FMA perturbation on `t_bin`.
                let perturbed = [
                    base_t.next_down().next_down(),
                    base_t.next_down(),
                    base_t,
                    base_t.next_up(),
                    base_t.next_up().next_up(),
                ];
                for t in perturbed {
                    if t >= 0.0 {
                        let bin = (t as usize).min(255);
                        let packed = lut[bin * 3 + ch].to_bits();
                        let lo = (packed & 0xffff) as usize;
                        let hi = (packed >> 16) as usize;
                        let got = bisect(ch, x, lo, hi);
                        assert_eq!(
                            got, expected,
                            "ch={ch} x={x:?} bin={bin} bracket=[{lo},{hi}] got={got} expected={expected}"
                        );
                    }
                }
            }
        }
    }
}

#[cfg(all(test, feature = "wgpu-backend"))]
mod wgsl_validation_tests {
    /// Parses and validates every `.wgsl` shader in `spektrafilm-shaders/wgsl`
    /// with naga, verifies `WORKGROUP_SIZE` pipeline overrides at mobile caps
    /// (128 for Mali, 256 for Adreno/baseline), checks `var<workgroup>` shared
    /// memory stays within Vulkan's 16 KiB minimum, and verifies SPIR-V emission.
    #[test]
    fn all_wgsl_shaders_validate_with_mobile_overrides_and_limits() {
        use std::borrow::Cow;
        use wgpu::naga;

        const MOBILE_MAX_WORKGROUP_STORAGE_BYTES: u32 = 16_384;
        let dir = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../spektrafilm-shaders/wgsl");
        let mut paths: Vec<_> = std::fs::read_dir(&dir)
            .expect("read spektrafilm-shaders/wgsl")
            .map(|e| e.unwrap().path())
            .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("wgsl"))
            .collect();
        paths.sort();
        assert!(!paths.is_empty(), "no .wgsl shaders found in {}", dir.display());

        let mut validated = 0usize;
        for path in paths {
            let name = path.file_name().unwrap().to_string_lossy().into_owned();
            if name == "display_post.wgsl" {
                continue;
            }
            let mut source = std::fs::read_to_string(&path).unwrap();
            if matches!(name.as_str(), "display_rgba8.wgsl" | "display_present.wgsl") {
                source.push_str(include_str!("../../spektrafilm-shaders/wgsl/display_post.wgsl"));
            }

            let module = naga::front::wgsl::parse_str(&source)
                .unwrap_or_else(|e| panic!("{name}: WGSL parse failed:\n{}", e.emit_to_string(&source)));
            let info = naga::valid::Validator::new(
                naga::valid::ValidationFlags::all(),
                naga::valid::Capabilities::empty(),
            )
            .validate(&module)
            .unwrap_or_else(|e| panic!("{name}: naga validation failed:\n{}", e.emit_to_string(&source)));

            // Check var<workgroup> shared memory against Vulkan's 16 KiB floor.
            let mut layouter = naga::proc::Layouter::default();
            layouter.update(module.to_ctx()).unwrap_or_else(|e| panic!("{name}: layout failed: {e:?}"));
            let mut workgroup_bytes = 0u32;
            for (_, var) in module.global_variables.iter() {
                if var.space == naga::AddressSpace::WorkGroup {
                    let layout = layouter[var.ty];
                    let align = layout.alignment.round_up(workgroup_bytes);
                    workgroup_bytes = align.checked_add(layout.size).expect("workgroup size overflow");
                }
            }
            assert!(
                workgroup_bytes <= MOBILE_MAX_WORKGROUP_STORAGE_BYTES,
                "{name}: var<workgroup> uses {workgroup_bytes} B > mobile 16 KiB limit"
            );

            let has_wg_override = module
                .overrides
                .iter()
                .any(|(_, ov)| ov.name.as_deref() == Some("WORKGROUP_SIZE"));

            let override_sizes: &[Option<u32>] = if has_wg_override {
                &[None, Some(128), Some(256)]
            } else {
                &[None]
            };

            for &wg_override in override_sizes {
                let mut constants = naga::back::PipelineConstants::default();
                if let Some(sz) = wg_override {
                    constants.insert("WORKGROUP_SIZE".to_string(), f64::from(sz));
                }
                let (m, i) = if module.overrides.is_empty() {
                    (Cow::Borrowed(&module), Cow::Borrowed(&info))
                } else {
                    naga::back::pipeline_constants::process_overrides(&module, &info, &constants)
                        .unwrap_or_else(|e| panic!("{name} (WORKGROUP_SIZE={wg_override:?}): override failed: {e:?}"))
                };

                // Emit SPIR-V for every entry point (Vulkan / Android target).
                #[cfg(not(target_arch = "wasm32"))]
                {
                    let spv_opts = naga::back::spv::Options::default();
                    for ep in &m.entry_points {
                        let pipe_opts = naga::back::spv::PipelineOptions {
                            shader_stage: ep.stage,
                            entry_point: ep.name.clone(),
                        };
                        let words = naga::back::spv::write_vec(&m, &i, &spv_opts, Some(&pipe_opts))
                            .unwrap_or_else(|e| {
                                panic!("{name} (ep={}, wg={wg_override:?}): SPIR-V emit failed: {e:?}", ep.name)
                            });
                        assert!(!words.is_empty(), "{name}: empty SPIR-V output");
                    }
                }
                let _ = (&m, &i);
            }
            validated += 1;
        }
        assert!(validated >= 25, "expected at least 25 WGSL shaders, validated {validated}");
    }
}
