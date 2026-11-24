"""Incremental voxel map and scan-progress metrics.

Re-observing a surface must *refine* it, not add a second copy: every point is bucketed into a voxel and
the voxel keeps the mean position/colour plus the number of times it was seen. A second pass over the
same wall therefore sharpens it instead of doubling the cloud, which is what "keep optimising the model"
means here, and the per-voxel count doubles as the "has this been seen well enough?" signal.

ScanProgress answers the operator question "did I cover the scene?" from evidence the map already has:
how fast new voxels appear (novelty), from which directions the scene was photographed (sector coverage)
and how much of the surface was seen more than once.
"""

from __future__ import annotations

import math
import time
from collections import deque

import numpy as np

#: 21 bits per axis keeps (x << 42 | y << 21 | z) inside int64 while allowing ~1M voxels per axis.
_BITS = 21
_OFFSET = 1 << (_BITS - 1)
_LIMIT = (1 << _BITS) - 1


class VoxelMap:
    """Voxel-averaged point cloud; merge() folds one observation into it."""

    def __init__(self, voxel_size: float = 0.02, max_points: int = 300_000) -> None:
        self.voxel_size = max(1e-4, float(voxel_size))
        self.max_points = max(1000, int(max_points))
        self.points = np.zeros((0, 3), dtype=np.float32)
        self.colors = np.zeros((0, 3), dtype=np.uint8)
        self.counts = np.zeros((0,), dtype=np.int32)

    @property
    def voxel_count(self) -> int:
        return int(self.points.shape[0])

    def merge(self, points: np.ndarray, colors: np.ndarray) -> int:
        """Adds an observation and returns how many *new* voxels it created (0 = nothing new)."""
        pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
        if pts.shape[0] == 0:
            return 0
        clr = np.asarray(colors, dtype=np.float32).reshape(-1, 3)
        if clr.shape[0] != pts.shape[0]:
            clr = np.zeros_like(pts)
        clr = np.clip(clr, 0, 255)

        xyz = np.vstack([self.points, pts])
        rgb = np.vstack([self.colors.astype(np.float32), clr])
        weight = np.concatenate([self.counts.astype(np.float32), np.ones(pts.shape[0], np.float32)])

        keys = _voxel_keys(xyz, self.voxel_size)
        before = self.voxel_count
        _, inverse = np.unique(keys, return_inverse=True)
        inverse = inverse.reshape(-1)

        order = np.argsort(inverse, kind="stable")
        sorted_inverse = inverse[order]
        starts = np.flatnonzero(np.r_[True, sorted_inverse[1:] != sorted_inverse[:-1]])

        sums_xyz = np.add.reduceat(xyz[order] * weight[order, None], starts, axis=0)
        sums_rgb = np.add.reduceat(rgb[order] * weight[order, None], starts, axis=0)
        sums_w = np.add.reduceat(weight[order], starts)

        merged = sums_xyz / sums_w[:, None]
        colors_out = np.clip(sums_rgb / sums_w[:, None], 0, 255).astype(np.uint8)
        counts_out = np.rint(sums_w).astype(np.int32)

        if merged.shape[0] > self.max_points:
            # Keep the best-observed voxels; a single-view outlier is the first thing to go.
            keep = np.argsort(-counts_out)[: self.max_points]
            keep.sort()
            merged, colors_out, counts_out = merged[keep], colors_out[keep], counts_out[keep]

        self.points = merged.astype(np.float32)
        self.colors = colors_out
        self.counts = counts_out
        return max(0, len(starts) - before)


def _voxel_keys(points: np.ndarray, voxel: float) -> np.ndarray:
    """Packs quantised voxel coordinates into one int64 so unique() stays 1-D and fast."""
    q = np.floor(points / voxel).astype(np.int64) + _OFFSET
    np.clip(q, 0, _LIMIT, out=q)
    return (q[:, 0] << (2 * _BITS)) | (q[:, 1] << _BITS) | q[:, 2]


class ScanProgress:
    """Turns map growth + camera track into the operator-facing "is the scan complete?" signal."""

    def __init__(self, sectors: int = 12, window_s: float = 5.0) -> None:
        self.sectors = max(4, int(sectors))
        self.window_s = float(window_s)
        self._visited: set[int] = set()
        self._novel: deque[tuple[float, int]] = deque()
        self._voxels = 0
        self._seen_total = 0
        self._multi_view = 0

    def observe(
        self,
        center: np.ndarray | None,
        eye: np.ndarray | None,
        new_voxels: int,
        counts: np.ndarray | None = None,
        now: float | None = None,
    ) -> None:
        """Records one keyframe: where the camera stood, and how much new surface it revealed."""
        now = time.monotonic() if now is None else now
        self._novel.append((now, int(new_voxels)))
        while self._novel and now - self._novel[0][0] > self.window_s:
            self._novel.popleft()
        if counts is not None and counts.size:
            self._voxels = int(counts.size)
            self._seen_total = int(counts.sum())
            self._multi_view = int((counts >= 2).sum())
        if center is None or eye is None:
            return
        offset = np.asarray(eye, dtype=np.float64).reshape(3) - np.asarray(center, dtype=np.float64).reshape(3)
        if float(np.linalg.norm(offset[:3])) < 1e-6:
            return
        azimuth = math.degrees(math.atan2(float(offset[0]), float(offset[2])))
        index = int((azimuth + 180.0) / 360.0 * self.sectors) % self.sectors
        self._visited.add(index)

    @property
    def novelty(self) -> float:
        """New voxels per second over the recent window; ~0 means the current view adds nothing."""
        if len(self._novel) < 2:
            return 0.0
        span = max(1e-3, self._novel[-1][0] - self._novel[0][0])
        return round(sum(n for _, n in self._novel) / span, 1)

    @property
    def coverage(self) -> float:
        return round(len(self._visited) / self.sectors, 3)

    @property
    def multi_view_ratio(self) -> float:
        return round(self._multi_view / self._voxels, 3) if self._voxels else 0.0

    def summary(self) -> dict:
        novelty = self.novelty
        # "Stalled" = the last few seconds added almost nothing to a map that already has content.
        stall_threshold = max(20.0, 0.01 * self._voxels)
        stalled = self._voxels > 500 and novelty < stall_threshold
        return {
            "coverage": self.coverage,
            "sectors": len(self._visited),
            "sectorsTotal": self.sectors,
            "novelty": novelty,
            "voxels": self._voxels,
            "multiView": self.multi_view_ratio,
            "complete": bool(stalled and self.coverage >= 0.75),
        }
