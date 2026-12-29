<p align="center">
  <img src="docs/media/icon.png" alt="Silvr icon" width="112" />
</p>

<h1 align="center">Silvr</h1>

<p align="center">
  <strong>Real spectral film development on Android — not LUT filters over JPEGs.</strong><br/>
  Direct Camera2 RAW, RAW HDR bursts, handheld long exposures, and RAW video developed on-device through the <a href="https://github.com/noahhaasis/negs">negs</a> spectral film engine.
</p>

<p align="center">
  <a href="https://github.com/ralphrodite/silvr/actions/workflows/ci.yml"><img src="https://github.com/ralphrodite/silvr/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <a href="https://github.com/ralphrodite/silvr/releases"><img src="https://img.shields.io/github/v/release/ralphrodite/silvr?include_prereleases&label=Release&color=informational" alt="Latest Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0--only-blue.svg" alt="License: GPL-3.0-only" /></a>
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(API%2029%2B)-3DDC84.svg" alt="Android 10+" />
  <img src="https://img.shields.io/badge/ABI-arm64--v8a-informational.svg" alt="arm64-v8a" />
  <img src="https://img.shields.io/badge/Stack-Kotlin%20%2B%20Compose%20%2B%20Rust%20%2B%20Vulkan-orange.svg" alt="Kotlin, Compose, Rust, Vulkan" />
</p>

---

## Download

Signed `arm64-v8a` APKs (with 16 KB ELF page alignment and APK Signature Scheme v3 for Android 15–17) are published on **[GitHub Releases](https://github.com/ralphrodite/silvr/releases)**:

- **Beta pre-releases (`v0.2.0-beta.N`):** built automatically after every 2 merged PRs on `main` with the latest features and fixes.
- **Stable releases:** promoted manually once a beta build has been verified on physical devices.

## Why Silvr?

Most mobile film apps apply a fixed colour lookup table over the phone's already tone-mapped, over-sharpened JPEG. Silvr captures **linear sensor RAW** directly from Android Camera2 across your phone's physical lenses and develops every frame on-device through a vendored build of [`negs`](https://github.com/noahhaasis/negs) (built on [`spektrafilm`](https://github.com/andreavolpato/spektrafilm)'s spectral film and paper emulsion models) — running on Vulkan with no desktop darkroom round trip.

Everything happens **100% locally on your device**: Silvr requests no `INTERNET` permission, includes zero analytics or telemetry, and keeps every photo and RAW negative on your phone.

## Features

### Capture (Direct Camera2)
- **Physical multi-lens RAW (`0.5×`, `1×`, `2×`, `3×`, `5×`, `10×`):** discovers rear ultra-wide, main, and telephoto sensors via API 31+ `MultiResolutionImageReader` on logical multi-cameras (seamless zoom-ratio switching with zero session teardown on devices like Pixel Pro), standalone OEM camera IDs, or `OutputConfiguration.setPhysicalCameraId` fallback — writing each DNG with that physical sensor's own calibration, color matrix, ISO/exposure bounds, and lens shading map.
- **Single RAW, JPEG, RAW HDR, & Night bursts:** single-call `captureBurst` brackets (`0 / 0 / -2 EV` in daylight, `0 / 0 / 0 / -2 EV` in low light and Night mode) aligned and merged directly inside `negs` with highlight recovery and per-quad ghost rejection.
- **Shutter priority & handheld long exposures:** hold slower shutter speeds as aligned, equal-weight bursts of short frames merged into one clean long exposure.
- **Film-format mechanics:** `16 mm`, `Half`, `35 mm`, `120`, and `4×5` formats scale physical grain and halation geometry, paired with format-specific mechanical haptic waveforms.
- **Real-time OpenGL ES 3.0 viewfinder:** 3D film LUT preview calibrated against Camera2 colour matrices (`ColorMatrix1/2` mired interpolation), async PBO histogram/luma readback (`AsyncPboReader`) & highlight zebras, tap-to-focus with edge peaking, grid & horizon level, EV drag, hold-to-compare, self-timer, intervalometer, and scene-aware film stock advice.

### Spectral Film Engine & Catalog (`negs` 0.22.1)
- **90 film & paper profiles** from `spektrafilm`, `Fotufilm`, and datasheet builds (colour negative, slide/reversal E-6, cinema ECN-2, and black & white) with authentic print paper pairings (Endura, Crystal Archive, Kodak 2383).
- **Lossless Vulkan GPU & CPU pipeline optimizations:** fused WGSL compute passes (log10 density, directional density subtraction, grain + USM + reduction), reusable GPU staging buffers, and zero-copy host pipelines that accelerate still & clip development without altering pixel output.
- **Physical darkroom controls:** exposure, contrast, highlights/shadows, colour temperature/tint, dye coupler saturation, halation, grain, and authentic 35 mm / 120 film borders.
- **Background development:** `libnegs.so` runs as an isolated native subprocess over JSON lines so shooting stays responsive while shots develop in the background.

### RAW Video Mode
- **True frame-by-frame RAW video:** records binned 12-bit RAW clips (`.slvraw`, 24 fps or 30 fps) with synchronized PCM audio and develops every frame through `negs` in a background foreground service (`ClipDevelopService`) into HEVC + AAC MP4 — with per-frame grain seeds and `4:3`, `16:9`, `1.85:1`, and `2.39:1` cinema aspect gates.

### Roll, Darkroom Editor & MaterialGlass + M3 Expressive UI
- **Non-destructive darkroom editor:** change film stocks, run one-tap scene-aware Auto Edit, adjust tone/balance/effects/crop/straighten, save custom looks, batch-apply looks across shots, and export darkroom or archival contact sheets.
- **MaterialGlass & Apple HIG clarity (`DESIGN.md`):** optical refractive glass controls (`app/silvr/glass/`, adapted from [MaterialGlass](https://github.com/Rahkeen/MaterialGlass)) paired with Material 3 Expressive OKLab dark surfaces seeded from the loaded film stock's palette, strictly achromatic `#0E0E0E` photo matte behind photographs, Google Sans Flex variable typography, Material Symbols Rounded iconography, and design rules enforced by `DesignLintTest`.

## Architecture

```mermaid
flowchart LR
    Cam["Camera2 Multi-Lens (MultiRes RAW / Physical / JPEG)"] --> GL["GLES 3.0 Viewfinder (3D LUT + Peaking + Async PBO Meter)"]
    Cam --> Coord["CaptureCoordinator & RawRecorder"]
    Coord -->|"JSON lines IPC"| Negs["libnegs.so (negs 0.22.1 Rust + Fused Vulkan WGSL)"]
    Negs -->|"Developed JPEG / HEVC MP4"| Roll["Roll & Android MediaStore"]
    Roll --> UI["Jetpack Compose MaterialGlass + M3 Expressive UI"]
```

See [docs/architecture.md](docs/architecture.md) for the full pipeline breakdown and [docs/camera-engineering.md](docs/camera-engineering.md) for colorimetric parity and verification gates.

## Device Requirements & Compatibility

- **Android 10+** (`minSdk = 29`, `targetSdk = 36`, 16 KB page-aligned + APK Signature Scheme v3 for Android 15–17)
- **64-bit ARM (`arm64-v8a`)**
- **Camera2 `RAW_SENSOR` capability** (for RAW, multi-lens RAW, RAW HDR, handheld long exposure, and RAW video)
- **Vulkan GPU support** (used by `libnegs.so` via `wgpu`)

> [!NOTE]
> Silvr was developed and primarily tested on a **POCO X7 Pro** (Android 16/17, MediaTek / Mali-G720). Camera2 multi-lens RAW characteristics, dual-illuminant matrices, and Vulkan drivers vary across Android devices. If you test Silvr on another phone, please share your results using the **Device Compatibility** issue template.

## Building from Source

### Prerequisites
- **JDK 17**
- **Android SDK** with platform **API 37** (`compileSdk = 37`) and **Android NDK**
- **Rust 1.89+** with the Android arm64 target:
  ```bash
  rustup target add aarch64-linux-android
  ```

### Quick Start

```bash
# 1. Build the vendored Rust film engine -> app/src/main/jniLibs/arm64-v8a/libnegs.so
./gradlew buildEngine

# 2. Run JVM unit tests and Android Lint
./gradlew :app:testDebugUnitTest :app:lintDebug

# 3. Build a release APK (AOT-compiled; ~2.6x faster RAW merges than debug builds)
./gradlew :app:assembleRelease
```

On Windows PowerShell, run `.\gradlew.bat` in place of `./gradlew`. For full cross-platform instructions, fast iteration flags (`assembleFastRelease -PslimAssets=true`), Rust host tests, release signing, automated beta/stable releases, and optional custom shutter sounds, see [docs/building.md](docs/building.md).

## Project Structure

```text
├── app/                     # Android app (Kotlin, Compose, Camera2, OpenGL ES, Media3)
│   └── src/main/java/app/silvr/
│       ├── camera/          # Camera2 controller, multi-lens discovery, capture coordinator, RAW recorder
│       ├── capture/         # RAW merge, DNG/clip pipeline, roll storage, contact sheets
│       ├── engine/          # libnegs.so process bridge & film catalog
│       ├── film/            # Recipes, exposure/WB math, ColorMatch, auto-edit, LUTs
│       ├── gl/              # EGL/GLES 3.0 viewfinder shaders, AsyncPboReader, HEVC/AAC muxing
│       ├── glass/           # MaterialGlass AGSL optical glass components & physics
│       ├── settings/        # DataStore preferences
│       ├── sound/           # Shutter timing, mechanical haptics, optional WAV loader
│       └── ui/              # MaterialGlass + M3 Expressive screens & ui/expressive/ kit
├── third_party/negs/        # Vendored GPL-3.0 Rust film engine (0.22.1 + VENDORED.md)
├── tools/
│   ├── build/               # Engine cross-compile scripts, negs Android patcher, auto-release CLI
│   ├── assets/              # Reproducible font, icon, launcher icon, and LUT scripts
│   └── dev/                 # RAW burst & .slvraw inspection/replay utilities
├── docs/                    # Architecture, build guide, roadmap, and engineering research
├── DESIGN.md                # Material 3 Expressive + MaterialGlass design system specification
├── PRODUCT.md               # Product principles and capabilities
└── THIRD_PARTY_NOTICES.md   # Full third-party license and asset attribution
```

## Contributing

Contributions, bug fixes, and multi-device Camera2 compatibility reports are welcome! Read [CONTRIBUTING.md](CONTRIBUTING.md) and [DESIGN.md](DESIGN.md) before opening a pull request.

## Credits & License

Silvr is licensed under the **GNU General Public License v3.0 (`GPL-3.0-only`)** — see [LICENSE](LICENSE).

Silvr stands on the shoulders of extraordinary open-source projects:
- **[negs](https://github.com/noahhaasis/negs)** (`GPL-3.0-only`) by Noah Haasis, Andrea Volpato, turbasvin, and yosoyelchris
- **[spektrafilm](https://github.com/andreavolpato/spektrafilm)** (`CC BY-SA 4.0`) by Andrea Volpato
- **[rawler](https://github.com/dnglab/dnglab)** (`LGPL-2.1`) from dnglab
- **[MaterialGlass](https://github.com/Rahkeen/MaterialGlass)** (`MIT`) by Rahkeen
- **[Fotufilm](https://fotufilm.com)** (`CC BY-SA 4.0`), **[athanor](https://github.com/alchemy-color/athanor)** (`CC BY-SA 4.0`), **[vkdt](https://github.com/hanatos/vkdt)** (`CC BY-SA 4.0`), **[romnn/film-borders](https://github.com/romnn/film-borders)** (`MIT`), **Google Sans Flex** (`SIL OFL 1.1`), and **Material Symbols Rounded** (`Apache-2.0`)

Full attribution and license texts are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
