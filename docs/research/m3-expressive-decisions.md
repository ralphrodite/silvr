# Silvr — Full Google Material 3 Expressive Plan

**Status: built (`15ad429`..`a72a50e`) and merged into `video-mode` (`c7efccc`, 2026-12-02).** `DESIGN.md` is now the source of truth for the screens; this plan keeps the decisions behind it. Overrides all prior UI plans (the earlier warm-brown hybrid `plan-ui-rebuild-m3-expressive.md`, `DESIGN.md` Silvr Pocket, and the Native Android 16 Darkroom direction). Carries forward the foundations, kit, Camera, All Films, Roll, and Viewer work already landed on `ui-m3-expressive` up to `f5e9b85`, refactoring them onto dynamic stock-seeded M3 Expressive surfaces and full M3E motion physics before finishing Editor, Settings, RAW Archive, and Permission Gate.

## Locked Decisions (2026-12-01)

| Decision | Choice |
|---|---|
| **Dynamic colour seed** | **Film stock accent** — the entire M3 dark tonal scheme derives from the loaded stock's `FilmTheme.accent` and smoothly cross-fades on stock switches. |
| **Surface tint strength** | **Google system-app balance** — subtle hue-tinted dark surfaces (`surfaceLowest` → `surfaceHighest`, low M3 Neutral chroma) paired with a vivid, WCAG-checked `primary` accent. |
| **Camera shutter colour** | **Follows dynamic `onSurface`** — shifts harmoniously with the loaded stock (warm cream on Portra, cool alabaster on Ektachrome, neutral crisp white on HP5). |
| **Film card art & labels** | Permanent coloured film rolls (`FilmRollArt`, proportionally scaled) + up-to-2-line labels (`SilvrCardLabel`, 11/13 sp) with maker prefixes on bare codes (`CineStill / 800T`, `Fuji / C200`, `Lomo / Color 100`). |
| **Camera layout** | Clean viewfinder (no telemetry line), no EV button (drag + sheet + mode pill shift), Photo \| Video switch below the shutter (Video disabled until video capture ships), no Roll button (reached via last shot → Viewer → Grid), slow-shutter pill 3 s (30 s cooldown) then amber speed in mode pill (1/15 s burst, 1/30 s single frame & fallback). |
| **Editor layout** | **Layout C (floating toolbar)** — photo fills the screen on the neutral matte, floating toolbar + attached Save FAB, rising panel above it. |
| **Photo matte** | Strictly achromatic `#0E0E0E` (`R = G = B`) behind photographs in Viewer, Roll grid, and Editor. |
| **Progressive blur** | Deferred follow-up once `compileSdk 37.1` / Jetpack Compose `1.13` (`BOM 2026.11.01`) is installed. |

---

## 1. Core Thesis: Native Google System App in Material 3 Expressive

Silvr behaves and feels like a first-party Google Android 16 app (Pixel Camera, Google Photos, Settings, Recorder) built natively on **Compose Material 3 Expressive** (`material3 1.5.0`, `MaterialExpressiveTheme`, `MotionScheme.expressive()`):

- **Dynamic tonal color everywhere — no frozen warm-brown palette.** Every surface step, ink, outline, tonal button, and floating overlay derives dynamically from the loaded film stock's accent, matching Google's Material You / M3 Expressive tonal palettes.
- **Expressive motion everywhere — no hard snapping.** Switching film stocks smoothly cross-fades the entire color scheme; connected button groups squish neighbours on press; icon buttons morph shape on press; pills, zoom stops, cards, toolbars, and top bars move on `MaterialTheme.motionScheme` springs.
- **Neutral matte behind photos.** Surfaces directly behind photographs (Viewer, Roll grid, Editor photo canvas) stay strictly achromatic (`#0E0E0E`) so film colour judgement is never skewed.

---

## 2. Dynamic Color Architecture (`Theme.kt` & `FilmPalette.kt`)

`silvrColorScheme(filmTheme)` generates a complete **Material 3 dark tonal palette** in OKLab from `filmTheme.accent`:

- **Dynamic roles (read via `MaterialTheme.colorScheme.*`, `Silvr.overlay`, `Silvr.shutter`):**
  - `surfaceContainerLowest` → `surfaceContainerHighest` (`L = 0.163..0.321`, `C = 0.009..0.021` scaled by seed chroma so B&W stocks land cleanly on pure neutral graphite).
  - `secondaryContainer` / `onSecondaryContainer` (`L = 0.297 / 0.905`, `C = 0.024 / 0.026`).
  - `onSurface` / `onSurfaceVariant` / `outline` / `outlineVariant` (`L = 0.935 / 0.800 / 0.590 / 0.375`).
  - `primary` / `onPrimary` / `primaryContainer` / `onPrimaryContainer` (WCAG AA ≥ 4.5:1 on both `surface` and `surfaceContainer`, and OKLab distance ≥ 8 from amber `live`).
  - `Silvr.overlay`: `MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)`.
  - `Silvr.shutter`: `MaterialTheme.colorScheme.onSurface`.
- **Protected constant semantics (`SilvrColors`):**
  - Achromatic photo matte: `photoMatte` (`#0E0E0E`), `onPhotoMatte` (`#E6E6E6`), `onPhotoMatteVariant` (`#A8A8A8`).
  - Live semantic: `live` (`#F4B15A`), `onLive`, `liveContainer`, `onLiveContainer`.
  - Error semantic: `error` (`#FFB4A8`), `onError`, `errorContainer`, `onErrorContainer`.
  - Scrim: `scrim` (`#8F080605`).
- **Animated theme cross-fade:** `SilvrTheme` animates all dynamic `ColorScheme` tokens with `animateColorAsState` using `MotionScheme.expressive().defaultEffectsSpec()` (or `snap()` under `rememberReducedMotion()`).

---

## 3. Full Material 3 Expressive Motion & Component Physics

All transitions use `MaterialTheme.motionScheme` (`MotionScheme.expressive()`): spatial springs for size, shape, and position; effects springs for color and opacity. Every animation respects `rememberReducedMotion()`.

| Surface / Control | Expressive Motion & Component |
|---|---|
| Theme switch | Animated `ColorScheme` cross-fade (`defaultEffectsSpec`) |
| `ConnectedChoice` | M3E `ButtonGroup` + `Modifier.animateWidth(interactionSource)` neighbour-squish + `ToggleButton` checked corner morph |
| `OverlayIconButton`, `RoundIconButton`, toolbar icons | `IconButtonDefaults.shapes()` round → squircle press morph |
| `SilvrShutter` | Circle → `Cookie9Sided` during burst, Circle → rounded `Square` on timer/record, spring press scale, on `Cookie4Sided` seat |
| `ModePill` ↔ `StatusPill` | `AnimatedContent` + `animateContentSize(fastSpatialSpec)` + `animateColorAsState(fastEffectsSpec)` |
| `ZoomStops` | Animated active indicator colour & text (`fastEffectsSpec`) |
| `FilmCard` & `FilmCarousel` | Animated border/dot on load (`fastSpatialSpec`/`fastEffectsSpec`); 38% burst dimming (`fastEffectsSpec`) |
| `SilvrFloatingToolbar` | Spring `slideInVertically` + `fadeIn` (`defaultSpatialSpec`/`fastEffectsSpec`) |
| Developing indicators | `CircularWavyProgressIndicator` on `LastShotButton` & `TileDevelopRing`; `ContainedLoadingIndicator` (`DevelopIndicator`) over Viewer photo; `LinearWavyProgressIndicator` for batch/storage bars |
| Settings & RAW Archive top bars | Collapsing `MediumFlexibleTopAppBar` (`exitUntilCollapsedScrollBehavior`) |

---

## 4. Typography, Shapes, Elevation & Assets

- **Font:** Google Sans Flex (`res/font/google_sans_flex.ttf`, `ROND 100` on Display/Headline/Countdown numerals, `tnum` tabular figures on live readouts, Sentence-Case Rule, `SilvrCardLabel` 11/13 sp).
- **Icons:** Material Symbols Rounded (`Symbols.kt`, Apache-2.0).
- **Shape:** M3E corner scale (`4, 8, 12, 16, 20, 28, 32, 48, Full`) + `MaterialShapes` strictly inside `ui/expressive/`.
- **Elevation:** Flat tonal surfaces (`no Modifier.shadow`, `no Brush.*Gradient`).
- **Dependencies:** Compose BOM `2026.09.00` + `material3 = 1.5.0` (stable Expressive components).

---

## 5. Verification & `DesignLintTest` Guardrails

- All 52 film stocks' full dynamic tonal palettes verified ≥ 4.5:1 WCAG AA across every surface step and primary/secondary container pair.
- Static surface/ink tokens forbidden outside `Theme.kt` once migrated — screens and `ui/expressive/` must read `MaterialTheme.colorScheme.*`, `Silvr.overlay`, and `Silvr.shutter`.
- `photoMatteIsAchromatic`, `photoScreensUseTheMatte`, `filmTintStaysApartFromLive`, `noDropShadowsInUi`, `noGradientsInUi`, `dpLiteralsOnlyInThemeAndOnTheFourDpGrid`, `materialShapesOnlyInKit`, `iconsAreMaterialSymbols`, `themeUsesGoogleSansFlexAndMaterialExpressive`, and `noDarkroomKitLeft` (in Phase E).

---

## 6. Phased Execution (branch `ui-m3-expressive`)

Prior progress carried forward from `f5e9b85`: Foundations (`3c78a89`..`3264e3e`), Kit, Camera + All Films + Phone checks 1 & 2 (`e5eca13`, `bda8bc0`), Roll & Viewer initial Expressive rebuild (`7557e93`, `c0a42a0`).

- **Phase A — Dynamic Stock-Tinted Color Engine & Animated `SilvrTheme`:** OKLab M3 dark tonal generator in `FilmPalette.kt` + `Theme.kt`, animated `ColorScheme` cross-fade in `SilvrTheme`, migrate `ui/expressive/` and Camera / All Films / Roll / Viewer to `MaterialTheme.colorScheme.*`, tighten `DesignLintTest`.
- **Phase B — Full M3 Expressive Motion & Component Physics Pass:** Real M3E `ButtonGroup` neighbour-squish in `ConnectedChoice`, `IconButtonDefaults.shapes()` press morphs, animated `ModePill`/`StatusPill`/`ZoomStops`/`FilmCard`/`SilvrFloatingToolbar`, multi-stock Compose preview verification (Portra 400, Ektachrome 100, Fuji C200, HP5 Plus).
- **Phase C — Verify Roll & Viewer under Dynamic Animated Theme:** Full JVM tests, `lintDebug`, and Roll/Viewer Compose previews.
- **Phase D — Rebuild Editor (Layout C Floating Toolbar):** `EditorScreen`, `EditorPanels`, `EditorSheets`, `EditorPhoto` on `photoMatte` + `SilvrFloatingToolbar` + rising panel + `SilvrSlider` + `SilvrSheet`s. **Phone check 1 (POCO X7 Pro, `fastRelease`):** dynamic stock cross-fades, M3E animations, Camera, All Films, Roll, Viewer, and Editor.
- **Phase E — Rebuild Settings, RAW Archive & Permission Gate + Cleanup:** Collapsing `MediumFlexibleTopAppBar`, segmented `ListGroup`s, `Cookie12Sided` permission hero, delete `ui/darkroom/` + `Darkroom*` aliases, enable `noDarkroomKitLeft`.
- **Phase F — Finish, Docs & Deferred Compose 1.13 Progressive Blur:** Final POCO X7 Pro release check, write final `DESIGN.md`, update `PRODUCT.md`, `AGENTS.md`, `docs/backlog.md`; evaluate Compose 1.13 progressive blur once `compileSdk 37.1` is installed.
