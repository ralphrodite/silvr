# Third-Party Notices

Silvr is licensed under the **GNU General Public License v3.0** (`LICENSE`). It bundles and relies on
the open-source software, film profiles, fonts, and icons listed below.

---

## negs film engine (`GPL-3.0-only`)

Photos and RAW video frames are developed by [negs](https://github.com/noahhaasis/negs), vendored in
`third_party/negs` and compiled into `lib/arm64-v8a/libnegs.so` (invoked as a subprocess over JSON
lines).

- License: GNU General Public License, version 3 (`third_party/negs/LICENSE`, packaged in APKs as
  `assets/negs/licenses/negs-GPL-3.0.txt`).
- Modifications: Silvr's local modifications to `third_party/negs` (RAW HDR streaming merge,
  handheld long-exposure merge, clip frame prefetch, chroma denoise, dual-illuminant white balance,
  DNG `GainMap` lens shading, Mali GPU shader optimizations, and per-frame grain seed) are documented
  with dates in `third_party/negs/VENDORED.md`.
- Copyright notices:
  - Copyright © Andrea Volpato ([spektrafilm](https://github.com/andreavolpato/spektrafilm))
  - Copyright © turbasvin ([spektrafilm-rs](https://github.com/turbasvin/spektrafilm-rs))
  - Copyright © 2026 Noah Haasis (negs)
  - Copyright © 2026 yosoyelchris (negs Prep controls and scopes)

## rawler (`LGPL-2.1`)

DNG/RAW decoding inside the negs engine uses [rawler](https://github.com/dnglab/dnglab), vendored
in `third_party/negs/vendor/rawler`.

- License: GNU Lesser General Public License v2.1 (`third_party/negs/vendor/rawler/LICENSE`,
  packaged in APKs as `assets/negs/licenses/rawler-LGPL-2.1.txt`).

## Film profiles, spectral tables, viewfinder LUTs, and film borders

- **spektrafilm profiles and spectral upsampling tables** (`third_party/negs/data/`, packaged as
  `assets/negs/`): licensed under **CC BY-SA 4.0** (`third_party/negs/data/SPEKTRAFILM_LICENSE.txt`).
  The default spectral table is by Johannes Hanatos ([vkdt](https://github.com/hanatos/vkdt)).
- **Fotufilm film profiles**: 29 additional film profiles adapted from
  [Fotufilm](https://fotufilm.com) by MUAStudio Inc., licensed under **CC BY-SA 4.0**
  (`third_party/negs/data/FOTUFILM_LICENSE.txt`; modifications listed in
  `third_party/negs/data/CHANGELOG.txt`).
- **Athanor 2027 spectral upsampling table**
  (`third_party/negs/data/luts/spectral_upsampling/athanor2027_reflectance_xy_tc.npy`): by
  Paulo Cunha Martins, Alchemy Color ([athanor](https://github.com/alchemy-color/athanor)),
  **CC BY-SA 4.0**.
- **Lab-scanner tables** (`third_party/negs/data/scanners/`, compiled into `spektrafilm-core`):
  `frontier_350_rec709.bin` derived from NegPy (`frontier.npz`, **GPL-3.0**) and `status_m.json`
  (ISO 5-3:1984 Table 4 transcription adapted from `ctruett/negs`, **GPL-3.0**).
- **Highlight reconstruction** (`third_party/negs/crates/spektrafilm-io/src/highlights.rs`):
  pre-demosaic "inpaint opposed" algorithm adapted from [darktable](https://www.darktable.org/)
  (darktable developers & G'MIC team, **GPL-3.0**).
- **negs datasheet profiles** (`"negs_built": true` in catalog): documented with sources in
  `third_party/negs/data/CHANGELOG.txt`.
- **Viewfinder 3D LUTs** (`app/src/main/assets/luts/`): baked from vendored `negs` /
  `spektrafilm-core` using spektrafilm profiles and spectral tables, licensed under **CC BY-SA 4.0**
  (`app/src/main/assets/SPEKTRAFILM_LICENSE.txt`).
- **120 film-border scan** (`third_party/negs/data/borders/film.png`): from
  [romnn/film-borders](https://github.com/romnn/film-borders), **MIT License**
  (`third_party/negs/data/borders/LICENSE-film-borders`).
- **35 mm film-border material** (`third_party/negs/data/borders/35mm/`): **CC BY-SA 4.0**,
  extracted from
  ["135 film. Konica VX 10. DX encoding"](https://commons.wikimedia.org/wiki/File:135_film._Konica_VX_10._DX_encoding.jpg)
  by Dmitry Makeev (`third_party/negs/data/borders/README.md`).

## Typography (`SIL OFL 1.1`)

- **Google Sans Flex** (`app/src/main/res/font/google_sans_flex.ttf`): variable Latin subset built by
  `tools/assets/fonts/google_sans_flex.py` from
  [google/fonts](https://github.com/google/fonts/tree/main/ofl/googlesansflex). Licensed under the
  **SIL Open Font License 1.1** (`app/src/main/assets/GOOGLE_SANS_FLEX_OFL.txt`; trademark terms in
  `app/src/main/assets/GOOGLE_SANS_FLEX_TRADEMARKS.md`).
- **Barlow Condensed SemiBold** (`third_party/negs/crates/spektrafilm-io/fonts/`): Copyright 2017
  The Barlow Project Authors, **SIL Open Font License 1.1**
  (`third_party/negs/crates/spektrafilm-io/fonts/OFL-BarlowCondensed.txt`). Used for 35 mm film
  border edge prints.

## Icons (`Apache-2.0`)

- **Material Symbols Rounded** (`app/src/main/res/drawable/ic_*.xml`): generated from Google's
  [Material Design Icons](https://github.com/google/material-design-icons) via
  `tools/assets/icons/material_symbols.py`. Licensed under the **Apache License 2.0**
  (`app/src/main/assets/MATERIAL_SYMBOLS_LICENSE.txt`).

## MaterialGlass (`MIT`)

- **MaterialGlass** (`app/src/main/java/app/silvr/glass/`): optical AGSL liquid-glass shader,
  backdrop renderer, and Material 3 Expressive glass components adapted from
  [Rahkeen/MaterialGlass](https://github.com/Rahkeen/MaterialGlass) by Rikin Marfatia,
  Copyright © 2026 Rikin Marfatia. Licensed under the **MIT License**
  (`app/src/main/java/app/silvr/glass/LICENSE-MaterialGlass-MIT.txt`).

## Android, Kotlin, and Rust dependencies

- **AndroidX, Jetpack Compose, Material 3, Media3 (ExoPlayer), Kotlin & Kotlinx Coroutines**:
  declared in `gradle/libs.versions.toml`, licensed under the **Apache License 2.0**.
- **Rust crates** (`wgpu`, `naga`, `image`, `rayon`, `serde`, `rustfft`, and transitive crates):
  exact versions and sources are pinned in `third_party/negs/Cargo.lock`, primarily under **MIT**
  and/or **Apache-2.0** licenses.
