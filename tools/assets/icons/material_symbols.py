"""Silvr's icons from Google's Material Symbols Rounded (Apache License 2.0): download and convert.

Run from anywhere: `python -I tools/assets/icons/material_symbols.py [project] [cache]`.

Restored from the first M3 Expressive pass (`1144d6a`, removed in `84b2bc2`) and reworked for
the 2026-12 rebuild (docs/plan-ui-rebuild-m3-expressive.md, Assets):

- Each drawable keeps its file name, so `Symbols.kt` and the rest of the code keep their
  references; only the artwork changes. New symbols get new files named after the symbol.
- SVGs come from Google Fonts' static symbol server (24 px, weight 400, outlined or filled) into a
  cache outside the project, then become vector drawables carrying an attribution header that
  `DesignLintTest.iconsAreMaterialSymbols` checks for.
- The launcher's drawables (`ic_launcher_*`) are left alone.
- The licence ships as `app/src/main/assets/MATERIAL_SYMBOLS_LICENSE.txt` (the LICENSE file of
  github.com/google/material-design-icons).
"""
import re
import sys
import urllib.request
from pathlib import Path

project = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3]
cache = Path(sys.argv[2]) if len(sys.argv) > 2 else Path.home() / ".cache/silvr-material-symbols"
cache.mkdir(parents=True, exist_ok=True)
res = project / "app/src/main/res/drawable"

URL = "https://fonts.gstatic.com/s/i/short-term/release/materialsymbolsrounded/{}/{}/24px.svg"

# Drawable file (without .xml) -> (Material Symbol, filled).
ICONS = {
    # Today's registry, artwork replaced in place.
    "ic_arrow_back": ("arrow_back", False),
    "ic_brightness_6": ("brightness_6", False),
    "ic_cameraswitch": ("cameraswitch", False),
    "ic_check": ("check", False),
    "ic_chevron_back": ("chevron_left", False),
    "ic_chevron_forward": ("chevron_right", False),
    "ic_close": ("close", False),
    "ic_crop_free": ("crop", False),
    "ic_crop_free_fill": ("crop", True),
    "ic_delete": ("delete", False),
    "ic_exposure": ("exposure", False),
    "ic_film_roll": ("camera_roll", False),
    "ic_filter_b_and_w": ("filter_b_and_w", False),
    "ic_filter_frames": ("filter_frames", False),
    "ic_flare": ("flare", False),
    "ic_flash_auto": ("flash_auto", False),
    "ic_flash_off": ("flash_off", False),
    "ic_flash_on": ("flash_on", False),
    "ic_grain": ("grain", False),
    "ic_grain_fill": ("grain", True),
    "ic_grid_off": ("grid_off", False),
    "ic_grid_on": ("grid_on", False),
    "ic_heart": ("favorite", False),
    "ic_heart_fill": ("favorite", True),
    "ic_info": ("info", False),
    "ic_more_horiz": ("more_horiz", False),
    "ic_movie": ("movie", False),
    "ic_palette": ("palette", False),
    "ic_photo_library": ("photo_library", False),
    "ic_raw_on": ("raw_on", False),
    "ic_redo": ("redo", False),
    "ic_replay": ("replay", False),
    "ic_settings": ("settings", False),
    "ic_share": ("share", False),
    "ic_straighten": ("straighten", False),
    "ic_style": ("style", False),
    "ic_style_fill": ("style", True),
    "ic_thermometer": ("thermostat", False),
    "ic_tune": ("tune", False),
    "ic_tune_fill": ("tune", True),
    "ic_undo": ("undo", False),
    "ic_vibration": ("vibration", False),
    "ic_volume_up": ("volume_up", False),
    "ic_wb_sunny": ("wb_sunny", False),
    # New for the rebuilt screens.
    "ic_film_roll_fill": ("camera_roll", True),
    "ic_photo_camera": ("photo_camera", False),
    "ic_photo_camera_fill": ("photo_camera", True),
    "ic_videocam": ("videocam", False),
    "ic_videocam_fill": ("videocam", True),
    "ic_keyboard_arrow_up": ("keyboard_arrow_up", False),
    "ic_tips_and_updates": ("tips_and_updates", False),
    "ic_back_hand_fill": ("back_hand", True),
    "ic_sd_card": ("sd_card", False),
    "ic_lock": ("lock", False),
    "ic_visibility": ("visibility", False),
    "ic_grid_view": ("grid_view", False),
    "ic_check_circle": ("check_circle", False),
    "ic_play_arrow_fill": ("play_arrow", True),
    "ic_pause_fill": ("pause", True),
    "ic_auto_awesome": ("auto_awesome", False),
    "ic_auto_awesome_fill": ("auto_awesome", True),
    "ic_compare": ("compare", False),
    "ic_description": ("description", False),
    "ic_apps": ("apps", False),
    "ic_search": ("search", False),
    "ic_colorize": ("colorize", False),
    "ic_blur_on": ("blur_on", False),
    "ic_volume_off": ("volume_off", False),
}

HEADER = "Material Symbols Rounded"


def fetch(symbol: str, filled: bool) -> list[str]:
    style = "fill1" if filled else "default"
    f = cache / f"{symbol}-{style}.svg"
    if not f.exists():
        req = urllib.request.Request(URL.format(symbol, style), headers={"User-Agent": "silvr-icons"})
        with urllib.request.urlopen(req, timeout=30) as r:
            f.write_bytes(r.read())
    svg = f.read_text(encoding="utf-8")
    if 'viewBox="0 -960 960 960"' not in svg:
        sys.exit(f"unexpected SVG for {symbol}/{style}: {svg[:120]}")
    paths = re.findall(r'<path[^>]* d="([^"]+)"', svg)
    if not paths:
        sys.exit(f"no paths in {symbol}/{style}")
    return paths


def vector(paths: list[str], symbol: str, filled: bool) -> str:
    body = "\n".join(f'        <path android:fillColor="#FFFFFFFF" android:pathData="{d}" />' for d in paths)
    return (
        f'<!-- {HEADER}: {symbol}{" (filled)" if filled else ""}. Google, Apache License 2.0. '
        "Written by tools/icons/material_symbols.py. -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    android:width="24dp"\n'
        '    android:height="24dp"\n'
        '    android:viewportWidth="960"\n'
        '    android:viewportHeight="960">\n'
        '    <group android:translateY="960">\n'
        f"{body}\n"
        "    </group>\n"
        "</vector>\n"
    )


written = 0
for name, (symbol, filled) in ICONS.items():
    (res / f"{name}.xml").write_text(vector(fetch(symbol, filled), symbol, filled), encoding="utf-8", newline="\n")
    written += 1

stray = sorted(
    p.name for p in res.glob("ic_*.xml")
    if not p.name.startswith("ic_launcher") and p.stem not in ICONS
)
print(f"{written} icons written" + (f"; not in the map: {stray}" if stray else ""))
