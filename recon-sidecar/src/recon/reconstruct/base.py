"""Reconstructor contract shared by synthetic, MASt3R-SLAM and VGGT adapters."""

from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass, field

import numpy as np

from ..ingest.base import Frame

TRACKING = "tracking"
LOST = "lost"
RELOCALIZING = "relocalizing"
NEW_SUBMAP = "new_submap"


@dataclass(slots=True)
class ReconstructionUpdate:
    """One keyframe's contribution, in world coordinates."""

    pose_wc: np.ndarray
    new_points: np.ndarray = field(default_factory=lambda: np.zeros((0, 3), dtype=np.float32))
    new_colors: np.ndarray = field(default_factory=lambda: np.zeros((0, 3), dtype=np.uint8))
    tracking: str = TRACKING
    replaced_chunks: list[int] = field(default_factory=list)
    keypoints: int = 0
    note: str = ""

    def __len__(self) -> int:
        return int(self.new_points.shape[0])


class Reconstructor(ABC):
    """Stateful, incremental, not thread-safe: the pipeline calls it from one worker."""

    name = "base"

    @abstractmethod
    def init(self, intrinsics: dict[str, float] | None, width: int, height: int) -> None:
        """Called once before the first keyframe; intrinsics may be None for synthetic sources."""

    @abstractmethod
    def add_keyframe(self, frame: Frame) -> ReconstructionUpdate | None:
        """Processes one keyframe. Returns None when the frame produced no update."""

    @abstractmethod
    def snapshot(self) -> tuple[np.ndarray, np.ndarray]:
        """Returns the full (points Nx3, colors Nx3) map for rendering/export."""

    def snapshot_mesh(self, *, plane_distance_ratio: float = 0.0):
        """Returns the fused :class:`~recon.reconstruct.surface.SurfaceMesh`, or None.

        Adapters without depth-based fusion leave this at None, so exporters can call it blindly.
        """
        return None

    def snapshot_keyframes(self) -> list[dict]:
        """Colour+depth+pose frames for texture baking; empty when the adapter keeps none."""
        return []

    def close(self) -> None:
        """Releases GPU memory / model handles."""

    @property
    @abstractmethod
    def point_count(self) -> int: ...

    @property
    def gpu_memory_mb(self) -> float:
        try:
            import torch  # noqa: PLC0415 - optional dependency

            if torch.cuda.is_available():
                return round(torch.cuda.memory_allocated() / (1024 * 1024), 1)
        except Exception:  # noqa: BLE001 - torch missing or GPU unavailable
            pass
        return 0.0
