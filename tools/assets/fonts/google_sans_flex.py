"""Silvr's UI face: Google Sans Flex (SIL OFL 1.1), downloaded, checked, pinned and subset.

Run from anywhere: `python -I tools/assets/fonts/google_sans_flex.py [project] [cache]`.

- Downloads the newest release from the Google Fonts repository (github.com/google/fonts,
  ofl/googlesansflex/) into a cache outside the project, with its OFL.txt and TRADEMARKS.md.
- Prints the TTF's git blob hash. v5.000 (added there 2026-10-09) is
  1d8d8ae5a7c6d0e48312d2a0a478bad92caee73a, the same file Silvr carried until 84b2bc2.
- Pins the slant (0) and width (100) axes, keeps weight, optical size and roundness (ROND)
  variable, and subsets to Latin with every OpenType feature kept (tnum included), into
  app/src/main/res/font/google_sans_flex.ttf.
- Copies the licence and trademark notes into app/src/main/assets/.

The OFL names no Reserved Font Names, so the subset may keep the family name (TRADEMARKS.md).
Needs fontTools (`pip install fonttools`).
"""
import hashlib
import sys
import urllib.parse
import urllib.request
from pathlib import Path

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

project = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[3]
cache = Path(sys.argv[2]) if len(sys.argv) > 2 else Path.home() / ".cache/silvr-fonts"
cache.mkdir(parents=True, exist_ok=True)

BASE = "https://raw.githubusercontent.com/google/fonts/main/ofl/googlesansflex/"
TTF = "GoogleSansFlex[ROND,opsz,slnt,wdth,wght].ttf"
KNOWN_BLOB = "1d8d8ae5a7c6d0e48312d2a0a478bad92caee73a"

# Basic Latin, Latin-1 (· × ° included), Latin Extended-A, and the punctuation, arrows and maths
# signs the UI writes (en and em dashes, ellipsis, minus, ≈, …).
UNICODES = (
    list(range(0x20, 0x7F)) + list(range(0xA0, 0x180)) +
    [0x131, 0x152, 0x153, 0x2BB, 0x2BC, 0x2C6, 0x2DA, 0x2DC] +
    list(range(0x2000, 0x2070)) + [0x2074, 0x20AC, 0x2122, 0x2190, 0x2191, 0x2192, 0x2193,
                                   0x2212, 0x2215, 0x2248, 0x2260, 0x2264, 0x2265, 0x221E]
)


def fetch(name: str) -> Path:
    target = cache / name.replace("[", "_").replace("]", "_").replace(",", "-")
    if not target.exists():
        url = BASE + urllib.parse.quote(name)
        req = urllib.request.Request(url, headers={"User-Agent": "silvr-fonts"})
        with urllib.request.urlopen(req, timeout=60) as r:
            target.write_bytes(r.read())
    return target


def git_blob(data: bytes) -> str:
    return hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()


ttf = fetch(TTF)
licence = fetch("OFL.txt")
trademarks = fetch("TRADEMARKS.md")

blob = git_blob(ttf.read_bytes())
print(f"{TTF}: {ttf.stat().st_size} bytes, git blob {blob}" +
      (" (v5.000, as Silvr carried until 84b2bc2)" if blob == KNOWN_BLOB else " (a newer release)"))

font = TTFont(ttf, lazy=False)
axes = {a.axisTag: (a.minValue, a.defaultValue, a.maxValue) for a in font["fvar"].axes}
print("axes:", axes)

options = subset.Options()
options.layout_features = ["*"]
options.name_IDs = ["*"]
options.name_languages = ["*"]
options.notdef_outline = True
options.glyph_names = False
options.hinting = False
sub = subset.Subsetter(options)
sub.populate(unicodes=UNICODES)
sub.subset(font)
# Pin after subsetting: fewer glyphs to instance, and the subsetter never meets half-pinned tables.
font = instancer.instantiateVariableFont(font, {"slnt": 0, "wdth": 100})

features = {fr.FeatureTag for fr in font["GSUB"].table.FeatureList.FeatureRecord}
print("GSUB features:", " ".join(sorted(features)))
if "tnum" not in features:
    print("WARNING: no tnum; live readouts need a fallback face")

out = project / "app/src/main/res/font/google_sans_flex.ttf"
out.parent.mkdir(parents=True, exist_ok=True)
font.save(out)
print(f"wrote {out.relative_to(project)}: {out.stat().st_size} bytes, axes "
      f"{[a.axisTag for a in font['fvar'].axes]}")

assets = project / "app/src/main/assets"
(assets / "GOOGLE_SANS_FLEX_OFL.txt").write_bytes(licence.read_bytes())
(assets / "GOOGLE_SANS_FLEX_TRADEMARKS.md").write_bytes(trademarks.read_bytes())
print("wrote assets/GOOGLE_SANS_FLEX_OFL.txt and GOOGLE_SANS_FLEX_TRADEMARKS.md")
