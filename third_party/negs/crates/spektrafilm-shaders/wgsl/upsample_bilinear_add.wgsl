// Bilinear upsample + optional per-channel accumulate from a downsampled RGB
// buffer back to full resolution.
//
// Sample centers align with `downsample_area.wgsl`:
//   (ox * scale + (scale - 1) / 2) -> (x + 0.5) / scale - 0.5
// clamped cleanly to [0, in_w - 1] × [0, in_h - 1].

struct Params {
    in_w: u32,
    in_h: u32,
    out_w: u32,
    out_h: u32,
    scale: f32,
    clear_first: u32,
    _pad0: u32,
    _pad1: u32,
    channel_scale: vec4<f32>, // .xyz used
    post_scale: vec4<f32>,    // .xyz applied after add/store (1.0 = identity)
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

    let x = idx % params.out_w;
    let y = idx / params.out_w;
    let max_x = params.in_w - 1u;
    let max_y = params.in_h - 1u;

    let sx = clamp((f32(x) + 0.5) / params.scale - 0.5, 0.0, f32(max_x));
    let sy = clamp((f32(y) + 0.5) / params.scale - 0.5, 0.0, f32(max_y));
    let x0 = u32(floor(sx));
    let y0 = u32(floor(sy));
    let x1 = min(x0 + 1u, max_x);
    let y1 = min(y0 + 1u, max_y);
    let fx = sx - f32(x0);
    let fy = sy - f32(y0);

    let i00 = (y0 * params.in_w + x0) * 3u;
    let i10 = (y0 * params.in_w + x1) * 3u;
    let i01 = (y1 * params.in_w + x0) * 3u;
    let i11 = (y1 * params.in_w + x1) * 3u;

    let w00 = (1.0 - fx) * (1.0 - fy);
    let w10 = fx * (1.0 - fy);
    let w01 = (1.0 - fx) * fy;
    let w11 = fx * fy;

    let out_base = idx * 3u;
    for (var c = 0u; c < 3u; c++) {
        let cs = params.channel_scale[c];
        let ps = params.post_scale[c];
        if cs == 0.0 {
            if params.clear_first != 0u {
                dst[out_base + c] = 0.0;
            } else if ps != 1.0 {
                dst[out_base + c] *= ps;
            }
            continue;
        }
        let s = w00 * src[i00 + c]
            + w10 * src[i10 + c]
            + w01 * src[i01 + c]
            + w11 * src[i11 + c];
        let scaled = cs * s;
        var v: f32;
        if params.clear_first != 0u {
            v = scaled;
        } else {
            v = dst[out_base + c] + scaled;
        }
        if ps != 1.0 {
            v *= ps;
        }
        dst[out_base + c] = v;
    }
}
