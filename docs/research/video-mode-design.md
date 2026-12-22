# Plan: Silvr's video mode

**Status (2026-12-02):** Step 0 (the raw24 phone gate) passed. Step 2A (`7b64849`) and Step 2B
(`e89c83b`) are built on `video-mode`, with two review fixes (`19e3343`: landscape-only aspects
keep the recorded orientation; `3a8b274`: a recording waits for a still under way). **The backend
is built** (Steps 2C–2E, unit-tested) and merged into `video-mode` from
`claude/video-backend-0fa829` in `b051e76`, on the user's OK (2026-12-02):

- 2C, clip records in the roll: `1ab5d3c`.
- 2D, the develop pipeline: `fb8ab3d` (negs film cache, RGBA8 frames), `0f7dc89` (encoder into
  the gallery descriptor with AAC), `c82c83d` (the mic's drift), `e0cddd5` (the clip developer).
- 2E, the queue and its service: `eb9e804` (recording start/stop races), `19008c6` (the storage
  reserve counts clips still to develop), `d61826a` (`ClipDevelopQueue`), `ff7149b` (wiring),
  `005b3c6` (`ClipDevelopService`), `a703a2e` (starting it).
- Fixes from Antigravity's reviews of 2C–2D (`9a2f52a`, `c3842be`, `094a837`) and of 2E
  (`9835594`, `5037a37`, `cc0adda`), and from its review of those fixes (`646c5b8`, `1af21ac`,
  `758d315`).

**Step 3, the UI, is built** from the spec below (unit-tested, lint-clean, previews rendered and
checked against this spec) and merged into `video-mode` from
`claude/video-ui` on the user's OK (2026-12-02, a fast-forward to `6f1490c`):

- The camera: `9806062` (matte geometry, with the sideways decision), `a23d3bb` (deck, top
  controls, recording state), `27b662c` (video controls sheet, Cinema-first film picker),
  `21cc4b4` (switching to Video, recording, permissions, the newest clip on `LastShotButton`),
  `b0f2bd7` (tests and previews), `d6b2672` and `46d12d7` (a compile fix and two lint warnings).
- The roll and Viewer: `86b3d99` (Media3 1.11.1), `b3717c5` (Retry, clip events, clip thumbnails,
  clips out of the editor), `a8eef61` (develop ring, indicator, toolbar states), `e86571e` (the
  Clips filter, clip tiles, batch rules), `945c248` (clip Details, and the trashed-photo Details
  fixes from backlog Next #10), `617df8f` (playback, developing and failed states, clip actions),
  `6a49fcc` (tests and previews), `20b6ec9` (pointer isolation and player lifecycle).
- After the merge, on the user's OK: `4d3f324` (the `volume_off` Material Symbol for the mute
  button).

Step 4's core path passed on the phone on 2026-12-02 (fixing `580356b` and `0696930`; see the
phone pass block under Step 4 below). The remaining in-hand checks are listed there.

Originally written 2026-12-01 by Claude Code (Claude Opus 5.5) as a design brief before any UI code
(`AGENTS.md`: show a plan or variations before a new UI direction or a big feature). **Audited and
reconciled 2026-12-01 by Antigravity** against the live Full Google Material 3 Expressive UI on
`ui-m3-expressive` (synced directly with the active UI rebuild session, including its collapsed
`FilmTriggerPill` & expanded tray, `StatusTone`, `ChipChoice` roll filters, and `DesignLintTest`
invariants), `negs-0.21`, Android 15/16 foreground service rules, and the user's confirmed
decisions below.

Historical Darkroom-era mockups live on the private canvas "Silvr video mode"
(https://claude.ai/artifact/GnuWijZhcNHyaFvgSDH9ba); earlier M3 Expressive mockups live on "Silvr
M3 Expressive rebuild" (https://claude.ai/artifact/3226YheBCzetfFBnAds2Wx). **This file is the
authoritative spec for building video mode.**

## Job and audience

One daily shooter (`PRODUCT.md`) wants a few moving seconds on film: a street, a trip, a
gathering. They shoot quickly, often one-handed. They don't wait for the result; it develops in
the background like their stills, and they watch it later, at rest, in the roll. The visitor mode
is **Operate**: Pixel Camera speed and muscle memory, with the frame owning the screen.

What's uniquely true: every frame is a real `negs` develop from the RAW, on motion-picture stocks
printed on Kodak 2383. So the camera must be honest that what it shows while filming is a preview,
and that the clip develops afterwards.

## Confirmed decisions (the user, 2026-12-01)

| Area | Decision |
|---|---|
| Kind | **RAW video only**, every frame developed by `negs` (no live LUT video) |
| When it develops | In the background after recording via a foreground service (`mediaProcessing` on API 35+, `dataSync` before); pauses between frames while recording a clip or RAW HDR burst |
| The RAW afterwards | Deleted once the MP4 is published cleanly; kept on failure (with Retry and Delete/Discard). No re-developing |
| Way in | **Photo \| Video `CaptureSwitch` below the shutter** (`ui/expressive/`, already scaffolded on `ui-m3-expressive` behind `VIDEO_CAPTURE_AVAILABLE`) |
| Camera & zoom | **Back camera only** (Flip hidden, `canFlip = false`, until front `2592×1944` RAW is tested & mirrored); **zoom locked to `1×`** (`showZoom = false`, pinch disabled — Android never crops `RAW_SENSOR` and `0.6×` switches physical sensors) |
| Frame rate | **24 / 30 fps, default 24** (`raw24` must pass the Step 0 phone check first) |
| Frame size | **Standard `2048×1536`** (2×2 Bayer-binned, 10-bit packed, default). **Full `3276×2458`** stays disabled until its capture, FOV, and encoder gates pass (see below) |
| Bitrate | Automatic, no picker — SDR BT.709 HEVC scaled to output pixels and fps (~0.4–0.45 bits/pixel/frame: ~25 Mbps at 24 fps / ~31 Mbps at 30 fps for `2048×1536`, clamped `8–80 Mbps`) |
| Aspect | **4:3 (default, full sensor gate), 16:9, 1.85:1, 2.39:1** (cropped at develop). **`4:3` and `16:9` follow phone orientation** at record start (allowing vertical `3:4` and `9:16`); **`1.85:1` and `2.39:1` stay landscape-only** (never a vertical `1:2.39` slit) |
| Stocks | **Cinema first** (Vision3 50D/250D/200T/500T, Eterna, Double-X, plus **CineStill 400D/800T explicitly included and printed on Kodak 2383 in video mode**, overriding their still catalog `use: "still"` / `kodak_portra_endura`); all other stocks a tap away in All Films. Video remembers its own stock (default **Vision3 500T**) |
| Gate | Dedicated **`VideoGate`** enum (`Super 8` 5.79 mm, `16 mm` 10.26 mm, `Super 35` 24.89 mm, default Super 35) — kept separate from stills' 5-option `FilmFormat` |
| Sound | Recorded by default (`AudioSource.CAMCORDER`), captured as raw PCM during recording and sample-accurately aligned, AAC-encoded, and muxed during develop |
| Controls & assists | Keep **White Balance** (Lab / Kelvin presets), **Grid & Level**, **Exposure Meter / Zebra**, EV drag/slider, and **Stock Advisor filtered to cinema stocks**. Hide Flash, Flip, Zoom stops, Self-timer, Interval, and still Capture modes |
| Length | No cap; recording stops automatically when free storage reaches the dynamic reserve |

## Storage, throughput & Full-mode gates

- **Standard `2048×1536` math:** 2×2 Bayer-binned and 10-bit packed = **3.94 MB/frame** (including
  header + 17×17 lens-shading metadata):
  - **24 fps:** ~94.5 MB/s, **~5.67 GB/min** (~26.4 s develop per 1 s of video at ~1.1 s/frame).
  - **30 fps:** ~118.1 MB/s, **~7.09 GB/min** (~33 s develop per 1 s of video).
  - On ~32 GB free storage (minus reserve), that holds **~5 minutes of 24 fps RAW per batch**
    (freed as each clip finishes developing).
- **Dynamic storage reserve (prevents `ENOSPC` at publish):**
  - Never use `StorageManager.getAllocatableBytes` during recording (`docs/plan-video-test.md`
    measured 6 s start stalls and 1.2 s polls); use fast, non-blocking `StatFs.availableBytes`.
  - Stream `MediaMuxer` directly to a MediaStore `ParcelFileDescriptor` (`MediaMuxer(fd, …)`, API
    26+) so publishing does **not** double the MP4's disk footprint (a 5-minute MP4 is ~0.9–1.2 GB;
    a cache-then-copy publish would overflow a flat 2 GB reserve).
  - Stop recording when available space reaches `max(2 GB, estimatedMp4Bytes * 1.5 + 512 MB)`.
- **Full `3276×2458` (disabled with a note until all three gates pass):**
  - MotionCam Pro's 3276×2458 open gate is 80% per side of the POCO's `4096×3072` `RAW_SENSOR`.
    Before enabling Full:
    1. **FOV / mosaic check:** compare MotionCam's field of view with Standard — a plain centre
       crop preserves the Bayer mosaic natively, while a scaled full frame requires a dedicated
       Bayer-aware resample design.
    2. **Capture throughput test:** ~10 MB/frame (~240 MB/s, ~14.5 GB/min at 24 fps) vs the
       ~119 MB/s tested so far.
    3. **Hardware encoder height check:** `c2.mtk.hevc.encoder` lists a maximum size of
       **`3840×2176`** (`docs/research-video-mode.md`). Uncropped 4:3 `3276×2458` (and portrait
       `2458×3276`) exceeds the 2176 px height ceiling — Full 4:3 would need software scaling or
       restricting Full to widescreen crops (`16:9` `3276×1842`, `1.85:1`, `2.39:1`) unless the
       encoder's `VideoCapabilities` reports higher support.

## UI specification (Full Google Material 3 Expressive — `ui/expressive/`)

Built strictly on `ui-m3-expressive`'s kit (`ui/expressive/`, dynamic stock-seeded
`MaterialTheme.colorScheme.*`, `Silvr.shutter`, `Silvr.overlay`, `SilvrColors.photoMatte`,
`SilvrColors.live`, `SilvrColors.error`, Google Sans Flex + `Silvr.tabular`, Material Symbols
Rounded) and its `DesignLintTest` invariants:

- No raw `.dp` outside `Theme.kt` (`4 dp` grid + `{0.5, 1, 2}` strokes), no `Color(0x..)` outside
  `Theme.kt`/`FilmPalette.kt`, no `.shadow` or `Brush.*Gradient`, `MaterialShapes`/`Morph` only
  inside `ui/expressive/`, no `.uppercase()` in `ui/expressive/`.
- **No legacy primitives (`DesignLintTest.noLegacySpringsOrKitBasicTextLeft`):** `Motion.kt`
  (`Springs.*`), `PressHighlight`, and `Kit.Text` are deleted; all video animations must use
  `MaterialTheme.motionScheme` + `rememberReducedMotion()`, all text uses
  `androidx.compose.material3.Text`, and buttons use `ButtonDefaults.shapes()` /
  `IconButtonDefaults.shapes()`.
- **System bars:** only the live Camera (`screen == Screen.Camera && !cameraOverlayOpen`) hides
  `systemBars()`; Roll, Viewer, All Films (`StyleSheet`), and Settings show transparent dark
  edge-to-edge system bars with `statusBars.union(displayCutout)` top insets.

### Camera — Video ready

- **Over the viewfinder (`CameraTopControls`):**
  - Top-left: empty `Box(Modifier.size(SilvrSize.TouchTarget))` (Flash hidden; **no permanent
    extra floating storage pill** over the viewfinder).
  - Top-centre: **`ModePill`** (`40 dp`, `SilvrShape.Full`) reading `"24 fps · Standard"` (plus
    non-default EV shift, locked Kelvin WB, or remaining time **only when low `< 2 min`**); opens
    the video controls sheet.
  - Top-right: **Settings** `OverlayIconButton` (`44 dp`, `LargeIncreased -> Medium` press morph).
  - Overlays kept: Grid & Level, live Histogram / Zebra when enabled, cinema-filtered
    `CameraAdvisorPill`, and `CameraAlertPill` (`Caution` / `Error`) on low-storage thresholds.
  - **Hidden:** Flash, `ZoomStops` (`CameraViewfinder(showZoom = false)` + pinch disabled, locked
    `1×`).
- **Viewfinder matte & orientation (`CameraViewfinder`):**
  - `fitViewfinder(windowArea, aspect, 0f)` + `viewfinderMatte(frame)` on strictly achromatic
    `SilvrColors.photoMatte` (`#0E0E0E`).
  - `4:3` (default) and `16:9` follow the phone's rotation at record start (portrait matte when
    upright, matching stills).
  - `1.85:1` and `2.39:1` are **landscape-only**: in the portrait-locked UI they frame a
    horizontal letterboxed matte (`width = full width`, height `width / 1.85` or `width / 2.39`)
    and always develop as a landscape frame. The clip keeps its recorded EXIF orientation and is
    the full-width horizontal strip of the upright frame (`1536×642` at `2.39:1` held upright),
    never the sensor's frame on its side (`VideoAspect.effectiveExifOrientation` /
    `outputSize`). **Held sideways** (the user's decision, 2026-12-02), the matte turns with the
    phone: a band down the portrait screen, `(4W/3)/r × 4W/3` inside the `W × 4W/3` frame, which
    looks like a letterbox to someone holding the phone sideways; the clip uses the sensor's long
    side (`2048×857` at `2.39:1`). The band follows the phone until recording starts and keeps
    that orientation until the stop, from the same rotation the recorded EXIF orientation comes
    from. Existing `topClearance = (topControlsBottomPx -
    frame.top).coerceAtLeast(0f) + Space.x2` keeps `CameraTopControls` cleanly in the upper matte
    band without overlapping the picture, and `showZoom = false` leaves the lower band clean.
- **Deck (`CameraDeck`):**
  - **Collapsed film selector by default:**
    1. `AnimatedVisibility(visible = filmTrayOpen)` expands `FilmCarousel` (`76 dp`
       `HorizontalUncontainedCarousel` + `AllFilmsCard`) upward above `FilmTriggerPill`, ordered
       **Cinema-first** (`Vision3 50D/250D/200T/500T`, `Eterna`, `Double-X`, `CineStill 400D/800T`,
       with `All films` opening `StyleSheet` on the `Cinema` tab).
    2. Centred **`FilmTriggerPill`** (`40 dp` `FilledTonalButton`, `Full -> Medium` press morph)
       with full-bleed `20 dp` `FilmRollArt`, single-line loaded video stock name (default
       `Vision3 500T`, remembered independently of stills), optional `4 dp` `primary` advisor dot
       (`hasSuggestion && !expanded`, driven by the cinema-filtered advisor), and rotating
       `Symbol.ChevronUp` (`0° -> 180°`). Collapses on Back, viewfinder tap, EV drag, controls
       open, shutter, or All Films.
  - **Shutter row (`92 dp`):** Flip hidden (`canFlip = false`); **`SilvrShutter`** (`80 dp` on
    `Cookie4Sided` `ShutterSeat`, `kind = CaptureKind.Video`) in dynamic `Silvr.shutter`
    (`onSurface`) with an amber (`SilvrColors.live`) record dot; **`LastShotButton`** (`64 dp`,
    reporting `onThumbPositioned` to `MainActivity.thumbTransformOrigin`) showing the latest photo
    *or* clip with its `CircularWavyProgressIndicator` + combined pending still/clip count.
  - **Bottom row:** **`CaptureSwitch`** (`Photo | Video`, `ButtonGroup` + `ToggleButton`) centred
    below the shutter (`VIDEO_CAPTURE_AVAILABLE = true`).

### Camera — Recording state

- **Semantic Restraint Rule:** amber (`SilvrColors.live` / `StatusTone.Caution`) for live
  recording state; crimson (`SilvrColors.error` / `StatusTone.Error`) only for failures,
  critical low-storage cutoff, and destructive actions (never `StatusTone.Accent`, so recording
  stays unmistakable across red/orange stocks like CineStill 800T).
- **`SilvrShutter`:** inner disc morphs Circle → amber rounded stop square (`SilvrColors.live`);
  ring pulses slowly (static under `rememberReducedMotion()`).
- **Top bar:** `ModePill` morphs via `AnimatedContent` into `StatusPill(tone = StatusTone.Caution)`
  showing `"00:12 · 5 min left"` (`Silvr.tabular.small`), escalating to `StatusTone.Error` when
  under 1 minute / approaching the auto-stop reserve. Settings hides while recording.
- **Viewfinder honesty:** shows the live GPU film preview inside the chosen aspect's matte;
  `"Preview · develops after"` caption (`StatusPill(tone = StatusTone.Neutral)`) shows once per
  session.
- **Deck collapse:** force `filmTrayOpen = false`; hide/disable `FilmTriggerPill`,
  `LastShotButton`, and `CaptureSwitch` (keep a clean locked stock caption or bare stop shutter
  during recording so nothing can switch stocks or navigate away mid-clip).
- **Hardware & lifecycle while recording:**
  - Hold `WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON` while recording so screen timeout never
    aborts a tripod or long shot.
  - Volume keys (`MainActivity.onKeyDown`) start/stop recording when on the live video viewfinder.
  - Leaving the app (`onStop` / incoming call) finalizes the recording cleanly and enqueues it for
    develop (discarding clips with 0 usable frames).
  - Shutter sound (`settings.shutterSound`) does not fire into the live mic stream.

### Video controls sheet (`SilvrSheet`)

Opened from the top-centre `ModePill`. Header shows live shutter/ISO readout **plus remaining
recording capacity** (`"1/48 · ISO 400 · 5 min left"`), then:

- **Exposure** (`ExposureControl` slider + Reset);
- **Frame rate:** `24` / `30` (`ConnectedChoice`, 2 items);
- **Frame size:** `Standard` / `Full` (`ConnectedChoice`, 2 items; Full disabled with note on
  capture + encoder gates);
- **Aspect:** `4:3`, `16:9`, `1.85:1`, `2.39:1` (`ConnectedChoice`, 4 items);
- **Gate:** `Super 8`, `16 mm`, `Super 35` (`ConnectedChoice`, 3 items, backed by `VideoGate`);
- **White balance:** `Auto (Lab)`, `3200 K`, `4300 K`, `5500 K`, `6500 K` (`ChipChoice`);
- **Sound:** `SwitchRow` (default on; prompts `RECORD_AUDIO` if needed, stays off with note if
  denied);
- **Exposure meter:** `Off`, `Graph`, `Graph + zebra` (`ConnectedChoice`);
- **Grid and level:** `SwitchRow`.

### Developing, Roll grid & Viewer

- **Notification:** foreground service shows `"Developing clip · 37%"` (or `"Developing 2 clips ·
  37%"`) with a **Cancel** action to abort an accidental recording and delete its RAW immediately.
- **Roll grid (`FilmRollGrid` on `SilvrColors.photoMatte`):**
  - Filter bar (`ChipChoice`, horizontally scrollable `FilterChip`s, 5 items): `All`, `Favs`,
    `Clips`, `HDR`, `Film`.
  - **Clip tile:** square, 3-column grid with `4 dp` gaps. While developing: first viewfinder frame
    (`viewfinder.jpg`), bottom-end tabular duration pill (`"0:12"` on `Silvr.overlay`), and top-end
    amber `TileDevelopRing` (`CircularWavyProgressIndicator`). Once developed: developed first frame
    (`poster.jpg`) + duration pill. On failure: poster + `"Develop failed"` + crimson `Retry`.
  - **Selection / batch rules (`SilvrFloatingToolbar`):** `Apply look` and `Contact sheet` skip
    clips (disabled if only clips are selected, or show a note `"Photos only · N clips skipped"`
    when mixed). `Favourite` works on both. `Delete` on an in-flight clip cancels its develop job
    before deleting files.
- **Viewer (`ViewerScreen` on `SilvrColors.photoMatte`):**
  - **Critical because Camera has no Roll button:** `LastShotButton` opens the Viewer directly, so
    `CameraScreen`'s `onLastShot` lookup must include clips (developing, failed, or developed), and
    the Viewer must handle all three clip states:
    1. *Developing:* viewfinder poster + live `"Developing clip · 37%"` `DevelopIndicator` +
       **Cancel** action.
    2. *Failed:* viewfinder poster + error `StatusPill(tone = StatusTone.Error)` + **Retry**
       attached FAB and **Delete** action.
    3. *Developed:* **Media3 ExoPlayer** (`media3-exoplayer` + `media3-ui`, only bound on
       `current == true`, paused on `ON_STOP`, released on dispose). Tap toggles play/pause &
       chrome; horizontal scrubber isolates pointer events so dragging never triggers
       `HorizontalPager` swipes or swipe-down-to-dismiss; mute/sound toggle.
  - **`SilvrFloatingToolbar` refactor (`ExpressiveChrome.kt`):** make `primary: ToolbarItem? =
    null` nullable so developed clips cleanly omit the Edit FAB (while failed clips can attach
    `Retry`). Secondary actions: **Share** (`video/mp4`), **Favourite**, **Details** (sheet
    showing film, paper, gate, aspect, duration, fps, resolution, codec, bitrate, audio, size via
    stored clip metadata / `MediaMetadataRetriever`), **Delete** (trashes MediaStore video URI and
    removes roll record). Open in Photos sends `"video/mp4"`.

## Build sequence

### Step 0 — Pre-build phone gate (adb-only, no UI)

1. Run `raw24` for 60 s on the POCO X7 Pro (pass: `≤ 0.5%` frames lost, writer backlog `≤ 1`,
   thermal `≤ MODERATE`).
2. Run a 30–60 s clip through `ClipDeveloper` on `negs-0.21` to measure sustained thermal
   throttling across 15–30 minutes and confirm peak `libnegs.so` GPU memory with
   `release_film_cache`.

### Step 1 — Capture, Audio & Clip Storage

1. **Production RAW capture (`camera/RawRecorder.kt`, `camera/CameraController.kt`):**
   - Support 24 and 30 fps on the back camera (`1×` zoom locked, `CONTROL_AE_ANTIBANDING_MODE_AUTO`).
   - Replace `StorageManager.getAllocatableBytes` with `StatFs.availableBytes` and enforce the
     dynamic storage reserve (`max(2 GB, estimatedMp4 * 1.5 + 512 MB)`).
   - Fix `CameraController.focus()` so tap-to-focus during recording keeps `rawTarget` and the
     locked `CONTROL_AE_TARGET_FPS_RANGE` instead of dropping a RAW frame.
   - Hold `FLAG_KEEP_SCREEN_ON` while recording; handle `onStop` / interruption cleanly.
2. **Sample-accurate PCM audio capture (`camera/AudioClipRecorder.kt`):**
   - Record raw 48 kHz stereo 16-bit PCM (`AudioSource.CAMCORDER`, ~11.5 MB/min) to `audio.pcm`
     alongside `raw.slvraw` (avoids live AAC encoder load and priming-offset alignment errors).
   - Query `CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE` (`REALTIME` →
     `AudioTimestamp.TIMEBASE_BOOTTIME`; `UNKNOWN` → `TIMEBASE_MONOTONIC`), latch the first valid
     `(framePosition, nanoTime)` anchor, and extrapolate sample 0 to store exact
     `audioStartNs` relative to the camera clock.
   - Graceful fallback when `RECORD_AUDIO` is denied (mute clip, no crash).
3. **Room-free clip records in `Roll` (`capture/Roll.kt`, `capture/RollBrowser.kt`, `capture/PhotoStore.kt`):**
   - Extend `Roll` entries (`files/roll/<id>/`) with a clip kind (`clip.json` or typed `ShotInfo`
     carrying `mediaKind = Video`, `durationMs`, `fps`, `width`, `height`, `videoAspect`,
     `videoGate`, `hasAudio`, `audioStartNs`, `developFramesDone`, `developFramesTotal`,
     `developed` MediaStore Video URI, `poster.jpg`, `viewfinder.jpg`, transient `raw.slvraw` +
     `audio.pcm`).
   - Update every photo-only assumption across the app:
     - `RollBrowser.loadEntry`: keep developed clips even after `raw.slvraw` is deleted
       (`shot.source == null`).
     - `Roll.usage()` / `rawEntries()`: exclude active clips from the stills RAW archive count, or
       surface failed `.slvraw` clips separately so multi-GB failed clips can never be orphaned.
     - `PhotoStore` / `CameraScreen.refreshThumbnail` / `onLastShot`: include latest clip
       (developing, failed, or developed) from `Roll` / `MediaStore.Video.Media`.
     - `MainActivity` Editor `onSwitch`: skip clips.
     - `ViewerScreen` (`share`, `openInPhotos`, `deleteDevelopedMedia`, `fileFacts`), `ContactSheet`,
       and `RollBrowser.applyLookToShots`: handle clips cleanly (`video/mp4` MIME types, skip clips
       in Apply Look & Contact Sheet, cancel develop before delete).
   - Add `VideoGate` enum (`Super8`, `Cine16`, `Super35`) and video settings fields in
     `Settings.kt` (`videoStockId`, `videoFps`, `videoAspect`, `videoGate`, `videoSound`,
     `videoWbKelvin`).

### Step 2 — Background Develop Service & Pipeline

1. **Foreground service (`capture/ClipDevelopService.kt`, `AndroidManifest.xml`):**
   - Declare permissions: `RECORD_AUDIO`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`,
     `FOREGROUND_SERVICE_MEDIA_PROCESSING`, `FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK`.
   - Start with `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` on API 35+ (`DATA_SYNC` on API 34 and
     below), hold `PARTIAL_WAKE_LOCK`, and **override `onTimeout(startId, fgsType)`** to persist
     progress and call `stopForeground` + `stopSelf` cleanly (prevents API 35/36 6-hour ANR).
   - Post live progress notification (`"Developing clip · 37%"`) with a **Cancel** PendingIntent.
2. **Queue, interleaving, pause & resilience (`capture/ClipDevelopQueue.kt`, `AppServices.kt`):**
   - Interleave clips with stills by releasing `engine.session` between clip frames (so stills
     develop within seconds instead of waiting behind a 20-minute clip).
   - Wire combined `developer.pending + clipQueue.pending` into **`EngineKeeper`** so `libnegs.so`
     is never stopped mid-clip in the background.
   - **Pause clip developing between frames** whenever `CameraController` is recording RAW video or
     capturing a RAW HDR burst (prevents CPU/GPU/flash contention and dropped frames).
   - Add per-frame `withEngineRetry` for transient `EngineException` crashes and resume unfinished
     clips in `AppServices.resumeUnfinished()` on launch.
   - Support cancelling an active or queued clip (stops after current frame, deletes partial output
     and `.slvraw` / `audio.pcm`).
3. **Pipeline upgrades (`capture/ClipDeveloper.kt`, `gl/VideoEncoder.kt`):**
   - **Color parity:** pass `scan_film = true` for positive slides, apply `LabWhiteBalance` cast
     (or locked Kelvin WB) from the clip's recorded WB setting, force `kodak_2383` for CineStill
     400D/800T in video mode, and keep `output_color_space = "sRGB"` for SDR BT.709 HEVC.
   - **Zero-JPEG frame path:** call `engine.render(..., preview = frameRgba, limitPreview = false)`
     and upload the RGBA8 buffer directly to `GlTarget` (`glTexImage2D`), applying the aspect crop
     in GL UV coordinates (eliminating both the unused `clip-preview.rgba` write and the lossy
     JPEG save + `BitmapFactory.decodeFile` round-trip).
   - Check `MediaCodecInfo.VideoCapabilities` width/height alignment (not only `and 1.inv()`) and
     handle landscape-only `1.85:1` / `2.39:1` orientation cleanly.
   - Call `engine.releaseFilmCache()` (`release_film_cache`, `negs-0.21`) when each clip finishes.
   - **Audio encode & direct MediaStore mux:** refactor `VideoEncoder` to add both video (HEVC) and
     audio (AAC-LC 48 kHz stereo 192 kbps, encoded from `audio.pcm` trimmed/padded to frame 0's
     sensor timestamp) tracks before `muxer.start()`, writing directly to a MediaStore
     `ParcelFileDescriptor` (`IS_PENDING = 1` → `0`).
   - Save developed frame 0 as `poster.jpg`; delete `raw.slvraw` and `audio.pcm` **only after**
     MediaStore publish succeeds.

### Step 3 — UI (after `ui-m3-expressive` merges, using `ui/expressive/`)

- Flip `VIDEO_CAPTURE_AVAILABLE = true` in `CameraDeck.kt`; wire `CaptureSwitch`, video
  `ModePill` / `StatusPill(tone = StatusTone.Caution)`, `FilmTriggerPill` + Cinema-first
  `FilmCarousel` & `AllFilmsSheet`, `SilvrShutter(kind = CaptureKind.Video)`, `VideoControlsSheet`
  (with `VideoGate`), cinema-filtered `SceneStockAdvisor`, `4:3`/`16:9` vs landscape-only
  `1.85:1`/`2.39:1` viewfinder matte, `FilmRollGrid` `Clips` `ChipChoice` + tile states,
  nullable `SilvrFloatingToolbar.primary`, and `ViewerScreen` ExoPlayer + Details + Retry/Cancel.
- Add Media3 dependency (`libs.versions.toml`, `app/build.gradle.kts`) and verify ProGuard/R8
  rules on `assembleRelease`.
- Update `DesignLintTest`, unit tests (audio sync offset math, storage reserve, `VideoGate`,
  aspect cropping, clip roll filtering, queue pause/cancel), and `ExpressivePreviews.kt`.
- Keep `PRODUCT.md`'s Video section current (synced in `68e4e69`).

### Step 4 — Phone checks (one release build, all issues listed first)

- `raw24` and `raw30` capture + sustained thermal check;
- recording clip 2 while clip 1 is developing (verify develop pauses and capture drops `≤ 0.5%`);
- hitting the low-storage cutoff and completing develop without `ENOSPC`;
- leaving the app mid-develop with screen off, notification Cancel, and process-kill resume;
- clap / lip-sync A/V verification (24 fps and 30 fps, long clip drift check);
- tap-to-focus during recording (zero RAW frame drops) and `KEEP_SCREEN_ON` over 1+ min;
- `4:3`, `16:9` (portrait & landscape) and landscape-only `1.85:1` / `2.39:1` framing;
- CineStill 800T (on 2383), Vision3 500T, and a slide stock (Provia/Ektachrome) color parity;
- failed-develop Retry in both Roll grid and Viewer.

**The backend (Steps 2C–2E).** Each is a check the unit tests can't make.
Before Step 3, adb's `raw24` then `develop` (`MainActivity.videoTestIfAsked`) reach the develop
pipeline on a test clip: the `"rwt"` descriptor, `MuxerGate`, `hevcRules()`, `retain_output` and
`release_film_cache`. They don't reach sound, the roll's clip records, the queue or the service.

- The foreground service: it starts with `mediaProcessing` on Android 16 and shows "Developing
  clip · N%"; its Cancel stops after the frame under way and deletes the clip; it stops itself
  when the queue empties. Without `POST_NOTIFICATIONS` (Step 3 asks for it) the notification is
  hidden but the service still runs.
- A recording finished by leaving the app (HOME mid-recording): whether Android lets the service
  start from the background. If it refuses, the clip develops only while the process lives and
  again on the next launch (`AppServices.show()` starts the service then).
- If `startForeground` is refused after `startForegroundService` (for example the
  `mediaProcessing` time limit already used up), whether the service's `stopSelf` still crashes
  the app ("did not then call startForeground").
- `onTimeout` (6 h in 24 h on Android 15+): the queue halts, the service stops in time, and the
  clip develops again from its first frame when Silvr is next opened.
- Process death mid-develop (swipe Silvr away from Recents): on the next launch the clip
  develops again from frame 0 and the stale pending gallery entry is removed (`reservedVideo`).
- A recording the app died in (still marked `recording`): what reached `raw.slvraw` develops,
  silent.
- The `"rwt"` MediaStore descriptor with `MediaMuxer(fd, …)`, and `hevcRules()` on
  `c2.mtk.hevc.encoder` (alignment, the 3840×2176 limit, a portrait clip).
- A 15–30 min clip: thermal throttling over the develop, engine RSS with `release_film_cache`,
  and the mic's drift (the `SilvrAudio` "mic rate on the camera's clock" line, then lip sync at
  the end).
- A clap test at the start of a clip: the AAC encoder's ~43 ms priming delay isn't compensated.
- White balance flicker from the per-frame Lab cast on a clip that pans across mixed light.
- The editor while a clip develops: negs re-decodes the editor's source after each clip frame,
  so slider renders may slow.
- The recording claim: the shutter twice while a still finishes, HOME or the Viewer while a
  recording is starting, and BACK right after a stop, leave no recording running, stills
  working, the camera closed when it should be, and the clip queued (`eb9e804`, `9835594`).
- A clip's sound on a short clip (under a second): the AAC encoder's format now comes from a
  blocking wait (`9a2f52a`); the clip must not be muxed silent.
- The service's timeout while Silvr is on screen: the queue carries on (`cc0adda`).
- With a clip still waiting to develop, a second recording's low-storage stop comes earlier by
  about 1.5× that clip's MP4 (`19008c6`), and develop still finishes without `ENOSPC`.
- HOME while a recording that had to rebind the camera is starting, then straight back: the
  stills' camera comes back, neither black nor stuck in the RAW-only video setup (`646c5b8`).
- A clip queued just as the one before it finishes still gets the service and its notification
  (`1af21ac`).

**The UI (Step 3).** Each is a check the previews can't make:

- The wide matte turns with the phone before recording, stays put from record start, and the
  developed clip frames what the band showed, upright and sideways.
- `POST_NOTIFICATIONS` and `RECORD_AUDIO` are asked once, on the first switch to Video; a denial
  never blocks recording, and Sound turns off with its note.
- Volume keys start and stop a recording; the screen stays on while recording; no shutter sound
  reaches the mic.
- The Viewer's player: plays only on the current page, pauses on HOME, the scrubber never pages
  the Viewer or swipes it away, mute works; Share sends `video/mp4`.
- Clip tiles in all three states, Retry from the grid and the Viewer, Cancel while developing,
  Delete on a developing clip.
- Details on a photo in the gallery's trash, and Settings at 1.3× font size with its long labels
  wrapped (backlog Next #10).

**Phone pass, 2026-12-02** (POCO X7 Pro, Android 16, release builds of `39ddb38`, then of
`0696930` after the two fixes below; driven over adb, three test clips and one still). No crash or
ANR in the whole logcat.

- **Passed:** the first switch to Video asks for the microphone and notifications; video ready
  (the camera rebinds with `videoMode=true`, zoom locked 1.0–1.0, flash, flip and zoom stops
  hidden, Vision3 500T theme); recording (amber pill "00:02 · 5 min left", the caption, the deck
  locked, `KEEP_SCREEN_ON`; 0 of 190 and 1 of 365 frames lost); the volume key stops a recording;
  the develop (`c2.mtk.hevc.encoder` at 1536×2048, 25 Mbps, into the `"rwt"` MediaStore entry,
  published with an AAC-LC stereo track at mean −36 dB, so not silent; about 1.1 s a frame on
  screen, 0.78 s off screen); the Viewer's three states for a developing and a developed clip
  (ExoPlayer plays in the release build, mute shows `volume_off`, Details); the Clips filter and
  tiles; process death mid-develop (on relaunch the clip develops again from frame 0 and the
  stale pending gallery entry is gone); Cancel from the Viewer (with its dialog) and from the
  notification, each deleting the clip and its entry; after the fix, the service runs as
  `mediaProcessing` with "Developing clip · N%", starts after HOME mid-recording (Android's
  visibility grace period), develops and publishes off screen, and stops itself when the queue
  empties; Delete on a developed clip moves its gallery copy to the trash.
- **Found and fixed:** `580356b`, every service start was refused ("type none") because androidx
  core 1.19.1's `ServiceCompat` masks `mediaProcessing` away; `0696930`, the Clips filter's header
  said "1 shot".
- **Noted, not changed:** a 7.9 s clip shows as "0:07" (rounds down, as the player does); the
  film code "V50T" for Vision3 500T reads like ISO 50 (the stills' code scheme); no MP4 edit list,
  so the AAC encoder's priming delay is uncompensated (the clap test below decides);
  `release_film_cache` succeeds and reports 0 bytes freed (expected on Android: `film_cache_budget`
  in `third_party/negs/crates/spektrafilm-gpu/src/wgpu_backend.rs:551` returns 0 unless
  `SPEKTRAFILM_FILM_CACHE` is set, so negs holds no film-cache buffers there); Video isn't
  remembered across a cold start (the plan doesn't say it should be).
- **Still to check by hand:** the wide matte held sideways (needs the phone turned), a clap and
  lip sync, TalkBack, a 15–30 min clip (thermal, engine memory, mic drift), the low-storage stop,
  a failed develop's Retry, 30 fps, the other aspects and stocks, the editor during a develop, WB
  flicker, the 6 h service timeout.
- **Post-pass code review (`db332b0..0696930`, 2026-12-02, Claude Opus 5.5):** found 3 Medium and
  4 Low issues, all fixed and unit-tested (`cc26ee4`, `f71e48f`; not yet installed on the phone):
  clip-record write failure crash + 0 s storage guard (M1), ExoPlayer audio focus & headphone
  unplugs (M2), screen wake lock during playback (M3), second shutter press during start &
  `startingRecord` gap (L1), `clipChanged` subscribe race & burst buffer (L2/L4), recorded
  orientation synced back to the matte lock (L3), plus `ON_STOP` chrome recovery, `settledPage`
  player binding, recording-pill exit label, filtered Roll developing count, and film picker tab.
  Check M2/M3/L3 and `SilvrSheet` export stability on the next phone build.

## Open for the user

All product, framing, stock, zoom, front-camera, control, and M3 Expressive UI decisions were
confirmed on 2026-12-01. The last open one, what the landscape-only `1.85:1` / `2.39:1` matte
shows when the phone is held sideways, was decided by the user on 2026-12-02: it turns with the
phone (see "Viewfinder matte & orientation"). Nothing is open now.
