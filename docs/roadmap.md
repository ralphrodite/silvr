# Roadmap & Known Limitations

## Current Status (`v0.2.0-beta.3`)

Silvr is a working daily-driver Android film camera with:
- Direct Camera2 single RAW, JPEG, RAW HDR burst, and handheld long-exposure capture across physical rear lenses (ultra-wide, main, and `5×`/`10×` telephoto via API 31+ `MultiResolutionImageReader`, standalone OEM IDs, and `setPhysicalCameraId` fallback)
- Shutter-priority film exposure control and calibrated manual/auto white balance
- Vendored `negs` 0.22.1 spectral film engine (90 film/paper profiles, borders, fused Vulkan WGSL compute shaders, and lossless GPU/CPU speedups)
- End-to-end RAW video mode (`.slvraw` 24/30 fps capture + background `ClipDevelopService` → HEVC/AAC MP4)
- MaterialGlass optical chrome + Apple HIG + Material 3 Expressive UI (`DESIGN.md`), darkroom editor, roll grid, contact sheets, and RAW archive
- Android 15–17 ready packaging (16 KB ELF page alignment, APK Signature Scheme v3) with automated 2-PR beta releases and manual stable promotion
- 579+ JVM unit tests (including `CameraLensesTest`, `DesignLintTest`, `ColorMatchTest`, `RawMergeReplayTest`, `CaptureCoordinatorTest`)

## Active Priorities

1. **Broader Android device & multi-lens RAW validation**
   - Validate physical multi-lens RAW (`MultiResolutionImageReader`, `setPhysicalCameraId`, standalone OEM IDs), Camera2 RAW metadata (`ColorMatrix1/2`, `GainMap` opcodes, ISO ranges, high-ISO ISP gain reporting), and Vulkan `wgpu` behaviour across Google Tensor (Pixel Pro), Qualcomm Adreno, Samsung Exynos/Xclipse, and MediaTek devices.
2. **RAW video polish & long-clip verification**
   - Verify 15–30 minute clip thermal behaviour, A/V lip-sync across devices, low-storage auto-stop, and failed-develop retry flows.
3. **Open-licensed mechanical shutter sounds**
   - Source or record authentic CC0 / public-domain mechanical camera shutter & film-wind audio clips for the five film formats (`16 mm`, `Half`, `35 mm`, `120`, `4×5`).
4. **Viewfinder ↔ darkroom colorimetric parity**
   - Continue tightening shadow/highlight exposure and white-balance parity between the live GLES 3.0 viewfinder LUT and final `negs` spectral develop (`ColorMatch`).
5. **Upstream `negs` tracking**
   - Keep `third_party/negs` cleanly synced with upstream `negs` releases while pruning obsolete Android compatibility patches in `tools/build/patch_negs_android.py`.

## Known Limitations

- **Portrait phone layout only:** landscape UI and tablet layouts are not implemented.
- **arm64-v8a only:** `libnegs.so` targets 64-bit ARM (`aarch64-linux-android`).
- **RAW video storage & develop time:** RAW clips require ~7 GB/minute temporarily until background development finishes (the temporary `.slvraw` file is removed after MP4 export).
- **Primary test hardware:** Most on-device validation to date has been on a POCO X7 Pro (Android 16/17, MediaTek / Mali-G720). Community device reports are encouraged.
