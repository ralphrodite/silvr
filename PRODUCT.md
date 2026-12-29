# Product

## Platform

Android (`arm64-v8a`, minSdk 29 / Android 10+, targetSdk 36, portrait phone layout).

## Users

Photographers shooting on Android phones with Camera2 RAW and Vulkan support who want authentic
on-device film development without a desktop darkroom round trip.

Silvr was designed around four real shooting workflows:

- **Daily walk-around:** quick, one-handed shooting in bright or changing light.
- **Low light and night:** dim rooms and night scenes, where Night mode, RAW HDR stacks, and
  handheld long-exposure stacking matter.
- **Trips and events:** extended shooting sessions where background development keeps the shutter
  responsive.
- **Editing at rest:** reviewing the roll and refining film stocks, darkroom adjustments, effects,
  and crops later.

## Product Purpose

Silvr is an open-source film camera for Android. It captures single RAW, RAW HDR bursts, handheld
long-exposure bursts, JPEG, and RAW video clips, and develops every shot directly on the phone
through the spectral [negs](https://github.com/noahhaasis/negs) film engine right after capture.

Success means negs-quality film development and editing on the phone with no desktop round trip, and
a final develop that stays faithful to the viewfinder preview (targeting within ±0.5 EV exposure and
within ΔE 5 daylight colour alignment via `ColorMatch`).

## Positioning

Real spectral film development, not a JPEG filter. `negs` (built on `spektrafilm`'s spectral film
and paper models) develops linear sensor RAW data through a chosen film stock and print paper right
on the device.

## Operating Context

- Portrait phone layout (`minSdk = 29`, `targetSdk = 36`, `arm64-v8a` with 16 KB page alignment & v3 signing, Camera2 `RAW_SENSOR`, Vulkan).
- Primary reference test hardware during development: POCO X7 Pro (Android 16/17, MediaTek / Mali-G720
  Vulkan).
- Core product flow:
  - Load a film stock (with scene-aware film advice).
  - Shoot stills in HDR, Night, RAW, or JPEG across physical rear lenses (ultra-wide, main, and
    telephoto stops up to `5×`/`10×`) with film formats (16 mm, Half, 35 mm, 120, 4×5), shutter
    priority / handheld long-exposure stacking, flash, self-timer, interval shooting, white balance
    presets, exposure compensation, front/back cameras, focus peaking, histogram/zebra meter, grid,
    and level.
  - Record RAW video clips at 24 fps or 30 fps (binned 2048×1536, 4:3 / 16:9 / 1.85:1 / 2.39:1
    cinema aspects) developed frame-by-frame through `negs` in a background foreground service.
  - Browse the roll (viewer, grid grouped by day, contact sheets, favourites), edit (film stock,
    one-tap auto edit, adjustments, halation/grain/border effects, crop/straighten, saved looks,
    batch-apply looks, original comparison), share, and manage the RAW archive.
- Product vocabulary: *film stock, load, shoot, develop, roll, print, contact sheet, look, RAW
  archive*.

## Capabilities and Constraints

- **Capture (`Camera2`):** single RAW, JPEG, RAW HDR burst (0, 0, −2 EV in good light; 0, 0, 0,
  −2 EV in dim light or Night mode), and handheld long-exposure stacks across physical rear lenses
  (`MultiResolutionImageReader` on API 31+ logical multi-cameras, standalone OEM IDs, or
  `setPhysicalCameraId`), merged directly in `negs`.
- **Background film engine:** `negs` runs as a separate arm64 binary (`libnegs.so`) over JSON lines.
  Pending develops are queued in the background with live progress visibility.
- **Honest HDR fallback:** when scene ISO exceeds the RAW HDR ceiling, capture falls back to a
  single RAW frame and surfaces that state clearly in the camera UI.
- **Film & paper catalog:** 90 film and paper profiles from `negs` 0.22.1 (`spektrafilm`, `Fotufilm`,
  and datasheet builds, CC BY-SA 4.0; see `THIRD_PARTY_NOTICES.md`) plus film-border scans.
- **RAW video:** every frame is developed by `negs` just like a still (no LUT-over-processed-video
  mode). Clips record binned 12-bit RAW + PCM audio, develop in the background via
  `ClipDevelopService` into HEVC + AAC MP4, and remove the temporary RAW clip once developed.
- **Performance:** measure capture and merge latency on release (AOT) builds only; debug builds run
  RAW burst alignment and merges roughly 2.6× slower.
- **License:** GPL-3.0-only (matching vendored `negs`), with full notices in
  `THIRD_PARTY_NOTICES.md`.

## Visual Direction

- **MaterialGlass + Material 3 Expressive (`DESIGN.md`):** optical refractive glass controls
  (`app/silvr/glass/`) paired with Apple HIG clarity and a dynamic OKLab dark tonal scheme seeded
  smoothly from the loaded film stock's accent, `onSurface` shutter ring and morphing disc, strictly
  achromatic `#0E0E0E` matte behind photographs, Google Sans Flex typography (`ROND 100`
  display/headline numerals, `tnum` tabular figures), Material Symbols Rounded icons, and zero
  hardware skeuomorphism or drop shadows.
- Package identifier: `app.silvr`.

## Product Principles

1. **The develop is the product.** Every screen serves taking a shot and getting a faithful
   develop of it.
2. **Fast muscle memory.** Optimize capture for speed, one-handed reach, and zero clutter.
3. **Ready in any light.** Equally usable one-handed in harsh sun and in dark night scenes.
4. **Honest state.** Always show the loaded film, the capture mode that will actually run, and what
   is still developing.
5. **Shooting and editing are different moments.** Capture is quick and on the move; editing is
   unhurried and at rest.
