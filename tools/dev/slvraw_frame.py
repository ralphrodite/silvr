"""Read a .slvraw clip from Silvr's adb RAW recording test (docs/plan-video-test.md, test 3).

Prints the header and frame timing, and writes one frame as a PNG preview: half size (one pixel
per 2x2 CFA block), black-subtracted, grey-world white balance, sRGB-ish gamma. It's a check that
the frames are real, not a develop.

Frames are binned on four threads and written as they finish, so the file can hold them slightly
out of order. Each carries its index and sensor timestamp; this script sorts by index.

A full clip is gigabytes, so pull just its start from the phone:

    adb exec-out "dd if=/sdcard/Android/data/app.silvr/files/raw-test/<clip>.slvraw bs=1048576 count=24" > head.slvraw
    python tools/slvraw_frame.py head.slvraw --frame 2 --out frame.png

The format is RawClip in app/src/main/java/app/silvr/camera/RawBin.kt. Version 2 clips also carry
each frame's capture metadata (exposure, ISO, white balance, lens-shading map), which this prints.
"""

import argparse
import struct
import sys

import numpy as np

# After the 8-byte magic: width, height, bits, packing, cfa, black x4, white, bin, fps (v1), + top ISO (v2).
HEADER_FIELDS = {b"SLVRAW01": struct.Struct("<12I"), b"SLVRAW02": struct.Struct("<13I"), b"SLVRAW03": struct.Struct("<13I")}
# v3 then: six 3x3 matrices as i32 numerator/denominator pairs, illuminant 1 and 2, orientation, make, model.
COLOUR = struct.Struct("<108i3I32s32s")
MATRICES = ("color_matrix1", "color_matrix2", "forward_matrix1", "forward_matrix2", "calibration1", "calibration2")
FRAME = {1: struct.Struct("<QII"), 2: struct.Struct("<QIII"), 3: struct.Struct("<QIII")}  # timestamp ns, index, payload length (, meta length)
META_CORE = struct.Struct("<QQII3fII")  # exposure ns, frame duration ns, ISO, boost, neutral x3, map width, height
CFA_NAMES = {0: "RGGB", 1: "GRBG", 2: "GBRG", 3: "BGGR"}


def read_header(f):
    magic = f.read(8)
    fields = HEADER_FIELDS.get(magic)
    if fields is None:
        sys.exit(f"not a .slvraw file (magic {magic!r})")
    raw = f.read(fields.size)
    if len(raw) < fields.size:
        sys.exit("file shorter than the header")
    values = fields.unpack(raw)
    width, height, bits, packing, cfa, b0, b1, b2, b3, white, binning, fps = values[:12]
    if bits != 10 or packing != 1:
        sys.exit(f"unsupported packing: {bits} bits, packing {packing}")
    h = dict(version=int(magic[-1:]), width=width, height=height, cfa=cfa, black=[b0, b1, b2, b3], white=white,
             bin=binning, fps=fps, iso_ceiling=values[12] if len(values) > 12 else 0, colour=None)
    if h["version"] >= 3:
        raw = f.read(COLOUR.size)
        if len(raw) < COLOUR.size:
            sys.exit("file shorter than the header")
        *ints, ill1, ill2, orientation, make, model = COLOUR.unpack(raw)
        colour = {name: [(ints[18 * m + 2 * i], ints[18 * m + 2 * i + 1]) for i in range(9)] for m, name in enumerate(MATRICES)}
        colour.update(illuminant1=ill1, illuminant2=ill2, orientation=orientation,
                      make=make.split(b"\0")[0].decode("ascii"), model=model.split(b"\0")[0].decode("ascii"))
        h["colour"] = colour
    return h


def frames(f, version=2):
    """Yields (timestamp, index, offset, length, meta_offset, meta_length) per complete frame, stopping at a truncated one."""
    frame = FRAME[version]
    start = f.tell()
    size = f.seek(0, 2)
    f.seek(start)
    while True:
        raw = f.read(frame.size)
        if len(raw) < frame.size:
            return
        ts, index, length, *rest = frame.unpack(raw)
        meta_length = rest[0] if rest else 0
        meta_offset = f.tell()
        offset = meta_offset + meta_length
        if offset + length > size:
            return
        f.seek(offset + length)
        yield ts, index, offset, length, meta_offset, meta_length


def parse_meta(data):
    """A frame's capture metadata (RawClip.FrameMeta), or None when the frame has none."""
    if len(data) < META_CORE.size:
        return None
    exposure, duration, iso, boost, n0, n1, n2, lw, lh = META_CORE.unpack_from(data)
    lsm = None
    if lw and lh:
        lsm = np.frombuffer(data, dtype="<f4", count=lw * lh * 4, offset=META_CORE.size).reshape(lh, lw, 4)
    return dict(exposure_ns=exposure, frame_duration_ns=duration, iso=iso, boost=boost, neutral=[n0, n1, n2], lsm=lsm)


def read_meta(f, frame):
    _, _, _, _, meta_offset, meta_length = frame
    if not meta_length:
        return None
    f.seek(meta_offset)
    return parse_meta(f.read(meta_length))


def unpack10(data, count):
    b = np.frombuffer(data, dtype=np.uint8).reshape(-1, 5).astype(np.uint16)
    out = np.empty((b.shape[0], 4), dtype=np.uint16)
    out[:, 0] = b[:, 0] | ((b[:, 1] & 0x03) << 8)
    out[:, 1] = (b[:, 1] >> 2) | ((b[:, 2] & 0x0F) << 6)
    out[:, 2] = (b[:, 2] >> 4) | ((b[:, 3] & 0x3F) << 4)
    out[:, 3] = (b[:, 3] >> 6) | (b[:, 4] << 2)
    return out.reshape(-1)[:count]


def preview(mosaic, h):
    black = np.array(h["black"], dtype=np.float32).reshape(2, 2)
    m = mosaic.astype(np.float32)
    quads = {}
    for y in (0, 1):
        for x in (0, 1):
            quads[(y, x)] = np.clip((m[y::2, x::2] - black[y, x]) / (h["white"] - black[y, x]), 0, 1)
    layout = CFA_NAMES.get(h["cfa"], "RGGB")
    pos = {c: [] for c in "RGB"}
    for i, c in enumerate(layout):
        pos[c].append((i // 2, i % 2))
    r = quads[pos["R"][0]]
    g = (quads[pos["G"][0]] + quads[pos["G"][1]]) / 2
    b = quads[pos["B"][0]]
    rgb = np.stack([r, g, b], axis=-1)
    means = rgb.reshape(-1, 3).mean(axis=0)
    rgb = rgb * (means.mean() / np.maximum(means, 1e-6))  # grey world
    rgb = rgb / max(np.percentile(rgb, 99.5), 1e-6)
    return (np.clip(rgb, 0, 1) ** (1 / 2.2) * 255).astype(np.uint8)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("clip")
    ap.add_argument("--frame", type=int, default=0, help="which complete frame to preview, counted in index order (0-based)")
    ap.add_argument("--out", help="PNG to write the preview to")
    args = ap.parse_args()

    with open(args.clip, "rb") as f:
        h = read_header(f)
        print(f"v{h['version']}: {h['width']}x{h['height']} {CFA_NAMES.get(h['cfa'], h['cfa'])}, black {h['black']}, "
              f"white {h['white']}, bin {h['bin']}, {h['fps']} fps, top ISO {h['iso_ceiling'] or 'not recorded'}")
        listed = sorted(frames(f, h["version"]), key=lambda fr: fr[1])
        if not listed:
            sys.exit("no complete frames")
        ts = np.array([fr[0] for fr in listed], dtype=np.int64)
        idx = np.array([fr[1] for fr in listed])
        gaps = np.diff(ts) / 1e6
        print(f"{len(listed)} complete frames, indices {idx[0]}..{idx[-1]} ({idx[-1] - idx[0] + 1 - len(listed)} missing)")
        if len(gaps):
            print(f"frame interval ms: median {np.median(gaps):.2f}, min {gaps.min():.2f}, max {gaps.max():.2f}")
        if h["version"] >= 2:
            metas = [read_meta(f, fr) for fr in listed]
            print(f"metadata: {sum(m is not None for m in metas)} of {len(metas)} frames")
            for fr, m in list(zip(listed, metas))[:3]:
                if m:
                    shading = f"{m['lsm'].shape[1]}x{m['lsm'].shape[0]} lens-shading map" if m["lsm"] is not None else "no lens-shading map"
                    print(f"  index {fr[1]}: {m['exposure_ns'] / 1e6:.2f} ms, ISO {m['iso']}, boost {m['boost']}, "
                          f"neutral {[round(v, 3) for v in m['neutral']]}, {shading}")
        if args.out:
            if not 0 <= args.frame < len(listed):
                sys.exit(f"frame {args.frame} not in the file's {len(listed)} complete frames")
            _, index, offset, length, _, _ = listed[args.frame]
            f.seek(offset)
            mosaic = unpack10(f.read(length), h["width"] * h["height"]).reshape(h["height"], h["width"])
            print(f"frame {args.frame} (index {index}): code values {mosaic.min()}..{mosaic.max()}, mean {mosaic.mean():.1f}")
            from PIL import Image
            Image.fromarray(preview(mosaic, h)).save(args.out)
            print(f"wrote {args.out}")


if __name__ == "__main__":
    main()
