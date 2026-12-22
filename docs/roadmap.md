# Roadmap & Known Limitations

## Current Status (`v0.1.0`)

Silvr is a working daily-driver Android film camera with:
- Direct Camera2 single RAW, JPEG, RAW HDR burst, and handheld long-exposure capture
- Shutter-priority film exposure control and calibrated manual/auto white balance
- Vendored `negs` 0.21 spectral film engine (90 film/paper profiles, borders, Vulkan GPU compute)
- End-to-end RAW video mode (`.slvraw` 24/30 fps capture + background `ClipDevelopService` → HEVC/AAC MP4)
- Full Material 3 Expressive UI (`DESIGN.md`), darkroom editor, roll grid, contact sheets, and RAW archive
- 500+ JVM unit tests (including `DesignLintTest`, `ColorMatchTest`, `RawMergeReplayTest`, `CaptureCoordinatorTest`)

## Active Priorities

1. **Broader Android device compatibility**
   - Validate Camera2 RAW metadata (`ColorMatrix1/2`, `GainMap` opcodes, ISO ranges, high-ISO ISP gain reporting) and Vulkan `wgpu` behaviour across Qualcomm Adreno, Samsung Exynos/Xclipse, Google Tensor, and additional MediaTek devices.
2. **RAW video polish & long-clip verification**
   - Verify 15–30 minute clip thermal behaviour, A/V lip-sync across devices, low-storage auto-stop, and failed-develop retry flows.
   - Explore further same-pixel GPU shader optimizations documented in [docs/research/clip-develop-speedups.md](research/clip-develop-speedups.md).
3. **Open-licensed mechanical shutter sounds**
   - Source or record authentic CC0 / public-domain mechanical camera shutter & film-wind audio clips for the five film formats (`16 mm`, `Half`, `35 mm`, `120`, `4×5`).
4. **Viewfinder ↔ darkroom colorimetric parity**
   - Continue tightening shadow/highlight exposure and white-balance parity between the live GLES 3.0 viewfinder LUT and final `negs` spectral develop (`ColorMatch`).
5. **Upstream `negs` tracking**
   - Keep `third_party/negs` cleanly synced with upstream `negs` releases while pruning obsolete Android compatibility patches in `tools/build/patch_negs_android.py`.

## Known Limitations

- **Portrait phone layout only:** landscape UI and tablet layouts are not implemented.
- **arm64-v8a only:** `libnegs.so` targets 64-bit ARM (`aarch64-linux-android`).
- **RAW video storage & develop time:** RAW clips require ~7 GB/minute temporarily until background development finishes (the temporary `.slvraw` file is removed after MP4 export). Development runs at roughly ~0.4 s per frame on reference hardware (Mali-G720).
- **Primary test hardware:** Most on-device validation to date has been on a POCO X7 Pro (Android 16, MediaTek / Mali-G720). Community device reports are encouraged.
