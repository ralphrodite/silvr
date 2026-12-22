# Engineering Research & Design Notes

This directory preserves the technical investigations, measurements, and architectural design
records behind Silvr's imaging pipeline, video mode, and UI.

| Document | Topic |
|---|---|
| [film-look.md](film-look.md) | Colorimetric alignment between the live GLES viewfinder and the `negs` spectral darkroom (dual-illuminant matrices, `GainMap` lens shading, tone placement) |
| [film-exposure.md](film-exposure.md) | Shutter-priority control and routing EV compensation into film development rather than sensor ISO |
| [handheld-long-exposure.md](handheld-long-exposure.md) | Multi-frame aligned equal-weight stacking for handheld slow shutter speeds |
| [video-mode.md](video-mode.md) | Feasibility benchmarks and on-device RAW video throughput measurements |
| [video-mode-design.md](video-mode-design.md) | End-to-end architecture for `.slvraw` capture, background `ClipDevelopService`, HEVC/AAC muxing, and video UI |
| [clip-develop-speedups.md](clip-develop-speedups.md) | Analysis of CPU/GPU overlap, density lookup, glare field caching, and WGSL shader speedups |
| [m3-expressive-decisions.md](m3-expressive-decisions.md) | Architectural decisions behind Silvr's Material 3 Expressive rebuild (companion to `DESIGN.md`) |

> [!NOTE]
> These documents are historical engineering records written as features were researched and built;
> for current source-of-truth specifications, see [DESIGN.md](../../DESIGN.md),
> [docs/architecture.md](../architecture.md), and [third_party/negs/VENDORED.md](../../third_party/negs/VENDORED.md).
