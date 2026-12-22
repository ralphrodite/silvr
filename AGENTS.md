# Silvr — Coding Agent Guidelines

Android film camera app (`app.silvr`): Kotlin + Jetpack Compose, direct Camera2 capture (RAW, JPEG,
RAW HDR bursts, handheld long exposures, RAW video), OpenGL ES 3.0 viewfinder, and the vendored
Rust [`negs`](https://github.com/noahhaasis/negs) film engine in `third_party/negs` (`libnegs.so`,
run as a subprocess over JSON lines via `app/src/main/java/app/silvr/engine/NegsEngine.kt`).

## Core Rules

- **Verify before claiming done:** Run JVM unit tests (`./gradlew :app:testDebugUnitTest`) and
  Android Lint (`./gradlew :app:lintDebug`) after code changes. When modifying `third_party/negs`,
  also run Rust host tests
  (`cargo test --manifest-path third_party/negs/Cargo.toml -p spektrafilm-io -p spektrafilm-native`).
- **Keep `third_party/negs/VENDORED.md` accurate:** Silvr's local engine edits live directly in
  `third_party/negs`. Document any new change in `VENDORED.md` so upstream `negs` upgrades stay a
  clean three-way merge.
- **License hygiene:** Silvr is `GPL-3.0-only`. Never commit proprietary fonts, non-redistributable
  audio clips, keystores, or personal paths/credentials. Update `THIRD_PARTY_NOTICES.md` whenever
  adding or removing third-party assets or dependencies.
- **Commit style:** One atomic commit per logical change, lowercase `area: what changed`
  (`camera`, `capture`, `editor`, `film`, `gl`, `negs`, `ui`, `docs`, `tools`, `test`, `refactor`,
  `fix`, `chore`).

## UI Design Rules (`DESIGN.md`)

`DESIGN.md` (Full Google Material 3 Expressive) is the source of truth for every screen and is
enforced automatically by `DesignLintTest`:

- Build UI primitives in `app/src/main/java/app/silvr/ui/expressive/`.
- No raw `.dp` literals outside `Theme.kt` (use `Space.*` / `SilvrSize.*` on the 4 dp grid).
- No `Color(0x...)` outside `Theme.kt` and `FilmPalette.kt`.
- Keep `MaterialShapes`, `RoundedPolygon`, and `Morph` inside `ui/expressive/`.
- Flat tonal elevation only: zero `Modifier.shadow` and zero `Brush.*Gradient`.
- Photo screens (`ViewerScreen.kt`, `EditorScreen.kt`) must render photographs on the strictly
  achromatic `#0E0E0E` `SilvrColors.photoMatte`.
- Dynamic stock-seeded schemes must keep WCAG AA (≥ 4.5:1) ink contrast and separation from
  `SilvrColors.live`.

## Build & Test Commands

- Build native arm64 engine: `./gradlew buildEngine` (dispatches `tools/build/build_engine.sh` on
  Linux/macOS or `tools/build/build_engine.ps1` on Windows; fast Rust iteration uses `-Profile android-dev`
  or `tools/build/build_engine.sh android-dev`).
- Unit tests: `./gradlew :app:testDebugUnitTest`
- Lint: `./gradlew :app:lintDebug`
- Fast AOT dev APK (skips R8 + optional `-PslimAssets=true`): `./gradlew :app:assembleFastRelease`
- Release APK: `./gradlew :app:assembleRelease`
- Note: Measure capture and RAW HDR merge performance on **release** (AOT) builds only; debug builds
  run RAW alignment/merges ~2.6× slower. See `docs/building.md` for full details.
