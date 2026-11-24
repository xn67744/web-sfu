"""Synthetic reconstructor: a growing room-shaped point cloud.

Purpose: exercise ingest → keyframe → map → render → WHIP without downloading model weights.
It also gives the GL/numpy renderer a deterministic scene to benchmark against.
"""

from __future__ import annotations

import math

import numpy as np

from ..ingest.base import Frame
from .base import TRACKING, ReconstructionUpdate, Reconstructor


class SyntheticReconstructor(Reconstructor):
    name = "synthetic"

    def __init__(self, seed: int = 7, reveal_per_keyframe: int = 1800) -> None:
        self._rng = np.random.default_rng(seed)
        self._reveal = max(1, int(reveal_per_keyframe))
        self._all_points: np.ndarray | None = None
        self._all_colors: np.ndarray | None = None
        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)
        self._cursor = 0
        self._frames = 0

    def init(self, intrinsics: dict[str, float] | None, width: int, height: int) -> None:
        self._all_points, self._all_colors = _build_room(self._rng)
        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)
        self._cursor = 0
        self._frames = 0

    def add_keyframe(self, frame: Frame) -> ReconstructionUpdate | None:
        self._frames += 1
        assert self._all_points is not None and self._all_colors is not None
        end = min(self._cursor + self._reveal, int(self._all_points.shape[0]))
        new_points = self._all_points[self._cursor:end].copy()
        new_colors = self._all_colors[self._cursor:end].copy()
        self._cursor = end

        if len(new_points):
            self._points = np.vstack([self._points, new_points])
            self._colors = np.vstack([self._colors, new_colors])

        # Camera walks a circle above the floor and always looks at the centre.
        angle = self._frames * 0.08
        eye = np.array([4.2 * math.sin(angle), 2.2, 4.2 * math.cos(angle)], dtype=np.float32)
        pose = _look_at(eye, np.array([0.0, 0.8, 0.0], dtype=np.float32))
        return ReconstructionUpdate(
            pose_wc=pose,
            new_points=new_points,
            new_colors=new_colors,
            tracking=TRACKING,
            keypoints=int(new_points.shape[0]),
            note="synthetic",
        )

    def snapshot(self) -> tuple[np.ndarray, np.ndarray]:
        return self._points, self._colors

    @property
    def point_count(self) -> int:
        return int(self._points.shape[0])


def _look_at(eye: np.ndarray, target: np.ndarray) -> np.ndarray:
    forward = target - eye
    forward /= np.linalg.norm(forward) + 1e-9
    z_axis = -forward
    up = np.array([0.0, 1.0, 0.0], dtype=np.float32)
    x_axis = np.cross(up, z_axis)
    x_axis /= np.linalg.norm(x_axis) + 1e-9
    y_axis = np.cross(z_axis, x_axis)
    pose = np.eye(4, dtype=np.float32)
    pose[:3, 0] = x_axis
    pose[:3, 1] = y_axis
    pose[:3, 2] = z_axis
    pose[:3, 3] = eye
    return pose


def _build_room(rng: np.random.Generator, size: float = 8.0, per_m2: float = 900.0) -> tuple[np.ndarray, np.ndarray]:
    """Floor grid + four walls + three blobs, roughly 60k points."""
    pts: list[np.ndarray] = []
    cols: list[np.ndarray] = []

    n = int(size * size * per_m2 / 4)
    floor_xy = rng.uniform([-size / 2, 0.0], [size / 2, size], size=(n, 2)).astype(np.float32)
    floor = np.column_stack([floor_xy[:, 0], np.zeros(n, dtype=np.float32), floor_xy[:, 1] - size / 2])
    grid = (np.abs(floor[:, 0] * 2 - np.round(floor[:, 0] * 2)) < 0.02) | (
        np.abs(floor[:, 2] * 2 - np.round(floor[:, 2] * 2)) < 0.02
    )
    floor_colors = np.tile(np.array([70, 74, 78], dtype=np.uint8), (n, 1))
    floor_colors[grid] = np.array([120, 126, 130], dtype=np.uint8)
    pts.append(floor)
    cols.append(floor_colors)

    wall_n = int(size * 2.4 * per_m2 / 6)
    for axis, sign in ((0, 1), (0, -1), (1, 1), (1, -1)):
        along = rng.uniform(-size / 2, size / 2, size=(wall_n, 2)).astype(np.float32)
        height = along[:, 1]
        lateral = np.full(wall_n, size / 2 * sign, dtype=np.float32)
        x = lateral if axis == 0 else along[:, 0]
        z = along[:, 0] if axis == 0 else lateral
        pts.append(np.column_stack([x, height * 2.4, z]))
        base = np.array([52, 58, 66], dtype=np.uint8) if sign > 0 else np.array([46, 50, 58], dtype=np.uint8)
        cols.append(np.tile(base, (wall_n, 1)))

    for center, radius, color in (
        (np.array([1.6, 0.7, 1.2]), 0.7, np.array([86, 170, 235], dtype=np.uint8)),
        (np.array([-2.0, 0.5, 0.4]), 0.5, np.array([235, 150, 86], dtype=np.uint8)),
        (np.array([0.2, 1.1, -1.8]), 0.9, np.array([120, 220, 150], dtype=np.uint8)),
    ):
        blob = rng.normal(size=(wall_n, 3)).astype(np.float32)
        blob /= np.linalg.norm(blob, axis=1, keepdims=True) + 1e-9
        blob *= (radius * (0.85 + 0.15 * rng.random((wall_n, 1)))).astype(np.float32)
        pts.append(blob + center.astype(np.float32))
        cols.append(np.tile(color, (wall_n, 1)))

    points = np.vstack(pts).astype(np.float32)
    colors = np.vstack(cols).astype(np.uint8)
    # Far-to-near ordering makes the first frames look like the scene grows from the camera.
    order = np.argsort(-np.linalg.norm(points, axis=1))
    return points[order], colors[order]
