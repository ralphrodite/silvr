# Research: algorithms and software that could make a clip develop faster

Written 2026-12-03 by Claude Code (Claude Opus 5.5) from three research agents' reports (grain;
negs' other GPU stages; existing RAW-video software and system techniques), with their main code
claims checked against the source. Nothing here is built or measured: every saving is an
estimate from reading the code and a bandwidth model, unless it says otherwise.

## Where a frame's time goes now

After Steps 1 and 2 of `docs/plan-faster-clip-develop.md`, a 2048×1536 clip frame takes 0.40 s
off screen: negs' GPU chain about 375 ms, the rest (RGBA write, turnaround) about 20 ms. The CPU
work is hidden. GPU stages for Vision3 500T on 2383 (`docs/research-video-mode.md` run 8):

| Stage | ms | What bounds it (agents' reading of the code) |
|---|---|---|
| grain | 123 | 17 full-image passes for 500T at Super 35 (about 1.4 GB moved a frame), and rejection samplers that diverge across a warp |
| halation | 71 | memory: 28 dispatches; at this gate all three scatter tails are under the 2.8 px cut-off (`reduced_blur_scale`, `wgpu_backend.rs:4980`), so they run at full resolution |
| DIR couplers | 43 | memory and dispatch count (23 dispatches) |
| front | 28.5 | arithmetic: a bicubic lookup with an integer `%` in `reflect_index` (`hanatos2025_rgb_to_raw.wgsl:54`); Mali has no hardware integer divide |
| scan + print spectral | 34 | arithmetic: up to 81 wavelength taps, an `exp2` each |
| log10 + print density | 25.6 | scattered table reads: every profile fails `is_uniform` (`wgpu_backend.rs:7701`; all 90 in `data/profiles`), so each pixel runs an 8-step binary search per channel |
| unsharp | 16.4 | memory, including a whole-frame copy back to `buf_b` |
| glare | 13.9 | memory; its seed is fixed (`base_seed: 42`, `pipeline.rs:1838`), so its blurred field is the same on every frame |
| gamut, post scan, highlight boost, upload | 24 | gamut arithmetic; the rest memory |

The simplest passes run at about 17–24 GB/s, so one full f32 RGB frame of traffic (37.7 MB)
costs about 1.5 ms (estimate). Outside grain the chain moves about 3.4 GB a frame, maybe 137 of
its 251 ms. **Most of the remaining time is memory traffic between passes**, so most of the
exact savings come from doing more in each pass.

## Short answer

- **Same pixels (class A):** six small-to-medium changes add up to perhaps 60–90 ms, which would
  take a frame from 0.40 s to about 0.31–0.34 s. Each can be checked bit for bit by a host
  `cargo test` against the current shader and by the per-frame RGBA checksum on the phone.
- **Slightly different look (class B), the user's decision:** grain drawn with Poisson thinning
  or a normal approximation, half-precision intermediates, LUTs for the spectral stages. Each
  saves 15–35 ms and needs an A/B in motion. To keep "a frame is a still's develop", stills would
  have to change with them.
- **Nothing existing does this faster at the same quality.** No app found runs a full spectral
  film develop on every frame on a phone. The closest, vkdt's `filmsim` (an implementation of the
  same spektrafilm model), precomputes per-stock tables and replaced the grain model for speed.
- **System tricks are small:** zero-copy hand-off, two frames in flight, performance hints
  and the like are worth 0–20 ms each. The RGBA write is only 12 ms.

## Decisions (2026-12-03)

The user's answers after reading this:

- **Next:** rows 1, 2 and 5 of class A (density lookup, front without modulo, glare field
  cache), checked bit for bit on the PC, and the measurements below, in one phone build that's
  installed with the user's OK.
- **How far Silvr's negs may drift from upstream:** small shader changes only (rows 1, 2 and 5).
  Grain fusion (rows 3 and 4) and the big rewrites (row 12) aren't wanted for now: every change
  has to be carried through each negs upgrade.
- **Look:** no class B changes. A clip frame stays a still's develop, pixel for pixel.
- **Phone files from run 8:** delete the six test MP4s in `Movies/Silvr`, keep the raw test clip
  (`raw-test/raw24-20261203-092115.slvraw`) for the next timing session.

**Measured (run 9, `docs/research-video-mode.md`):** rows 1 and 5 saved what this doc estimated
(density about 12 ms, glare about 10); row 2 saved nothing measurable, so the front pass isn't
bound by its integer modulo, and the user had it undone (`534ecdc`). Every frame stayed the same. Of the measurements below, 1 (the
production path) and 3's buffer question (a 256 MiB pool: 7 ms) are answered; 2 (grain pass by
pass) wasn't run, since grain fusion isn't wanted for now.

## First: measure (changes no pixel)

These can share one phone build, with the user's OK:

1. **The production path.** Steps 1 and 2 have only been timed with Silvr in front. A clip
   developed by the queue and its `mediaProcessing` service, Silvr in the background, screen
   off, with sound, hasn't been. Android moves an app between CPU groups by writing the app's
   own PID; negs is a child started by `ProcessBuilder` (`NegsEngine.kt:398`), so it likely keeps
   the group it started in. Read `/proc/<pid>/cpuset` and `/proc/<pid>/cgroup` for negs both ways
   (started in front, and restarted in the background), and log the frame split and thermal
   headroom over 10+ minutes. That run is also the plan's missing heat check.
2. **Grain pass by pass.** Point `bench_spectral_and_grain_12mp` (`wgpu_backend.rs:8357`, which
   already times each pass) at 2048×1536 with 500T's grain settings. It confirms or kills the
   estimate that 65–80 of grain's 123 ms is memory passes.
3. **Truer stage times and the buffer question (Step 3).** Profile with timestamp queries
   (wgpu-hal's Vulkan backend supports them) instead of a submit and wait after every stage.
   Under `SPEKTRAFILM_GPU_PROFILE`, clear every newly created buffer right after "upload" and
   mark it `zero_init`. wgpu then skips its own hidden clears, so that row is the fill cost.
   Time `create_buffer` on the CPU, and add a `SPEKTRAFILM_POOL_MIB` override of the 64 MiB cap
   to compare on run 8's clip. The agents' estimate: about 145 MB of zero fill a frame (4–6 ms of
   GPU) plus 5–15 ms of CPU page work. That's below Step 3's 20 ms gate, but not by much.

## Class A: same pixels, ranked by saving for the effort

| # | Idea | Stage | Saving (est.) | Effort | How to verify |
|---|---|---|---|---|---|
| 1 | **Density lookup without the binary search:** a host-built index table on a uniform grid, plus at most two compare steps, finds the same `lo` and so the same interpolation (the same `<=` on ties) | log10 + print density + DIR's re-interpolation | 12–18 ms | low | host test of old vs new on random values, grid points and edges; checksum |
| 2 | **Front without integer modulo:** the index only ever falls in [−1, n], so `reflect_index` becomes two `select`s; compute the column indices and weights once outside the inner loop | front | 8–15 ms | very low | `front_pass_boundary_matches_cpu`; checksum |
| 3 | **Draw grain inside the dye-cloud row blur:** one pass draws the blurred sub-layers into a shared-memory tile, blurs the rows and writes them; one column pass blurs and sums them in the current order. 9 dispatches become 2 | grain | 20–27 ms on stocks with blurred sub-layers (500T); 0 on Portra at this gate | medium | exact host test after `grain_fused_multi_layer_matches_single_layers` (`wgpu_backend.rs:9529`); checksum. Risk: different FMA contraction, so maybe 1 ULP rather than bit-identical |
| 4 | **Grain tail, cheap fusion:** clamp in the pixel blur's column store; USM combine and the first level of integer sums in the USM column pass (the integer sums don't depend on order) | grain | 10–15 ms | low | same |
| 5 | **Cache the glare field:** key it on size, mu, sigma, blur and tile origin (one channel, 12.6 MB), as `tc_lut_cache` does; add it inside scan spectral or gamut | glare | 10–12 ms | low–medium | checksum identical; a test that the cache misses when the seed or size changes |
| 6 | **Unsharp in place:** bind `buf_b` read-write and drop the frame copy; later move the combine and post scan's sRGB encode into the vertical blur pass | unsharp, post scan | 3 ms, then 6–9 more | low, then medium | checksum |
| 7 | Small halation fusions: renormalise inside the bounce upsample, mix inside the last tail's vertical pass, skip blur channels whose kernel is the identity | halation | 5–7 ms | low | `halation_and_dir_tail_parity_12mp_params`; checksum |
| 8 | DIR fusion: log10, density and matmul in one pass; upsample, subtract and re-interpolation in one | DIR | about 9 ms | medium | DIR end-to-end tests; checksum |
| 9 | One kernel for print spectral → print density → scan spectral (→ glare add → gamut) when no enlarger diffusion sits between them | spectral | 8–12 ms | medium | `spectral_print_and_scan_match_cpu`; register count (above 32, Mali occupancy halves) |
| 10 | Write the RGBA in place: overwrite a pre-sized file or a shared memory buffer instead of `std::fs::write` truncating and rewriting 12.6 MB (`main.rs:2103`) | write | 5–10 ms | small | checksum |
| 11 | Merge `sample_binomial`'s two inlined copies of each sampler (`grain.wgsl:262`); a lookup table in front of the total-curve binary search | grain | 1–15 ms | low | checksum; Arm Mali Offline Compiler |
| 12 | Bigger rewrites: grain's whole tail as one tiled pass (20–30 ms); halation's core, tails and mix as one tiled 2D kernel while every radius is ≤ 9 px (20–30 ms) | grain, halation | 40–60 ms | high | same tests; shared memory around 20 KB a workgroup |
| 13 | Two frames in flight on the GPU (submit the next chain before this one's readback) | all | ≤ 20 ms | medium | needs a second buffer set (~150 MB, Step 3's worry) |

Rows 1, 2 and 5 are where to start: small, bit-identical, about 30–45 ms together. Rows 3 and
4 come next, after the grain profile confirms where its time goes. Rank the shader changes on the
host first by compiling the WGSL to SPIR-V with naga and reading cycles and registers from Arm's
Mali Offline Compiler for the G720.

Not worth it: subgroup operations (wgpu 24 has them on Vulkan 1.3; only the grain reduce gains,
≤ 1 ms); a different workgroup size (test H4, `7204937`, found no difference); drawing grain on
the CPU (the density exists only mid-chain, and the f64 port would need about 0.5 s a frame);
`bounds_checks: false` (2–5% of the arithmetic-bound stages, but a hidden out-of-bounds read
then returns garbage); sustained performance mode (needs a window) or setting the GPU clock (not
possible unrooted; the governor follows load, which Steps 1 and 2 keep near 95%); an ADPF hint
session (the CPU work is already hidden, and any GPU boost is up to the vendor).

## Class B: a slightly different look (the user's decision)

| Idea | Stage | Saving (est.) | What changes |
|---|---|---|---|
| **Poisson thinning:** Poisson(λ) then Binomial(N, p) is exactly Poisson(λp), so draw that once | grain | 15–25 ms | the same statistics, a different pattern for a given seed; every video frame already has its own seed, so there's no reference frame to differ from |
| Normal approximation where λp ≥ 100–1000, exact Poisson below (no rejection loops, no divergence) | grain | 25–35 ms with the above | skew 1/√μ; the shadows' grain needs a look |
| One Gaussian per channel for all unblurred sub-layers (the large-count limit of negs' model) | grain | the draw down to 3–5 ms | differs at low particle counts |
| Half-precision intermediates (`pack2x16float` needs no device feature) | grain, blurs | 15–30 ms | up to about ±1 code value in 8 bits |
| negs' existing print and scan LUTs (`use_enlarger_lut`, `use_scanner_lut`: 17³, tetrahedral). The GPU chain never reads these switches (no mention in `spektrafilm-gpu`), so using them needs GPU work | spectral | 20–28 ms | a LUT is never exact; a SMPTE study puts invisible error in 10-bit SDR at about 31³ tetrahedral |
| Scatter tails at reduced resolution at this gate; FIR instead of IIR for σ 3–5 | halation, DIR | 10–20 ms | small, near-invisible blur differences |

Class C, a different develop: a statistics-based grain renderer (Zhang et al. 2023), Gaussian
texture grain (Newson et al.), AV1 or H.274 style grain templates (5–10 ms for all grain, but no
longer negs' model, and templates can repeat visibly); a 3D LUT for the whole colour chain
(impossible exactly: the couplers, halation, grain, glare and unsharp stages are spatial and sit
between the per-pixel ones); extended-box or dual-Kawase blurs; FFT convolution; temporal reuse
of grain or halation between frames; an NPU (NNAPI is deprecated since Android 15, and the APU
works in INT8/INT16/FP16, so nothing exact).

## Existing software

- **vkdt** (Vulkan darktable): the closest match. Everything runs in GLSL compute with frames
  kept on the GPU. It decodes MLV and MotionCam RAW in real time on the GPU. Its `filmsim` module
  implements Andrea Volpato's spektrafilm and precomputes `filmsim.lut` once per stock. Its grain
  model "was swapped out" for speed, and it has an unfinished Android port needing 4 GB of video
  memory. The lessons: precompute per stock, keep frames resident. GPU decode would hurt here,
  since the GPU is the bottleneck and the CPU decode is already hidden.
- **MotionCam** (Android RAW video): CPU processing built with Halide; the GPU only for preview.
  No film grain or halation.
- **MLV App** (Magic Lantern RAW): multi-threaded CPU processing. Its speed comes from cheaper
  debayers, which would change the look.
- **DaVinci Resolve, Dehancer, FilmConvert Nitrate, Filmbox:** full quality on the GPU of a
  desktop. Dehancer's own guidance says grain and halation are the expensive parts, as in negs.
  Filmbox ties grain to the negative's density.
- **Kino (iPhone):** a 3D LUT grade during recording, no spatial film effects.
- Phone film-look video apps (FilmLab, Film(ish), Filmos and others) publish nothing technical,
  and their models look simplified.

## Corrections to earlier notes

- The idea that negs 0.21's "grain 390 → 520 ms" came from new per-stock grain settings doesn't
  hold: `data/presets/grain.toml` dates from the engine's first commit (`91ca0fb`), and the 0.21
  merge (`6d5dd81`) only appended the Eterna entries. The slowdown is still unexplained
  (`docs/backlog.md`, negs 0.21 follow-ups).
- Step 3's buffer re-creation is likely 4–6 ms of GPU plus 5–15 ms of CPU a frame. That's
  consistent with not building it until measurement 3 above says otherwise.

## Sources

- vkdt: https://github.com/hanatos/vkdt and its filmsim readme,
  https://github.com/hanatos/vkdt/blob/master/src/pipe/modules/filmsim/readme.md
- MotionCam: https://github.com/v6p/motioncam; MLV App: https://github.com/ilia3101/MLV-App
- Dehancer, performance: https://dehancer.com/learn/article/performance-tips; grain:
  https://blog.dehancer.com/articles/how-does-film-grain-work-in-dehancer-ofx-plugin/
- FilmConvert Nitrate: https://filmconvert.com/nitrate; Filmbox user guide:
  https://videovillage.com/images/filmbox/features/Filmbox%20Looks%20User%20Guide.pdf
- Resolve's Film Look Creator: https://blog.frame.io/2024/08/15/what-is-resolves-new-film-look-creator-plugin/
- Newson et al., realistic film grain rendering (IPOL 2017): https://www.ipol.im/pub/art/2017/192/;
  Gaussian grain synthesis: https://hal.archives-ouvertes.fr/hal-01494123
- Zhang et al., TOG 2023: https://doi.org/10.1145/3592127
- Jarzynski and Olano, hash functions for GPU rendering (JCGT 2020):
  https://www.jcgt.org/published/0009/03/02/paper.pdf
- Giles, inverse Poisson on GPUs: https://people.maths.ox.ac.uk/~gilesm/talks/GTC2014-poissinv.pdf
- libplacebo AV1 grain: https://code.videolan.org/videolan/libplacebo/issues/63; FFmpeg H.274
  grain: https://ffmpeg.org/doxygen/7.0/structAVFilmGrainH274Params.html
- Arm: Mali best practices,
  https://developer.arm.com/community/arm-community-blogs/b/mobile-graphics-and-gaming-blog/posts/arm-mali-best-practices;
  compute fundamentals,
  https://developer.arm.com/community/arm-community-blogs/b/mobile-graphics-and-gaming-blog/posts/arm-mali-compute-architecture-fundamentals;
  barriers on Mali,
  https://developer.arm.com/community/arm-community-blogs/b/mobile-graphics-and-gaming-blog/posts/vulkan-synchronization-how-pipeline-barriers-map-to-mali-gpu-hardware
- Vulkan mobile compute guide:
  https://docs.vulkan.org/tutorial/latest/Advanced_Vulkan_Compute/12_Mobile_and_Embedded_Compute/03_mobile_optimization.html
- Fusion: https://learn.arm.com/learning-paths/mobile-graphics-and-gaming/android_halide/fusion/,
  https://arxiv.org/pdf/1909.07190
- Blurs: extended box, https://www.mia.uni-saarland.de/Publications/gwosdek-ssvm11.pdf; Intel's
  survey,
  https://intel.com/content/www/us/en/developer/articles/technical/an-investigation-of-fast-real-time-gpu-based-image-blur-algorithms.html
- wgpu's buffer initialisation tracking: https://wgpu.rs/doc/wgpu_core/init_tracker/index.html
- Android: thermal headroom,
  https://developer.android.com/reference/android/os/PowerManager#getThermalHeadroom(int);
  foreground service timeouts, https://developer.android.com/develop/background-work/services/fgs/timeout;
  AHardwareBuffer, https://developer.android.com/ndk/reference/group/a-hardware-buffer; NNAPI
  migration, https://developer.android.com/ndk/guides/neuralnetworks/migration-guide;
  process groups,
  https://android.googlesource.com/platform/system/core/+/refs/heads/main/libprocessgroup/task_profiles.cpp
- LUT accuracy (SMPTE 2018): https://journal.smpte.org/conferences/SMPTE%202018/13/
