# Vendored negs

- Source: https://github.com/noahhaasis/negs
- Commit: `v0.23.0` (`c88aeba3`, 2026-12-26). Every negs release is marked prerelease. Merged into
  Silvr's copy on 2026-12-30; the copy before it was `v0.22.1` (`f822008f`, merged 2026-12-23).
- License: GPL-3.0-only (`LICENSE`); profiles and tables CC BY-SA 4.0 (`data/*_LICENSE.txt`,
  `data/CHANGELOG.txt`); bundled scanner tables (`data/scanners/`) and darktable highlight
  reconstruction (`crates/spektrafilm-io/src/highlights.rs`) GPL-3.0.

Copied: the workspace manifest and lockfile, the engine crates (`core`, `gpu`, `math`,
`model`, `io`, `native`, `shaders`), `vendor/rawler` and `data/`.
Left out: the apps (macOS, Windows, Linux, web, Android), the CLI, the wasm crates,
`negs-library`, LibRaw (`crates/negs-libraw`, `vendor/libraw`: see below), docs, research and
`data/profile-sources` (the datasheets the profiles were prepared from, not read at run time).

## Local changes

`tools/build/patch_negs_android.py`: the workspace trimmed to the engine crates, the `android` and
`android-dev` profiles, and LibRaw left out of `spektrafilm-io` (Silvr develops its own DNGs,
which rawler reads; LibRaw would add a C++ build to every engine build). Upstream gates the
engine for Android itself since 0.20.2.

Silvr's engine modifications, made here directly:

- **RAW HDR merge:** `spektrafilm-io/src/raw_merge.rs` (streaming merge during the burst) and
  the `merge_start`, `merge_frame`, `merge_cancel` and `merge_finish` commands in
  `spektrafilm-native/src/main.rs`, which pre-decode the merged frame for the next render
  (`PredecodedSource`) and drop the session's caches for it (`invalidate_path`). Strip unpack
  and `build_merged_dng_bytes` use bulk little-endian copies without cloning the dead reference
  pixel strip, `compute_ghost_scores` scores all non-reference frames in one pass per reference
  quad row, partial/full-clip highlight fallback uses each quad's participating clip floors and
  local other-channel cube-root estimates rather than burst-global `brightest` (preventing 4×
  channel spikes and `9×9`-quad cutouts when a dark bracket is ghost-rejected), and
  `align_prepared_frame` / `quad_ratio` trust tightly peaked aligned exposure-ratio histograms
  beyond `RATIO_TRUST` (re-aligning once when actual exposure deviates from what was asked).
- **Handheld long exposure** (`docs/plan-handheld-long-exposure.md` in Silvr):
  `StreamingLongExposure` and `merge_files_long` in `raw_merge.rs`, a second merge mode for a
  burst of short frames that adds up to one slow speed. Each frame is lined up by one global
  shift (`align`, in whole 2×2 quads), never tile by tile, and added to a running sum with equal
  weight and no ghost rejection, then dropped (at most `LONG_FRAMES_IN_FLIGHT` frames held).
  `merge_start` and `merge_finish` take `long_exposure` (`MergeSession` in `main.rs`); a streamed
  session is used only when its mode matches the finish's. `gain_ev` is 0.
- **Engine process** (`spektrafilm-native/src/main.rs`): render and save report `timing_ms`; a
  render whose preview path is `/dev/null` (a develop) writes no display image and skips the
  GPU RGBA8 preview; no film histogram (`SILVR_FILM_HISTOGRAM`, Silvr has no tone graph);
  preview RGBA8 and display buffers are overwritten in place without `O_TRUNC`
  (`write_preview_in_place`); `render_key` JSON construction is skipped when neither
  `retain_render_state` nor an explicit output path needs it; `release_film_cache` also calls
  `ComputeBackend::release_image_pool` so pooled clip buffers drop to 0 MiB when idle. Upstream's
  bounded preview decode runs only when a request or `SPEKTRAFILM_MAX_PREVIEW_SOURCE_PIXELS` asks
  for it, which Silvr doesn't.
- **Clip frames** (`spektrafilm-native/src/main.rs`): a render's `prefetch` names the next clip
  frame (its input, generation and params); once the render's film chain is on the GPU, negs
  decodes and chroma-denoises that frame on a `negs-prefetch` thread (`begin_prefetch`,
  `PrefetchSlot`, `decode_whole`), and the next render's `load_source` takes it when its path,
  generation, file signature, white balance, lens correction, denoise and interpretation all
  match. The slot is separate from RAW HDR's `predecoded`; a dropped slot waits for its thread;
  `release_film_cache` and `invalidate_path` drop it. The GPU RGBA8 render answer reports
  `timing_ms` (with `write`) and both render answers `prefetched` and `prefetching`.
- **Chroma denoise** (`spektrafilm-io/src/denoise.rs`, `io.raw_chroma_denoise`): applied to a
  RAW as it is read (`load_source`), kept by presets, reusing per-thread row/band scratch
  buffers across parallel iterations, measuring 8th-row noise σ directly from RGB before
  allocating full-size planes, fusing Y/Cb/Cr encode with 4×4 `shrink` per 4-row strip, and
  solving Cb/Cr guided filters concurrently via `rayon::join`. Separate from upstream's scanner
  colour noise reduction, which works on the scan.
- **White balance & RAW decode CPU speedups:** a `cast` the camera matrix keeps
  (`white_balance.rs`, `wb_tests.rs`), the dual-illuminant matrix interpolated by mired
  (`vendor/rawler/src/rawimage.rs` `resolve_d65_color_matrix`, `chromatic_adaption.rs`,
  `imgop/develop.rs`), and `calibrate` adapting to D65 for any white balance but As shot
  (`wb_target_cct`). Upstream's DNG `AnalogBalance` correction (0.20.3) and deferred WB source
  reuse (0.22.1) are kept on top. Full-frame RAW develop scales sensor samples once before
  `Highlights::new_scaled` (borrowing float strips directly instead of re-scaling up to 3×),
  fuses `calibrate` + `white_balance::finish` per pixel (`calibrate_and_finish`, preserving exact
  `f32 -> f64 -> f32` arithmetic), and `spektrafilm-math`'s `ImageBuf::oriented(5..=8)` uses a
  32×32 cache-tiled parallel transpose. `spektrafilm-core/src/catalog.rs` loads film profiles in
  parallel with Rayon.
- **DNG lens shading:** `spektrafilm-io/src/lens/{mod.rs,dng.rs,tests.rs}`, `gain_map.rs`,
  `bounded.rs`, and `src/lib.rs` honour `io.lens_correction.enabled` and `keep_vignette` percent
  of light falloff (`GainMaps::keeping_falloff`), converting the resulting `OpcodeList2`
  `GainMap`s into upstream's `gain_map::GainMap` entries (`GainMaps::to_gain_maps`) so
  upstream's pre-demosaic highlight reconstruction (`src/highlights.rs`) detects clipping before
  GainMaps and maps are never applied twice. `read_side_data_from` parses `OpcodeList2`,
  `OpcodeList3`, raw `GainMap`s, and EXIF orientation in a single `rawler::get_decoder` pass, and
  `spektrafilm-io/src/gain_map.rs` hoists per-column axis LUTs out of row loops with parallel CFA
  strip processing.
- **JPEG & EXIF:** `spektrafilm-io/src/jpeg_fast.rs`, a parallel strip encoder `save.rs` uses for
  JPEGs (writing 300 DPI JFIF metadata to match upstream v0.22.1). `SaveOptions` and
  `ImageMetadata` accept optional `image_description` and `software` IFD0 overrides so callers
  write film/app tags in the single encode pass without a second full-file EXIF rewrite.
- **GPU film chain, tuned on the Mali-G720** (`spektrafilm-gpu/src/wgpu_backend.rs` and
  `spektrafilm-shaders/wgsl`):
  - `H6` reduced-resolution broad blurs (`downsample_area.wgsl`, `upsample_bilinear_add.wgsl`,
    `ReducedBlurGroup`): halation `scatter_tail` (grouped by matching reduced scale) and bounces
    at `scale=2`/`4`, DIR couplers' `dir_tail` at `scale=8`; `scatter_core` and `dir_size` stay
    full resolution. In a tiled export these reduce each tile on its own, so tiles may not match
    a whole-frame export bit for bit (Silvr doesn't use tiled export yet).
  - Compacted `SpectralTap` uniforms in `print_spectral` and `scan_spectral`
    (`MAX_SPECTRAL_TAPS = 128`).
  - Grain: contiguous unblurred sub-layers drawn in one pass (`grain.wgsl`,
    `MAX_GRAIN_LAYERS = 16`, deduplicated `sample_binomial` branches, 256-bin monotonic curve
    bracket LUT in `locate_curve` [#11b]) with upstream's tile origin, so the grain is drawn per
    frame pixel; coalesced reads in `grain_sum_reduce.wgsl` with upstream's exact integer sums;
    zero-radius `ref_blur` skipped (`ref_blur_effective`).
  - Work groups capped at 128 threads on Mali (`preferred_max_workgroup_size`), and at 256 on
    Android Adreno as upstream does.
  - Clip develop & still Class A speed-ups (2026-12-03, 2026-12-23 & 2026-12-27), each rendering
    upstream's bits (0-ULP verified in `silvr_speed_tests`):
    - The density lookup (`density_curve_interp.wgsl` mode 2, `density_grid_mode`) guesses the
      knot from the mean step and walks to the one the bisect finds, for grids that never fall
      (every profile: evenly spaced to within 2e-5 of a step, which `is_uniform` rejects;
      `silvr_speed_tests`).
    - Glare keeps its blurred field (`GlareField`, `glare_keep.wgsl`, `glare_apply.wgsl`'s
      `stride`) for the next untiled chains of the same size and glare, at most two fields of up
      to 32 MiB, dropped by `release_glare_cache` (the `release_film_cache` command and a
      brightness reference) and not by a new source (`spektrafilm-core/tests/glare_cache.rs`).
    - Column-blur epilogues (`ref_blur_fir_cols.wgsl`, `ref_blur_iir_cols.wgsl`,
      `RefBlurStoreMode`): mode `ClampZero` fuses the post-blur grain USM clamp (skipping
      `grain_usm_clamp`); mode `UnsharpCombine` folds the final sharpening unsharp combine and
      buffer copy directly into the column blur pass in place (also freeing one scratch buffer
      when unsharp is active).
    - Halation: `upsample_bilinear_add.wgsl` and `add_scaled_per_channel.wgsl` apply a fused
      per-channel `post_scale` renormalization (skipping the separate `halation_renormalize`
      pass and gating full-res halation bounces with `active_ch`); `scatter_mix.wgsl`
      (`core_from_result`) skips the `scatter_core` blur dispatch when its radii are below the
      effective blur threshold; same-`r_scale` `scatter_tail` components share one
      `ReducedBlurGroup`.
    - Five full-frame Class A GPU pass fusions:
      1. `film_log10_density.wgsl`: fuses `log10_inplace` + film `density_curve_interp` (+
         `dir_matmul` straight into `scratch[0]` when DIR is active, or skips the dead `buf_b`
         write-back when DIR is inactive).
      2. `dir_subtract_density.wgsl`: fuses `add_scaled(-1)` / `dir_receiver_subtract` into
         DIR's final `density_curves_0` interpolation into `buf_a`.
      3. `grain_usm_combine_reduce.wgsl` (#4b): fuses `grain_usm_combine` into level-0
         `grain_sum_reduce` for untiled renders.
      4. `gamut_compress.wgsl`: fuses `glare_apply` before gamut compression whenever both glare
         and gamut compression are active.
      5. `display_rgba8.wgsl`: fuses `post_scan`'s `delta` + sRGB OETF directly into display
         packing for `ChainOutput::Rgba8`.
    - Provably finite-loop compute shaders added to `relaxed_loop_bounding`; Android intermediate
      watchdog flushes (`flush_android`) gated to `n_pixels >= 6_000_000` (keeping 12 MP Adreno
      KGSL watchdog safety without fragmenting 3.15 MP clip command buffers).
  - Host WGSL/naga validation test (`wgsl_validation_tests`) checking every shader against
    mobile `WORKGROUP_SIZE` overrides (`128`/`256`), 16 KiB shared-memory limit, and SPIR-V
    emission, plus opt-in `SPEKTRAFILM_ALLOW_CPU_GPU=1` for CI/host Vulkan testing on Lavapipe.
  - Android `ImagePool` defaults to 192 MiB while active (fitting a 2048×1536 clip frame's full
    working set, overridable via `SPEKTRAFILM_POOL_MIB`), and `release_film_cache` calls
    `release_image_pool` to drop it to 0 MiB when idle.
- **CPU backend BLAS safety** (`spektrafilm-gpu/src/cpu_backend.rs`): serialises concurrent
  `cblas::dgemm` calls via a `Mutex` on macOS/Linux so concurrent threads (e.g. parallel tests)
  cannot corrupt OpenBLAS/Accelerate internal scratch buffers.
- **Grain seed** (`spektrafilm-core/src/{params.rs,grain.rs}`, `spektrafilm-model/src/grain.rs`):
  `film_render.grain.seed` (default 0) picks the grain pattern, mixed through `seed_offset`
  into the GPU `base_seed` and every CPU stream seed; seed 0 is upstream's grain. A video
  develops each frame with its own seed.
- **Film stages and optics** (`14e78f6`): opt-in CPU physics that turn off the GPU-resident
  chain when used (`Pipeline::uses_tier3_cpu_physics`: lens falloff, reciprocity failure,
  oblique halation scatter, the Callier effect; `stages/filming.rs`, `stages/printing.rs`,
  `print_morph.rs`, `spektrafilm-model/src/diffusion.rs`), and `film_render.reciprocity_failure`.
- Smaller fixes: rawler's Kang (2002) `yc` branches (`5eadffb`), `bounded.rs` calibrating with
  a 2-row halo like the full develop, `metadata.rs` and `raw/mod.rs` changes for the above.

For the exact list: `git diff` this folder against the upstream commit above (minus the paths
left out), as the upgrade below does.

## To upgrade

Silvr's changes are carried by a three-way merge, not by re-applying patches:

1. Clone negs; make a branch at the commit above; copy this folder's committed files over the
   same paths (`git archive HEAD third_party/negs`) and commit that.
2. Merge the new upstream commit into that branch and resolve the conflicts, keeping each
   change listed above.
3. Run `python tools/build/patch_negs_android.py <clone>`.
4. Copy the same paths back here (without `data/profile-sources` and `vendor/libraw`), update
   the commit above and this list, then build (`./gradlew buildEngine` or
   `tools/build/build_engine.sh` / `tools/build/build_engine.ps1`) and run the engine's
   tests.
