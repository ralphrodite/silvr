"""Bake spektrafilm's reversal (slide) stocks as directly scanned film.

spektrafilm renders slides by scanning the developed transparency (io.scan_film) instead of
printing it, but its LUT builder always prints. This runs the same builder with scan_film on.

Run inside the spektrafilm environment:
  uv run --python 3.13 --with git+https://github.com/andreavolpato/spektrafilm.git bake_slides.py <work dir> [resolution]
"""
import sys
from pathlib import Path

import spektrafilm.runtime.params_builder as params_builder
from spektrafilm_lut_creator.builders import BundleBuilder
from spektrafilm_lut_creator.bundles import BundleSpec

SLIDES = ['kodak_kodachrome_64', 'kodak_ektachrome_100', 'fujifilm_velvia_100', 'fujifilm_provia_100f']
# The print stage is skipped when scanning film; the builder still wants a print profile.
UNUSED_PRINT = 'kodak_supra_endura'

_init_params = params_builder.init_params


def _init_scanned(*args, **kwargs):
    params = _init_params(*args, **kwargs)
    params.io.scan_film = True
    return params


def main(work: Path, resolution: int):
    # The builder imports init_params from this module at bake time, so patch it here.
    params_builder.init_params = _init_scanned
    for film in SLIDES:
        spec = BundleSpec(
            film_profile=film,
            print_profiles=(UNUSED_PRINT,),
            input_color_space='srgb',
            output_color_space='srgb',
            topology='1lut',
            resolution=resolution,
            name=f'slide_{film}',
        )
        builder = BundleBuilder(spec)
        out = builder.write(builder.build(), work / film / spec.name)
        print(f'baked {film} -> {out}')


if __name__ == '__main__':
    main(Path(sys.argv[1]), int(sys.argv[2]) if len(sys.argv) > 2 else 33)
