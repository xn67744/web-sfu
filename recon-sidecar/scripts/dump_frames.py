"""CLI: dump frames + keyframes from a video and print the keyframe statistics.

    python scripts/dump_frames.py --video D:/samples/room.mp4 --out runs/room --fps 8
    python scripts/dump_frames.py --make-sample runs/sample.mp4
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from recon.config import ModeConfig  # noqa: E402
from recon.reconstruct.offline_dump import dump_frames, make_walkthrough_video, write_colmap  # noqa: E402


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--video", help="input video")
    parser.add_argument("--out", default="runs/dump", help="output directory")
    parser.add_argument("--fps", type=int, default=8, help="max sampled frames per second")
    parser.add_argument("--long-side", type=int, default=640)
    parser.add_argument("--max-frames", type=int, default=0)
    parser.add_argument("--make-sample", help="write a synthetic walkthrough video to this path and use it")
    parser.add_argument("--no-colmap", action="store_true", help="skip the COLMAP text skeleton")
    args = parser.parse_args()

    video = args.video
    if args.make_sample:
        video = make_walkthrough_video(args.make_sample)
        print(f"sample video: {video}")
    if not video:
        parser.error("--video or --make-sample is required")

    mode = ModeConfig(fps_max=args.fps, long_side=args.long_side)
    result = dump_frames(video, args.out, mode=mode, max_frames=args.max_frames)
    print(json.dumps(result.to_dict(), indent=2))
    if not args.no_colmap:
        target = write_colmap(args.out, result.width or 960, result.height or 540)
        print(f"colmap skeleton: {target}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
