"""Make a negs checkout build for Silvr's Android engine (aarch64-linux-android).

Since 0.20.2 negs ships its own Android app and gates its engine crates for
target_os = "android" itself. What this still does, after vendoring a new negs:
  - adds target_os = "android" to any gate upstream left without it (no system BLAS,
    like Windows and the browser; Vulkan through wgpu, like Windows and Linux);
  - leaves LibRaw out: Silvr develops its own DNGs, which rawler reads, and LibRaw is
    a C++ build (crates/negs-libraw, vendor/libraw) that Silvr doesn't vendor;
  - trims the workspace to the crates the engine process needs and adds the
    android and android-dev profiles for building on an 8 GB machine.

Silvr's own engine changes (raw_merge.rs, timing_ms, chroma denoise, the grain seed and
the rest, listed in third_party/negs/VENDORED.md) live in third_party/negs itself and are
carried across a negs upgrade by a three-way merge, not by this script.

Idempotent: re-running on a patched tree changes nothing. Then build with
tools/build_engine.ps1.

Usage: patch_negs_android.py <negs dir>
"""
import re
import sys
from pathlib import Path

# (old, new) pairs applied to Rust sources. Each adds target_os = "android" beside the
# platform whose behaviour Android shares.
RUST = [
    ('any(target_os = "windows", target_arch = "wasm32")',
     'any(target_os = "windows", target_os = "android", target_arch = "wasm32")'),
    ('any(target_os = "windows", target_os = "linux", target_arch = "wasm32", test)',
     'any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32", test)'),
    ('any(target_os = "windows", target_os = "linux", target_arch = "wasm32")',
     'any(target_os = "windows", target_os = "linux", target_os = "android", target_arch = "wasm32")'),
    ('any(target_os = "windows", target_os = "linux"))',
     'any(target_os = "windows", target_os = "linux", target_os = "android"))'),
]

# The "other Unix" BLAS dependencies must not apply to Android.
TOML = [
    ("cfg(all(not(target_os = \"macos\"), not(target_os = \"windows\"), not(target_arch = \"wasm32\")))",
     "cfg(all(not(target_os = \"macos\"), not(target_os = \"windows\"), not(target_os = \"android\"), not(target_arch = \"wasm32\")))"),
]

# LibRaw left out of spektrafilm-io: off by default, and no negs-libraw dependency.
IO_TOML = [
    ('default = ["apple-raw", "libraw"]', 'default = ["apple-raw"]'),
    ('libraw = ["dep:negs-libraw"]',
     '# Silvr: LibRaw left out (crates/negs-libraw is not vendored); never enable.\nlibraw = []'),
    ('negs-libraw = { workspace = true, optional = true }\n', ''),
]

ENGINE_CRATES = ['core', 'gpu', 'math', 'model', 'io', 'native']

ANDROID_PROFILES = '''
# Silvr: the engine for Android, built with ThinLTO + 4 codegen units for cross-crate
# optimization across spektrafilm-io/core/gpu/math without excess build memory.
[profile.android]
inherits = "release"
lto = "thin"
codegen-units = 4
strip = true

# Silvr: fast incremental Android iteration profile (no LTO, 16 codegen units).
# Use `tools/build_engine.ps1 -Profile android-dev` while iterating on Rust; switch back
# to `-Profile android` for release builds.
[profile.android-dev]
inherits = "release"
opt-level = 2
lto = false
codegen-units = 16
incremental = true
strip = true
'''


def replace_all(path: Path, pairs) -> bool:
    text = path.read_text(encoding='utf-8')
    new = text
    for old, rep in pairs:
        if rep and rep in new:
            continue
        new = new.replace(old, rep)
    if new != text:
        path.write_text(new, encoding='utf-8', newline='\n')
        return True
    return False


def main(root: Path):
    changed = []
    for crate in ENGINE_CRATES:
        base = root / 'crates' / f'spektrafilm-{crate}'
        for rs in (base / 'src').rglob('*.rs'):
            if replace_all(rs, RUST):
                changed.append(rs)
        if replace_all(base / 'Cargo.toml', TOML):
            changed.append(base / 'Cargo.toml')

    io_toml = root / 'crates' / 'spektrafilm-io' / 'Cargo.toml'
    if replace_all(io_toml, IO_TOML):
        changed.append(io_toml)
    if 'negs-libraw' in io_toml.read_text(encoding='utf-8').replace('crates/negs-libraw', ''):
        sys.exit(f'{io_toml}: still depends on negs-libraw (negs changed?)')

    workspace = root / 'Cargo.toml'
    text = workspace.read_text(encoding='utf-8')
    members = '\n'.join(f'    "crates/spektrafilm-{c}",' for c in ENGINE_CRATES)
    new = re.sub(r'members = \[[^\]]*\]', 'members = [\n' + members + '\n]', text, count=1)
    new = re.sub(r'^negs-libraw = \{[^\n]*\}\n', '', new, flags=re.M)
    if '[profile.android]' not in new:
        new = new.rstrip('\n') + '\n' + ANDROID_PROFILES
    if new != text:
        workspace.write_text(new, encoding='utf-8', newline='\n')
        changed.append(workspace)

    for path in changed:
        print('patched', path.relative_to(root))
    if not changed:
        print('already patched')


if __name__ == '__main__':
    main(Path(sys.argv[1]))
