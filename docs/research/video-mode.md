# Is a video mode plausible?

Researched 2026-11-30 by Claude Code (Claude Opus 5.5). Code reading, a read-only
`dumpsys media.camera` and the phone's codec tables (`/vendor/etc/media_codecs_c2.xml`,
`media_codecs_performance.xml`), and web sources. Nothing was built or run on the phone.

**Yes, as a live mode: record what the viewfinder already shows.** The viewfinder already runs a
GPU film stage at camera frame rate ([FilmPipeline.kt](../app/src/main/java/app/silvr/gl/FilmPipeline.kt),
[film.frag](../app/src/main/assets/shaders/film.frag)). It applies negs' own exported film-and-print
LUT, the stock's halation and in-emulsion scatter, and grain sized from the stock's particles and
the film gate, reseeded every frame. A video mode renders that same pass into a hardware encoder's
input surface as well as onto the screen. The phone can carry it: 4K at 30 fps from the camera,
an HEVC encoder rated for 4K60, and 10-bit HLG. negs also ships the real motion-picture chain:
Kodak Vision3 50D, 250D, 200T and 500T, Fujifilm Eterna 500 and Eterna Vivid 500, printed on
Kodak 2383 print film, which [NegsCatalog.kt](../app/src/main/java/app/silvr/engine/NegsCatalog.kt)
already picks for cine stocks (`CINE_DEFAULT_PAPER`).

**No, if you mean a negs develop of every frame.** The full negs chain takes about 1.3 s on the
GPU per 12.6 MP still. At video sizes that's roughly 0.2 s a frame at 1080p and 0.9 s at 4K
(GPU chain only, assuming time scales with pixel count). Live video needs 33 ms. RAW video,
developed with negs afterwards, is possible: the phone advertises RAW at 20 fps at most, but it
delivers full-size RAW at 30 fps on an ordinary Camera2 session, measured while MotionCam Pro
recorded (see "RAW video" below).

**The catch is honesty, not engineering.** Live video starts from the camera's processed stream,
not the RAW: the phone's tone curve, noise reduction and sharpening come first, and then a negs
LUT and modelled grain go over the top. That is the viewfinder's look, and today the viewfinder
and the develop still differ (shadows +0.98 EV and ΔE00 7.3 on a night stack on 2026-11-20,
backlog Now #2).
`PRODUCT.md` positions Silvr as "real film development, not a filter", against apps that lay a
LUT over a JPEG. Live video sits nearer that line than stills do. Whether that's acceptable, and
what to call it, is a product decision for you.

## What the POCO X7 Pro offers for video

Read from the phone on 2026-11-30 (`dumpsys media.camera`, read-only; the camera wasn't opened).
Apps see two cameras, 0 (back) and 1 (front).

| | Back camera (0) | Front camera (1) |
|---|---|---|
| Hardware level | LEVEL_3 | not read |
| Capabilities that matter | `DYNAMIC_RANGE_TEN_BIT`, `STREAM_USE_CASE`, `CONSTRAINED_HIGH_SPEED_VIDEO`, `COLOR_SPACE_PROFILES` | same list |
| AE frame-rate ranges | 14, 15–20, 20, **24**, 14–30, **30** | 10, 15, 15–20, 20, **24**, 10–30, **30** |
| Processed streams | PRIVATE and YUV up to 4096×3072, including **3840×2160 at 33.3 ms (30 fps)** | |
| 10-bit | P010 listed (3840×2160 among them); profiles **HLG10** (recommended), HDR10, HDR10+, Dolby Vision 10-bit OEM | |
| High-speed sessions | 1920×1080 and 1280×720 at 120 fps; 1920×1080 at 240 fps | |
| Stabilisation | video stabilisation off, on, preview stabilisation; OIS off, on | |
| Tone map modes | contrast curve, fast, high quality (no preset, no gamma) | |
| RAW | RAW_SENSOR 4096×3072 only, **50 ms minimum frame duration advertised (20 fps)**, but measured at 30 fps (below) | RAW_SENSOR 2592×1944, 50 ms advertised |

The hardware encoder is `c2.mtk.hevc.encoder` (also `c2.mtk.avc.encoder`). It goes up to
3840×2176, with performance points of 4K at 60 fps and 1080p at 120 fps, measured rates of 55–122
fps at 4K and 147–324 fps at 1080p, bitrates up to 160 Mbps, and the `hlg-editing` and
`hdr-editing` features.

What follows from that:

- **24 and 30 fps, not 60.** The public frame-rate ranges stop at 30. Xiaomi's own camera
  probably reaches 60 through MediaTek vendor tags (`availableHfpsModes`,
  `availableHfpsMaxResolutions` appear in the dump), but they're undocumented and guessing at them
  is fragile. Locked 24 fps is offered, which suits a film look.
- **4K is a stream size the camera offers at 30 fps.** Whether the GPU film pass keeps up at 4K
  for minutes is a different question (below).
- **RAW video: the advertised limit isn't the real one.** MotionCam records RAW frames through
  Camera2 into a losslessly compressed container, then develops them afterwards or live
  ([PetaPixel](https://petapixel.com/2021/12/03/motioncam-app-is-the-first-to-enable-raw-video-on-android-devices/),
  [Play listing](https://play.google.com/store/apps/details?id=com.motioncam.pro),
  [CineD](https://www.cined.com/log-cam-and-raw-cam-bring-open-gate-raw-and-log-video-to-older-iphones-a-skeptical-look/)).
  Every camera device on the POCO, the hidden ones (2–4) included, advertises its RAW stream
  at a 50 ms minimum frame duration (20 fps). The HAL doesn't enforce it. Read from
  `dumpsys media.camera` while the user recorded RAW at 30 fps in MotionCam Pro (2026-11-30,
  22:06):
  - camera **0**, the public back camera Silvr uses, in a NORMAL session with no vendor tricks;
  - two streams: a 1600×1200 SurfaceTexture preview and an ImageReader of **4096×3072
    RAW_SENSOR**, full size, the same pair Silvr's RAW session has;
  - **30.0 fps** delivered: 35 frames in 1.166 s by sensor timestamps, result `frameDuration`
    33.35 ms, `aeTargetFpsRange [30, 30]`, exposure 30.0 ms.

  So Silvr's own session could record RAW at 30 (or 24) fps with a repeating request on both
  streams. The cost is the data rate: about 25 MB a frame, or 755 MB/s at 30 fps (45 GB a
  minute). That's why MotionCam bins and compresses in native code before writing. A 2×2
  Bayer bin to 2048×1536 is 6.3 MB a frame (about 11 GB a minute), and lossless compression
  roughly halves or thirds that.
- **The tone curve problem carries over.** The camera has no sRGB preset curve for the preview
  stream, so `PreviewTone` leaves it on the camera's own curve. A video stream would inherit that.

## What Silvr already has

- **The film pass.** `FilmPipeline.render` takes an external camera texture. It applies the
  preview→develop colour correction (`CameraColor`), exposure, the stock's scatter, three-bounce
  halation blurred at reduced resolution, and binomial grain in negative density, then the 33³
  LUT. `LutCache.negs` exports that LUT from negs for every stock on its paper. The comment there
  says it "matches what develops", with grain and halation left to the shader.
- **Grain that already behaves like motion-picture film.** Grain is computed from pixel pitch
  (`pixelPitchUm` from the film gate and output size), so a smaller gate reads as coarser grain
  at the same output size. The viewfinder passes `cameraFrames` as the seed, so the grain changes
  every frame, as it does on a projected print. A video mode would set the gate to the format
  being imitated, for example about 5.8 mm for Super 8, 10.3 mm for 16 mm and 24.9 mm for Super 35.
- **The viewfinder loop.** [ViewfinderRenderer.kt](../app/src/main/java/app/silvr/gl/ViewfinderRenderer.kt)
  owns the GL thread, a 1440×1080 `SurfaceTexture` from the camera, a film render capped at 1600
  px on the long side, and a thermal step-down (`quality` 0.85 at moderate, 0.65 at severe, set in
  `MainActivity`). At most 1600×1200 (about 1.9 MP) at 30 camera frames a second, that's up to
  58 MP/s through the film shader. 1080p video is about 62 MP/s, so recording 1080p while showing the screen as a
  downscale of the recorded frame costs the GPU about what the viewfinder costs now. 4K is about
  249 MP/s, roughly 4.3 times as much.
- **The motion-picture stocks** listed above, already in the catalog, the stock advisor and
  `TUNGSTEN_STOCK_IDS`.

## Three ways to do it

### A. Live film video (recommended to try first)

One camera stream feeds the GL thread, and the GL thread feeds both the screen and the encoder.

1. **Camera session.** One PRIVATE `SurfaceTexture` output at the video size (1920×1080 or
   3840×2160), `TEMPLATE_RECORD`, a locked range (`[24, 24]` or `[30, 30]`), video stabilisation
   on, and `NOISE_REDUCTION_MODE` and `EDGE_MODE` kept low so the ISP's smoothing and sharpening
   don't fight the grain. No RAW or JPEG readers. A single stream sits inside every guaranteed
   stream combination.
2. **Render once per camera frame.** Today's loop renders on the display's vsync when a frame is
   waiting. Recording needs exactly one film render per camera frame, stamped with
   `SurfaceTexture.getTimestamp()` through `eglPresentationTimeANDROID`. The film pass renders
   into an offscreen target at the video size, which is then drawn to two EGL window surfaces:
   the encoder's input surface and the viewfinder, scaled down.
3. **Encode.** The simplest route is `MediaRecorder` with `VideoSource.SURFACE` (HEVC + AAC, muxed
   to MP4, SDR). For more control, use `MediaCodec.createInputSurface()` with `AudioRecord` and
   `MediaMuxer`, the way Android's Camera2Video sample does
   ([HDR video capture](https://developer.android.com/media/camera/camera2/hdr-video-capture)).
   Silvr left CameraX for Camera2, so CameraX's `CameraEffect` and Media3 effect adapters don't
   apply.
4. **Keep frames over resolution when hot.** The encoder's size can't change mid-clip, but the
   film pass can render at a lower internal scale and upscale into the encoder surface, as
   `quality` does for the viewfinder now.

Cost and risk:

- **GPU and heat at 4K are unmeasured.** The film shader does about five hashed Gaussian samples,
  up to nine scatter taps and one 3D LUT fetch per pixel, plus halation at reduced resolution.
  That's light per frame, but the camera, ISP, encoder and GPU all run together for minutes. The
  backlog already measured heat costing about 20% on stills (`docs/plan-refine.md`, removed
  2026-12-02, in git history). Start at
  1080p.
- **The bigger work is the roll, not the film pass.** The roll, viewer, editor, contact sheets,
  share and storage all assume photos: video needs thumbnails, playback (a Media3 ExoPlayer
  dependency), a duration display, the `RECORD_AUDIO` permission if it records sound, and storage.
  HEVC at about 20 Mbps is about 150 MB a minute at 1080p, and 4K at about 50 Mbps is about
  375 MB a minute.
- **The UI needs a plan before it's built.** A mode switch, a record button, a timer and a
  frame-rate choice are new UI direction, which `AGENTS.md` says to show and get approved first.

### B. Live, with a 10-bit HLG source (phase 2 of A)

HLG's camera curve is scene-referred: a fixed gamma-plus-log curve whose inverse returns light
proportional to the scene ([colour-science](https://colour.readthedocs.io/en/latest/generated/colour.models.oetf_inverse_BT2100_HLG.html),
[ITU-R BT.2390](https://www.itu.int/dms_pub/itu-r/opb/rep/R-REP-BT.2390-8-2020-PDF-E.pdf)). Asking
the camera for an HLG10 stream (`OutputConfiguration.setDynamicRangeProfile`) and undoing HLG in
the shader would give the film pass something much closer to the linear scene negs expects than
the SDR stream with the phone's curve. The output stays SDR, because a film print is SDR.

Unknowns, each a phone check:

- Whether the POCO's ISP adds local tone mapping to its HLG stream. If it does, the inverse curve
  doesn't get the scene back.
- Whether a 10-bit external texture keeps its precision when sampled through
  `samplerExternalOES` on the Mali-G720.
- Whether HLG beats the SDR stream against a RAW develop of the same scene. The existing
  `ColorMatch` comparison (`viewfinder → develop`) can measure that.

If HLG does come back close to linear, the same trick might fix the stills viewfinder's tone
curve gap (backlog Now #2) without the sRGB preset the POCO lacks. That alone could make the
experiment worth running.

### C. Record clean, develop with negs afterwards (later, maybe)

Record HLG10 HEVC without the film, then develop a clip through the full negs chain after the
fact, like a roll going to the lab. That would be true negs, with DIR couplers and the spectral
print, matching the stills promise. The cost: about 300 frames per 10 s at 30 fps. At the scaled
estimates above that's a minute or more of GPU time per 10 s at 1080p and over four minutes at
4K, before decoding, encoding and per-frame overhead, competing with stills develops. negs would
also need a video path: today every request is a file in and a file out over JSON lines. A frame
stream that keeps the film chain loaded is engine work. This only makes sense for short clips
the user picks in the editor.

## Phone results

Measured with the adb-only test build (`docs/plan-video-test.md`, `313cd1e` installed as
`fastRelease`), back camera, Kodak Vision3 500T on 2383, propped facing a dim indoor desk
(about 1/30 s, ISO 900–1200).

**Before any run (2026-11-30, from the start-up logs):**

- `EGL_RECORDABLE_ANDROID` config: available (`recordable=true`), so encoder surfaces are safe.
- `GL_EXT_YUV_target`: present, so test 2's raw Y′CbCr reading (`hlg-yuv`) can run.
- `GL_EXT_disjoint_timer_query`: **absent** on the Mali-G720 driver, so there's no GPU time per
  frame. The logs give render-thread time, which doesn't include the GPU's work unless a
  swap blocks. Dropped frames and the encoder keeping pace are the real signal that the GPU
  finished in time.
- The camera accepted the video session at once: 1920×1080 with the video-record use case,
  `c2.mtk.hevc.encoder`.

**Run 1: 1080p30, film on, 5 minutes (21:50–21:55). Passed.**

| | Result | Pass criterion |
|---|---|---|
| Frames | 9,000 from the camera, 8,999 encoded | |
| Dropped | 6 (0.1%): 5 while the session started, 1 at 199 s | ≤ 0.5% |
| Render thread | p50 4.6 ms, p99 14.0 ms for the run; one second (107 s) had p99 29.6 ms | p99 < 25 ms |
| Thermal status | 0 throughout (headroom 0.4, unchanged) | never past MODERATE |
| Battery | 38.8 → 39.3 °C | |
| Bitrate | 19.8 Mbps average (asked 20); the clip is 744 MB | |

The file finished cleanly and the normal RAW session came back. The viewfinder showed the
recorded frame upright, letterboxed 9:16, with grain. The conditions were harsher than daily
use: the phone was charging from the PC at 31% and started at 38.8 °C, not cool. The clip hasn't
been watched yet. The PC's drive had 932 MB free, too little to pull it, so it stays on the
phone at `/sdcard/Android/data/app.silvr/files/video-test/`, with a copy in the gallery at
`Movies/Silvr/`. The gallery reads it as 1920×1080, 299.9 s, rotation 90°, so it plays upright.

**Run 2: RAW recording, 30 fps, 60 s (2026-12-01, 01:05–01:06). Passed.** Test 3 of the plan,
on build `85bc508`: Silvr's own RAW session, every full-size frame binned 2×2 to 2048×1536,
packed to 10 bits on four Kotlin worker threads, and written to one file. Phone charging at 56%,
battery 38.7 °C at the start, facing a very dark scene (ISO about 12,800).

| | Result | Pass criterion |
|---|---|---|
| Frames | 1,799 from the camera (60 s × 30), 1,794 written | |
| Lost | 1 (0.1%): one frame dropped while all four workers were busy, at 56 s; none skipped by the sensor, none because the writer was behind | ≤ 0.5% |
| Work per frame | p50 18.6 ms, p99 57.7 ms (one second peaked at 145.6 ms) against 133 ms per worker | |
| Writer | backlog never above 1 frame; 112.7 MB/s average, about 119 MB/s steady; 7.1 GB for the minute | backlog doesn't grow |
| Heat | thermal status 0 throughout; battery 38.7 → 37.7 °C | never past MODERATE |

The other four of the 1,799 frames arrived after the stop, once the recorder had stopped
taking frames. The first 24 MB pulled to the PC hold frames 0–5, exactly 33.30 ms apart, and
`tools/slvraw_frame.py` shows the scene (the laptop keyboard), noisy as the light demanded.
Frames are stored slightly out of order, since workers finish in their own order; each carries
its index and timestamp. One binning thread at 18.6 ms a frame would almost keep up alone, so
**Kotlin is fast enough; native code isn't needed for capture.** The clip was deleted afterwards.

So RAW video at 30 fps, developed by negs afterwards, works on the capture side. Still open:
developing the frames (negs takes one file per request today, and a frame needs colour
metadata that the test file doesn't carry yet), a full-resolution option, storage (7 GB a
minute), and a cool, unplugged repeat.

**Run 3: one recorded frame developed by negs (2026-12-01, 01:12).** Works end to end.
`tools/slvraw_to_dng.py` wrote frame 3 of run 2's clip as a DNG. It takes the POCO's colour
tags (colour and forward matrices, illuminants, orientation) from the checked-in Silvr burst
DNG, and the white balance from a grey-world estimate of the frame. The phone's own
`libnegs.so` developed it, run from adb's shell with the film data pushed to
`/data/local/tmp/silvr-negs/`, on the GPU (`wgpu (GPU)`), on Kodak Vision3 500T printed on
Kodak 2383, Super 35 grain (24.9 mm), with Silvr's RAW settings except auto exposure on.

- **Time per frame at 2048×1536:** about 0.77 s to render warm (decode from the DNG about
  170 ms, film process about 480 ms, pipeline about 85 ms) plus about 0.04 s to save a JPEG.
  The first render in a session takes 1.4–1.9 s. So a 10 s clip at 30 fps takes about
  4 minutes to develop, and a minute about 24. The 0.5 s estimate above was optimistic.
- **Look: not judged.** The frame averaged 2.6 code values above black, about 5 stops under,
  because the RAW test locks 30 fps (exposure at most 33 ms) in a dark room and the ISP's
  extra gain isn't in the RAW. Auto exposure lifted mostly noise, and the shadows went magenta,
  the toe effect `docs/research-film-look.md` describes. A look test needs a well-lit recording.
- **What a real develop needs that the test clip lacks:** per-frame exposure time, ISO and any
  gain past the RAW's range (so exposure can be set instead of guessed), the frame's white
  balance (`AsShotNeutral` from the capture result), and the lens-shading map. With those,
  frames could be written as DNGs, or better fed to negs directly, which would also save the
  decode time.

**Run 4: a well-lit RAW clip with per-frame metadata, developed by negs (2026-12-01, 01:24).
Works.** Build `57bdcab` (clip format v2). 10 s of `raw30` pointed at a laptop screen (desktop
wallpaper of animal stickers, 1/60 s at ISO 89 in the viewfinder): 299 frames, none lost, 296
written, every one with its metadata (20.0 ms at ISO 110, no boost, the sensor's neutral
`[0.426, 1, 0.705]`, a 17×17 lens-shading map). Frame 3 went through `tools/slvraw_to_dng.py`
(its own white balance, exposure and ISO tags, and a GainMap) and the phone's negs, with Silvr's
RAW settings and its fixed exposure (0.70 EV; auto exposure off), lens correction active:

- **Vision3 500T on 2383 (Super 35 gate):** cinema contrast with near-black shadows
  (1st-percentile luma 1.3 of 255) and a warm cast. That's the tungsten-balanced stock under
  daylight-white light without an 85 filter, which Silvr's stills develop would show too: only the
  stock advice and the auto edit use the tungsten flag.
- **Portra 400 on Portra Endura (35 mm gate):** neutral to slightly cool, lifted shadows
  (1st percentile 14.7), gentler contrast.
- Fine detail (fur, lettering, icon edges) holds at 2048×1536, and the grain reads as grain. The
  render took 1.8 s cold, 0.64 s for the second stock with the decode reused.

So RAW video at 30 fps, developed through negs with each frame's own metadata, works end to end
on this phone, with the frames converted on the PC so far. What's left to make it a feature: the
develop on the phone (negs taking the clip's frames directly instead of DNG files), a full-size
option, storage (7 GB a minute binned), and the product questions in "Recommendation".

**Run 5: two seconds of RAW video developed by negs into an MP4 (2026-12-01, 01:33).** A
3-second `raw30` pan across the laptop: 147 frames written, none lost, all with metadata (frame 0:
30 ms at ISO 1072). `tools/slvraw_clip.py` developed the first 60 frames on the phone's negs on
Vision3 500T and 2383 with each frame's own exposure, white balance and lens correction, in
44.5 s (median 664 ms a frame warm). It shifted them back, cropped, turned them upright and
encoded a 2.0 s, 30 fps, 1080×1448 H.264 clip (10.4 MB). The clip looks like motion-picture
film, with real motion blur from 30 ms exposures at 30 fps.

- **negs' grain is frozen across frames.** Its GPU grain is seeded with a fixed `base_seed: 0`
  (`spektrafilm-model/src/grain.rs`), and its shader notes that the same seed and image size
  reproduce the same pattern. So every frame of a sequence gets identical grain, like dust on
  the lens. For this run each frame was shifted by a random even offset before the develop
  (`tools/slvraw_to_dng.py --offset`, padding by reflection to keep the CFA pattern, with the
  GainMap moved to match) and shifted back after it. Consecutive frames' fine detail then
  correlates at −0.001, where identical grain would give 1.0. **Fixed in negs since (`6d26f20`):**
  `film_render.grain.seed` (default 0) picks the pattern, on the GPU and the CPU. Checked on the
  phone with an engine built from it: seed 0 reproduces the old engine's JPEG byte for byte, and
  on a flat grey frame seeds 0, 1 and 2 give grain with the same mean and spread and no
  correlation (±0.001). `tools/slvraw_clip.py` now gives each frame its own seed; `--grain shift`
  keeps the workaround for older engines. The glare stage also has a fixed seed (42); it's
  subtle.
- The live GPU film pass (test 1) already varies its grain per frame (`frameSeed`).

**Run 6: a RAW clip developed entirely on the phone (2026-12-01, 02:33–02:36).** Build `9749a6a`
(clip format v3 with the camera's colour data, the Kotlin DNG writer, the clip develop) with the
engine from `6d26f20`. 5 s of `raw30` held in landscape at the laptop: 148 frames written, none
lost, 147 with metadata. Then `--es silvr.video develop --es silvr.film cinestill_800t` (printed on
Portra Endura, negs' pairing for it):

- **148 of 148 frames in 163.5 s, 1.10 s a frame** (DNG 55 ms, negs median 939 ms, encode
  62 ms). That's slower than the 0.66 s from adb's shell, because inside the app the engine runs
  at nice 2 with two cores kept for the UI. So 10 s of video takes about 5.5 minutes.
- The result is a 4.93 s HEVC MP4 at the real sensor timing (30.03 fps average), 2048×1536
  (landscape, as held: orientation 3 in the clip), 31 Mbps, 19.3 MB, saved to `Movies/Silvr/`
  through MediaStore.
- **The same as the PC path:** frame 3 written as a DNG by `tools/slvraw_to_dng.py` and developed
  with the same settings and seed matches the phone's video frame 3 at PSNR 36.2 dB, with average
  colour within 1.5 levels. Their fine detail correlates at 0.79, against 0.30 with the phone's
  frame 4, so the grain pattern is the same: the phone wrote the same DNG and used the same seed.
  The rest is the HEVC encode and the RGB-to-YUV round trip.
- The clip's colour data is the camera's own: colour matrix 1 [0.6668, −0.1589, …], forward
  matrix and identity calibration, as in Silvr's stills DNGs; illuminants 21 and 17.

**Run 7: `raw24` capture for 60 s + on-phone develop (2026-12-01, 23:16–23:20). Passed.**
Step 0 gate for `docs/plan-video-mode.md`, run on the installed `fastRelease` build (engine
`6d26f20`), phone charging at 72%, battery 37.7 °C, thermal 0, indoor light:

| | Result | Pass criterion |
|---|---|---|
| Frames | 1,442 from the camera (60.7 s), 1,438 written (1 without metadata) | |
| Lost | 1 (0.1%): 1 sensor skip, 0 busy drops, 0 writer-behind drops | ≤ 0.5% |
| Cadence (`slvraw_frame.py`, first 6 frames) | median 41.61 ms, min 41.61 ms, max 41.61 ms (**24.03 fps** exact); 40.02 ms exposure, ISO ~2348, 17×17 lens-shading map | locked 24 fps |
| Work per frame | p50 21.3 ms, p99 43.8 ms | |
| Writer | max backlog 0; 93.2 MB/s average; **5.66 GB** (`5,661,183,324` bytes) | backlog doesn't grow |
| Heat | thermal status 0 throughout; battery 37.7 → 37.7 °C | never past MODERATE |

- **Confirmed `StorageManager.getAllocatableBytes` stall:** recording start stalled **6.39 s**
  after session bind and one logger poll stalled **2.5 s** on `TestTelemetry.freeBytes`. Step 1
  replaces it with `StatFs.availableBytes`.
- **Develop (`kodak_vision3_500t`, partial 116 frames):** stopped cleanly when Silvr went to
  background after ~2 min (~1.05 s/frame), publishing `SILVR_RAW_raw24-20261201-231605-kodak_vision3_500t.mp4`
  (`4.827 s`, **24.03 fps**, `1536×2048` upright, `18.92 MB` / 31.4 Mbps). Sustained 15–30 min
  thermal and `negs-0.21` `release_film_cache` memory check deferred until Step 2's foreground
  service is built. The 5.66 GB `.slvraw` clip was deleted afterwards.

**Run 8: the faster clip develop, measured (2026-12-03, 09:20–09:36).** Step 0 of
`docs/plan-faster-clip-develop.md`, on a release build of `1c441b9` with its `android` engine,
driven over adb. Phone charging at 90–92%, battery 37.4–38.7 °C, thermal status 0 in every run.
One 15 s `raw24` clip of a dim indoor scene: 353 frames from the camera, 349 written, none lost,
89.5 MB/s, 1.37 GB. Each develop used `kodak_vision3_500t` on `kodak_2383`, 1536×2048 upright,
no sound (the adb recording has none). Runs 1–5 ran on the Roll grid, run 6 on the camera screen:

| Develop | Frames | A frame | negs answer (median) | negs' own split (median) |
|---|---|---|---|---|
| 1. One at a time (`silvr.overlap false`) | 120 | **0.64 s** (76.5 s) | 561 ms | decode with denoise 174, GPU chain 368, write 11 ms |
| 2. Step 1 alone (`silvr.prefetch false`) | 120 | **0.57 s** (68.2 s) | 558 ms | the same |
| 3. Steps 1 + 2 | 120 | **0.40 s** (48.5 s) | 396 ms | decode 5 (119 of 120 decoded ahead), GPU chain 375, write 12 ms |
| 4. Steps 1 + 2, GPU stages profiled | 24 | 0.65 s | 572 ms | see below |
| 5. Steps 1 + 2, the whole clip | 349 | **0.40 s** (140.6 s, 2.3 min) | 394 ms | GPU chain 369 ms in the first 50 frames, 377 in the last 50 |
| 6. Steps 1 + 2 on the camera screen | 120 | **0.60 s** (72.4 s) | 593 ms | decode 6, GPU chain 566, write 13 ms |

- **The same frames:** each frame's RGBA CRC (`silvr.checksum`) matches between develops 1, 2,
  3 and 6, for all 120 frames.
- **1.6× faster:** 0.64 s to 0.40 s a frame off screen. Step 1 alone saves 11%; Step 2 is most of
  it. A frame now takes as long as negs' GPU chain plus about 20 ms: writing the DNGs and
  encoding are hidden, and so is the decode. A 15 s clip takes 2.3 min instead of 3.7 min.
- **No slowdown over the whole clip:** the four quarters of develop 5 took 389, 397, 394 and
  396 ms a frame; the battery went from 37.8 to 38.4 °C.
- **The viewfinder costs about 190 ms a frame** of GPU time: the chain takes 566 ms on the
  camera screen against 375 off it.
- **GPU stages for a 2048×1536 frame** (develop 4, median of frames 2–24, negs 0.21): grain 123,
  halation 71, DIR couplers 43, front 28.5, scan spectral 17.5, print spectral 16.8, unsharp
  16.4, log10 density 14.3, glare 13.9, print density 11.3, gamut 7.7, upload 7.3, highlight
  boost 4.7, post scan 4.5 ms; 374 ms in all, which matches the unprofiled chain (375 ms). Each
  stage takes about a quarter of its time on a 12.5 MP still (`docs/backlog.md`, negs 0.21.0),
  so a clip frame costs what its pixels cost. Profiling waits after every stage, so the next
  frame's decode can't overlap it: develop 4's time a frame isn't a throughput figure.
- The earlier 0.89 s a frame came from other clips, builds and screens (run 6, the 2026-12-02
  phone pass). This run's comparison is one clip, one build, back to back.
- Not checked here: a clip through the production path (the queue and its `mediaProcessing`
  service, Silvr in the background, with sound) and a 10-minute develop for heat.
- Left on the phone: the six test MP4s in `Movies/Silvr` and the clip
  (`raw-test/raw24-20261203-092115.slvraw`).

**Run 9: three same-pixel speed-ups, Step 3's pool and the background develop (2026-12-03,
17:07–17:34).** Release build of `4c32b36` (`docs/plan-faster-clip-develop.md`, "Next"), driven
over adb with `tools/clip-develop-run.sh`. USB powered, battery 55–59%, 36.1–39.6 °C, thermal
status 0 throughout. Runs 1–4 and 7 on the Roll grid with run 8's clip; run 5 a new clip:

| Develop | Frames | Frame period (median) | negs' GPU chain (median) |
|---|---|---|---|
| 1. 500T, checksums | 120 | **366 ms** (run 8: 395) | 347 ms |
| 2. 500T, GPU stages profiled | 24 | (profiled) | see below |
| 3. 500T, pool 64 MiB, then 256, 256, 64 | 120 each | 369, 365, 361, 372 ms | 349, 343, 340, 349 ms |
| 5. Vision3 50D, 10.26 mm gate, recorded in Video mode (70 s, sound), developed by the queue, Silvr in the background, screen off | 1687 | **390 ms** (11 min 2 s) | 365 ms |
| 7. Vision3 50D, 10.26 mm gate, run 8's clip, in front | 120 | 369 ms | 347 ms |

- **The same pixels on the phone:** every frame of develops 1, 3 (all four) matches run 8's CRC
  (`docs/clip-develop-reference-crcs.txt`), 120 of 120 each; the 500T MP4s are byte-for-byte the
  same size.
- **29 ms a frame saved (7%):** 395 to 366 ms. By stage (develop 2 against run 8's develop 4,
  medians of frames 2–24): glare 13.9 → 3.9, log10 density 14.3 → 10.0, print density 11.3 →
  7.1, DIR couplers 43.1 → 39.4, front 28.5 → 27.4 ms. So glare's cache saved about 10 ms and
  the density walk about 12 ms (three lookups); the front change saved nothing measurable
  (the unchanged stages moved 1–2 ms between the two runs too) and was undone (`534ecdc`).
- **Step 3's pool:** a 256 MiB pool that keeps a frame's buffers saves about 7 ms a frame
  (361–365 against 369–372 ms), under the plan's 20 ms gate.
- **The background develop is steady:** each minute of develop 5 took 388–393 ms a frame, no
  throttling, battery at most 39.6 °C. negs moves with the app: its cgroup is the app's
  (`/apps/uid_10493/pid_22577`), so Android moved it from `top-app` to `foreground` with Silvr
  when the screen went off.
- **The background costs about 5%:** the same film and gate in front take 369 ms (GPU chain 347)
  against 390 ms (365) in the background. Develop 5 also encoded sound and was a different clip,
  so not all of it is the background's.
- Afterwards, at the user's decision: the seven test MP4s deleted, develop 5's clip deleted in
  Silvr (its MP4 went to the system trash). Run 8's six MP4s were already gone. Left on the
  phone: run 8's raw clip, and the release build of `4c32b36` (which still has the front change
  that `534ecdc` undid; the pixels are the same).

Not run yet: 1080p24 (30 s), 2160p30 with and without film, test 2 (HLG), and a 15–30 min
background develop thermal check (run 9's was 11 min).

## Recommendation

**Decided (the user, 2026-12-01, after run 6):** RAW video only, developed in the background
after shooting, the RAW deleted once developed, cinema stocks first. Live film video won't ship
(`PRODUCT.md`, `docs/plan-raw-video-develop.md`). The recommendation below is the one from before
the runs.

1. **Decide the product question first.** Does a live film video mode fit "the develop is the
   product"? If it does, it needs an honest name that sets it apart from developed stills.
2. **Then a measurement build, no UI** (adb-triggered, like the existing `debug.silvr.*`
   switches). Record five minutes at 1080p and at 4K through the film pass, and log GPU frame
   time, dropped frames and thermal status. In the same build, request an HLG10 stream and
   compare it with a RAW develop through `ColorMatch`.
3. **If those pass, build A at 1080p, 24 and 30 fps, SDR HEVC with sound**, using the
   motion-picture stocks on 2383 and the existing film formats extended to cine gates. Add 4K and
   the HLG source (B) when the measurements support them. Leave C until A is in daily use.

## Sources

- Android, [HDR video capture](https://developer.android.com/media/camera/camera2/hdr-video-capture):
  HLG10 required on 10-bit Android 13+ devices, `setDynamicRangeProfile`, `createInputSurface`,
  and the Camera2Video sample.
- Lux, [Introducing Kino](https://lux.camera/introducing-kino-pro-video-camera), and
  [RedShark's review](https://www.redsharknews.com/lux-optics-kino-camera-app-review-for-iphone):
  the closest comparison, an iPhone video app from Halide's makers that bakes a LUT grade into the
  recording, with the option to keep ungraded Apple Log.
- [PetaPixel on MotionCam](https://petapixel.com/2021/12/03/motioncam-app-is-the-first-to-enable-raw-video-on-android-devices/)
  and its [Play listing](https://play.google.com/store/apps/details?id=com.motioncam.pro): RAW
  video on Android depends on a fast Camera2 RAW stream.
- [colour-science, inverse HLG OETF](https://colour.readthedocs.io/en/latest/generated/colour.models.oetf_inverse_BT2100_HLG.html)
  and [ITU-R BT.2390-8](https://www.itu.int/dms_pub/itu-r/opb/rep/R-REP-BT.2390-8-2020-PDF-E.pdf):
  HLG is scene-referred.
- [CameraX 1.4 and Media3 effects](https://android-developers.googleblog.com/2024/12/whats-new-in-camerax-140-and-jetpack-compose-support.html):
  the CameraX route, not usable as long as Silvr is on Camera2.
- In the repository: the GPU chain timing (`docs/backlog.md`, Later, about 1.3 s), heat costing
  about 20% (`docs/plan-refine.md`, in git history), and the viewfinder→develop gap (`docs/backlog.md`, Now #2).
