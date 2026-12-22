"""Pack spektrafilm .cube bundles into tiled 8-bit PNGs the camera app can upload as 3D textures.

Usage: cube_to_png.py <bundles dir> <out dir>

Each N^3 cube becomes a PNG of ceil(sqrt(N)) x ceil(N / cols) tiles. Tile b holds the
blue = b slice, with red along x and green along y. Stdlib only.
"""
import json
import math
import struct
import sys
import zlib
from pathlib import Path


def read_cube(path):
    size, rows = None, []
    for line in path.read_text().splitlines():
        s = line.strip()
        if not s or s.startswith('#'):
            continue
        if s.startswith('LUT_3D_SIZE'):
            size = int(s.split()[1])
        elif s[0].isalpha():
            continue
        else:
            rows.append([float(v) for v in s.split()])
    assert size and len(rows) == size ** 3, f'{path}: bad cube'
    return size, rows


def write_png(path, width, height, rgb):
    raw = b''.join(b'\x00' + bytes(rgb[y * width * 3:(y + 1) * width * 3]) for y in range(height))

    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data))

    path.write_bytes(
        b'\x89PNG\r\n\x1a\n'
        + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0))
        + chunk(b'IDAT', zlib.compress(raw, 9))
        + chunk(b'IEND', b'')
    )


def main(src, dst):
    dst.mkdir(parents=True, exist_ok=True)
    manifest = []
    for meta_path in sorted(src.glob('**/bundle.json')):
        bundle = meta_path.parent
        meta = json.loads(meta_path.read_text())
        film, prints = meta['stocks']['film'], meta['stocks']['prints']
        size, rows = read_cube(bundle / meta['luts'][0]['path'])
        cols = math.ceil(math.sqrt(size))
        tiles_y = math.ceil(size / cols)
        width, height = cols * size, tiles_y * size
        rgb = bytearray(width * height * 3)
        # .cube order: red fastest, then green, then blue.
        for i, (r, g, b) in enumerate(rows):
            ri, gi, bi = i % size, (i // size) % size, i // (size * size)
            x = (bi % cols) * size + ri
            y = (bi // cols) * size + gi
            o = (y * width + x) * 3
            rgb[o:o + 3] = bytes(max(0, min(255, round(c * 255))) for c in (r, g, b))
        write_png(dst / f'{film}.png', width, height, rgb)
        manifest.append({
            'id': film,
            'print': prints[0],
            'file': f'{film}.png',
            'size': size,
            'cols': cols,
            'stopsAboveMidgray': meta['input_exposure']['stops_above_midgray'],
            'spektrafilm': meta['provenance']['spektrafilm_version'],
        })
        print(f'packed {film} ({width}x{height})')
    (dst / 'manifest.json').write_text(json.dumps(manifest, indent=1))


if __name__ == '__main__':
    main(Path(sys.argv[1]), Path(sys.argv[2]))
