// Fused DIR coupler epilogue: subtract diffused inhibitor correction (plain or
// receiver Langmuir for positives) from `log_raw` and immediately interpolate
// `density_curves_0` into `output` (`buf_a`), skipping the dead write/read of
// corrected `log_raw` back to `buf_b`.
//
// Exact GPU equivalent of running:
//   1. `add_scaled.wgsl` (scale = -1.0) or `dir_receiver_subtract.wgsl` on `log_raw`
//   2. `density_curve_interp.wgsl` (log_raw -> density_cmy)

struct Params {
    width: u32,
    height: u32,
    k: u32,
    uniform_grid: u32,
    gamma_inv: vec3<f32>,
    has_receiver: u32,
    receiver_k: vec4<f32>,
    receiver_c_ref: vec4<f32>,
    receiver_saturating: vec4<u32>,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> log_raw: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read> correction: array<f32>;     // [H*W*3]
@group(0) @binding(3) var<storage, read> log_exposure: array<f32>;   // [K]
@group(0) @binding(4) var<storage, read> density_curves: array<f32>; // [K*3]
@group(0) @binding(5) var<storage, read_write> output: array<f32>;   // [H*W*3]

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
    let c = vec3<f32>(correction[base], correction[base + 1u], correction[base + 2u]);
    var lr0: f32;
    var lr1: f32;
    var lr2: f32;
    if params.has_receiver != 0u {
        let rk = params.receiver_k.xyz;
        let saturated = c * (rk + params.receiver_c_ref.xyz) / (rk + c);
        let arrived = select(c, saturated, params.receiver_saturating.xyz != vec3<u32>(0u));
        lr0 = log_raw[base] - arrived.x;
        lr1 = log_raw[base + 1u] - arrived.y;
        lr2 = log_raw[base + 2u] - arrived.z;
    } else {
        // Match `add_scaled.wgsl` with `scale = -1.0` exactly.
        lr0 = log_raw[base] + (-1.0) * c.x;
        lr1 = log_raw[base + 1u] + (-1.0) * c.y;
        lr2 = log_raw[base + 2u] + (-1.0) * c.z;
    }
    output[base] = interp_channel(lr0, params.gamma_inv.x, 0u);
    output[base + 1u] = interp_channel(lr1, params.gamma_inv.y, 1u);
    output[base + 2u] = interp_channel(lr2, params.gamma_inv.z, 2u);
}
