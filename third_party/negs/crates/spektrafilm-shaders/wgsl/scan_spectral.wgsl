// Scanning stage: density CMY -> XYZ -> RGB via spectral path.
//
// Pre-folded on CPU per active wavelength:
//   tap.neg_cd_log2.xyz = -channel_density[wl] * log2(10)
//   tap.weight.xyz      = 10^(-base_density[wl]) * viewing_illuminant[wl] * cmf[wl]
// For each pixel:
//   1. XYZ += exp2(dot(cmy, tap.neg_cd_log2.xyz)) * tap.weight.xyz
//   2. XYZ /= normalization
//   3. RGB = xyz_to_rgb_matrix * XYZ

struct SpectralTap {
    neg_cd_log2: vec4<f32>,
    weight: vec4<f32>,
}

struct Params {
    width: u32,
    height: u32,
    n_wavelengths: u32,
    normalization: f32,
    xyz_to_rgb: mat3x3<f32>,
    // B&W/slide luminance remap: x=m, y=q, z=enable (0/1).
    // Mirrors ColorReference::xyz_scale - clip(m*Y+q, 0, 1)/(Y+1e-10) on the
    // pre-matrix scan XYZ. Identity (skipped) when z==0.
    // w=skip_clamp (0/1): when 1 the output is NOT clamped to [0,1] -
    // required when output gamut compression follows (it needs the
    // out-of-gamut values; the CPU scan path never clamps here either).
    bw: vec4<f32>,
    taps: array<SpectralTap, 128>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> density_cmy: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read_write> output_rgb: array<f32>;  // [H*W*3]

// Threads per workgroup; the host may lower it to what the GPU's
// compiled pipeline supports (see `WgpuBackend::workgroup_size`).
override WORKGROUP_SIZE: u32 = 1024u;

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

    var xyz = vec3<f32>(0.0, 0.0, 0.0);
    let n = min(params.n_wavelengths, 128u);

    for (var wl = 0u; wl < n; wl++) {
        let tap = params.taps[wl];
        let light = exp2(dot(cmy, tap.neg_cd_log2.xyz));
        xyz += light * tap.weight.xyz;
    }

    xyz /= params.normalization;

    // B&W/slide luminance remap on the pre-matrix XYZ (the combined
    // CAT * xyz_to_rgb matrix is linear, so scaling here == scaling the
    // pre-CAT XYZ as the CPU LUT path does).
    if params.bw.z != 0.0 {
        let y = xyz.y;
        let scale = clamp(params.bw.x * y + params.bw.y, 0.0, 1.0) / (y + 1e-10);
        xyz = xyz * scale;
    }

    // XYZ -> RGB via matrix multiply
    let rgb = params.xyz_to_rgb * xyz;

    if params.bw.w != 0.0 {
        output_rgb[base] = rgb.x;
        output_rgb[base + 1u] = rgb.y;
        output_rgb[base + 2u] = rgb.z;
    } else {
        output_rgb[base] = clamp(rgb.x, 0.0, 1.0);
        output_rgb[base + 1u] = clamp(rgb.y, 0.0, 1.0);
        output_rgb[base + 2u] = clamp(rgb.z, 0.0, 1.0);
    }
}
