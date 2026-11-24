"""Multi-camera coordination.

Version 1: every source pushes frames with a local `recv_time`, the coordinator hands the oldest
pending frame to the right reconstructor, and each source's points are mapped into one shared world
frame before they are merged.  Alignment priority is manual extrinsics -> ARCore pose -> identity, so
a single camera keeps the previous behaviour while two cameras need either a shared anchor/pose or a
calibrated 4x4 matrix.
"""

from __future__ import annotations

import heapq
from dataclasses import dataclass, field

import numpy as np

from ..ingest.base import Frame


def pose_to_matrix(pose: dict) -> np.ndarray | None:
    """ARCore ``q`` (x, y, z, w) + ``p`` (x, y, z) -> 4x4 camera-to-world."""
    try:
        quaternion = [float(value) for value in (pose.get("q") or [])]
        position = [float(value) for value in (pose.get("p") or [])]
    except (TypeError, ValueError):
        return None
    if len(quaternion) != 4 or len(position) != 3:
        return None
    x, y, z, w = quaternion
    norm = (x * x + y * y + z * z + w * w) ** 0.5
    if norm < 1e-9:
        return None
    x, y, z, w = x / norm, y / norm, z / norm, w / norm
    rotation = np.array(
        [
            [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
            [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
            [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
        ],
        dtype=np.float32,
    )
    matrix = np.eye(4, dtype=np.float32)
    matrix[:3, :3] = rotation
    matrix[:3, 3] = position
    return matrix


def matrix_from_flat(values) -> np.ndarray | None:
    """16 floats in row-major order -> 4x4, or None when the payload is malformed."""
    try:
        flat = [float(value) for value in values]
    except (TypeError, ValueError):
        return None
    if len(flat) != 16:
        return None
    matrix = np.asarray(flat, dtype=np.float32).reshape(4, 4)
    return matrix if np.isfinite(matrix).all() else None


@dataclass(slots=True)
class Alignment:
    """Source -> shared world transform plus where it came from."""

    matrix: np.ndarray
    kind: str  # manual | arcore | identity


@dataclass(slots=True)
class FusionStats:
    offered: int = 0
    taken: int = 0
    dropped: int = 0
    skew_ms: float = 0.0
    per_source: dict[str, int] = field(default_factory=dict)
    aligned: dict[str, str] = field(default_factory=dict)

    def to_dict(self) -> dict:
        return {
            "offered": self.offered,
            "taken": self.taken,
            "dropped": self.dropped,
            "skewMs": round(self.skew_ms, 1),
            "perSource": dict(self.per_source),
            "aligned": dict(self.aligned),
        }


class FusionCoordinator:
    def __init__(
        self,
        max_sources: int = 1,
        backlog_per_source: int = 2,
        window_s: float = 0.1,
        extrinsics: dict[str, list[float]] | None = None,
        poses: dict[str, dict] | None = None,
    ) -> None:
        self.max_sources = max(1, max_sources)
        self.backlog_per_source = max(1, backlog_per_source)
        self.window_s = window_s
        self.stats = FusionStats()
        self._heap: list[tuple[float, int, Frame]] = []
        self._seq = 0
        self._latest: dict[str, float] = {}
        self._manual: dict[str, np.ndarray] = {}
        self._poses: dict[str, np.ndarray] = {}

        for source_id, flat in (extrinsics or {}).items():
            matrix = matrix_from_flat(flat)
            if matrix is not None:
                self._manual[str(source_id)] = matrix
        for source_id, pose in (poses or {}).items():
            matrix = pose_to_matrix(pose or {})
            if matrix is not None:
                self._poses[str(source_id)] = matrix

    def alignment(self, source_id: str) -> Alignment:
        if source_id in self._manual:
            return Alignment(self._manual[source_id], "manual")
        if source_id in self._poses:
            return Alignment(self._poses[source_id], "arcore")
        return Alignment(np.eye(4, dtype=np.float32), "identity")

    def transform(self, source_id: str, points: np.ndarray) -> np.ndarray:
        """Maps one source's world-space points into the shared world frame."""
        pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
        alignment = self.alignment(source_id)
        self.stats.aligned[source_id] = alignment.kind
        if alignment.kind == "identity" or pts.size == 0:
            return pts
        rotation = alignment.matrix[:3, :3]
        translation = alignment.matrix[:3, 3]
        return (pts @ rotation.T + translation).astype(np.float32)

    def offer(self, frame: Frame) -> None:
        self.stats.offered += 1
        self._latest[frame.source_id] = frame.recv_time
        self.stats.per_source[frame.source_id] = self.stats.per_source.get(frame.source_id, 0) + 1
        if len(self._latest) > 1:
            self.stats.skew_ms = (max(self._latest.values()) - min(self._latest.values())) * 1000.0

        while len(self._heap) >= self.max_sources * self.backlog_per_source:
            heapq.heappop(self._heap)
            self.stats.dropped += 1
        self._seq += 1
        heapq.heappush(self._heap, (frame.recv_time, self._seq, frame))

    def pick(self) -> Frame | None:
        if not self._heap:
            return None
        frame = heapq.heappop(self._heap)[2]
        self.stats.taken += 1
        return frame

    def pending(self) -> int:
        return len(self._heap)
