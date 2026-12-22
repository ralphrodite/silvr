"""Write one frame of a .slvraw clip (Silvr's adb RAW recording test) as a DNG negs can develop.

    python -I tools/slvraw_to_dng.py head.slvraw --frame 3 --out frame3.dng

The clip carries the mosaic, CFA and black/white levels, and (version 2) each frame's exposure,
ISO, white balance and lens-shading map. It has no colour matrices, so the DNG takes the POCO X7
Pro's own (colour and forward matrices, calibration illuminants, make and model, orientation) from
a Silvr DNG of the same camera, by default the checked-in burst sample. From the frame's metadata
it writes AsShotNeutral, ExposureTime, ISO and an OpcodeList2 GainMap (as DngCreator does from
the lens-shading map), and it prints the exposure compensation Silvr would give negs: 0.7 EV plus
any gain past the RAW's ISO range. A version 1 clip, or a frame without metadata, gets a
grey-world white balance and no exposure tags. It's for trying frames through the film engine,
not a final pipeline.

negs seeds its GPU grain with a fixed value, so every frame of a sequence gets the same grain
pattern. --offset DY DX shifts the frame's content by an even number of pixels (padding by
reflection, which keeps the CFA pattern) and moves the GainMap with it; shift each frame by a
different random offset, develop, then shift the output back and crop the margin, and the grain
lands differently on every frame. --orientation 1 leaves the frame in sensor orientation, which
makes shifting back simpler.
"""
import argparse
import importlib.util
import math
import struct
import sys
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True  # loading the sibling tools below shouldn't leave tools/__pycache__


def load(name):
    spec = importlib.util.spec_from_file_location(name, HERE / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


burst = load("make_burst_sample")
clip = load("slvraw_frame")

# Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT -> DNG CFAPattern (0 red, 1 green, 2 blue).
CFA_PATTERNS = {0: [0, 1, 1, 2], 1: [1, 0, 2, 1], 2: [1, 2, 0, 1], 3: [2, 1, 1, 0]}
DROP = {33434, 34855, 33437, 37386}  # the template's exposure time, ISO, f-number, focal length: not this frame's
RAW_CALIBRATION_EV = 0.7  # Recipe.RAW_CALIBRATION_EV


def rational(values):
    return (5, len(values), b"".join(struct.pack("<II", round(v * 1_000_000), 1_000_000) for v in values))


def micro_rational(values):
    """RATIONAL at 1e6, rounded half up, exactly as ClipDng.kt does it."""
    return (5, len(values), b"".join(struct.pack("<II", math.floor(v * 1_000_000 + 0.5), 1_000_000) for v in values))


def canonical_entries(h, meta, pattern, neutral):
    """The DNG tags for a v3 clip, from its own colour data: the fixed list ClipDng.kt writes too."""
    c = h["colour"]
    e = {
        254: (4, 1, struct.pack("<I", 0)),  # NewSubfileType
        258: (3, 1, struct.pack("<H", 16)),  # BitsPerSample
        259: (3, 1, struct.pack("<H", 1)),  # Compression: none
        262: (3, 1, struct.pack("<H", 32803)),  # PhotometricInterpretation: CFA
        274: (3, 1, struct.pack("<H", c["orientation"] or 1)),
        277: (3, 1, struct.pack("<H", 1)),  # SamplesPerPixel
        284: (3, 1, struct.pack("<H", 1)),  # PlanarConfiguration
        305: (2, 6, b"Silvr\0"),  # Software
        33421: (3, 2, struct.pack("<2H", 2, 2)),  # CFARepeatPatternDim
        33422: (1, 4, bytes(pattern)),  # CFAPattern
        50706: (1, 4, bytes([1, 4, 0, 0])),  # DNGVersion
        50707: (1, 4, bytes([1, 1, 0, 0])),  # DNGBackwardVersion
        50710: (1, 3, bytes([0, 1, 2])),  # CFAPlaneColor
        50711: (3, 1, struct.pack("<H", 1)),  # CFALayout
        50713: (3, 2, struct.pack("<2H", 2, 2)),  # BlackLevelRepeatDim
        50714: (4, 4, struct.pack("<4I", *h["black"])),  # BlackLevel
        50717: (4, 1, struct.pack("<I", h["white"])),  # WhiteLevel
        50728: micro_rational(neutral),  # AsShotNeutral
    }
    for tag, text in ((271, c["make"]), (272, c["model"])):
        if text:
            e[tag] = (2, len(text) + 1, text.encode("ascii") + b"\0")
    unique = f"{c['make']} {c['model']}".strip() or "Silvr RAW clip"
    e[50708] = (2, len(unique) + 1, unique.encode("ascii") + b"\0")  # UniqueCameraModel
    tags = {"color_matrix1": 50721, "color_matrix2": 50722, "calibration1": 50723, "calibration2": 50724,
            "forward_matrix1": 50964, "forward_matrix2": 50965}
    for name, tag in tags.items():
        pairs = c[name]
        if all(d != 0 for _, d in pairs):
            e[tag] = (10, 9, b"".join(struct.pack("<ii", n, d) for n, d in pairs))  # SRATIONAL
    if 50721 in e and c["illuminant1"]:
        e[50778] = (3, 1, struct.pack("<H", c["illuminant1"]))
    if 50722 in e and c["illuminant2"]:
        e[50779] = (3, 1, struct.pack("<H", c["illuminant2"]))
    if meta and meta["exposure_ns"] > 0:
        e[33434] = (5, 1, struct.pack("<II", (meta["exposure_ns"] + 500) // 1000, 1_000_000))  # ExposureTime in µs
        e[34855] = (3, 1, struct.pack("<H", min(meta["iso"], 65535)))  # ISO
    return e


def gain_map_opcodes(lsm, width, height, pattern, origin=(0.0, 0.0)):
    """OpcodeList2 with one GainMap per CFA position, the way DngCreator writes Camera2's lens-shading map.

    lsm has shape (rows, cols, 4), channels R, G on even rows, G on odd rows, B. Opcode lists are
    big-endian whatever the TIFF's byte order.
    """
    rows, cols, _ = lsm.shape
    ops = []
    for y0, x0 in ((0, 0), (0, 1), (1, 0), (1, 1)):
        colour = pattern[2 * y0 + x0]
        channel = 0 if colour == 0 else 3 if colour == 2 else (1 if y0 == 0 else 2)
        params = struct.pack(">10I", y0, x0, height, width, 0, 1, 2, 2, rows, cols)
        params += struct.pack(">4d", 1.0 / max(rows - 1, 1), 1.0 / max(cols - 1, 1), origin[0], origin[1])
        params += struct.pack(">I", 1) + lsm[:, :, channel].astype(">f4").tobytes()
        ops.append(struct.pack(">4I", 9, 0x01030000, 0, len(params)) + params)
    return struct.pack(">I", len(ops)) + b"".join(ops)


def post_raw_gain_ev(iso, ceiling, boost):
    """CameraController.postRawGainEv: gain the RAW lacks, past the advertised ISO top or as a post-RAW boost."""
    beyond = math.log2(iso / ceiling) if ceiling > 0 and iso > ceiling else 0.0
    boost_ev = math.log2(boost / 100) if boost > 100 else 0.0
    return max(beyond, boost_ev)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("clip")
    ap.add_argument("--frame", type=int, default=0, help="complete frame to write, counted in index order")
    ap.add_argument("--template", default=str(HERE.parent / "app/src/test/resources/burst-sample/frame-0.dng"),
                    help="a Silvr DNG from the same camera, for its colour tags")
    ap.add_argument("--out", required=True)
    ap.add_argument("--offset", type=int, nargs=2, default=(0, 0), metavar=("DY", "DX"),
                    help="shift the content by this many pixels (even, at most 64), padding by reflection")
    ap.add_argument("--orientation", type=int, help="override the template's TIFF Orientation (1 = as the sensor reads)")
    args = ap.parse_args()

    with open(args.clip, "rb") as f:
        h = clip.read_header(f)
        listed = sorted(clip.frames(f, h["version"]), key=lambda fr: fr[1])
        if not 0 <= args.frame < len(listed):
            sys.exit(f"frame {args.frame} not in the clip's {len(listed)} complete frames")
        frame = listed[args.frame]
        _, index, offset, length, _, _ = frame
        meta = clip.read_meta(f, frame)
        f.seek(offset)
        mosaic = clip.unpack10(f.read(length), h["width"] * h["height"]).reshape(h["height"], h["width"])
    dy, dx = args.offset
    if dy % 2 or dx % 2 or max(abs(dy), abs(dx)) > 64:
        sys.exit("--offset must be even and at most 64 pixels, to keep the CFA pattern")
    if dy or dx:
        # Content row y lands on row y - dy: crop a reflection-padded copy (reflection keeps each
        # pixel's CFA parity).
        m = 64
        padded = np.pad(mosaic, m, mode="reflect")
        mosaic = padded[m + dy:m + dy + h["height"], m + dx:m + dx + h["width"]]

    canonical = h.get("colour") is not None
    if canonical:
        # A v3 clip carries the camera's colour data: no template.
        pattern = CFA_PATTERNS[h["cfa"]]
        entries = {}
    else:
        _, entries = burst.read_dng(Path(args.template))
        pattern = list(entries[33422][2])
        if pattern != CFA_PATTERNS.get(h["cfa"]):
            sys.exit(f"template CFA {pattern} doesn't match the clip's ({h['cfa']}: {CFA_PATTERNS.get(h['cfa'])})")

    # Grey world over the mosaic, black subtracted: the neutral is each channel's response to white.
    black = np.array(h["black"], dtype=np.float64).reshape(2, 2)
    means = {}
    for y in (0, 1):
        for x in (0, 1):
            c = pattern[2 * y + x]
            means.setdefault(c, []).append(max((mosaic[y::2, x::2] - black[y, x]).mean(), 1e-3))
    r, g, b = (float(np.mean(means[c])) for c in (0, 1, 2))
    neutral, wb_from = [r / g, 1.0, b / g], "grey world"
    if meta and all(v > 0 for v in meta["neutral"]):
        neutral, wb_from = meta["neutral"], "the capture result"

    notes = [f"AsShotNeutral {[round(v, 3) for v in neutral]} from {wb_from}"]
    if canonical:
        entries = canonical_entries(h, meta, pattern, neutral)
        notes.append(f"colour data from the clip ({h['colour']['make']} {h['colour']['model']})")
    else:
        entries = {t: e for t, e in entries.items() if t not in DROP}
        entries[50714] = rational([float(v) for v in h["black"]])  # BlackLevel, 2x2 raster order
        entries[50717] = (4, 1, struct.pack("<I", h["white"]))  # WhiteLevel
        entries[50728] = rational(neutral)  # AsShotNeutral
        if meta and meta["exposure_ns"] > 0:
            entries[33434] = rational([meta["exposure_ns"] / 1e9])  # ExposureTime
            entries[34855] = (3, 1, struct.pack("<H", min(meta["iso"], 65535)))  # ISO
    if meta and meta["exposure_ns"] > 0:
        gain = post_raw_gain_ev(meta["iso"], h["iso_ceiling"], meta["boost"])
        notes.append(f"{meta['exposure_ns'] / 1e6:.2f} ms at ISO {meta['iso']} (top {h['iso_ceiling']}, boost {meta['boost']})")
        notes.append(f"Silvr's exposure_compensation_ev: {RAW_CALIBRATION_EV + gain:.2f} (0.7 + post-RAW gain {gain:.2f})")
    if meta and meta["lsm"] is not None:
        # The lens's shading moved with the content: sample the map dy, dx further on.
        blob = gain_map_opcodes(meta["lsm"], h["width"], h["height"], pattern, origin=(-dy / h["height"], -dx / h["width"]))
        entries[51009] = (7, len(blob), blob)  # OpcodeList2
        notes.append(f"GainMap from a {meta['lsm'].shape[1]}x{meta['lsm'].shape[0]} lens-shading map")
    # make_burst_sample drops opcode lists (full-frame geometry in a crop); this one is the frame's own.
    burst.DROPPED = burst.DROPPED - {51009}
    if args.orientation is not None:
        entries[274] = (3, 1, struct.pack("<H", args.orientation))  # Orientation
    if dy or dx:
        notes.append(f"content shifted by ({dy}, {dx}) px")
    burst.write_dng(Path(args.out), entries, h["width"], h["height"], np.ascontiguousarray(mosaic).astype("<u2").tobytes())
    print(f"frame {args.frame} (index {index}) -> {args.out}: {h['width']}x{h['height']}, "
          f"mean above black {float((mosaic - black.mean()).mean()):.1f}")
    for note in notes:
        print(f"  {note}")


if __name__ == "__main__":
    main()
