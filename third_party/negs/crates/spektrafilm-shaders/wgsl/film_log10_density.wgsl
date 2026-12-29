// Fused film front-end epilogue: log10 + normalized film density curve
// interpolation + optional DIR coupler matmul, in a single pass.
//
// Exact GPU equivalent of running:
//   1. `log10_inplace.wgsl` on `log_raw` (buf_b)
//   2. `density_curve_interp.wgsl` (log_raw -> density_cmy)
//   3. (when `write_dir != 0`) `dir_matmul.wgsl` (density_cmy -> correction)
//
// When `store_log_raw != 0` (DIR couplers active), the log10 exposure is
// written back to `log_raw` for DIR's later subtraction; otherwise `log_raw`
// is never read again and the write is skipped. When `write_dir != 0`,
// `output` receives the DIR `correction` buffer directly without touching
// `buf_a` (which DIR's diffusion blur immediately overwrites as scratch).

struct Params {
    width: u32,
    height: u32,
    k: u32,
    uniform_grid: u32,
    gamma_inv: vec3<f32>,
    store_log_raw: u32,
    write_dir: u32,
    positive: u32,
    _pad0: u32,
    _pad1: u32,
    density_max: vec4<f32>,
    m_row0: vec4<f32>,
    m_row1: vec4<f32>,
    m_row2: vec4<f32>,
    donor_k: vec4<f32>,
    donor_ref: vec4<f32>,
    donor_saturating: vec4<u32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read_write> log_raw: array<f32>;        // [H*W*3] raw in, optional log_raw out
@group(0) @binding(2) var<storage, read> log_exposure: array<f32>;         // [K]
@group(0) @binding(3) var<storage, read> density_curves: array<f32>;       // [K*3]
@group(0) @binding(4) var<storage, read_write> output: array<f32>;         // [H*W*3] density_cmy or dir_correction

fn interp_channel(xq: f32, gamma_inv_c: f32, channel: u32) -> f32 {
    let k = params.k;
    if k == 0u {
        return 0.0;
    }
    let xa0 = log_exposure[0] * gamma_inv_c;
    let xa_last = log_exposure[k - 1u] * gamma_inv_c;

    if xq <= xa0 {
        return density_curves[0u * 3u + channel];
    }
    if xq >= xa_last {
        return density_curves[(k - 1u) * 3u + channel];
    }

    if params.uniform_grid == 1u {
        let step = (xa_last - xa0) / f32(k - 1u);
        let t = (xq - xa0) / step;
        let i = u32(floor(t));
        let frac = t - f32(i);
        let y0 = density_curves[i * 3u + channel];
        let y1 = density_curves[(i + 1u) * 3u + channel];
        return y0 + frac * (y1 - y0);
    }

    var lo = 0u;
    if params.uniform_grid == 2u {
        let step = (xa_last - xa0) / f32(k - 1u);
        lo = min(u32((xq - xa0) / step), k - 2u);
        loop {
            if lo == 0u || !(log_exposure[lo] * gamma_inv_c > xq) { break; }
            lo -= 1u;
        }
        loop {
            if lo + 2u >= k || !(log_exposure[lo + 1u] * gamma_inv_c <= xq) { break; }
            lo += 1u;
        }
    } else {
        var hi = k;
        loop {
            if lo + 1u >= hi { break; }
            let mid = (lo + hi) / 2u;
            let xa_mid = log_exposure[mid] * gamma_inv_c;
            if xa_mid <= xq {
                lo = mid;
            } else {
                hi = mid;
            }
        }
    }
    let xa_lo = log_exposure[lo] * gamma_inv_c;
    let xa_hi = log_exposure[lo + 1u] * gamma_inv_c;
    let dx = xa_hi - xa_lo;
    let frac = select(0.0, (xq - xa_lo) / dx, dx != 0.0);
    let y0 = density_curves[lo * 3u + channel];
    let y1 = density_curves[(lo + 1u) * 3u + channel];
    return y0 + frac * (y1 - y0);
}

override WORKGROUP_SIZE: u32 = 1024u;

@compute @workgroup_size(WORKGROUP_SIZE)
fn main(
    @builtin(global_invocation_id) gid: vec3<u32>,
    @builtin(num_workgroups) groups: vec3<u32>,
) {
    let pixel_idx = gid.y * groups.x * WORKGROUP_SIZE + gid.x;
    let total = params.width * params.height;
    if pixel_idx >= total {
        return;
    }
    let base = pixel_idx * 3u;
    let log10_inv = 1.0 / log(10.0);
    let lr0 = log(max(log_raw[base], 1e-10)) * log10_inv;
    let lr1 = log(max(log_raw[base + 1u], 1e-10)) * log10_inv;
    let lr2 = log(max(log_raw[base + 2u], 1e-10)) * log10_inv;
    if params.store_log_raw != 0u {
        log_raw[base] = lr0;
        log_raw[base + 1u] = lr1;
        log_raw[base + 2u] = lr2;
    }

    let d0 = interp_channel(lr0, params.gamma_inv.x, 0u);
    let d1 = interp_channel(lr1, params.gamma_inv.y, 1u);
    let d2 = interp_channel(lr2, params.gamma_inv.z, 2u);

    if params.write_dir != 0u {
        var silver = vec3<f32>(d0, d1, d2);
        if params.positive != 0u {
            silver = params.density_max.xyz - silver;
        }
        let dk = params.donor_k.xyz;
        let saturated = silver * (dk + params.donor_ref.xyz) / (dk + silver);
        silver = select(silver, saturated, params.donor_saturating.xyz != vec3<u32>(0u));

        output[base] = silver.x * params.m_row0.x + silver.y * params.m_row1.x + silver.z * params.m_row2.x;
        output[base + 1u] = silver.x * params.m_row0.y + silver.y * params.m_row1.y + silver.z * params.m_row2.y;
        output[base + 2u] = silver.x * params.m_row0.z + silver.y * params.m_row1.z + silver.z * params.m_row2.z;
    } else {
        output[base] = d0;
        output[base + 1u] = d1;
        output[base + 2u] = d2;
    }
}
