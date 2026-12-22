"""Develop the start of a RAW test clip on the phone's negs into an MP4 (docs/research-video-mode.md, run 5).

    python -I tools/dev/slvraw_clip.py /sdcard/Android/data/app.silvr/files/raw-test/<clip>.slvraw --out clip.mp4

From Git Bash, prefix MSYS_NO_PATHCONV=1, or the phone path gets rewritten as a Windows one.

It pulls the clip's first frames, writes each as a DNG (tools/slvraw_to_dng.py) and pushes them to
the phone. The phone's libnegs.so then develops each one with Silvr's RAW settings, the exposure its
metadata calls for (0.7 EV plus any gain past the ISO range), and its own grain seed
(film_render.grain.seed, frame number + 1), so the grain changes from frame to frame. Each output is
turned upright and encoded with ffmpeg.

An engine from before the grain seed (negs before 6d26f20) ignores it and gives every frame the same
grain; --grain shift works around that by shifting each frame by a random even offset before the
develop and back after it, cropping the margin. --engine runs another libnegs.so, for example one
pushed to /data/local/tmp/silvr-negs/ to try without reinstalling Silvr.

It needs the film data in /data/local/tmp/silvr-negs/negs-data (adb push third_party/negs/data's
profiles, luts, filters, presets and borders there), Silvr installed, and ffmpeg on PATH. It
removes its temporary files from the phone; the clip itself is left for you to delete.
"""
import argparse
import importlib.util
import json
import os
import random
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from PIL import Image

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
ADB = os.environ.get("ADB") or shutil.which("adb") or "adb"
R = "/data/local/tmp/silvr-negs"
ENV = dict(os.environ, MSYS_NO_PATHCONV="1")


def load(name):
    spec = importlib.util.spec_from_file_location(name, HERE / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


clip = load("slvraw_frame")
to_dng = load("slvraw_to_dng")


def adb(*args):
    r = subprocess.run([ADB, *args], env=ENV, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"adb {' '.join(args)} failed: {r.stderr}")
    return r.stdout


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("clip", help="the .slvraw clip's path on the phone")
    ap.add_argument("--frames", type=int, default=60)
    ap.add_argument("--film", default="kodak_vision3_500t")
    ap.add_argument("--paper", default="kodak_2383")
    ap.add_argument("--gate", type=float, default=24.9, help="film gate's long side in mm (24.9 Super 35, 36 for 35 mm stills)")
    ap.add_argument("--grain", choices=("seed", "shift"), default="seed",
                    help="vary the grain per frame with negs' grain seed, or with random shifts (older engines)")
    ap.add_argument("--margin", type=int, default=16, help="--grain shift: largest shift, cropped off afterwards (even)")
    ap.add_argument("--engine", help="libnegs.so on the phone to run (default: the installed Silvr's)")
    ap.add_argument("--width", type=int, default=1080, help="output width")
    ap.add_argument("--ffmpeg", default="ffmpeg")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    n = args.frames
    margin = args.margin if args.grain == "shift" else 0

    work = Path(tempfile.mkdtemp(prefix="slvraw-clip-"))
    try:
        head = work / "head.slvraw"
        t0 = time.time()
        with open(head, "wb") as f:
            subprocess.run([ADB, "exec-out", f"dd if={args.clip} bs=1048576 count={n * 4 + 8} 2>/dev/null"], env=ENV, stdout=f, check=True)
        print(f"pulled {head.stat().st_size / 1e6:.0f} MB in {time.time() - t0:.1f} s", flush=True)
        with open(head, "rb") as f:
            h = clip.read_header(f)
            listed = sorted(clip.frames(f, h["version"]), key=lambda fr: fr[1])
            if len(listed) < n:
                sys.exit(f"only {len(listed)} complete frames in the pulled start of the clip")
            metas = [clip.read_meta(f, fr) for fr in listed[:n]]

        rng = random.Random(7)
        offsets = [(2 * rng.randint(-margin // 2, margin // 2), 2 * rng.randint(-margin // 2, margin // 2)) for _ in range(n)]
        seeds = [k + 1 if args.grain == "seed" else 0 for k in range(n)]
        evs = [to_dng.RAW_CALIBRATION_EV + (to_dng.post_raw_gain_ev(m["iso"], h["iso_ceiling"], m["boost"]) if m else 0.0) for m in metas]
        adb("shell", f"rm -f {R}/seq*.dng {R}/seq*.jpg")
        t0 = time.time()
        batch = []
        for k, (dy, dx) in enumerate(offsets):
            dng = work / f"seq{k:03d}.dng"
            r = subprocess.run([sys.executable, "-I", str(HERE / "slvraw_to_dng.py"), str(head), "--frame", str(k),
                                "--offset", str(dy), str(dx), "--orientation", "1", "--out", str(dng)], capture_output=True, text=True)
            if r.returncode != 0:
                sys.exit(f"frame {k}: {r.stderr or r.stdout}")
            batch.append(dng)
            if len(batch) == 10 or k == n - 1:
                adb("push", *map(str, batch), f"{R}/")
                for b in batch:
                    b.unlink()
                batch = []
        head.unlink()
        print(f"converted and pushed {n} DNGs in {time.time() - t0:.1f} s; exposure compensation {min(evs):.2f}..{max(evs):.2f} EV", flush=True)

        lines = []
        for k in range(n):
            params = {"camera": {"auto_exposure": False, "exposure_compensation_ev": evs[k], "film_format_mm": args.gate},
                      "film_render": {"halation": {"halation_amount": 1.0, "boost_ev": 1.0, "protect_ev": 2.5},
                                      "grain": {"seed": seeds[k]}},
                      "io": {"raw_white_balance": {"mode": "as_shot", "temperature": 5500, "tint": 0},
                             "lens_correction": {"enabled": True, "keep_vignette": 40}, "raw_chroma_denoise": 100},
                      "enlarger": {"print_exposure_compensation": False}}
            lines.append({"id": 2 * k + 1, "command": "render", "input": f"{R}/seq{k:03d}.dng", "source_generation": 1000 + k,
                          "film": args.film, "paper": args.paper, "params": params, "limit_preview": True,
                          "preview_path": f"{R}/preview.rgba"})
            lines.append({"id": 2 * k + 2, "command": "save", "render_id": 2 * k + 1, "output": f"{R}/seq{k:03d}.jpg",
                          "crop_after_post": True, "save_options": {"jpeg_quality": 95, "copy_metadata": False, "color_space": "sRGB"}})
        req = work / "requests-seq.jsonl"
        req.write_text("\n".join(json.dumps(line) for line in lines) + "\n", newline="\n")
        adb("push", str(req), f"{R}/")
        exe = args.engine or adb("shell", "pm path app.silvr").strip().replace("package:", "").replace("base.apk", "") + "lib/arm64/libnegs.so"
        t0 = time.time()
        adb("shell", f"cd {R} && XDG_CACHE_HOME={R}/cache TMPDIR={R}/tmp HOME={R} RAYON_NUM_THREADS=6 RUST_LOG=warn "
                     f"{exe} --data-dir {R}/negs-data < {R}/requests-seq.jsonl > {R}/out-seq.jsonl 2> {R}/err-seq.txt")
        wall = time.time() - t0
        renders = []
        for line in adb("shell", f"cat {R}/out-seq.jsonl").splitlines():
            r = json.loads(line)
            if "error" in r:
                sys.exit(f"engine error: {r}")
            if "elapsed_ms" in r.get("result", {}):
                renders.append(r["result"]["elapsed_ms"])
        rest = sorted(renders[1:])
        print(f"developed {len(renders)} frames in {wall:.1f} s on the phone: render ms first {renders[0]:.0f}, "
              f"median of the rest {rest[len(rest) // 2] if rest else 0:.0f}", flush=True)

        frames = work / "frames"
        frames.mkdir()
        for k, (dy, dx) in enumerate(offsets):
            jpg = work / f"seq{k:03d}.jpg"
            adb("pull", f"{R}/seq{k:03d}.jpg", str(jpg))
            im = Image.open(jpg)
            w, hh = im.size  # sensor orientation
            # Content row y sits at output row y - dy: crop the content rows margin..h-margin back out, then turn upright.
            im = im.crop((margin - dx, margin - dy, w - margin - dx, hh - margin - dy)).transpose(Image.Transpose.ROTATE_270)
            im.save(frames / f"f{k:03d}.jpg", quality=95)
            jpg.unlink()
        subprocess.run([args.ffmpeg, "-y", "-loglevel", "error", "-framerate", str(h["fps"]), "-i", str(frames / "f%03d.jpg"),
                        "-vf", f"scale={args.width}:-2", "-c:v", "libx264", "-crf", "16", "-preset", "slow",
                        "-pix_fmt", "yuv420p", "-movflags", "+faststart", args.out], check=True)
        print(f"wrote {args.out} ({Path(args.out).stat().st_size / 1e6:.1f} MB)", flush=True)
    finally:
        adb("shell", f"rm -f {R}/seq*.dng {R}/seq*.jpg")
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
