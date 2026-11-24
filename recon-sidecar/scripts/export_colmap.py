"""CLI: (re)generate the COLMAP text skeleton, or export a PLY from a .npy point map.

    python scripts/export_colmap.py --frames runs/dump/keyframes --out runs/dump --width 960 --height 540
    python scripts/export_colmap.py --ply runs/dump/points.npy --colors runs/dump/colors.npy --out runs/dump/scene.ply
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from recon.reconstruct.offline_dump import export_ply, write_colmap  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--frames", default="keyframes", help="folder with jpg frames (inside --out)")
    parser.add_argument("--out", default="runs/dump")
    parser.add_argument("--width", type=int, default=960)
    parser.add_argument("--height", type=int, default=540)
    parser.add_argument("--focal", type=float, default=0.0)
    parser.add_argument("--ply", help="points .npy (N,3 float32)")
    parser.add_argument("--colors", help="colors .npy (N,3 uint8)")
    args = parser.parse_args()

    if args.ply:
        points = np.load(args.ply)
        colors = np.load(args.colors) if args.colors else np.full((points.shape[0], 3), 200, np.uint8)
        print(export_ply(points, colors, args.out))
        return 0

    target = write_colmap(args.out, args.width, args.height, args.focal or None, frames_dir=args.frames)
    print(target)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
