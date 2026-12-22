// Printing stage: film CMY density → print log-exposure via spectral path.
//
// Pre-folded on CPU per active wavelength:
//   tap.neg_cd_log2.xyz = -channel_density[wl] * log2(10)
//   tap.weight.xyz      = 10^(-base_density[wl]) * enlarger_illuminant[wl] * print_sensitivity[wl]
// For each pixel:
//   1. raw += exp2(dot(cmy, tap.neg_cd_log2.xyz)) * tap.weight.xyz
//   2. Normalize by midgray factor + preflash
//   3. log10(raw)

struct SpectralTap {
    neg_cd_log2: vec4<f32>,
    weight: vec4<f32>,
}

struct Params {
    width: u32,
    height: u32,
    n_wavelengths: u32,
    normalization_factor: f32,
    // Spatially-constant preflash exposure (per channel), added before log10.
    // Zero unless the enlarger preflash is active.
    preflash: vec4<f32>,
    taps: array<SpectralTap, 128>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> density_cmy: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read_write> output: array<f32>;       // [H*W*3]

// Threads per workgroup; the host may lower it to what the GPU's
// compiled pipeline supports (see `WgpuBackend::workgroup_size`).
override WORKGROUP_SIZE: u32 = 1024u;

const INV_LOG2_10: f32 = 0.3010299956639812;

@compute @workgroup_size(WORKGROUP_SIZE)
fn main(
    @builtin(global_invocation_id) gid: vec3<u32>,
    @builtin(num_workgroups) groups: vec3<u32>,
) {
    // 2D grid above 65535 workgroups (see `linear_dispatch_grid`).
    let pixel_idx = gid.y * groups.x * WORKGROUP_SIZE + gid.x;
    let total_pixels = params.width * params.height;
    if pixel_idx >= total_pixels {
        return;
    }

    let base = pixel_idx * 3u;
    let cmy = vec3<f32>(density_cmy[base], density_cmy[base + 1u], density_cmy[base + 2u]);

    var raw = vec3<f32>(0.0, 0.0, 0.0);
    let n = min(params.n_wavelengths, 128u);

    for (var wl = 0u; wl < n; wl++) {
        let tap = params.taps[wl];
        let light = exp2(dot(cmy, tap.neg_cd_log2.xyz));
        raw += light * tap.weight.xyz;
    }

    raw = raw * params.normalization_factor + params.preflash.xyz;

    // Python: log10(np.fmax(raw, 0.0) + 1e-10)
    let clamped = log2(max(raw, vec3<f32>(0.0)) + vec3<f32>(1e-10)) * INV_LOG2_10;
    output[base] = clamped.x;
    output[base + 1u] = clamped.y;
    output[base + 2u] = clamped.z;
}
