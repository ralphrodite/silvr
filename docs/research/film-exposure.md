# Plan: film exposure

**Status (2026-12-14):** approved with the recommended choices (1a, 2a, 3a, 4a; nothing from
"Left out"). Steps 0–3 are built and unit-tested; the release build is on the phone and Step 4 is
under way: checks 1 and 5 and the "Too dark" half of 3 pass, the rest need shots in the right
light. See "What was built" and "On the phone" at the end.

The goal: exposure on Silvr should behave like exposing film, without turning the camera into a
digital camera's manual mode. Three changes, from the evaluation of 2026-12-14:

1. **Plus compensation exposes the film, not the sensor**, so overexposure rolls off like a
   negative instead of clipping like a sensor.
2. **Shutter priority**: you choose the shutter speed for the blur you want, and Silvr picks the
   sensor's gain.
3. **The camera shows the film's speed**, not the sensor's gain.

Manual ISO and aperture are left out, for the reasons below.

## Why not a manual mode

- **ISO.** On a film camera, ISO belongs to the roll, not to each shot. On the phone, ISO is
  sensor gain: it trades noise for brightness, and past the sensor's top ISO the phone adds the
  gain after the RAW, so a dial there would show a number that never reaches the RAW
  (`CameraController.kt:1813-1820`).
- **Aperture.** The lens is fixed at f/1.5 (`docs/research-film-look.md:12`). A synthetic aperture
  would be a filter, which `PRODUCT.md` ("Positioning") rules out.
- **Shutter speed** is the one setting with a physical effect, motion blur, but on this phone only
  in dim light. There's no aperture to stop down and no ND filter, so in bright light the shutter
  can't go slow. Assuming a base ISO near 50 (Step 0 reads the real one):

  | Light | EV₁₀₀ | Slowest speed that isn't overexposed |
  |---|---|---|
  | Sun | 15 | about 1/8000 |
  | Overcast | 12 | about 1/1000 |
  | Bright interior, dusk | 9 | about 1/125 |
  | Living room | 6 | about 1/15 |
  | Night street | 3 | about 1/2 s |

  So shutter priority matters at night and indoors, not on the bright daily walk-around.

What Silvr already gets right: the film's exposure is a number set at develop time
(`exposure_compensation_ev = rating + 0.7 + BaselineExposure + rawGainEv`, `Recipe.kt:180-185`),
separate from the sensor, and the viewfinder's film stage already takes a film exposure
(`DevelopSettings.filmEv`, `FilmPipeline.kt:15-16`, applied as `2^filmEv` at `FilmPipeline.kt:87`).
This plan uses both.

## What's there now

- **Compensation is hardware compensation.** The exposure drag sets `settings.exposureEv`, which
  `CameraController.setExposure` turns into `CONTROL_AE_EXPOSURE_COMPENSATION`
  (`CameraController.kt:1658-1666`) on the preview (`:1048`) and on single shots (`:1779`). Its
  comment, "real light, so highlights keep their detail", dates from the pre-negs baseline
  (`9c4502a`, 2026-11-05), when the develop worked on the camera's JPEG. For minus compensation
  it's still right; for plus compensation it now costs highlights (section 1).
- **Bursts start from the compensated meter.** The preview's metered exposure (`:958`) feeds
  `hdrBurstPlan` (`:2575`): 0, 0 and −2 EV in good light, 0, 0, 0 and −2 EV in dim light.
  `bracketExposure` (`:2560`) lengthens the shutter up to 1/15 s (`MAX_HANDHELD_NS`, `:2306`), then
  raises the ISO.
- **Single shots run on auto exposure** with the compensation (`:1779-1780`).
- **New shots start at `rating` 0** (`CameraScreen.kt:848`).
- **The viewfinder** linearises the preview, multiplies it by `2^filmEv`, then applies the film LUT
  (`film.frag:11`). `filmEv` is always 0 (`CameraScreen.kt:405`). The histogram and zebra read the
  film-rendered viewfinder (`ViewfinderRenderer.kt:401-419`); the stock advisor reads the scene
  before the film (`:425-442`).
- **Readouts.** Camera controls shows `1/60 · ISO 1250` with the sensor's ISO
  (`CameraDeck.kt:820-823`), the video controls the same (`CameraDeck.kt:180-189`), while the film
  picker shows the stock's `ISO 400` (`PocketFilmPicker.kt:224`). The mode pill lists what changes
  the next shot: compensation, self-timer and a fixed white balance (`CameraDeck.kt:110-125`),
  reading the camera's `cam.ev` (`:427`).
- **Slow shutter notice:** amber from 1/30 s, or 1/15 s for bursts (`PocketCamera.kt:187-191`),
  as a Caution alert (`PocketCamera.kt:402`).

## 1. Plus compensation exposes the film

**The problem.** +2 EV moves the sensor 2 stops, and the burst's −2 EV frame starts from that
compensated meter, so +2 EV uses up the 2 stops of highlight room the −2 EV frame exists to
provide: skies clip. Negative film looks best at +1 or +2 and holds about +3 before highlights
suffer (`docs/research-film-look.md:31`).

**The change.** The user's compensation (`settings.exposureEv`, with the same drag, scale and
range) is split in two:

- **The minus part stays on the sensor**, as now: real underexposure, a thin negative, and more
  highlight room.
- **The plus part goes to the film:** it becomes the new shot's `rating` and the viewfinder's
  `filmEv`, while the sensor stays at the meter.

One pure function, `exposureSplit(ev, path) → (sensorEv, filmEv)`, decides it, with unit tests.
Everything stays on the sensor, as today, for:

- shots developed from the camera's JPEG (RAW off): a JPEG has no room above its own clip;
- flash On or Auto: the flash is metered with the compensation, and the viewfinder can't know
  whether Auto will fire;
- video mode: clips develop with their own recipe (`docs/plan-video-mode.md`).

**Where it shows:**

- **Viewfinder:** `DevelopSettings.filmEv = filmEv` (`CameraScreen.kt:405`), so the viewfinder
  still brightens by the full amount. The zebra and histogram show the film's highlights, as now.
- **The shot:** `Recipe(rating = filmEv)` at `CameraScreen.kt:848`. Details already shows a
  non-zero rating as "+2.0 EV" (`ViewerDetails.kt:165`), and the editor's Exp slider starts there,
  so it can be undone after the shot.
- **Mode pill and exposure scale:** they show the user's compensation from settings, not
  `cam.ev`, which becomes the sensor part only. The sync that copies `cam.ev` into settings
  (`CameraScreen.kt:542-548`) copies the user's value instead.

**What it costs.** With the sensor held at the meter, +2 EV on the film brightens the sensor's
shadows by 2 stops, so in good light they show more noise than a real +2 EV exposure, which could
have used a 4× longer shutter. In dim light the shutter is already at its 1/15 s limit, so today's
+2 EV only raises the gain. If the IMX882 is close to ISO-invariant there, nothing is lost. That
isn't measured: the phone A/B checks it. If the noise shows, decision 1(b) splits by the scene's
highlights instead.

**Risks:**

- **Viewfinder match.** The preview still carries the phone's own tone curve (`docs/backlog.md`,
  `:136-189`), so ×4 in the shader on a tone-curved preview won't match a +2 EV develop exactly in
  the highlights. Midtones should match. The phone session measures it with `ColorMatch` at 0,
  +1 and +2.
- **Slide films** get the plus compensation on their own curve, so a reversal stock blows its
  highlights as Ektachrome would. That's honest to each stock.
- The editor's Auto exposure (`ExposurePlacement`) still resets the rating to its measured
  placement, as it would discard a sensor +2 today. Unchanged.

## 2. Shutter priority

You choose the shutter speed; Silvr picks the sensor's gain so the RAW lands on the meter. The
viewfinder keeps running on auto exposure (a 1/4 s preview would run at 4 fps), so, like an SLR's
viewfinder, it doesn't show the blur.

**The control.** A "Shutter" row in Camera controls, under "Capture mode", built as a `ChipChoice`
(`DESIGN.md:301`: a list longer than five that scrolls, like white balance):
*Auto · 1 s · 1/2 · 1/4 · 1/8 · 1/15 · 1/30 · 1/60 · 1/125 · 1/250 · 1/500 · 1/1000*. Full stops,
as film cameras mark them, slowest first so the speeds that matter in dim light come first.
Speeds the camera can't expose (`SENSOR_INFO_EXPOSURE_TIME_RANGE`) are left out. Stored by name
like the other settings, as a `ShutterSpeed` enum.

- **The mode pill shows the chosen speed** ("HDR · 1/8"), by its own rule that it lists what
  changes the next shot (`CameraDeck.kt:110-114`), in tabular numerals (`DESIGN.md:238`). A speed
  left set is always visible.
- **No dial, no drawn mechanism** (`DESIGN.md:201`).
- Not in video mode: clips keep their locked frame rate.
- Off with flash On or Auto: flash metering needs auto exposure. The row then reads "Auto with
  flash".

**Capture.**

- **Gain:** `iso = iso0 × t0 / t` from the meter (the arithmetic `bracketExposure` already does),
  clamped to the camera's ISO range. The metered `t0` and `iso0` already include any minus
  compensation, because the preview's auto exposure applies it.
- **When the clamp bites,** the RAW is off the meter by `log2(iso needed / iso used)` stops. One
  pure function returns `(timeNs, iso, errorEv)`, with unit tests.
- **The meter's warning, before the shot:** a Caution alert like the slow-shutter one
  (`PocketCamera.kt:402`, `StatusPill` Caution tone, `DESIGN.md:296`): "Too bright for 1/8 s ·
  +2.3" or "Too dark for 1/500 s · −1.7". It follows the live meter with the same third-of-a-stop
  hysteresis as the slow-shutter zone (`PocketCamera.kt:194`). Where the error goes is decision 2.
- **Single shots go manual:** auto exposure off, with the time and ISO set, as burst frames
  already are (`CameraController.kt:1921-1923`), instead of auto exposure (`:1779-1780`).
- **Bursts:** decision 3. The recommendation is equal-length frames only (0, 0 in good light;
  0, 0, 0 in dim light), because the −2 EV frame is a quarter as long, and the merge takes clipped
  highlights from it. A car's light trail would get its bright core from a trail a quarter as
  long.
- **Long exposures:** `SENSOR_FRAME_DURATION` set to at least the exposure time (nothing sets it
  today), and each frame's reported exposure time logged against the one asked for, as bursts
  already do (`CameraController.kt:1940-1952`).
- **Sound and blackout need no change:** the shutter voice already plays for the exposure's
  length and the viewfinder stays dark for it (`docs/plan-film-shutter.md`, section 2), so 1/4 s
  sounds like "click … clack".

## 3. The camera shows the film's speed

- **Camera controls** reads `1/60 · ISO 400`, where 400 is the loaded film's speed
  (`FilmStock.iso`), not the sensor's gain (`CameraDeck.kt:820-823`). The video controls do the
  same with the video stock (`CameraDeck.kt:180-189`).
- **The sensor's gain** stays where a technical reader looks for it: the shot's Details EXIF line
  (`ViewerDetails.kt:380`) is unchanged.

**Why there's no roll rating ("rate HP5 at 1600") in this plan.** Without push development, a
rating is a minus compensation that lasts for the roll, and the drag already does that (with
"Keep across stocks" holding it). The value is in push development, and negs' data gives
development times, not a ladder of stops:

| Stock | Development times (min) | Default |
|---|---|---|
| HP5 Plus | 6.5, 9.5, 14 (the last two estimated) | 6.5 |
| Delta 3200 | 7, 9, 12, 16 | 9 |
| FP4 Plus | 6, 8, 9 | 8 |
| Acros 100 II | 4, 7, 10 | 7 |
| T-Max 100 | 6, 7.5 | 6 |

Turning stops into minutes needs the makers' data sheets. Meanwhile the editor's Development Time
tool (`EditorScreen.kt:743`) pushes these five stocks after the shot, and Portra 800 Push 1 and 2
are stocks in the picker. Under "Left out" below.

## What stays the same

- The exposure drag, its scale and range; the shutter button and the deck.
- Minus compensation still exposes the sensor.
- In Auto: the burst plans, single shots, flash, camera-JPEG shots, and video.
- No new screens; one new row in Camera controls.

## Steps

0. **The camera's ranges (code, then the phone).** Log once per bind
   `SENSOR_INFO_EXPOSURE_TIME_RANGE`, `SENSOR_INFO_SENSITIVITY_RANGE` and
   `SENSOR_INFO_MAX_FRAME_DURATION`. They fix the shutter list and the table above. They're read in
   the phone session, or earlier from `adb shell dumpsys media.camera` with your OK.
1. **Exposure split (code only, unit-tested):** `exposureSplit`, the viewfinder's `filmEv`, the
   new shot's `rating`, and the mode pill and settings sync on the user's value. Tests: the split
   for each path (RAW, JPEG, flash, video), the rating on new shots, the pill's label.
2. **Shutter priority (code only, unit-tested):** the setting, the row, manual single shots,
   equal-length bursts, frame duration, the meter's warning, the mode pill. Tests: the
   exposure arithmetic and its clamps, the burst plan, the warning's hysteresis, the setting's
   round trip, the labels; `DesignLintTest`; the row at 1.0× and 1.3× font scale in a preview
   (`DESIGN.md:311`).
3. **Film speed readout (code only, unit-tested).**
4. **One phone session (with your OK for the build and the install).** Built together with what's
   already waiting for the phone (the shutter voices, `docs/plan-film-shutter.md` Step 3; the 5:4
   frame, `d551e77`; the viewer fixes), so it's one build. Every issue listed first, then fixed in
   one batch with one build (`AGENTS.md`, "The phone").

One commit per step.

## Phone checks (Step 4)

1. The logged ranges: exposure time, ISO, maximum frame duration.
2. **Plus compensation:** the same bright scene with sky at +1 and +2 EV, on the installed build
   and the new one: sky detail and shadow noise. A dim room at +1 EV: noise. `ColorMatch` from
   viewfinder to develop at 0, +1 and +2.
3. **Shutter priority:** 1/8 and 1/4 handheld indoors with people moving; a night street at
   1/2 s, propped, with car light trails (no cut-off cores); "Too bright" in daylight at 1/30;
   "Too dark" at 1/1000 indoors; asked against actual exposure time in the log at 1 s.
4. The shutter voice and dark viewfinder at 1/4 s and 1 s.
5. Camera controls shows the film's ISO; the mode pill shows the speed.

## Left out (ask if you want any)

- **Manual ISO and aperture** (see "Why not a manual mode").
- **Roll rating with push development**, until stops are mapped to minutes from the makers' data
  sheets (section 3).
- **Centre-weighted metering** (`docs/research-film-look.md:66`): a design call of its own.
- **Reciprocity failure turned on automatically past 1 s.** negs has it, and the editor's
  Reciprocity slider sets it by hand (`EditorScreen.kt:754`).
- **Slow-sync flash** (shutter priority with the flash): the party look, but the LED flash and its
  metering need their own plan.
- **Shutter priority in video** (the 180° shutter rule).

## Your decisions

1. **Plus compensation:** (a) **all of it on the film, the sensor at the meter** (recommended), or
   (b) split by the scene's highlights: the sensor goes as far as the viewfinder's highlights allow
   and the film takes the rest. (b) means more code and needs highlight measurements from the
   preview.
2. **Shutter priority's meter error:** (a) **the film takes it**, like a film camera whose meter
   needle is pinned: the negative comes out over or under (recommended); or (b) the develop
   corrects it back to the meter, keeping the clipped highlights or the noise.
3. **Bursts in shutter priority:** (a) **equal-length frames only, no −2 EV frame**
   (recommended), or (b) the usual plans with the −2 EV frame.
4. **The chosen speed:** (a) **stays set until you change it, like a dial** (recommended; the mode
   pill and the warning keep it in view), or (b) back to Auto each time the camera opens.
5. Any of the "Left out" items to add.

## What was built (2026-12-14)

- **Step 0** (`a3fba48`): each bind logs the exposure-time range, the ISO range manual frames use
  and the longest frame duration; `CameraUi` carries the ranges for the Shutter row.
- **Step 1** (`8fd97ae`): `ExposureSplit` sends plus compensation on a RAW still without the
  flash to the film. The sensor's auto exposure gets only the minus part; the viewfinder's film
  stage previews the plus part (`CameraUi.filmEv`), and a new shot takes it as its `rating`.
  Camera-JPEG shots, the flash and video keep hardware compensation. The drag, scale and mode pill
  still show the whole compensation.
- **Step 2** (`214be51`): the `ShutterSpeed` setting (Auto, 1 s to 1/1000, stored by name) and a "Shutter"
  `ChipChoice` row under Capture mode, offering only the speeds the camera can expose. With a speed
  held, single shots go manual at that speed, with the gain from the meter (`ShutterPriority`);
  bursts keep only their equal-length frames; exposures longer than 1/30 s set
  `SENSOR_FRAME_DURATION`; each still logs the time asked for against the time taken. The mode
  pill shows the speed ("HDR · 1/8"). When the ISO range can't hold the meter, a brief pill reads
  "Too dark for 1/8 s · −1.7", then the stops off the meter stay in the mode pill in amber; the
  film takes them (decision 2a). With the flash on (On or Auto, back camera) or in video mode, the
  camera exposes on auto and the setting stays as it is; the row then reads "Auto with flash". The shutter
  voice and the dark viewfinder follow the held speed. The slow-shutter pill also follows it, and
  the mode pill's amber slot shows the meter's error instead of the speed the label already shows.
- **Step 3** (`6a64ff7`): Camera controls and Video controls read the loaded film's box speed
  (`FilmStock.iso`), and with a held speed, that speed.

Verified on the host: the full unit tests (537, `DesignLintTest` included) and lint. Not
verified: everything on the phone (Step 4's checks), and the new previews
(`CameraShutterPriorityPreview`, `CameraControlsSheetPreview`, at 1.0× and 1.3×) have not been
rendered.

## On the phone (2026-12-14)

Release build of `57223f5` installed at 12:44 (`assembleRelease`, engine from 2026-12-03),
compiled with `speed-profile`.

- **Check 1, passed.** Back camera: exposure time 51 µs to 30 s, ISO 72 to 6400 (Silvr's manual
  cap is also 6400, so shutter priority has the whole range), longest frame duration 30 s. All
  twelve speeds are offered.
- **Check 5, passed.** Camera controls read "1/15 · ISO 800" with CineStill 800T loaded; with
  1/8 held, "1/8 · ISO 800" and the mode pill "HDR · 1/8".
- **Check 3, "Too dark" passed.** 1/1000 indoors: the pill "Too dark for 1/1000 s · −3.0", then
  "HDR · 1/1000 · −3.0" with the −3.0 in amber. The shutter was set back to Auto after.
- **Left:** check 2 (sky at +1 and +2 EV against the old build, noise in a dim room, ColorMatch
  at 0, +1, +2), the rest of check 3 (1/8 and 1/4 handheld with people moving, light trails at
  1/2 s, "Too bright" at 1/30 in daylight, 1 s asked against taken in the log), and check 4 (the
  shutter voice and dark viewfinder at 1/4 and 1 s). These need shots in the right light; none was
  taken.

