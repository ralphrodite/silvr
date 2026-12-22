# Contributing to Silvr

Thanks for your interest in contributing to Silvr! Whether you are fixing a Camera2 quirk on a new
device, speeding up the Vulkan film pipeline, or refining the Material 3 Expressive UI, this guide
explains how the repository works.

## Ways to Contribute

- **Device compatibility reports:** Test Silvr on your Android phone and open a *Device
  Compatibility* issue with your device model, SoC/GPU, Android version, and what worked or failed.
- **Bug fixes & Camera2 hardening:** Vendor HALs vary widely in RAW metadata, dual-illuminant
  matrices, AF/AE states, and ISO ceilings. Reproducible fixes with JVM unit tests are especially
  valuable.
- **Performance & engine improvements:** Improvements to `third_party/negs` (keeping upstream
  diffability in `third_party/negs/VENDORED.md`).
- **Open shutter audio:** Contributing CC0 / public-domain mechanical camera recordings compatible
  with `ShutterRecording` (`app/src/main/assets/sounds/`).

## Development Setup

Follow [docs/building.md](docs/building.md) to install JDK 17, Android SDK 37, Android NDK, and
Rust 1.89+ (`aarch64-linux-android`).

## Code & Design Standards

### Kotlin / Android UI (`DESIGN.md`)
All screens follow **Full Google Material 3 Expressive** as specified in [DESIGN.md](DESIGN.md) and
enforced automatically by `DesignLintTest`:

- Build screens from the component kit in `app/src/main/java/app/silvr/ui/expressive/`.
- **No raw `.dp` literals** outside `Theme.kt` (use `Space.*` / `SilvrSize.*` on the 4 dp grid).
- **No `Color(0x...)`** outside `Theme.kt` and `FilmPalette.kt` (use `MaterialTheme.colorScheme.*`,
  `Silvr.overlay`, `Silvr.shutter`, or `SilvrColors`).
- **Flat tonal elevation only:** zero `Modifier.shadow` and zero `Brush.*Gradient`.
- Keep `MaterialShapes` / `RoundedPolygon` / `Morph` inside `ui/expressive/`.
- Keep photo canvases (Viewer and Editor) on the strictly achromatic `#0E0E0E` `SilvrColors.photoMatte`.
- Every dynamic film scheme must maintain WCAG AA (≥ 4.5:1) ink contrast.

### Native Engine (`third_party/negs`)
- Keep Silvr's local modifications documented in [third_party/negs/VENDORED.md](third_party/negs/VENDORED.md)
  so future upstream `negs` upgrades stay a clean three-way merge.
- Add or update Rust unit tests alongside changes in `spektrafilm-io` / `spektrafilm-native`.

### Licensing
- Silvr is licensed under **GPL-3.0-only**. Any third-party code, fonts, icons, or audio added to
  the repository must be GPL-3.0 compatible (or cleanly attributed under a compatible open license
  such as CC0, MIT, Apache-2.0, SIL OFL 1.1, or CC BY-SA 4.0 for data assets) and recorded in
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- Never commit proprietary fonts, non-redistributable sound effects, keystores, or personal files.

## Verification Before Opening a Pull Request

Run the full test and lint suite locally before submitting:

```bash
# Android JVM unit tests (includes DesignLintTest, ColorMatchTest, CaptureCoordinatorTest, RawMergeReplayTest)
./gradlew :app:testDebugUnitTest

# Android Lint (must pass with 0 errors)
./gradlew :app:lintDebug

# Rust engine host tests (when touching third_party/negs)
cargo test --manifest-path third_party/negs/Cargo.toml -p spektrafilm-io -p spektrafilm-native
```

## Commit & Pull Request Style

- Keep commits focused and atomic (`area: concise summary`, e.g. `camera: ...`, `capture: ...`,
  `negs: ...`, `ui: ...`, `docs: ...`, `tools: ...`).
- Clearly state in your PR description what was tested on JVM vs on a physical device (and which
  device/Android version, if applicable).
- For visual UI changes, attach before/after screenshots or Compose Preview renders.
