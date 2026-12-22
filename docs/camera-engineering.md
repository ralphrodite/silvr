# Silvr Camera Engineering & Verification Process

Silvr combines two parallel imaging paths that must stay photographically and colorimetrically
aligned—a real-time OpenGL ES viewfinder at preview frame rate and a linear 16-bit DNG + film
emulation darkroom powered by `negs`.

## 1. Dual-Path Pipeline Architecture

| Stage | Live Viewfinder Path | Darkroom Develop Path |
| :--- | :--- | :--- |
| **Sensor Capture** | Direct Camera2 (`CameraController.kt`) preview `SurfaceTexture` stream (hardware YUV/RGB ISP stream) | Direct Camera2 `ImageReader` (`ImageFormat.RAW_SENSOR` DNG + optional JPEG) and single-call `captureBurst` RAW HDR / long-exposure brackets paired by `CaptureCoordinator.kt` |
| **Multi-Frame Merge** | Single live preview frame (`OIS` enabled when supported) | Primary streaming merge in `negs` (`spektrafilm-io/src/raw_merge.rs` via `merge_start` / `merge_frame` / `merge_finish` during capture) with `capture/RawMerge.kt` as the Kotlin fallback: aligns Bayer quads, computes HDR `asked` exposure ratios, rejects ghosts per quad (or adds whole aligned frames for handheld long exposures), accumulates weights, recovers neutral clipped highlights (`AsShotNeutral`), and emits `gainEv` headroom |
| **Lens & Vignette** | Camera2 ISP preview stream | `spektrafilm-io` DNG `OpcodeList2` (`GainMap` lens shading) & `OpcodeList3` (geometric distortion warp) |
| **Color Matrix & WB** | `CameraController.Calibration.ccm(kelvin)` + `CameraColor.correction(rgbFromCamera, ccm)` applied pre-film in `film.frag` | Mired-interpolated DNG `ColorMatrix1/2`, `AsShotNeutral` or `Recipe` (`WhiteBalance.Custom` + Kelvin), daylight `rgbFromCamera` |
| **Film Emulation** | Real-time 3D LUT + fast preview approximation (`LumaAnalyzer` 32-bin histogram, highlight warning overlay, and Tap-to-Focus Assist 2× loupe + gradient edge peaking in `composite.frag`) | Full `negs` GPU/CPU pipeline (tone curve, dye coupler matrix, grain, halation, 120/35mm borders & crop, plus sequential batch re-develop & contact sheet proof rendering) |

## 2. Calibrated 3A & Spatial Consistency

- **Manual White Balance Lock (`CameraController.setWhiteBalance`):**
  - Instead of freezing a stale AWB `lastCcm` matrix, `Calibration.matrix(kelvin)` mired-interpolates the sensor's `SENSOR_COLOR_TRANSFORM1/2` between `SENSOR_REFERENCE_ILLUMINANT1/2`.
  - `Calibration.ccm(kelvin)` calls `CameraColor.rgbFromCamera(matrix(kelvin))` so neutral white rows sum cleanly to `1.0`, drives `COLOR_CORRECTION_TRANSFORM`, and immediately refreshes `renderer.cameraColor`.
  - Unlocking back to auto (`wbKelvin == null`) explicitly sets `CaptureRequest.CONTROL_AWB_MODE_AUTO` and `CaptureRequest.COLOR_CORRECTION_MODE_FAST` in `CameraController.applyWhiteBalance`.
  - At shutter release, `CameraScreen` persists any locked Kelvin into `ShotInfo`'s `Recipe` (`WhiteBalance.Custom`, `temperature = lockedWb.toFloat()`) so the darkroom engine and editor reflect capture intent.
- **Aspect & Mirror Aware Tap-to-Focus (`CameraController.mapViewfinderToSensor`):**
  - Viewfinder taps `[0..1] × [0..1]` are first un-cropped from the active portrait aspect (`ThreeTwo`, `FourThree`, `FiveFour`, `Square`) back onto the 4:3 portrait sensor buffer, then mapped for back (`90°`) vs front (`270°` + horizontal selfie mirror) sensor orientation and mapped through `CameraController.focusRegion` (zoom-aware on the sensor active array) to construct the Camera2 AF/AE `MeteringRectangle`.

## 3. Perceptual QA & Regression Gates

### Host JVM & Engine Gates (zero skipped tests)

Run after every pipeline or UI change:

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug
cargo test --manifest-path third_party/negs/Cargo.toml -p spektrafilm-io -p spektrafilm-native
```

To verify AOT-compiled RAW HDR merge performance on device, build and install the release package
(`./gradlew :app:assembleRelease`).

- **`DesignLintTest`**: Enforces `DESIGN.md` across every Kotlin file under `ui/`: tokens only in
  `Theme.kt` (no raw `.dp`, no numeric `RoundedCornerShape(...)`, no `Color(0x…)` outside
  `Theme.kt`/`FilmPalette.kt`, the 4 dp grid), no drop shadows or gradients,
  `MaterialShapes`/`RoundedPolygon`/`Morph` only in `ui/expressive/`, no `.uppercase()` in the kit,
  photo screens on achromatic `SilvrColors.photoMatte`, Google Sans Flex and Material Symbols
  Rounded, and WCAG AA contrast plus live-amber separation for every film-tinted scheme.
- **`ColorMatchTest`**: Verifies Sharma–Wu–Dalal (2005) $\Delta E_{00}$ precision, ±3 px ZNCC
  spatial registration with 5% ROI border margin, local 5×5 window luminance SSIM, and tonal-zone
  exposure deltas (`shadowEv` for $L^* < 35$, `midtoneEv` for $35 \le L^* \le 70$, `highlightEv` for
  $L^* > 70$).
- **`CameraCalibrationAndMeteringTest`**: Verifies mired matrix interpolation, endpoint clamping,
  neutral-white row-sum conservation across colour temperatures, and tap-to-sensor focus coordinates
  across aspects and front/back cameras.
- **`RawMergeReplayTest`**: Runs always-on synthetic ColorChecker + HDR bracket (`0/-2/+2 EV`) and
  4-frame dim-light stack regressions (checking SNR reduction, highlight recovery past single-frame
  saturation, chromatic ratio stability, and per-quad ghost rejection). Its `replay` merges a real
  burst into `replay/`: the folder in `SILVR_BURST` if set, else the crop checked in under
  `app/src/test/resources/burst-sample/`, else a synthetic bracket. Generate a new anonymized crop
  from a pulled burst with `python -I tools/dev/make_burst_sample.py preview <last-burst> preview.png`
  and `crop <last-burst> app/src/test/resources/burst-sample --x X --y Y`; it preserves merge tags
  and strips GPS, dates, serial numbers, and full-frame opcode lists.
- **`CaptureCoordinatorTest`**: Exercises single shots and RAW HDR bursts through
  `CaptureCoordinator` with `FakeCamera2` delivering callbacks in shuffled, threaded, and faulty
  orders.
- **Engine Rust tests (`spektrafilm-io`, `spektrafilm-native`)**: Cover dim stacks, HDR brackets,
  handheld long exposures, measured ratios, highlight recovery, alignment, unusable frames, damaged
  DNGs, prefetch, and JSON-line `merge_*` commands.
- **On-Device Instrumentation (`app/src/androidTest/`)**: `DeviceServicesAndAssetsTest` and
  `MainActivityLaunchTest` run via `./gradlew connectedDebugAndroidTest`.

### On-Device Parity Target

During controlled WYSIWYG parity captures comparing viewfinder previews against developed outputs:
- `0` `AndroidRuntime:E` crashes or ANRs
- Exposure delta `|ΔEV| <= 0.50`
- Daylight colour alignment `ΔE00 <= 8.0` (targeting `<= 5.0`)
- Structural similarity `SSIM >= 0.70` after ZNCC registration

### Replaying a Real Burst from a Device

The app caches the latest burst in `cache/last-burst/` (`frame-N.dng` + `notes.txt`). With a debug
build installed:

```bash
adb exec-out run-as app.silvr cat cache/last-burst/frame-0.dng > burst/frame-0.dng
# ...pull remaining frames...
SILVR_BURST=burst ./gradlew :app:testDebugUnitTest --tests '*RawMergeReplayTest*'
```
