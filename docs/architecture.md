# Silvr Architecture

Silvr pairs a real-time **OpenGL ES 3.0 viewfinder** with an isolated **Rust + Vulkan spectral film
engine** (`libnegs.so`) so shooting stays responsive while every photo and RAW video frame receives
authentic on-device film development.

## System Overview

```mermaid
flowchart TB
    subgraph AndroidApp["Android App (app.silvr — Kotlin + Jetpack Compose)"]
        Camera["camera/\nCameraController · CaptureCoordinator · RawRecorder"]
        GL["gl/\nViewfinderRenderer · FilmPipeline · VideoEncoder · AacEncoder"]
        Capture["capture/\nDeveloper · RawMerge · ClipDeveloper · ClipDevelopService · Roll"]
        Film["film/\nRecipe · CameraColor · ColorMatch · ExposurePlacement · EditorAutoEdit"]
        Engine["engine/\nNegsEngine (JSON-lines IPC) · NegsCatalog"]
        UI["ui/ & ui/expressive/\nCamera · FilmPicker · Roll · Viewer · Editor · Settings"]
    end

    subgraph NativeEngine["Native Subprocess (libnegs.so — Rust + wgpu Vulkan)"]
        IO["spektrafilm-io\nrawler DNG decode · RAW HDR / Long-Exposure merge · GainMap · Chroma denoise"]
        Core["spektrafilm-core & spektrafilm-model\nSpectral film & print paper emulsion models"]
        GPU["spektrafilm-gpu & spektrafilm-shaders\nWGSL compute shaders (halation, DIR couplers, grain, density LUT)"]
    end

    Camera --> GL
    Camera --> Capture
    Capture --> Film
    Capture --> Engine
    UI --> Camera
    UI --> Capture
    UI --> GL
    Engine <-->|"stdin/stdout JSON lines"| IO
    IO --> Core --> GPU
```

## Package Breakdown

| Package | Responsibilities |
|---|---|
| `app.silvr.camera` | Direct Camera2 session management (`CameraController`), frame/result pairing (`CaptureCoordinator`), shutter-priority & exposure splitting (`ShutterPriority`, `ExposureSplit`, `LongExposure`), self-timer/intervalometer (`CaptureTimer`), RAW binning (`RawBin`), binned `.slvraw` video + PCM audio capture (`RawRecorder`, `AudioClipRecorder`), and storage monitoring (`StorageMonitor`). |
| `app.silvr.capture` | Background still development (`Developer`), Kotlin fallback RAW merge (`RawMerge`), `.slvraw` clip reading & DNG wrapping (`ClipReader`, `ClipDng`, `ClipFrames`), overlapping RAW video frame pipeline & foreground service (`ClipFramePipeline`, `ClipDeveloper`, `ClipDevelopQueue`, `ClipDevelopService`), roll storage & MediaStore gallery sync (`Roll`, `RollBrowser`, `PhotoStore`), and darkroom/archival contact sheets (`ContactSheet`). |
| `app.silvr.engine` | Spawns and supervises `libnegs.so` from `nativeLibraryDir`, unpacks versioned `assets/negs/` data on first launch (fingerprinted via `data.stamp`), manages JSON-lines RPC commands (`merge_*`, `render`, `save`, `release_film_cache`, `invalidate_path`), and loads the 90-profile catalog (`NegsCatalog`). |
| `app.silvr.film` | Domain models for film stocks, formats, recipes, presets, saved looks (`FilmStock`, `Recipe`, `EditPresets`, `RecipeBook`), colorimetric calibration & parity metrics (`CameraColor`, `ColorMatch`, `LabWhiteBalance`, `DisplayExposure`, `ExposurePlacement`), scene-aware recommendations (`SceneStockAdvisor`, `EditorSceneAnalyzer`, `EditorAutoEdit`, `HorizonEstimator`), and viewfinder LUT/border loading (`Lut`, `BorderAssets`). |
| `app.silvr.gl` | Offscreen/onscreen EGL/GLES 3.0 viewfinder renderer (`ViewfinderRenderer`, `FilmPipeline`, `FocusAssist`, `LumaMeter`, `FrameStats`) and hardware MediaCodec HEVC/AAC encoding (`VideoEncoder`, `AacEncoder`, `MuxerGate`). |
| `app.silvr.sound` | Film-format shutter mechanism mapping, split open/close timing, mechanical vibration waveforms (`ShutterVoices`), and low-latency `SoundPool` / `MediaActionSound` playback (`ShutterSounds`, `ShutterRecordings`). |
| `app.silvr.settings` | Jetpack DataStore persistence for camera, viewfinder, saving, video, and sound/haptic preferences (`Settings`). |
| `app.silvr.ui` | Jetpack Compose screens (`CameraScreen`, `CameraDeck`, `CameraPanels`, `CameraState`, `FilmPickerSheet`, `FilmRollGrid`, `ViewerScreen`, `ViewerVideo`, `EditorScreen`, `SettingsScreen`, `RawFilesScreen`, `PermissionGate`) and the Material 3 Expressive component kit (`ui/expressive/`). |

## Native Film Engine IPC (`libnegs.so`)

Android restricts executing native binaries outside `ApplicationInfo.nativeLibraryDir`. Silvr
packages the compiled Rust binary (`spektrafilm-native`) as `jniLibs/arm64-v8a/libnegs.so` with
`useLegacyPackaging = true`, then launches it as a child process in `NegsEngine.kt`:

1. **Process isolation:** Vulkan driver crashes or large RAW decode allocations stay isolated from
   the Android UI process and are automatically restarted on demand.
2. **Streaming burst merge:** During RAW HDR or handheld long-exposure capture, each DNG frame is
   streamed to `libnegs.so` (`merge_start` → `merge_frame` → `merge_finish`) while the burst is
   still being written, pre-decoding the merged result in memory for immediate development.
3. **Overlapped RAW video development:** `ClipFramePipeline` overlaps CPU decode/chroma-denoise of
   frame `N+1` (`prefetch`) with Vulkan film development of frame `N`, writing RGBA8 frames straight
   into the hardware HEVC encoder while `AacEncoder` muxes drift-compensated PCM audio.

See [third_party/negs/VENDORED.md](../third_party/negs/VENDORED.md) for the exact list of local
engine modifications carried over upstream `negs`.

## UI & Design System

Every screen implements **Full Google Material 3 Expressive** per [DESIGN.md](../DESIGN.md):
- Dynamic OKLab dark tonal palettes generated from the active film stock (`FilmPalette.kt` +
  `Theme.kt`).
- Achromatic `#0E0E0E` `SilvrColors.photoMatte` behind all photographs in Viewer and Editor so UI
  colour never biases colour perception.
- Automated architectural enforcement via `DesignLintTest` on every CI run.
