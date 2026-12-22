"""Add spatial effect parameters (halation, scatter, grain) and authentic target_print pairing to manifest.json.

Supports either upstream spektrafilm:
  uv run --python 3.13 --with git+https://github.com/andreavolpato/spektrafilm.git dump_effects.py <luts dir>
Or the vendored negs native binary (packs tiled PNGs + updates manifest.json):
  uv run --no-project dump_effects.py --bake <spektrafilm-native.exe> <data dir> <luts dir> [resolution]
"""
import dataclasses
import json
import math
import subprocess
import sys
import tempfile
from pathlib import Path

from cube_to_png import read_cube, write_png


REFERENCE_RMS_GRANULARITY = 4.5
BASE_PARTICLE_SCALE = [1.6, 1.6, 3.2]


def calibrated_particle_scale(rms):
    if not rms or len(rms) < 3:
        return list(BASE_PARTICLE_SCALE)
    uniform = abs(rms[0] - rms[1]) < 1e-3 and abs(rms[1] - rms[2]) < 1e-3
    out = []
    for c in range(3):
        base = BASE_PARTICLE_SCALE[c] if uniform else BASE_PARTICLE_SCALE[0]
        ratio = max(0.1, rms[c] / REFERENCE_RMS_GRANULARITY)
        out.append(round(base * ratio * ratio, 4))
    return out


def pack_cube_to_png(cube_path: Path, png_path: Path):
    size, rows = read_cube(cube_path)
    cols = math.ceil(math.sqrt(size))
    tiles_y = math.ceil(size / cols)
    width, height = cols * size, tiles_y * size
    rgb = bytearray(width * height * 3)
    for i, (r, g, b) in enumerate(rows):
        ri, gi, bi = i % size, (i // size) % size, i // (size * size)
        x = (bi % cols) * size + ri
        y = (bi // cols) * size + gi
        o = (y * width + x) * 3
        rgb[o:o + 3] = bytes(max(0, min(255, round(v * 255))) for v in (r, g, b))
    write_png(png_path, width, height, rgb)
    return size, cols


def bake_with_native(native_exe: Path, data_dir: Path, luts: Path, resolution: int):
    manifest_path = luts / 'manifest.json'
    manifest = json.loads(manifest_path.read_text())

    cat_proc = subprocess.run(
        [str(native_exe), '--data-dir', str(data_dir)],
        input='{"id":1,"command":"catalog"}\n',
        text=True,
        capture_output=True,
        check=True,
    )
    catalog = json.loads(cat_proc.stdout.splitlines()[0])['result']
    profiles = {p['id']: p for p in catalog['profiles']}

    headroom_ev = math.log2(0.18 * (2 ** 4))
    requests = []
    temp_dir = Path(tempfile.mkdtemp(prefix='negs-bake-'))
    try:
        for idx, entry in enumerate(manifest):
            film_id = entry['id']
            prof = profiles[film_id]
            film_json = json.loads((data_dir / 'profiles' / f'{film_id}.json').read_text())['info']
            positive = bool(prof.get('positive'))
            target_print = prof.get('target_print')
            if not positive and target_print and profiles.get(target_print, {}).get('paper'):
                paper_id = target_print
            elif positive:
                paper_id = entry.get('print', 'kodak_supra_endura')
            else:
                paper_id = 'kodak_portra_endura'

            cube_path = temp_dir / f'{film_id}.cube'
            params = {
                'camera': {'exposure_compensation_ev': headroom_ev},
                'enlarger': {'print_exposure_compensation': False},
            }
            if positive:
                params['io'] = {'scan_film': True}
            requests.append((idx, entry, prof, film_json, paper_id, cube_path, params))

        stdin_lines = ''.join(
            json.dumps({
                'id': idx + 1,
                'command': 'export_lut',
                'film': entry['id'],
                'paper': paper_id,
                'size': resolution,
                'output': str(cube_path),
                'params': params,
            }) + '\n'
            for idx, entry, _, _, paper_id, cube_path, params in requests
        )
        subprocess.run(
            [str(native_exe), '--data-dir', str(data_dir)],
            input=stdin_lines,
            text=True,
            check=True,
        )

        for _, entry, prof, film_json, paper_id, cube_path, _ in requests:
            size, cols = pack_cube_to_png(cube_path, luts / entry['file'])
            positive = bool(prof.get('positive'))
            entry['print'] = paper_id
            entry['printName'] = 'Scanned transparency' if positive else profiles[paper_id]['name']
            entry['name'] = prof['name']
            entry['type'] = 'positive' if positive else 'negative'
            entry['use'] = film_json.get('use', entry.get('use', 'still'))
            entry['antihalation'] = film_json.get('antihalation', entry.get('antihalation', 'weak'))
            entry['size'] = size
            entry['cols'] = cols
            entry['stopsAboveMidgray'] = 4.0
            entry['negs'] = '0.13.0'

            hal = prof.get('halation') or {}
            if 'halation_strength' in hal:
                entry['halation']['halation_strength'] = hal['halation_strength']
            if 'halation_first_sigma_um' in hal:
                entry['halation']['halation_first_sigma_um'] = hal['halation_first_sigma_um']

            gr = prof.get('grain') or {}
            entry['grain']['particle_scale'] = calibrated_particle_scale(gr.get('rms_granularity'))
            if 'uniformity' in gr:
                entry['grain']['uniformity'] = gr['uniformity']
            print(f"baked {entry['id']} on {entry['print']} (scale={entry['grain']['particle_scale']})")

        manifest_path.write_text(json.dumps(manifest, indent=1) + '\n')
    finally:
        for p in temp_dir.glob('*'):
            p.unlink(missing_ok=True)
        temp_dir.rmdir()


def main(luts):
    from spektrafilm import digest_params, init_params

    path = luts / 'manifest.json'
    manifest = json.loads(path.read_text())
    for entry in manifest:
        params = digest_params(init_params(entry['id'], entry['print']))
        film = params.film.info
        entry['name'] = film.name
        entry['type'] = film.type
        # Slides are scanned directly (bake_slides.py); there is no print.
        entry['printName'] = 'Scanned transparency' if film.type == 'positive' else params.print.info.name
        entry['use'] = film.use
        entry['antihalation'] = film.antihalation
        entry['filmFormatMm'] = params.camera.film_format_mm
        entry['halation'] = dataclasses.asdict(params.film_render.halation)
        entry['grain'] = dataclasses.asdict(params.film_render.grain)
        print(f"{entry['id']}: {film.use}/{film.antihalation} halation {entry['halation']['halation_strength']}")
    path.write_text(json.dumps(manifest, indent=1))


if __name__ == '__main__':
    if len(sys.argv) >= 5 and sys.argv[1] == '--bake':
        bake_with_native(
            Path(sys.argv[2]),
            Path(sys.argv[3]),
            Path(sys.argv[4]),
            int(sys.argv[5]) if len(sys.argv) > 5 else 33,
        )
    else:
        main(Path(sys.argv[1]))
