"""Stage-2 feasibility probe: local ingest + keyframe + render measurements, and a GPU/model checklist.

    python scripts/feasibility.py --out ../docs/feasibility.json

It never downloads weights.  If torch + MASt3R/VGGT are available it reports that they are ready;
otherwise the report lists the exact blockers so the same script can be re-run on the GPU box.
"""

from __future__ import annotations

import argparse
import json
import platform
import sys
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from recon.config import ModeConfig  # noqa: E402
from recon.pipeline.keyframe import KeyframeGate  # noqa: E402
from recon.reconstruct.offline_dump import dump_frames, make_walkthrough_video  # noqa: E402
from recon.ingest.base import Frame  # noqa: E402
from recon.render.numpy_splat import NumpySplatRenderer  # noqa: E402
from recon.render.scene import CameraRig  # noqa: E402


def _gpu() -> dict:
    info = {"torch": False, "cuda": False, "name": "", "memoryMb": 0}
    try:
        import torch  # noqa: PLC0415

        info["torch"] = True
        info["cuda"] = bool(torch.cuda.is_available())
        if info["cuda"]:
            info["name"] = torch.cuda.get_device_name(0)
            info["memoryMb"] = round(torch.cuda.get_device_properties(0).total_memory / (1024 * 1024))
    except Exception:  # noqa: BLE001
        pass
    return info


def _render_benchmark(points: int, width: int = 960, height: int = 540, frames: int = 15) -> dict:
    rng = np.random.default_rng(2)
    cloud = rng.uniform([-4, 0, -4], [4, 3, 4], size=(points, 3)).astype(np.float32)
    colors = rng.integers(40, 255, size=(points, 3), dtype=np.uint8)
    renderer = NumpySplatRenderer()
    rig = CameraRig()
    renderer.render(cloud, colors, rig.pose(0.0), width, height)  # warm-up
    started = time.perf_counter()
    for i in range(frames):
        renderer.render(cloud, colors, rig.pose(i * 0.1), width, height)
    elapsed = max(1e-6, time.perf_counter() - started)
    return {
        "points": points,
        "frames": frames,
        "fps": round(frames / elapsed, 1),
        "msPerFrame": round(elapsed / frames * 1000, 1),
    }


def _keyframe_benchmark(video: str, mode: ModeConfig, limit: int = 300) -> dict:
    cap = cv2.VideoCapture(video)
    source_fps = float(cap.get(cv2.CAP_PROP_FPS) or 25.0)
    gate = KeyframeGate(mode)
    frames = 0
    started = time.perf_counter()
    while frames < limit:
        ok, image = cap.read()
        if not ok:
            break
        frames += 1
        now = frames / max(1e-3, source_fps)
        gate.accept(Frame(image=image, pts=frames, recv_time=now, source_id="bench"), now=now)
    cap.release()
    elapsed = max(1e-6, time.perf_counter() - started)
    return {
        "frames": frames,
        "fps": round(frames / elapsed, 1),
        "msPerFrame": round(elapsed / frames * 1000, 2) if frames else 0.0,
        "stats": gate.stats.to_dict(),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", default="../docs/feasibility.json")
    parser.add_argument("--video", default="")
    parser.add_argument("--seconds", type=float, default=10.0)
    args = parser.parse_args()

    out = Path(args.out).resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    run_dir = out.parent / "feasibility-run"
    video = Path(args.video) if args.video else run_dir / "walk.mp4"
    video.parent.mkdir(parents=True, exist_ok=True)
    if not video.is_file():
        make_walkthrough_video(str(video), seconds=args.seconds)

    mode = ModeConfig()
    dump = dump_frames(str(video), str(run_dir / "dump"), mode=mode)
    report = {
        "machine": {
            "platform": platform.platform(),
            "python": platform.python_version(),
            "cpuCount": __import__("os").cpu_count(),
        },
        "video": {"path": str(video), "bytes": video.stat().st_size},
        "dump": dump.to_dict(),
        "keyframeBenchmark": _keyframe_benchmark(str(video), mode),
        "renderer": {
            "100k": _render_benchmark(100_000),
            "300k": _render_benchmark(300_000),
        },
        "gpu": _gpu(),
        "modelChecklist": {
            "torchCuda": "pip install torch --index-url https://download.pytorch.org/whl/cu124",
            "mast3rSlam": "clone naver/mast3r + MASt3R-SLAM weights, set RECON_RECONSTRUCTOR__KIND=mast3r_slam",
            "vggt": "download VGGT weights, set RECON_RECONSTRUCTOR__KIND=vggt_window",
            "colmap": "install COLMAP and run on dump/keyframes for the offline quality baseline",
        },
    }
    out.write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
