---
name: Silvr — Full Google Material 3 Expressive
description: Film-seeded dynamic OKLab Material 3 Expressive Android 16 camera and darkroom editor with Google Sans Flex, Material Shapes, animated tonal cross-fades, and a strictly achromatic photo matte.
colors:
  primary: "#F28842"
  on-primary: "#18120E"
  primary-container: "#5C3923"
  on-primary-container: "#F4CEB7"
  secondary-container: "#372A23"
  on-secondary-container: "#EFDBD1"
  surface-lowest: "#110D0B"
  surface: "#18120E"
  surface-low: "#201915"
  surface-container: "#271E1A"
  surface-high: "#322721"
  surface-highest: "#3C302A"
  on-surface: "#F4E6DF"
  on-surface-variant: "#CEB9AE"
  outline: "#8C796F"
  outline-variant: "#4B3E37"
  photo-matte: "#0E0E0E"
  on-photo-matte: "#E6E6E6"
  on-photo-matte-variant: "#A8A8A8"
  live: "#F4B15A"
  on-live: "#2B1A05"
  live-container: "#4A3212"
  on-live-container: "#FFDDB0"
  error: "#FFB4A8"
  on-error: "#3B0A06"
  error-container: "#6A1E16"
  on-error-container: "#FFDAD4"
  scrim: "#8F080808"
typography:
  display-large:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "57sp"
    fontWeight: 400
    lineHeight: "64sp"
    fontVariation: "ROND 100"
  headline-large:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "32sp"
    fontWeight: 500
    lineHeight: "40sp"
    fontVariation: "ROND 100"
  headline-small:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "24sp"
    fontWeight: 500
    lineHeight: "32sp"
    fontVariation: "ROND 100"
  title-large:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "22sp"
    fontWeight: 500
    lineHeight: "28sp"
  title-medium:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "16sp"
    fontWeight: 600
    lineHeight: "24sp"
  title-small:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "14sp"
    fontWeight: 600
    lineHeight: "20sp"
  body-large:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "16sp"
    fontWeight: 400
    lineHeight: "24sp"
  body-medium:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "14sp"
    fontWeight: 400
    lineHeight: "20sp"
  body-small:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "12sp"
    fontWeight: 400
    lineHeight: "16sp"
  label-large:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "14sp"
    fontWeight: 600
    lineHeight: "20sp"
  label-medium:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "12sp"
    fontWeight: 600
    lineHeight: "16sp"
  label-small:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "11sp"
    fontWeight: 600
    lineHeight: "16sp"
  card-label:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "11sp"
    fontWeight: 600
    lineHeight: "13sp"
  tabular-hero:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "56sp"
    fontWeight: 600
    lineHeight: "60sp"
    fontFeature: "tnum"
    fontVariation: "ROND 100"
  tabular-large:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "24sp"
    fontWeight: 500
    lineHeight: "28sp"
    fontFeature: "tnum"
  tabular-medium:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "15sp"
    fontWeight: 500
    lineHeight: "20sp"
    fontFeature: "tnum"
  tabular-small:
    fontFamily: "Google Sans Flex, sans-serif"
    fontSize: "13sp"
    fontWeight: 600
    lineHeight: "16sp"
    fontFeature: "tnum"
rounded:
  extra-small: "4dp"
  small: "8dp"
  medium: "12dp"
  large: "16dp"
  large-increased: "20dp"
  extra-large: "28dp"
  extra-large-increased: "32dp"
  extra-extra-large: "48dp"
  full: "9999dp"
spacing:
  x1: "4dp"
  x2: "8dp"
  x3: "12dp"
  x4: "16dp"
  x5: "20dp"
  x6: "24dp"
  x8: "32dp"
  x12: "48dp"
  x16: "64dp"
components:
  shutter-primary:
    backgroundColor: "{colors.on-surface}"
    rounded: "{rounded.full}"
    size: "80dp"
  shutter-seat:
    backgroundColor: "{colors.surface-container}"
    width: "152dp"
    height: "92dp"
  mode-pill:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.on-surface}"
    typography: "{typography.label-large}"
    rounded: "{rounded.full}"
    height: "40dp"
  floating-toolbar:
    backgroundColor: "{colors.surface-container}"
    textColor: "{colors.on-surface}"
    rounded: "{rounded.full}"
    height: "64dp"
  toolbar-fab:
    backgroundColor: "{colors.primary}"
    textColor: "{colors.on-primary}"
    rounded: "{rounded.large-increased}"
    size: "64dp"
  list-row:
    backgroundColor: "{colors.surface-container}"
    textColor: "{colors.on-surface}"
    rounded: "{rounded.large-increased}"
    padding: "12dp 16dp"
  film-card:
    backgroundColor: "{colors.surface-container}"
    textColor: "{colors.on-surface}"
    typography: "{typography.card-label}"
    rounded: "{rounded.large}"
    size: "76dp"
  button-destructive:
    backgroundColor: "{colors.error-container}"
    textColor: "{colors.on-error-container}"
    typography: "{typography.label-large}"
    rounded: "{rounded.full}"
    height: "48dp"
---

# Design System: Silvr — Full Google Material 3 Expressive

## Overview

**Creative North Star: "The Emulsion-Harmonized System Camera"**

Silvr is a native Android 16 spectral film camera and editor built directly on **Compose Material 3 Expressive** (`material3 1.5.0`, `MaterialExpressiveTheme`, `MotionScheme.expressive()`). It behaves like a first-party Google Android 16 system app — standing beside Pixel Camera, Google Photos, Recorder, and Android Settings — while adapting its entire tonal palette dynamically to the photochemical emulsion loaded in the camera.

Rather than locking chrome into static warm brown or sterile charcoal, `silvrColorScheme(filmTheme)` derives a complete dark OKLab tonal ladder (`surfaceLowest` through `surfaceHighest`, `secondaryContainer`, `onSurface`, `outline`, `primary`, and `primaryContainer`) from the active film stock's accent and cross-fades it smoothly on `MotionScheme.expressive().defaultEffectsSpec()` whenever a stock changes. Monochrome films collapse chroma cleanly onto pure neutral graphite. Directly behind developed photographs on Viewer, Roll grid, and Editor canvases, the ground stays strictly achromatic `#0E0E0E` so emulsion tone and paper colour remain unskewed.

Silvr refuses both frozen static chrome and retro camera-body skeuomorphism (3D rubber keycaps, metallic bezels, seven-segment digits, `.shadow` halos, gradients, and forced all-caps labels). Design tokens live in [Theme.kt](app/src/main/java/app/silvr/ui/Theme.kt), film stock seeds in [FilmPalette.kt](app/src/main/java/app/silvr/ui/FilmPalette.kt), and reusable M3 Expressive components in [app/src/main/java/app/silvr/ui/expressive/](app/src/main/java/app/silvr/ui/expressive/).

**Key Characteristics:**
- Dynamic OKLab M3 dark tonal scheme seeded from `FilmTheme.accent` with smooth cross-fades on stock change and WCAG AA (`>= 4.5:1`) verified across all stocks (`DesignLintTest`).
- Strictly achromatic `#0E0E0E` `photoMatte` behind photographs so colour judgement stays calibrated.
- Expressive Google Sans Flex typography (`ROND 100` Display/Headline/Countdown numerals and `tnum` tabular live readouts) paired exclusively with Material Symbols Rounded icons (`Symbols.kt`).
- Real M3E spring physics: `ButtonGroup` neighbour-squish, `IconButtonDefaults.shapes()` press morphs, `MaterialShapes` morphs (`Cookie4Sided`, `Cookie9Sided`, `Cookie12Sided`, `Square`), wavy progress indicators, and collapsing `MediumFlexibleTopAppBar`.

## Colors

The palette balances Google system-app subtle tonal tinting across UI surfaces with strict semantic isolation for live camera states (`live`), failures (`error`), and achromatic photography (`photo-matte`). Frontmatter values above represent the default Portra 400 scheme (`FilmPalette.Default`); every dynamic role adapts smoothly per loaded stock.

### Primary
- **Film-Seeded Primary (`primary`, `on-primary`)**: Softened from `FilmTheme.accent` via `filmPrimaryFor()` until clearing `>= 4.5:1` contrast against both `surface` and `surface-container` while staying at least `MIN_TINT_TO_LIVE` (`8.0` OKLab ×100 units) apart from live amber. Used for active `ConnectedChoice` toggles, active `SilvrFloatingToolbar` tabs, emphasized Save/Edit FABs, selected film borders, slider handles/tracks, and Settings headers.
- **Film-Seeded Primary Container (`primary-container`, `on-primary-container`)**: Deep 22% accent mix over `surface-high` for `HeroBadge` (`NotAsked`), `ChipChoice` active pills, loaded film card headers, and contextual active toggles (`Keep`, `Auto`).

### Secondary
- **Tonal Neutral Companion (`secondary-container`, `on-secondary-container`)**: Low-chroma OKLab step (`L = 0.297`, `C = 0.024`) backing inactive connected segments, secondary toolbar buttons, and subdued Save FABs (`unsaved = false`).

### Tertiary & Fixed Semantics
- **Live Amber (`live`, `live-container`)**: Slow-shutter warnings (`<= 1/15 s` HDR/Night or `<= 1/30 s` single frame/fallback), HDR-to-RAW fallbacks, `TileDevelopRing` / `DevelopIndicator` progress, burst `SilvrShutter` `Cookie9Sided` pulse ring, self-timer `CountdownBadge`, video record dot, un-saved RAW warnings, and reclaimable (>30 day) storage share bars.
- **Failure & Destructive Crimson (`error`, `error-container`)**: Tonal `SilvrDestructiveButton` (`Delete`, `Purge`), destructive `SilvrDialog` confirmations, and storage/develop failure messages.

### Neutral & Matte
- **Dynamic Tonal Surface Ladder (`surface-lowest` .. `surface-highest`)**: Six flat OKLab steps (`L = 0.163..0.321`, `C = 0.009..0.021` scaled down to `0` chroma for B&W films) separating app background, sheets/docks, list groups, buttons, and slider tracks without drop shadows.
- **Dynamic Shutter (`on-surface`)**: Both `Silvr.shutter` (outer ring and morphing inner disc) and primary ink follow dynamic `onSurface`, shifting harmoniously from warm cream (Portra) to cool alabaster (Ektachrome) to neutral white (HP5 Plus).
- **Photo Matte (`photo-matte`, `on-photo-matte`, `on-photo-matte-variant`)**: Strictly achromatic `R = G = B` matte (`#0E0E0E`) behind every photograph in Viewer, Roll Grid, and Editor.

**The Dynamic Tonal Harmony Rule.** Screens and `ui/expressive/` components must never hardcode surface or ink hexes; read `MaterialTheme.colorScheme.*`, `Silvr.overlay` (`surface` at 72% alpha), or `Silvr.shutter` (`onSurface`), animating transitions through `SilvrTheme`.

**The Neutral Matte Rule.** Any canvas rendering a still photograph (`ViewerScreen`, `EditorScreen`, `FramedPhoto`) sits directly on strictly achromatic `SilvrColors.photoMatte`.

**The Semantic Restraint Rule.** Amber (`SilvrColors.live`) signals live hardware/develop/warning states; crimson (`SilvrColors.error`) signals errors or destructive actions; film tint (`primary`) never overlaps live amber (`>= 8.0` OKLab distance).

## Typography

**UI & Display Face:** Google Sans Flex (`res/font/google_sans_flex.ttf`, SIL OFL 1.1) with `ROND 0` on UI text and `ROND 100` (`GoogleSansFlexRounded`) on Display, Headline, and Countdown Hero figures.
**Numeric Variant:** `fontFeatureSettings = "tnum"` (`SilvrTabularType`) on all changing readouts (`hero`, `large`, `medium`, `small`).

**Character:** Warm, humanist Google Android 16 system typography in natural sentence case, paired with non-jittering tabular numerals for optical telemetry, sliders, and storage totals. `.uppercase()` is forbidden inside `ui/expressive/`.

### Hierarchy
- **Display & Headline (`displayLarge`..`headlineSmall`, `ROND 100`)**: Expressive collapsing `MediumFlexibleTopAppBar` expanded titles (`Settings`, `RAW archive`), `PermissionGate` prompts (`headlineSmall`), and empty-state headings.
- **Title (`titleLarge` 22 sp, `titleMedium` 16 sp, `titleSmall` 14 sp)**: `SilvrTopBar` titles, modal sheet headings, stock names, and day/group headers.
- **Body (`bodyLarge` 16 sp, `bodyMedium` 14 sp, `bodySmall` 12 sp)**: List row labels, helper descriptions, dialog prose, and leaflet copy.
- **Label (`labelLarge` 14 sp, `labelMedium` 12 sp, `labelSmall` 11 sp, `SilvrCardLabel` 11/13 sp)**: `ConnectedChoice` options, buttons, floating toolbar tabs, tile tags, and two-line `FilmCard` names (`SilvrCardLabel`).
- **Tabular (`Silvr.tabular.hero` 56 sp, `large` 24 sp, `medium` 15 sp, `small` 13 sp)**: Self-timer countdown, archive totals, slow-shutter pill, exposure scale, ZoomStops, slider value pills, and tile byte labels.

**The Sentence-Case Rule.** Every label, chip, group title, and button is authored in sentence case to match TalkBack output and Google Android system conventions cleanly.

## Layout

All screens use edge-to-edge layout on a `4 dp` spatial grid (`Space.x1` through `Space.x16`), enforcing `48 dp` minimum touch targets (`SilvrSize.TouchTarget`) and at least `8 dp` separation between adjacent interactive targets. Only the live Camera viewfinder runs immersive (system bars hidden with `displayCutout` top clearance and `mandatorySystemGestures` bottom clearance); Viewer, Editor, Roll, All Films, Settings, and RAW Archive show transparent dark edge-to-edge system bars with `displayCutout` unioned on every top bar (`SilvrTopBar` and `SilvrCollapsingTopBar`).

- **Camera (`CameraScreen`, `PocketCamera`, `CameraDeck`, `CameraPanels`)**: Unobstructed `weight(1f)` viewfinder fitted to the frame aspect (`fitViewfinder`) with floating `44 dp` `OverlayIconButton` flash (start, inside `48 dp` touch frame), `AnimatedContent` `ModePill` / `StatusPill` (centre), `44 dp` `OverlayIconButton` settings (end), `ZoomStops` (snapping discrete stop labels immediately on tap while showing live decimal zoom during pinch), tap-to-focus reticles, and vertical EV `ExposureScale`. Below on the dynamic surface, in a deck whose height never changes: compact `FilmTriggerPill` (`FilmRollArt` + loaded stock name + chevron) opening the `FilmTray` on tap so the viewfinder stays calm by default (the `76 dp` `FilmCarousel` of `FilmRollArt` + 2-line `SilvrCardLabel` + `AllFilmsCard` on a `surface` strip that rises from the deck's top edge over the bottom of the viewfinder without resizing it; while it is open the `ZoomStops` hide, the viewfinder's alert and advisor pills lift above it, and touches on the strip never reach the viewfinder), shutter row (`RoundIconButton` flip, `80 dp` `SilvrShutter` on `Cookie4Sided` `ShutterSeat`, `LastShotButton` with `CircularWavyProgressIndicator` driving the Camera → Viewer zoom origin), and centred `CaptureSwitch` (`Photo | Video`).
- **All Films (`PocketFilmPicker`)**: Full-screen `SilvrScreen` + `SilvrTopBar`, `ConnectedChoice` stock type tabs, 3-column proportionally scaled `FilmCard` grid, and stock leaflet footer.
- **Roll Grid & Viewer (`FilmRollGrid`, `RollModals`, `RollThumbnails`, `ViewerScreen`, `ViewerDetails`)**: Collapsible/clean `SilvrTopBar` + `ConnectedChoice` filter row (`All`, `Favs`, `HDR`, `Film`) with a `ChipChoice` film-stock strip under `Film` + 3-column grid with `TileDevelopRing` overlays + floating multi-select `SilvrFloatingToolbar`; Viewer renders edge-to-edge `HorizontalPager` on `photoMatte`, `DevelopIndicator`, EXIF + `SilvrHistogramSpark` footer, and floating action toolbar.
- **Editor — Layout C (`EditorScreen`, `EditorPanels`, `EditorSheets`, `EditorPhoto`)**: Full-height `SilvrColors.photoMatte` workspace with `SilvrTopBar` (`Looks`, `Undo`, `Redo`), centred zoomable/pannable `FramedPhoto` (`weight(1f)`, `1×..4×` pinch + `1× ↔ 2.5×` double-tap + pixel-locked press-and-hold original compare), overlaid bottom-centre `StatusPill` (`StatusTone.Accent` for active tools like `"Auto editing"` / `"Metering"` / `"Tap something grey"`, `Neutral` for `"Camera original"` / `"Saved"`, `Caution` for warnings, `Error` for failures), collapsible spring `EditorFloatingPanel` (tool chips + `SilvrSlider` / `ConnectedChoice` or `FilmWorkspaceHeader` + `FilmStrip` + `CircularWavyProgressIndicator` + utility row), and bottom `SilvrFloatingToolbar` (`Film`, `Adjust`, `Effects`, `Crop`) paired with the attached `64 dp` Save FAB.
- **Settings, RAW Archive & Permission Gate (`SettingsScreen`, `RawFilesScreen`, `PermissionGate`)**: Unified `SilvrScreen` (`scheme.surface`) + `SilvrCollapsingTopBar` (`MediumFlexibleTopAppBar` + `displayCutout` insets + `exitUntilCollapsedScrollBehavior` + tabular subtitle readouts), consolidated `Storage` segmented group with honest kept-RAW counts and `SilvrWavyLinearProgress`, single-rail segmented `ListGroup` cards (`SilvrSize.ListGap = 2.dp`) with `PickerListRow` radio `SilvrSheet` pickers, 3-column RAW archive tiles with conditional empty-state hierarchy and tonal `SilvrDestructiveButton` bar, and centred `Cookie12Sided` `HeroBadge` permission prompt.

**The Spatial Grid Rule.** Every `.dp` size and spacing constant lives exclusively in `Theme.kt` (`Space.*` or `SilvrSize.*`) on the `4 dp` grid plus `{0.5, 1, 2} dp` strokes; `DesignLintTest` rejects any raw `.dp` literal outside `Theme.kt`.

## Elevation & Depth

Silvr renders **flat tonal surface layering with zero drop shadows and zero gradients**. Depth separates through the dynamic six-step OKLab surface ladder (`surfaceContainerLowest` through `surfaceContainerHighest`), `Silvr.overlay` (`surface` at `72%` alpha over camera pixels), `0.5 dp` `outlineVariant` dividers, and animated `2 dp` `primary` selection outlines.

**The Flat Tonal Elevation Rule.** Never use `Modifier.shadow(...)` or `Brush.*Gradient` anywhere in `app/src/main/java/app/silvr/ui/`; separate visual layers strictly with dynamic surface container tokens and hairline strokes (`DesignLintTest.noDropShadowsInUi`, `DesignLintTest.noGradientsInUi`).

## Shapes

Silvr uses Material 3 Expressive corners (`SilvrShape` in `Theme.kt`) alongside geometric `MaterialShapes` (`MorphShape` strictly encapsulated inside `ui/expressive/` per `DesignLintTest.materialShapesOnlyInKit`):
- **`ExtraSmall` (`4 dp`)**: `ListGroup` middle rows (`ListMiddle`) and inner segmented junctions (`ListFirst` / `ListLast` inner corners).
- **`Small` (`8 dp`)**: Compact film-strip inner thumbnails and small chips.
- **`Medium` (`12 dp`)**: `ChipChoice` filter chips, pressed `IconButton` morph targets, RAW tiles, and `SilvrSlider` handle/track geometry.
- **`Large` (`16 dp`)**: `FilmCard` (`76 dp`), film strip cards, gallery tiles, and viewfinder aperture corners.
- **`LargeIncreased` (`20 dp`)**: Attached floating toolbar FABs (`64 dp`), `ListGroup` outer corners (`ListOnly`, `ListFirst`, `ListLast`), and `EditorFloatingPanel` cards.
- **`ExtraLarge` (`28 dp`)**: Bottom sheet top caps (`SheetTop`) and Stock leaflet cards.
- **`Full` (`CircleShape`)**: `OverlayIconButton`, `RoundIconButton`, `SilvrFloatingToolbar` capsule, `ConnectedChoice` active toggle morph, `ModePill`/`StatusPill`, `SilvrShutter` ready ring, and primary buttons.
- **`MaterialShapes`**: `Cookie4Sided` (`ShutterSeat`), `Cookie9Sided` (`SilvrShutter` exposing disc + `CountdownBadge`), `Cookie12Sided` (`HeroBadge`), `Square` (`SilvrShutter` timer/record stop).

**The Expressive Shape Grammar Rule.** `MaterialShapes`, `RoundedPolygon`, and `Morph` calls live exclusively inside `app/src/main/java/app/silvr/ui/expressive/`, and all numeric `RoundedCornerShape` definitions live exclusively in `Theme.kt`.

## Components

Every UI primitive sits in [app/src/main/java/app/silvr/ui/expressive/](app/src/main/java/app/silvr/ui/expressive/) built cleanly atop `androidx.compose.material3` `1.5.0`:

### Navigation & Chrome (`ExpressiveChrome.kt`)
- **`SilvrTopBar` & `SilvrCollapsingTopBar`**: Unified back navigation (`IconButtonDefaults.shapes()` press morph) with semantic headings; Settings & RAW Archive use M3E `MediumFlexibleTopAppBar` wired to `exitUntilCollapsedScrollBehavior()`.
- **`SilvrFloatingToolbar`**: M3E `HorizontalFloatingToolbar` capsule paired with a `64 dp` attached primary `FloatingToolbarDefaults` FAB (`emphasized` shifts from `secondaryContainer` to vivid `primary`); enters/exits on `MotionScheme.expressive()` springs.
- **`SilvrSheet` & `SilvrDialog`**: Modal bottom sheets (`enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)`, `SheetTop` corners) and Material dialogs with distinct `onDismissAction` vs cancel/destructive confirm roles.
- **`ListGroup`, `ListRow`, `PickerListRow`, `SwitchRow`, `ChoiceListRow`**: Segmented cards separated by `2 dp` (`SilvrSize.ListGap`) using `ListFirst` / `ListMiddle` / `ListLast` corner morphs; `PickerListRow` pairs a tonal value pill and Material Symbol chevron with a spacious segmented radio `SilvrSheet`.
- **Progress Indicators**: `DevelopIndicator` (`ContainedLoadingIndicator`), `TileDevelopRing` (`CircularWavyProgressIndicator`), `LastShotButton` ring, and `SilvrWavyLinearProgress` (`LinearWavyProgressIndicator`).

### Capture & Shutter (`ExpressiveCapture.kt`, `ExpressiveShutter.kt`, `ExpressiveFilm.kt`)
- **`SilvrShutter` & `ShutterSeat`**: `80 dp` circular `Silvr.shutter` (`onSurface`) ring over a `152 × 92 dp` `Cookie4Sided` `ShutterSeat`; inner disc scales `0.86×` on press and morphs via `Morph` from Circle -> `Cookie9Sided` (exposing burst, amber breathing ring) -> rounded `Square` (countdown/recording stop).
- **`ModePill` ↔ `StatusPill`**: `AnimatedContent` pill with semantic `StatusTone` (`Neutral`, `Accent`, `Caution`, `Error`), animated container/ink colours (`fastEffectsSpec`), and `animateContentSize` (`fastSpatialSpec`).
- **`FilmTriggerPill`, `FilmCarousel`, `FilmCard`, `FilmRollArt`**: Compact loaded-film pill (hidden-by-default carousel trigger) plus proportional painted film canisters (`FilmRollArt`) above 2-line `SilvrCardLabel`s with animated selection borders and dots (`38%` alpha during bursts).

### Choice & Precision (`ExpressiveChoice.kt`, `ExpressiveSlider.kt`)
- **`ConnectedChoice`**: M3E `ButtonGroup` + `Modifier.animateWidth` neighbour-squish + `ToggleButton` checked pill morph (`40 dp` min height), for up to five short options that all fit on one line: capture mode, film format, frame ratio, self-timer, exposure meter, colour space, roll filters, film type tabs. The same setting uses the same row and the same words wherever it appears (camera controls and Settings).
- **`ChipChoice`**: Scrollable M3 `FilterChip` strip (`48 dp` min height) for longer or open-ended lists that may scroll: white balance presets, interval delays, the roll's film-stock filter.
- **`SilvrSlider` & `ExposureControl`**: M3 slider with `tickEvery` grid markers, detent haptic snaps on default, piecewise-linear centering for asymmetric ranges (`Temperature`, `Tint`, `Halation`, dynamic WB presets) so untouched defaults sit dead-centre with zero active fill, and tabular value readouts.

## Do's and Don'ts

### Do:
- **Do** read every surface, ink, outline, and accent colour from `MaterialTheme.colorScheme.*`, `Silvr.overlay`, `Silvr.shutter`, or `SilvrColors` (`live`, `error`, `photoMatte`, `scrim`).
- **Do** define all `.dp` metrics (`4 dp` grid + `{0.5, 1, 2}` strokes), typography styles, and `RoundedCornerShape` radii exclusively in `Theme.kt`.
- **Do** animate state, size, shape, and colour transitions through `MaterialTheme.motionScheme` while respecting `rememberReducedMotion()` (which turns every transition into a snap or a plain fade).
- **Do** move between screens the way they connect: Camera → Viewer zooms out of the last-shot thumbnail and back into it; Roll grid → Viewer zooms from the tapped tile; other screen pushes slide `64 dp` (`Space.x16`) with a `0.97×` scale and a fade; the editor slides between shots in the swipe's direction and cross-fades its tabs and tools; every pushed screen (Viewer, Editor, Settings, RAW archive, All films) follows the predictive-back gesture through `PredictiveBackScreen`.
- **Do** keep `48 dp` minimum touch targets, TalkBack semantics (`heading()`, roles, descriptions), and tabular `tnum` numerals on every changing number, verified at both `1.0x` and `1.3x` font scale.

### Don't:
- **Don't** add `Modifier.shadow`, `Brush.*Gradient`, hardcoded `Color(0x..)` outside `Theme.kt`/`FilmPalette.kt`, or raw `.dp` literals outside `Theme.kt`.
- **Don't** use `MaterialShapes`, `RoundedPolygon`, `Morph`, or `.uppercase()` rules loosely across screen files (`MaterialShapes` only in `ui/expressive/`, sentence case everywhere).
- **Don't** place tinted chrome directly behind developed photographs on Viewer or Editor canvases (always `SilvrColors.photoMatte` `#0E0E0E`).
- **Don't** reintroduce legacy `ui/darkroom/`, `ui/pocket/`, `Darkroom*` tokens, SF Symbol drawables, or bundled legacy fonts (`DesignLintTest.noDarkroomKitLeft`).
