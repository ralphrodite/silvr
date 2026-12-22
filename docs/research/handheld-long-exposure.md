# Plan: handheld long exposures

**Status (2026-12-14):** approved (1a, 2a). Steps 1–3 built and committed (`6b09550` negs,
`94e542e` capture, `6f6bbe5` Shutter row note). Engine host tests pass (187 + 36), app unit
tests pass (544), lint has no errors, and the phone's engine is built into `jniLibs`. **Not yet
on the phone:** Step 4 needs the user's OK for the release build and the install. Also left:
this plan's "What was built" section, backlog #13 and `docs/handoff.md`. Besides the plan, the
RAW reader now takes every waiting frame and looks again after each close (a 16-frame burst can
outrun the disk); check that on the phone too. `merge_start`'s mode is a `long_exposure` flag,
not a `"mode"` string.

The goal: a slow shutter speed held in shutter priority (`docs/plan-film-exposure.md`) gives a
long exposure's look handheld. Whatever moves blurs over the whole time, and whatever stands
still stays sharp.

## What happened

The shot of 2026-12-14 12:49 (phone log): HDR with 1/2 s held, metered at 1/25 s and ISO 1275.
Shutter priority took two frames of 1/2 s at ISO 102, and the camera exposed the full 500 ms it
was asked for. The merge found the frames 10 px apart (`offsets [(0, 0), (10, -10)]`), moved 2685
of 3072 tiles and kept 40.9%.

Lining the frames up removes the shake *between* them, not the shake *within* each half second,
and that is the blur. With or without stabilisation, no single frame much longer than 1/15 s stays
sharp handheld (the slow-shutter warning for bursts starts there, `PocketCamera.kt:191`).

## The fix: one long exposure from short frames

When the held speed is longer than one sharp handheld frame, Silvr takes a run of short frames
back to back that together last the chosen time. It lines each frame up with the first to cancel
the hand's movement, then adds them all together, leaving nothing out:

- **Still things are sharp:** each frame is short, and the frames are lined up.
- **Moving things blur over the whole chosen time:** people walking, water, car light trails.
  That's the reason to choose the speed.
- **Noise is about that of one frame of the chosen time:** the frames together gather the same
  light. Each frame is exposed at the meter for its own length, as shutter priority does now.

### The frames

The phone fixes two numbers (read on 2026-12-14 from `dumpsys media.camera`):

- **The main camera has optical stabilisation** (`availableOpticalStabilization [0 1]`).
- **Its shortest full-size RAW frame is 50 ms** (4096×3072, `availableMinFrameDurations`), so at
  most 20 frames a second. A frame of 1/20 s or longer follows the one before with no gap, and a
  light trail stays unbroken. Shorter frames would leave gaps, and the trail would come out dashed.

So each frame lasts at least the camera's shortest RAW frame (read at bind, 50 ms here), with at
most 16 frames: `frames = min(16, floor(T / shortest))`, each `T / frames` long.

| Held speed | Frames | Each |
|---|---|---|
| 1/15 or faster | 1 | as held (as now) |
| 1/8 | 2 | 1/16 s |
| 1/4 | 5 | 1/20 s |
| 1/2 | 10 | 1/20 s |
| 1 s | 16 | 1/16 s |

Frames of 1/20 to 1/16 s are inside what stabilisation holds steady. The −2 EV frame stays out,
as decided for shutter priority (decision 3a there).

### The merge

negs' burst merge is built for the opposite job. It lines up each 32-pixel tile on its own
(`raw_merge.rs:697`) and leaves out tiles that differ between frames as ghosts (`:946`), so a
person walking would be frozen or dropped. A long exposure needs a second mode in the same merge:

- **One shift for the whole frame**, the hand's movement (`align`, `raw_merge.rs:666`), and no
  tile-by-tile shifts, so moving things keep their blur.
- **Every frame counted equally**, with no ghost rejection.
- **A running sum:** each frame is added as it arrives and then released. Today's merge holds
  every frame until the end (`finish_merge`, `:1485`), and 16 frames would take about 0.5 GB.

The shift is a translation only. A hand that rolls the phone during a second softens the corners;
that's a phone check, and rotation is under "Left out".

### Which shots

- **Shutter priority with RAW:** decision 1 below.
- **JPEG mode** can't stack the camera's JPEGs. It stays one long frame, and the Shutter row says
  so.
- **Auto is unchanged.** Android's auto exposure stays near 1/15 s or faster, and bursts already
  line up their frames.
- **Without negs** (it failed to start), bursts merge in Kotlin (`RawMerge.kt`), which holds every
  frame (about 42 MB each). A long exposure then keeps only its first frame: sharp, at the meter,
  with no motion blur.
- **The kept last burst** (`cache/last-burst`, for replaying merges) keeps only the first four
  frames of a long exposure, about 100 MB instead of 400 MB.

### The screen

- **The Shutter row's note says what a held speed takes:** "10 frames of 1/20 s"; in JPEG mode,
  "One frame · hold steady". It's a changing number, so tabular (`DESIGN.md:311`), in the row's
  note like white balance's "Lab, from the light".
- **Unchanged:** the mode pill ("HDR · 1/2"); the shutter voice, open for the whole half second;
  the dark viewfinder; the meter's warning.
- **The slow-shutter "hold steady" pill stays.** The frames are lined up by shift only, so a
  steady hand still helps.

## Your decisions

1. **Which modes stack a slow held speed:** (a) **HDR, Night and RAW alike** (recommended: the held
   speed is the intent, and one long RAW frame handheld always blurs), or (b) only HDR and Night,
   with RAW kept as one true long frame for a phone on a tripod.
2. **A phone on a tripod:** (a) **always stack** (recommended for now: on a tripod the stack gives
   the same picture, with a little more noise from reading out several frames), or (b) detect a
   still phone with the gyroscope and take one true long frame. (b) needs tuning on the phone, so
   it's under "Left out" unless you want it now.

## Steps

1. **Engine (negs, Rust, host-tested):** the long-exposure mode in `raw_merge.rs` and
   `merge_start`'s `"mode"`. Host `cargo test` with synthetic frames: a shifted still scene comes
   out sharp, a moving bright dot becomes an unbroken trail, and a "ghost" is kept, not left out.
   An entry in `VENDORED.md`. Built with `build_engine.ps1 -Profile android`, with Gradle stopped.
2. **Capture (code only, unit-tested):** a pure `longExposurePlan(T, shortestFrameNs)` that gives
   frames and length (the table above is its test); the capture that runs it; the shortest RAW
   frame read at bind and logged; the merge mode passed to negs; the Kotlin fallback; the kept
   burst's four frames.
3. **The Shutter row's note (code only, unit-tested),** with a preview at 1.0× and 1.3×.
4. **One phone session (with your OK for the build and the install).** Every issue listed first,
   then fixed in one batch with one build.

One commit per step.

## Phone checks (Step 4)

1. **Light trails** at 1/2 s and 1 s, handheld: unbroken, with a sharp street.
2. **People walking** at 1/4 s, handheld: they blur, and the room is sharp.
3. **Corners** at 1 s: rotation blur, if any.
4. **Develop time and memory** for 16 frames against the 2-frame burst's 815 ms (`merge_finish`
   in the log); the cache emptied after.
5. **The 1/2 s shot from 12:49 again,** for comparison.

## Left out (ask if you want any)

- **Rotation in the alignment** (a similarity transform fitted to the tiles' shifts).
- **Tripod detection with the gyroscope** (decision 2b).
- **Darker frames for highlight room:** frames exposed under the meter and added back up, for
  light trails' bright cores. It needs the merge to carry the gain to the develop.
- **Long exposures in video.**
