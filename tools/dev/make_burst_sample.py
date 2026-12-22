"""Crop a RAW HDR burst pulled from the phone into a small sample for RawMergeReplayTest.

usage:
  python -I tools/make_burst_sample.py preview BURST_DIR OUT.png
  python -I tools/make_burst_sample.py crop BURST_DIR OUT_DIR --x X --y Y [--width 512 --height 384]

BURST_DIR is a pulled `last-burst/` (frame-0.dng as captured, frame-1.dng …, notes.txt), as
`tools/qa-device.ps1` pulls it. `preview` writes frame 0 at 1/8 size with a 256 px grid, to pick
the crop. `crop` cuts the same window out of every frame and writes them to OUT_DIR with the merge
report from notes.txt (not the shot's id).

The DNGs are DngCreator's: little-endian, uncompressed 16-bit, one strip, exposure and ISO in
IFD0. The crop starts on even pixels, so the CFA pattern is unchanged. Only IFD0 is kept, minus
the tags that describe the full frame (opcode lists, active area, default crop) and anything that
could say where or when the photo was taken (GPS and EXIF sub-IFDs, dates, serial numbers).
"""
import argparse
import struct
import sys
import zlib
from pathlib import Path

TYPE_SIZE = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8}
WIDTH, HEIGHT, STRIP_OFFSETS, ROWS_PER_STRIP, STRIP_BYTES = 256, 257, 273, 278, 279
DROPPED = {
    306, 36867, 36868,  # DateTime, DateTimeOriginal, DateTimeDigitized
    315, 33432,  # Artist, Copyright
    330, 34665, 34853, 40965,  # SubIFDs, ExifIFD, GPSInfo, InteropIFD
    42033, 50735,  # BodySerialNumber, CameraSerialNumber
    50719, 50720, 50829,  # DefaultCropOrigin, DefaultCropSize, ActiveArea
    50740,  # DNGPrivateData
    51008, 51009, 51022,  # OpcodeList1-3 (lens shading GainMap and the like: full-frame geometry)
}


def read_dng(path):
    data = path.read_bytes()
    if data[:4] != b"II*\x00":
        sys.exit(f"{path.name}: not a little-endian TIFF")
    ifd = struct.unpack_from("<I", data, 4)[0]
    (count,) = struct.unpack_from("<H", data, ifd)
    entries = {}
    for i in range(count):
        tag, ty, n, val = struct.unpack_from("<HHII", data, ifd + 2 + 12 * i)
        size = TYPE_SIZE.get(ty, 1) * n
        at = ifd + 2 + 12 * i + 8 if size <= 4 else val
        entries[tag] = (ty, n, data[at:at + size])
    return data, entries


def scalar(entry):
    ty, _, raw = entry
    return struct.unpack_from("<H" if ty == 3 else "<I", raw)[0]


def frame_pixels(path):
    data, entries = read_dng(path)
    if scalar(entries[259]) != 1 or scalar(entries[258]) != 16 or entries[STRIP_OFFSETS][1] != 1:
        sys.exit(f"{path.name}: expected an uncompressed 16-bit single-strip DNG")
    w, h = scalar(entries[WIDTH]), scalar(entries[HEIGHT])
    strip = scalar(entries[STRIP_OFFSETS])
    return entries, w, h, data[strip:strip + 2 * w * h]


def write_dng(path, entries, w, h, strip):
    entries = {t: e for t, e in entries.items() if t not in DROPPED}
    entries[WIDTH] = (4, 1, struct.pack("<I", w))
    entries[HEIGHT] = (4, 1, struct.pack("<I", h))
    entries[ROWS_PER_STRIP] = (4, 1, struct.pack("<I", h))
    entries[STRIP_BYTES] = (4, 1, struct.pack("<I", len(strip)))
    entries[STRIP_OFFSETS] = (4, 1, b"\0\0\0\0")  # set below
    tags = sorted(entries)
    ifd_at = 8
    data_at = ifd_at + 2 + 12 * len(tags) + 4
    blobs = bytearray()
    out_entries = []
    for tag in tags:
        ty, n, raw = entries[tag]
        if len(raw) <= 4:
            out_entries.append((tag, ty, n, raw.ljust(4, b"\0")))
        else:
            if len(blobs) % 2:
                blobs += b"\0"
            out_entries.append((tag, ty, n, struct.pack("<I", data_at + len(blobs))))
            blobs += raw
    if len(blobs) % 2:
        blobs += b"\0"
    strip_at = data_at + len(blobs)
    out = bytearray(b"II*\x00" + struct.pack("<I", ifd_at) + struct.pack("<H", len(tags)))
    for tag, ty, n, val in out_entries:
        if tag == STRIP_OFFSETS:
            val = struct.pack("<I", strip_at)
        out += struct.pack("<HHI", tag, ty, n) + val
    out += struct.pack("<I", 0) + blobs + strip
    path.write_bytes(bytes(out))


def frames(burst):
    found = sorted(burst.glob("frame-*.dng"), key=lambda p: int(p.stem.split("-")[1]))
    if len(found) < 2:
        sys.exit(f"{burst}: expected frame-0.dng and at least one more")
    return found


def preview(burst, out):
    _, w, h, strip = frame_pixels(frames(burst)[0])
    px = memoryview(strip).cast("H")
    step = 8
    pw, ph = w // step, h // step
    greens = sorted(px[(y * step) * w + x * step + 1] for y in range(0, ph, 4) for x in range(0, pw, 4))
    top = max(greens[len(greens) * 995 // 1000], 1)
    rows = bytearray()
    for y in range(ph):
        rows.append(0)
        for x in range(pw):
            grid = (x * step) % 256 < step or (y * step) % 256 < step
            v = min(px[(y * step) * w + x * step + 1] / top, 1.0) ** (1 / 2.2)
            rows.append(255 if grid else int(v * 230))
    png = b"\x89PNG\r\n\x1a\n"
    for kind, body in (
        (b"IHDR", struct.pack(">IIBBBBB", pw, ph, 8, 0, 0, 0, 0)),
        (b"IDAT", zlib.compress(bytes(rows), 9)),
        (b"IEND", b""),
    ):
        png += struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    out.write_bytes(png)
    print(f"{out}: {w}x{h} at 1/{step}, grid every 256 px")


def crop(burst, out_dir, x, y, cw, ch):
    x, y = x & ~1, y & ~1
    out_dir.mkdir(parents=True, exist_ok=True)
    for frame in frames(burst):
        entries, w, h, strip = frame_pixels(frame)
        if x + cw > w or y + ch > h:
            sys.exit(f"{frame.name}: {cw}x{ch} at ({x}, {y}) is outside {w}x{h}")
        rows = [strip[2 * ((y + r) * w + x):2 * ((y + r) * w + x + cw)] for r in range(ch)]
        write_dng(out_dir / frame.name, entries, cw, ch, b"".join(rows))
        print(f"{frame.name}: {cw}x{ch} at ({x}, {y}) of {w}x{h}")
    notes = burst / "notes.txt"
    report = notes.read_text(encoding="utf-8").splitlines()[1:] if notes.exists() else []
    (out_dir / "notes.txt").write_text(
        f"cropped {cw}x{ch} at ({x}, {y}) by tools/make_burst_sample.py\n" + "\n".join(report) + "\n",
        encoding="utf-8",
    )


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("preview")
    p.add_argument("burst", type=Path)
    p.add_argument("out", type=Path)
    c = sub.add_parser("crop")
    c.add_argument("burst", type=Path)
    c.add_argument("out", type=Path)
    c.add_argument("--x", type=int, required=True)
    c.add_argument("--y", type=int, required=True)
    c.add_argument("--width", type=int, default=512)
    c.add_argument("--height", type=int, default=384)
    a = ap.parse_args()
    if a.cmd == "preview":
        preview(a.burst, a.out)
    else:
        crop(a.burst, a.out, a.x, a.y, a.width, a.height)


if __name__ == "__main__":
    main()
