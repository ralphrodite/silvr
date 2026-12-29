# Building Silvr

This guide covers building the native Rust film engine (`libnegs.so`), running tests and lint, and
assembling APKs on **Linux**, **macOS**, and **Windows**.

## Prerequisites

| Tool | Version / Requirement |
|---|---|
| **JDK** | **JDK 17** (Eclipse Temurin / Adoptium or equivalent) |
| **Android SDK** | Platform **API 37** (`compileSdk = 37`), Build Tools, Platform Tools (`adb`) |
| **Android NDK** | Any recent NDK (r26+ / r27+ with LLVM clang toolchain) |
| **Rust** | **1.89+** (`edition = "2024"`) with `aarch64-linux-android` target |

Install the Android arm64 Rust target once:

```bash
rustup target add aarch64-linux-android
```

Ensure Android SDK/NDK discovery works via either environment variables (`ANDROID_HOME`,
`ANDROID_NDK_HOME`) or a local `local.properties` file (gitignored):

```properties
sdk.dir=/path/to/Android/Sdk
```

---

## 1. Build the Native Film Engine (`libnegs.so`)

`app/src/main/jniLibs/` is gitignored; you must compile `libnegs.so` before installing an APK on a
device (JVM unit tests do not require `libnegs.so`).

### Via Gradle (cross-platform)

```bash
./gradlew buildEngine
```

This dispatches `tools/build/build_engine.sh` on Linux/macOS and `tools/build/build_engine.ps1` on
Windows, producing `app/src/main/jniLibs/arm64-v8a/libnegs.so` using the `android` Cargo profile
(ThinLTO, stripped).

### Faster Rust Iteration (`android-dev` profile)

When iterating on `third_party/negs`, use the `android-dev` profile (no LTO, incremental):

```bash
# Linux / macOS
tools/build/build_engine.sh android-dev

# Windows PowerShell
powershell -File tools/build/build_engine.ps1 -Profile android-dev
```

Switch back to the default `android` profile before building a release APK.

---

## 2. Run Tests & Lint

```bash
# Build/release helper tests
python3 -m unittest discover -s tools/build -p "test_*.py" -v

# JVM unit tests (579+ tests including CameraLensesTest, DesignLintTest, ColorMatchTest, RawMergeReplayTest)
./gradlew :app:testDebugUnitTest

# Android Lint (0 errors required)
./gradlew :app:lintDebug
```

### Rust Engine Host Tests

On Linux (Debian/Ubuntu hosts need `libopenblas-dev` for `openblas-src`) and macOS:

```bash
# Ubuntu / Debian (one-time prerequisite for host tests)
sudo apt-get install -y libopenblas-dev

cargo test --manifest-path third_party/negs/Cargo.toml -p spektrafilm-io -p spektrafilm-native
```

On Windows with the GNU Rust toolchain (`x86_64-pc-windows-gnu`), crates using `raw-dylib` require
a GNU assembler shim. Run the helper script once (places the shim in gitignored
`third_party/negs/.host-test-bin/`):

```powershell
powershell -File tools/build/setup_rust_host_test.ps1 -RunTests
```

---

## 3. Build & Install APKs

| Build Variant | Command | When to Use |
|---|---|---|
| **Release (recommended)** | `./gradlew :app:assembleRelease` | Full R8 optimization + full `negs` assets + ART AOT speed. Always measure RAW merge & develop performance on release builds (~2.6× faster than debug). |
| **Fast AOT dev build** | `./gradlew :app:assembleFastRelease -PslimAssets=true` | Non-debuggable AOT speed without R8; `-PslimAssets=true` omits the 62 MB static `negs` data bundle when the device already has `files/negs-data/` unpacked. |
| **Debug build** | `./gradlew :app:assembleDebug` | Debugger attachment and `adb shell run-as app.silvr` inspection. |

Output APKs are placed under `app/build/outputs/apk/<variant>/`.

After installing a release APK over `adb`, you can force ahead-of-time compilation immediately:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell cmd package compile -m speed-profile -f app.silvr
```

### Release Signing & Automated Releases

By default, local builds without a release keystore sign with the Android SDK debug key (handy for
sideloading over a debug install without clearing the local roll). For distributable release APKs,
configure either:

1. A gitignored `keystore.properties` file at the repo root:
   ```properties
   storeFile=/path/to/release.jks
   storePassword=...
   keyAlias=...
   keyPassword=...
   ```
2. Or environment variables (used by `.github/workflows/release.yml`):
   `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`.

GitHub Actions (`.github/workflows/auto-release.yml` + `tools/build/auto_release.py`) automatically
builds and publishes a signed beta pre-release APK (`vX.(Y+1).0-beta.N`) after every **2** merged
PRs on `main` once CI passes (`AUTO_RELEASE_BETA_COMMITS` repo variable overrides the threshold).
Stable releases (`vX.(Y+1).0`) are promoted manually via **Actions → Auto Release → Run workflow**
with `force=stable` and `dry_run=false` once a beta APK has been verified on device (or automatically
if `AUTO_RELEASE_STABLE_COMMITS > 0` is set).

---

## 4. Memory Tuning

`gradle.properties` uses conservative defaults (`-Xmx1792m`, `org.gradle.workers.max=1`) so builds
stay stable on 8 GB machines without swap thrashing. On 16 GB+ workstations, you can override heap
and parallelism globally in `~/.gradle/gradle.properties`:

```properties
org.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g -XX:+UseParallelGC
org.gradle.workers.max=4
org.gradle.parallel=true
```

---

## 5. Regenerating Assets & Optional Shutter Audio

- **Google Sans Flex variable subset:** `python -I tools/assets/fonts/google_sans_flex.py`
- **Material Symbols Rounded drawables:** `python -I tools/assets/icons/material_symbols.py`
- **Adaptive launcher icon:** `python -I tools/assets/icon/generate_icon.py app/src/main/res docs/media`
- **Viewfinder 3D LUTs:** `powershell -ExecutionPolicy Bypass -File tools/assets/luts/bake-luts.ps1`
- **Optional custom shutter recordings:** Silvr ships without bundled proprietary shutter WAVs and
  uses Android's system shutter click alongside format-specific mechanical haptic waveforms. To
  bundle your own CC0 or recorded clips in a personal build, place uncompressed 48 kHz 16-bit mono
  WAV files matching the names in `ShutterRecording` (e.g. `shutter_slr_whole.wav`) under
  `app/src/main/assets/sounds/`; `ShutterSounds` loads them automatically and `ShutterTest`
  validates their format.
