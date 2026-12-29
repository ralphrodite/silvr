// Fused grain multiplicative unsharp-mask combine + level-0 mass sum reduction
// (Row #4b): computes `g[i] = d[i] <= 0 ? 0 : pow(max(d[i], eps), 1+amount) /
// pow(max(g[i], eps), amount)` in place on `g`, and reduces the exact 64-bit
// fixed-point per-channel `(Σbefore, Σafter)` block sums in the same pass.
//
// Exact bit-for-bit equivalent of running `grain_usm.wgsl` (mode 1) followed
// by `grain_sum_reduce.wgsl` (mode 0, untiled) — eliminating one full-frame
// read of both `d` and `g` (75.4 MB at 2048×1536).

struct Params {
    n_values: u32,
    amount: f32,
    final_to_f32: u32,
    _pad: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> d: array<f32>;
@group(0) @binding(2) var<storage, read_write> g: array<f32>;
@group(0) @binding(3) var<storage, read_write> output: array<f32>;

var<workgroup> pa_lo: array<vec3<u32>, 256>;
var<workgroup> pa_hi: array<vec3<u32>, 256>;
var<workgroup> pb_lo: array<vec3<u32>, 256>;
var<workgroup> pb_hi: array<vec3<u32>, 256>;

const FP_SCALE: f32 = 65536.0;
const FP_INV: f32 = 1.0 / 65536.0;

fn to_fixed(v: vec3<f32>) -> vec3<u32> {
    let c = clamp(v, vec3<f32>(0.0), vec3<f32>(65535.0));
    return vec3<u32>(round(c * FP_SCALE));
}

fn add64_u32(a_lo: vec3<u32>, a_hi: vec3<u32>, b_lo: vec3<u32>, b_hi: vec3<u32>) -> array<vec3<u32>, 2> {
    let lo = a_lo + b_lo;
    let carry = vec3<u32>(
        select(0u, 1u, lo.x < a_lo.x),
        select(0u, 1u, lo.y < a_lo.y),
        select(0u, 1u, lo.z < a_lo.z),
    );
    let hi = a_hi + b_hi + carry;
    return array<vec3<u32>, 2>(lo, hi);
}

fn mult_usm_ch(dv: f32, gv: f32, amount: f32) -> f32 {
    let eps = 1e-6;
    if dv <= 0.0 {
        return 0.0;
    }
    return pow(max(dv, eps), 1.0 + amount) / pow(max(gv, eps), amount);
}

@compute @workgroup_size(256)
fn main(
    @builtin(workgroup_id) wid: vec3<u32>,
    @builtin(local_invocation_id) lid: vec3<u32>,
    @builtin(num_workgroups) groups: vec3<u32>,
) {
    let local = lid.x;
    let block = wid.y * groups.x + wid.x;
    let first = block * 2048u + local;
    let amount = params.amount;
    var sa_lo = vec3<u32>(0u);
    var sa_hi = vec3<u32>(0u);
    var sb_lo = vec3<u32>(0u);
    var sb_hi = vec3<u32>(0u);

    for (var i = 0u; i < 8u; i++) {
        let px = first + i * 256u;
        if px < params.n_values {
            let base = 3u * px;
            let da = vec3<f32>(d[base], d[base + 1u], d[base + 2u]);
            let gb = vec3<f32>(
                mult_usm_ch(da.x, g[base], amount),
                mult_usm_ch(da.y, g[base + 1u], amount),
                mult_usm_ch(da.z, g[base + 2u], amount),
            );
            g[base] = gb.x;
            g[base + 1u] = gb.y;
            g[base + 2u] = gb.z;

            let va = to_fixed(da);
            let vb = to_fixed(gb);
            let ra = add64_u32(sa_lo, sa_hi, va, vec3<u32>(0u));
            sa_lo = ra[0];
            sa_hi = ra[1];
            let rb = add64_u32(sb_lo, sb_hi, vb, vec3<u32>(0u));
            sb_lo = rb[0];
            sb_hi = rb[1];
        }
    }

    pa_lo[local] = sa_lo;
    pa_hi[local] = sa_hi;
    pb_lo[local] = sb_lo;
    pb_hi[local] = sb_hi;
    workgroupBarrier();

    var stride = 128u;
    loop {
        if local < stride {
            let ra = add64_u32(pa_lo[local], pa_hi[local], pa_lo[local + stride], pa_hi[local + stride]);
            pa_lo[local] = ra[0];
            pa_hi[local] = ra[1];
            let rb = add64_u32(pb_lo[local], pb_hi[local], pb_lo[local + stride], pb_hi[local + stride]);
            pb_lo[local] = rb[0];
            pb_hi[local] = rb[1];
        }
        workgroupBarrier();
        if stride == 1u {
            break;
        }
        stride = stride / 2u;
    }

    if local == 0u && block * 2048u < params.n_values {
        if params.final_to_f32 != 0u {
            let o = 6u * block;
            let fa = (vec3<f32>(pa_hi[0]) * 4294967296.0 + vec3<f32>(pa_lo[0])) * FP_INV;
            let fb = (vec3<f32>(pb_hi[0]) * 4294967296.0 + vec3<f32>(pb_lo[0])) * FP_INV;
            output[o] = fa.x;
            output[o + 1u] = fa.y;
            output[o + 2u] = fa.z;
            output[o + 3u] = fb.x;
            output[o + 4u] = fb.y;
            output[o + 5u] = fb.z;
        } else {
            let o = 12u * block;
            output[o] = bitcast<f32>(pa_lo[0].x);
            output[o + 1u] = bitcast<f32>(pa_lo[0].y);
            output[o + 2u] = bitcast<f32>(pa_lo[0].z);
            output[o + 3u] = bitcast<f32>(pb_lo[0].x);
            output[o + 4u] = bitcast<f32>(pb_lo[0].y);
            output[o + 5u] = bitcast<f32>(pb_lo[0].z);
            output[o + 6u] = bitcast<f32>(pa_hi[0].x);
            output[o + 7u] = bitcast<f32>(pa_hi[0].y);
            output[o + 8u] = bitcast<f32>(pa_hi[0].z);
            output[o + 9u] = bitcast<f32>(pb_hi[0].x);
            output[o + 10u] = bitcast<f32>(pb_hi[0].y);
            output[o + 11u] = bitcast<f32>(pb_hi[0].z);
        }
    }
}
