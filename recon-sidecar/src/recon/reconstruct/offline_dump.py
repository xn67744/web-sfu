"""Offline tooling for stage-2 feasibility: frame dump, COLMAP skeleton, PLY export.

No model weights are required here, so this runs on any machine with OpenCV.  Point the dumped
frames at COLMAP / MASt3R / VGGT on a GPU box afterwards.
"""

from __future__ import annotations

import json
import math
import time
from dataclasses import dataclass, field
from pathlib import Path

import cv2
import numpy as np

from ..config import ModeConfig
from ..ingest.base import Frame
from ..pipeline.keyframe import KeyframeGate


@dataclass(slots=True)
class DumpResult:
    frames: int = 0
    elapsed_s: float = 0.0
    accepted: int = 0
    keyframe_stats: dict[str, int] = field(default_factory=dict)
    video_fps: float = 0.0
    width: int = 0
    height: int = 0
    out_dir: str = ""

    def to_dict(self) -> dict:
        return {
            "frames": self.frames,
            "elapsedS": round(self.elapsed_s, 2),
            "dumpFps": round(self.frames / self.elapsed_s, 1) if self.elapsed_s else 0.0,
            "acceptedKeyframes": self.accepted,
            "keyframeStats": self.keyframe_stats,
            "videoFps": round(self.video_fps, 2),
            "width": self.width,
            "height": self.height,
            "outDir": self.out_dir,
        }


def dump_frames(
    video: str,
    out_dir: str,
    mode: ModeConfig | None = None,
    max_frames: int = 0,
    write_keyframes: bool = True,
) -> DumpResult:
    """Writes every Nth frame plus the accepted keyframes; returns timing/statistics."""
    mode = mode or ModeConfig()
    cap = cv2.VideoCapture(video)
    if not cap.isOpened():
        raise FileNotFoundError(f"cannot open video: {video}")

    target = Path(out_dir)
    all_dir = target / "frames"
    key_dir = target / "keyframes"
    all_dir.mkdir(parents=True, exist_ok=True)
    if write_keyframes:
        key_dir.mkdir(parents=True, exist_ok=True)

    source_fps = float(cap.get(cv2.CAP_PROP_FPS) or 25.0)
    width = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH) or 0)
    height = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT) or 0)
    gate = KeyframeGate(mode)
    result = DumpResult(video_fps=source_fps, width=width, height=height, out_dir=str(target))

    # Sample by frame index: source_fps / fps_max frames between dumps.
    step = max(1.0, source_fps / max(1, mode.fps_max))
    next_index = 0.0
    index = 0
    started = time.perf_counter()
    while True:
        ok, image = cap.read()
        if not ok:
            break
        t = index / max(1e-3, source_fps)
        if index + 1e-6 >= next_index:
            next_index += step
            name = f"{index:06d}.jpg"
            cv2.imwrite(str(all_dir / name), image, [int(cv2.IMWRITE_JPEG_QUALITY), 92])
            result.frames += 1
            frame = Frame(image=image, pts=int(t * 1000), recv_time=time.monotonic(), source_id="file")
            if gate.accept(frame):
                result.accepted += 1
                if write_keyframes:
                    cv2.imwrite(str(key_dir / name), image, [int(cv2.IMWRITE_JPEG_QUALITY), 92])
        index += 1
        if max_frames and result.frames >= max_frames:
            break
    cap.release()
    result.elapsed_s = max(1e-6, time.perf_counter() - started)
    result.keyframe_stats = gate.stats.to_dict()
    (target / "dump.json").write_text(json.dumps(result.to_dict(), indent=2), encoding="utf-8")
    return result


def write_colmap(
    out_dir: str,
    width: int,
    height: int,
    focal: float | None = None,
    frames_dir: str = "keyframes",
) -> Path:
    """Writes a COLMAP text-model skeleton (identity poses) for external SfM/MASt3R runs."""
    target = Path(out_dir) / "colmap"
    target.mkdir(parents=True, exist_ok=True)
    focal = focal or 0.9 * max(width, height)
    cx, cy = width / 2.0, height / 2.0
    (target / "cameras.txt").write_text(
        "# Camera list with one line of data per camera:\n"
        "#   CAMERA_ID, MODEL, WIDTH, HEIGHT, PARAMS[]\n"
        f"1 PINHOLE {width} {height} {focal:.3f} {focal:.3f} {cx:.3f} {cy:.3f}\n",
        encoding="utf-8",
    )

    names = sorted(p.name for p in (Path(out_dir) / frames_dir).glob("*.jpg"))
    lines = ["# Image list with two lines of data per image:", "#   IMAGE_ID, QW, QX, QY, QZ, TX, TY, TZ, CAMERA_ID, NAME", "#   POINTS2D[]"]
    for image_id, name in enumerate(names, start=1):
        lines.append(f"{image_id} 1 0 0 0 0 0 0 1 {name}")
        lines.append("")
    (target / "images.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")
    (target / "points3D.txt").write_text("# 3D point list: POINT3D_ID, X, Y, Z, R, G, B, ERROR, TRACK[]\n", encoding="utf-8")
    return target


def export_ply(points: np.ndarray, colors: np.ndarray, path: str) -> str:
    """Binary little-endian PLY, readable by MeshLab/CloudCompare for the feasibility review."""
    pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
    clr = np.asarray(colors, dtype=np.uint8).reshape(-1, 3)
    if pts.shape[0] != clr.shape[0]:
        raise ValueError("points/colors length mismatch")
    header = (
        "ply\n"
        "format binary_little_endian 1.0\n"
        f"element vertex {pts.shape[0]}\n"
        "property float x\nproperty float y\nproperty float z\n"
        "property uchar red\nproperty uchar green\nproperty uchar blue\n"
        "end_header\n"
    )
    record = np.empty(pts.shape[0], dtype=[("x", "<f4"), ("y", "<f4"), ("z", "<f4"), ("red", "u1"), ("green", "u1"), ("blue", "u1")])
    record["x"], record["y"], record["z"] = pts[:, 0], pts[:, 1], pts[:, 2]
    record["red"], record["green"], record["blue"] = clr[:, 0], clr[:, 1], clr[:, 2]
    out = Path(path)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("wb") as fh:
        fh.write(header.encode("ascii"))
        fh.write(record.tobytes())
    return str(out)


def make_walkthrough_video(path: str, seconds: float = 10.0, fps: int = 24, size: tuple[int, int] = (960, 540)) -> str:
    """Synthetic camera walk for environments without a sample clip (no ffmpeg needed)."""
    width, height = size
    writer = cv2.VideoWriter(path, cv2.VideoWriter_fourcc(*"mp4v"), fps, (width, height))
    if not writer.isOpened():
        raise RuntimeError("OpenCV cannot create the sample video (missing codec?)")
    total = int(seconds * fps)
    rng = np.random.default_rng(5)
    blobs = [(rng.uniform(-1, 1), rng.uniform(-0.6, 0.6), rng.uniform(0.4, 1.0)) for _ in range(24)]
    for i in range(total):
        t = i / fps
        pan = math.sin(t * 0.4) * 120.0
        image = np.zeros((height, width, 3), dtype=np.uint8)
        image[:] = (28, 32, 38)
        for j in range(0, width, 60):
            x = int(j + pan)
            cv2.line(image, (x, 0), (x, height), (44, 50, 58), 1)
        for j in range(0, height, 60):
            cv2.line(image, (0, j), (width, j), (40, 46, 54), 1)
        for bx, by, depth in blobs:
            cx = int(width / 2 + (bx * width * 0.5) + pan * depth * 0.6)
            cy = int(height / 2 + by * height * 0.6 + math.sin(t * 0.7 + bx) * 8 * depth)
            radius = int(14 + depth * 26)
            color = (int(120 + 100 * depth), int(90 + 80 * (1 - depth)), 220)
            cv2.circle(image, (cx, cy), radius, color, -1)
        cv2.putText(image, f"walk {t:05.2f}s", (18, 34), cv2.FONT_HERSHEY_SIMPLEX, 0.8, (230, 235, 240), 2)
        writer.write(image)
    writer.release()
    return path
