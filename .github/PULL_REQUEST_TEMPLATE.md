## Summary

<!-- Explain what this PR changes and why. -->

## Type of Change

- [ ] Bug fix
- [ ] New feature
- [ ] Engine (`third_party/negs`) change
- [ ] UI / Design (`DESIGN.md`) change
- [ ] Documentation / Tooling

## Verification

- [ ] `./gradlew :app:testDebugUnitTest` passes (including `DesignLintTest`)
- [ ] `./gradlew :app:lintDebug` passes with 0 errors
- [ ] Rust host tests pass (`cargo test --manifest-path third_party/negs/Cargo.toml -p spektrafilm-io -p spektrafilm-native`) — *if touching `third_party/negs`*
- [ ] Tested on physical device: <!-- Device model, Android version, release/debug build, or "N/A (JVM-only)" -->

## Checklist

- [ ] Changes follow [DESIGN.md](DESIGN.md) (no raw `.dp`, no raw hex outside `Theme.kt`/`FilmPalette.kt`, flat tonal elevation)
- [ ] Local engine changes are documented in [third_party/negs/VENDORED.md](third_party/negs/VENDORED.md) *(if applicable)*
- [ ] Any new third-party assets or dependencies are GPL-3.0 compatible and listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
