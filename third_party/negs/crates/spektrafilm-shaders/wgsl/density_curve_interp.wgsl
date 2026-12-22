// Density curve interpolation: log_raw → density_cmy per channel.
//
// Per pixel per channel:
//   t = (log_raw[c] * gamma_inv - log_exp[0]) / step    (uniform-grid lookup)
//   density[c] = lerp(curve[low][c], curve[low+1][c], frac)
//
// Falls back to bisect-style binary search if `uniform_grid == 0`,
// matching numpy `searchsorted(side='right') - 1` semantics. With
// `uniform_grid == 2` (Silvr) it finds that same knot by guessing from the
// mean step and walking to it (see `interp_channel`).

struct Params {
    width: u32,
    height: u32,
    k: u32,              // number of curve samples
    uniform_grid: u32,   // 1 if log_exposure is uniformly spaced (fast path), 2 guess and walk, 0 bisect
    gamma_inv: vec3<f32>,
    _pad: f32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> log_raw: array<f32>;        // [H*W*3]
@group(0) @binding(2) var<storage, read> log_exposure: array<f32>;   // [K]
@group(0) @binding(3) var<storage, read> density_curves: array<f32>; // [K*3]
@group(0) @binding(4) var<storage, read_write> output: array<f32>;   // [H*W*3]

fn interp_channel(xq: f32, gamma_inv_c: f32, channel: u32) -> f32 {
    let k = params.k;
    if k == 0u {
        return 0.0;
    }
    // First and last x-axis values for this channel.
    let xa0 = log_exposure[0] * gamma_inv_c;
    let xa_last = log_exposure[k - 1u] * gamma_inv_c;

    // Endpoint clamps — matches Python `fast_interp` behavior.
    if xq <= xa0 {
        return density_curves[0u * 3u + channel];
    }
    if xq >= xa_last {
        return density_curves[(k - 1u) * 3u + channel];
    }

    if params.uniform_grid == 1u {
        // Uniform grid fast path — direct index computation.
        let step = (xa_last - xa0) / f32(k - 1u);
        let t = (xq - xa0) / step;
        let i = u32(floor(t));
        let frac = t - f32(i);
        let y0 = density_curves[i * 3u + channel];
        let y1 = density_curves[(i + 1u) * 3u + channel];
        return y0 + frac * (y1 - y0);
    }

    // The last knot at or below xq: numpy searchsorted(side='right') - 1.
    var lo = 0u;
    if params.uniform_grid == 2u {
        // Silvr: guess from the mean step, then walk to that knot. negs'
        // profiles are evenly spaced to within 2e-5 of a step but fail
        // `is_uniform`'s 1e-9, so the guess is right or one off, where the
        // bisect cost 8 dependent reads a channel. The host picks this only
        // for a grid that never falls and a positive gamma: there the f32
        // knots never fall either, so the walk stops at the knot the bisect
        // finds, and the interpolation below is the same arithmetic.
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
        // Bisect.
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
    let total = params.width * params.height;
    if pixel_idx >= total {
        return;
    }
    let base = pixel_idx * 3u;
    output[base] = interp_channel(log_raw[base], params.gamma_inv.x, 0u);
    output[base + 1u] = interp_channel(log_raw[base + 1u], params.gamma_inv.y, 1u);
    output[base + 2u] = interp_channel(log_raw[base + 2u], params.gamma_inv.z, 2u);
}
