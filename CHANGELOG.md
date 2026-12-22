# Changelog

All notable changes to Silvr are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.1.0] - 2026-12-23

### Added
- Initial public GPL-3.0 open-source repository release.
- Direct Camera2 still capture: single RAW, JPEG, RAW HDR burst (`0 / 0 / -2 EV` daylight;
  `0 / 0 / 0 / -2 EV` low light & Night mode), and handheld long-exposure frame stacking.
- Shutter-priority exposure control with film-speed metering and EV compensation routed into film
  development.
- Vendored `negs` 0.21 spectral film engine (`libnegs.so` over JSON lines) with 90 film/paper
  profiles, 35 mm / 120 film borders, dual-illuminant white balance, DNG `GainMap` lens shading,
  RAW chroma denoise, and Vulkan GPU optimizations.
- RAW video mode (`.slvraw` 24/30 fps capture with PCM audio, background `ClipDevelopService`
  developing each frame through `negs` into HEVC + AAC MP4, per-frame grain seeds, and `4:3`,
  `16:9`, `1.85:1`, `2.39:1` aspect gates).
- Real-time OpenGL ES 3.0 viewfinder with 3D film LUT preview, calibrated camera colour matrices,
  luminance histogram & highlight zebras, tap-to-focus peaking, grid, and horizon level.
- Non-destructive darkroom editor (film stock switcher with scene advice, one-tap auto edit,
  tone/colour/effects/crop adjustments, saved looks, batch look application, original comparison)
  and roll viewer/grid with darkroom & archival contact sheet export.
- Full Google Material 3 Expressive UI (`DESIGN.md`) with OKLab film-seeded dynamic dark theming,
  Google Sans Flex variable font, Material Symbols Rounded icons, format-specific mechanical
  haptic waveforms, and in-app Open-Source Licenses sheet.
- Cross-platform native engine build scripts (`tools/build/build_engine.sh` and
  `tools/build/build_engine.ps1`) and GitHub Actions CI/Release workflows.
