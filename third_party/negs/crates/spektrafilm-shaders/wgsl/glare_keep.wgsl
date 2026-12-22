// Silvr: copies channel 0 of the glare field (`glare_gen.wgsl`, after its
// blur) into a one-channel buffer, which the next chains of the same size
// and glare settings apply instead of making the field again
// (`GlareField` in wgpu_backend.rs).

struct Params {
    n_pixels: u32,
    _pad0: u32,
    _pad1: u32,
    _pad2: u32,
}

@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var<storage, read> field: array<f32>;       // [N*3]
@group(0) @binding(2) var<storage, read_write> kept: array<f32>;  // [N]

// Threads per workgroup; the host may lower it to what the GPU's
// compiled pipeline supports (see `WgpuBackend::workgroup_size`).
override WORKGROUP_SIZE: u32 = 1024u;

@compute @workgroup_size(WORKGROUP_SIZE)
fn main(
    @builtin(global_invocation_id) gid: vec3<u32>,
    @builtin(num_workgroups) groups: vec3<u32>,
) {
    // 2D grid above 65535 workgroups (see `linear_dispatch_grid`).
    let idx = gid.y * groups.x * WORKGROUP_SIZE + gid.x;
    if idx >= params.n_pixels { return; }
    kept[idx] = field[idx * 3u];
}
