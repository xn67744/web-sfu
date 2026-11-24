"""MASt3R-SLAM adapter.

The heavy parts (model, CUDA, weights) live behind :class:`SlamBackend`; this class owns the
incremental policy: depth -> world point cloud, voxel de-duplication, tracking state machine and
submap replacement.  A fake backend can be injected, which is how the unit tests run without CUDA.
"""

from __future__ import annotations

import importlib
from dataclasses import dataclass
from typing import Protocol

import numpy as np

from ..ingest.base import Frame
from .base import NEW_SUBMAP, ReconstructionUpdate, Reconstructor
from .geometry import backproject, intrinsics_matrix, voxel_downsample
from .tracking import TrackingStateMachine, Transition


@dataclass(slots=True)
class TrackResult:
    """One keyframe from the SLAM backend, all poses camera-to-world."""

    ok: bool
    pose_wc: np.ndarray | None = None
    depth: np.ndarray | None = None
    confidence: np.ndarray | None = None
    inliers: int = 0
    note: str = ""


class SlamBackend(Protocol):
    def track(self, image: np.ndarray, K: np.ndarray) -> TrackResult: ...

    def close(self) -> None: ...


def _load_backend() -> SlamBackend:
    try:
        module = importlib.import_module("mast3r_slam.slam")
    except Exception as exc:
        raise RuntimeError(
            "MASt3R-SLAM is not installed. Clone naver/mast3r, install MASt3R-SLAM with its weights, "
            "then set recon-sidecar/config.yaml reconstructor.kind=mast3r_slam. "
            "Use kind=synthetic to run the pipeline without a model."
        ) from exc
    if not hasattr(module, "Slam"):
        raise RuntimeError("mast3r_slam.slam has no 'Slam' class; adapt Mast3rSlamReconstructor._load_backend")
    return _UpstreamBackend(module.Slam())


class _UpstreamBackend:
    """Thin shim over the upstream SLAM object.

    The upstream constructor and ``track`` signature change between releases; adjust this class to
    the pinned commit.  Nothing else in the sidecar depends on the upstream API.
    """

    def __init__(self, slam: object) -> None:
        self._slam = slam

    def track(self, image: np.ndarray, K: np.ndarray) -> TrackResult:
        out = self._slam.track_frame(image, K)  # type: ignore[attr-defined]
        pose = out.get("pose")
        return TrackResult(
            ok=bool(out.get("ok", True)),
            pose_wc=None if pose is None else np.asarray(pose, dtype=np.float32),
            depth=None if out.get("depth") is None else np.asarray(out["depth"], dtype=np.float32),
            confidence=None if out.get("confidence") is None else np.asarray(out["confidence"], dtype=np.float32),
            inliers=int(out.get("inliers", 0)),
            note=str(out.get("note", "")),
        )

    def close(self) -> None:
        close = getattr(self._slam, "close", None)
        if callable(close):
            close()


class Mast3rSlamReconstructor(Reconstructor):
    name = "mast3r_slam"

    def __init__(
        self,
        max_points: int = 800_000,
        voxel_size: float = 0.02,
        *,
        backend: SlamBackend | None = None,
        lost_after: int = 3,
        relocalize_timeout_s: float = 3.0,
        min_inliers: int = 20,
        depth_stride: int = 1,
        min_depth: float = 0.05,
        max_depth: float = 20.0,
        conf_percentile: float = 30.0,
        conf_threshold: float = 0.0,
    ) -> None:
        self.max_points = max(1000, int(max_points))
        self.voxel_size = max(1e-4, float(voxel_size))
        self.depth_stride = max(1, int(depth_stride))
        self.min_depth = float(min_depth)
        self.max_depth = float(max_depth)
        self.conf_percentile = float(conf_percentile)
        self.conf_threshold = float(conf_threshold)
        self._backend = backend
        self._tracker = TrackingStateMachine(lost_after, relocalize_timeout_s, min_inliers)
        self._K: np.ndarray | None = None
        self._pose = np.eye(4, dtype=np.float32)
        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)
        self._frames = 0

    def init(self, intrinsics: dict[str, float] | None, width: int, height: int) -> None:
        self._K = intrinsics_matrix(intrinsics, width, height)
        if self._backend is None:
            self._backend = _load_backend()
        self._tracker.reset()
        self._pose = np.eye(4, dtype=np.float32)
        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)
        self._frames = 0

    def add_keyframe(self, frame: Frame) -> ReconstructionUpdate | None:
        if self._K is None or self._backend is None:
            raise RuntimeError("init() must be called before add_keyframe()")

        result = self._backend.track(frame.image, self._K)
        pose = result.pose_wc
        if pose is not None and np.asarray(pose).shape == (4, 4) and np.isfinite(pose).all():
            self._pose = np.asarray(pose, dtype=np.float32)

        transition = self._tracker.observe(result.ok, result.inliers, now=frame.recv_time)
        replaced: list[int] = []
        if transition is Transition.NEW_SUBMAP:
            self._points = np.zeros((0, 3), dtype=np.float32)
            self._colors = np.zeros((0, 3), dtype=np.uint8)
            replaced = [0]  # chunk 0 is the main map; the renderer drops it wholesale

        new_points = np.zeros((0, 3), dtype=np.float32)
        new_colors = np.zeros((0, 3), dtype=np.uint8)
        if result.ok and result.depth is not None:
            new_points, new_colors = backproject(
                result.depth,
                frame.image,
                self._K,
                self._pose,
                stride=self.depth_stride,
                min_depth=self.min_depth,
                max_depth=self.max_depth,
                confidence=result.confidence,
                conf_threshold=self.conf_threshold,
                conf_percentile=self.conf_percentile,
            )
            if len(new_points):
                self._points, self._colors = voxel_downsample(
                    np.vstack([self._points, new_points]),
                    np.vstack([self._colors, new_colors]),
                    self.voxel_size,
                    self.max_points,
                )

        self._frames += 1
        tracking = NEW_SUBMAP if transition is Transition.NEW_SUBMAP else self._tracker.state
        return ReconstructionUpdate(
            pose_wc=self._pose,
            new_points=new_points,
            new_colors=new_colors,
            tracking=tracking,
            replaced_chunks=replaced,
            keypoints=len(new_points),
            note=result.note or f"mast3r frames={self._frames}",
        )

    def snapshot(self) -> tuple[np.ndarray, np.ndarray]:
        return self._points, self._colors

    @property
    def point_count(self) -> int:
        return int(self._points.shape[0])

    def close(self) -> None:
        if self._backend is not None:
            self._backend.close()
            self._backend = None
