// Box-average downsample of an interleaved f32 RGB buffer by integer `scale`.
//
// Each output pixel (ox, oy) averages the [ox*scale .. min((ox+1)*scale, in_w))
// by [oy*scale .. min((oy+1)*scale, in_h)) block, preserving DC energy even when
// in_w or in_h is not a multiple of scale.

struct Params {
    in_w: u32,
    in_h: u32,
    out_w: u32,
    out_h: u32,
    scale: u32,
    _pad0: u32,
    _pad1: u32,
    _pad2: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> src: array<f32>;
@group(0) @binding(2) var<storage, read_write> dst: array<f32>;

// Threads per workgroup; the host may lower it to what the GPU's
// compiled pipeline supports (see `WgpuBackend::workgroup_size`).
override WORKGROUP_SIZE: u32 = 256u;

@compute @workgroup_size(WORKGROUP_SIZE)
fn main(
    @builtin(global_invocation_id) gid: vec3<u32>,
    @builtin(num_workgroups) groups: vec3<u32>,
) {
    // 2D grid above 65535 workgroups (see `linear_dispatch_grid`).
    let idx = gid.y * groups.x * WORKGROUP_SIZE + gid.x;
    if idx >= params.out_w * params.out_h { return; }

    let ox = idx % params.out_w;
    let oy = idx / params.out_w;
    let x0 = ox * params.scale;
    let y0 = oy * params.scale;
    let x1 = min(x0 + params.scale, params.in_w);
    let y1 = min(y0 + params.scale, params.in_h);

    var sum = vec3<f32>(0.0);
    for (var y = y0; y < y1; y++) {
        let row_off = y * params.in_w;
        for (var x = x0; x < x1; x++) {
            let base = (row_off + x) * 3u;
            sum += vec3<f32>(src[base], src[base + 1u], src[base + 2u]);
        }
    }

    let inv = 1.0 / f32((x1 - x0) * (y1 - y0));
    let out_base = idx * 3u;
    dst[out_base] = sum.x * inv;
    dst[out_base + 1u] = sum.y * inv;
    dst[out_base + 2u] = sum.z * inv;
}
