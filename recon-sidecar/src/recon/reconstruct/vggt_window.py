"""VGGT sliding-window adapter.

VGGT reconstructs a whole window at once; this class keeps a short window of keyframes, aligns each
new window to the world poses already known for the overlapping frames (Umeyama, optionally scale),
then back-projects the newest depth map into the shared point cloud.  A fake backend can be injected
for tests, so nothing here needs CUDA.
"""

from __future__ import annotations

import logging
import os
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

import numpy as np

from ..config import SurfaceConfig
from ..ingest.base import Frame
from .base import NEW_SUBMAP, ReconstructionUpdate, Reconstructor
from .geometry import (
    backproject,
    confidence_threshold,
    intrinsics_matrix,
    pose_residual,
    similarity_transform,
    transform_pose,
    voxel_downsample,
)
from .surface import SurfaceMesh, TsdfSurface
from .tracking import TrackingStateMachine, Transition


@dataclass(slots=True)
class WindowResult:
    """One window inference: poses/depths are per frame, poses camera-to-window-origin."""

    ok: bool
    poses: np.ndarray
    depths: np.ndarray
    confidence: np.ndarray | None = None
    inliers: int = 0
    note: str = ""
    # Per-frame 3x3 intrinsics on the frame's own resolution. VGGT predicts them alongside the pose,
    # so they are far better than the 0.9*long-side fallback for back-projection and TSDF fusion.
    intrinsics: np.ndarray | None = None


class WindowBackend(Protocol):
    def infer(self, images: list[np.ndarray]) -> WindowResult: ...

    def close(self) -> None: ...


LOG = logging.getLogger(__name__)

_MODEL_LOCK = threading.Lock()
# weights path -> loaded model, so a new session does not pay the ~15 s load again.
_MODELS: dict[str, object] = {}


def load_backend() -> WindowBackend:
    """Public alias so offline tools (scripts/build_mesh.py) can infer a whole clip in one pass."""
    return _load_backend()


def weights_location() -> str:
    """Picks the weights: RECON_VGGT_WEIGHTS, else the repo's third_party/vggt-weights, else the hub id.

    A hub id makes transformers/hub probe huggingface.co before reading the cache; on a machine behind a
    blocked or rate-limited mirror that probe stalls for minutes, so a local copy is preferred when present.
    """
    configured = os.environ.get("RECON_VGGT_WEIGHTS")
    if configured:
        return configured
    local = Path(__file__).resolve().parents[3] / "third_party" / "vggt-weights"
    if (local / "model.safetensors").is_file():
        LOG.info("using local VGGT weights at %s", local)
        return str(local)
    return "facebook/VGGT-1B"


def _load_backend() -> WindowBackend:
    try:
        from vggt.models.vggt import VGGT  # type: ignore[import-not-found]
    except Exception as exc:
        raise RuntimeError(
            "VGGT is not installed. Clone facebookresearch/vggt, install its requirements and weights, "
            "then set recon-sidecar/config.yaml reconstructor.kind=vggt_window. "
            "Use kind=synthetic to run the pipeline without a model."
        ) from exc
    weights = weights_location()
    try:
        # Inference only reads the weights, so the model is shared between sessions of this process.
        with _MODEL_LOCK:
            model = _MODELS.get(weights)
            if model is None:
                model = VGGT.from_pretrained(weights)
                _MODELS[weights] = model
    except Exception as exc:
        raise RuntimeError(
            f"cannot load VGGT weights '{weights}'. Download them with "
            "`huggingface-cli download facebook/VGGT-1B`, or point RECON_VGGT_WEIGHTS at a local copy."
        ) from exc
    return _VggtBackend(model)


class _VggtBackend:
    """Upstream VGGT wrapper; adapt the preprocessing to the pinned release."""

    def __init__(self, model: object, device: str | None = None) -> None:
        import torch

        self._device = device or ("cuda" if torch.cuda.is_available() else "cpu")
        self._model = model.to(self._device).eval()  # type: ignore[attr-defined]

    def infer(self, images: list[np.ndarray]) -> WindowResult:
        import torch
        from vggt.utils.pose_enc import pose_encoding_to_extri_intri

        # Depth is back-projected with the newest frame of the window, so normalise to its size:
        # using the oldest frame breaks as soon as the phone switches resolution mid-window.
        height, width = images[-1].shape[:2]
        fit_h, fit_w = _fit_size(height, width)
        batch = np.stack([_fit(image, width, height) for image in images]).astype(np.float32) / 255.0
        tensor = torch.from_numpy(batch).permute(0, 3, 1, 2).unsqueeze(0).to(self._device)
        with torch.no_grad():
            predictions = self._model(tensor)

        extrinsics, intrinsics = pose_encoding_to_extri_intri(predictions["pose_enc"], (fit_h, fit_w))
        extrinsics = extrinsics[0].cpu().numpy()  # (S, 3, 4) world -> camera
        poses = []
        for extrinsic in extrinsics:
            world_to_camera = np.eye(4, dtype=np.float32)
            world_to_camera[:3, :4] = extrinsic
            poses.append(np.linalg.inv(world_to_camera).astype(np.float32))
        intrinsic_per_frame = np.asarray(intrinsics[0].cpu().numpy(), dtype=np.float32).copy()
        depths = predictions["depth"][0].cpu().numpy().reshape(len(images), fit_h, fit_w)
        confidence = predictions.get("depth_conf")
        confidence = None if confidence is None else confidence[0].cpu().numpy().reshape(len(images), fit_h, fit_w)
        if (fit_h, fit_w) != (height, width):
            # The caller back-projects with intrinsics for the original frame size, so the predicted
            # intrinsics (which live on the fit grid) have to move with the depth.
            import cv2

            scale_x, scale_y = width / max(1, fit_w), height / max(1, fit_h)
            intrinsic_per_frame[:, 0, :] *= scale_x
            intrinsic_per_frame[:, 1, :] *= scale_y
            depths = np.stack([cv2.resize(d, (width, height), interpolation=cv2.INTER_NEAREST) for d in depths])
            if confidence is not None:
                confidence = np.stack(
                    [cv2.resize(c, (width, height), interpolation=cv2.INTER_NEAREST) for c in confidence]
                )
        return WindowResult(
            ok=True,
            poses=np.stack(poses),
            depths=depths,
            confidence=confidence,
            inliers=len(images),
            intrinsics=intrinsic_per_frame,
        )

    def close(self) -> None:
        self._model = None


#: VGGT's training long side. Feeding it 720p phone frames costs several times more GPU time for no
#: extra detail: the predicted depth is resized back to the frame size before back-projection anyway.
VGGT_LONG_SIDE = 518


def _fit_size(height: int, width: int) -> tuple[int, int]:
    """Caps the long side to VGGT_LONG_SIDE and rounds both sides to the 14 px patch."""
    long_side = max(int(height), int(width), 14)
    scale = min(1.0, VGGT_LONG_SIDE / long_side)
    return (
        max(14, int(round(height * scale / 14)) * 14),
        max(14, int(round(width * scale / 14)) * 14),
    )


def _fit(image: np.ndarray, width: int, height: int) -> np.ndarray:
    import cv2

    fit_h, fit_w = _fit_size(height, width)
    if image.shape[0] == fit_h and image.shape[1] == fit_w:
        return image
    return cv2.resize(image, (fit_w, fit_h), interpolation=cv2.INTER_AREA)


class VggtWindowReconstructor(Reconstructor):
    name = "vggt_window"

    def __init__(
        self,
        max_points: int = 800_000,
        voxel_size: float = 0.02,
        *,
        backend: WindowBackend | None = None,
        window: int = 6,
        min_frames: int = 2,
        align_min_overlap: int = 3,
        align_max_residual: float = 0.25,
        lost_after: int = 3,
        relocalize_timeout_s: float = 3.0,
        min_inliers: int = 2,
        depth_stride: int = 1,
        min_depth: float = 0.05,
        max_depth: float = 20.0,
        conf_percentile: float = 30.0,
        conf_threshold: float = 0.0,
        surface: SurfaceConfig | None = None,
        max_keyframes: int = 40,
    ) -> None:
        self.max_points = max(1000, int(max_points))
        self.voxel_size = max(1e-4, float(voxel_size))
        self._surface_cfg = surface
        self.window = max(2, int(window))
        self.min_frames = min(self.window, max(2, int(min_frames)))
        self.align_min_overlap = max(3, int(align_min_overlap))
        self.align_max_residual = max(1e-3, float(align_max_residual))
        self.depth_stride = max(1, int(depth_stride))
        self.min_depth = float(min_depth)
        self.max_depth = float(max_depth)
        self.conf_percentile = float(conf_percentile)
        self.conf_threshold = float(conf_threshold)
        self._backend = backend
        self._surface: TsdfSurface | None = None
        # Colour source for texture baking: the TSDF only keeps one colour per voxel, which is what
        # makes a close-up look washed out. Capped, and halved rather than truncated when full so the
        # retained frames still cover the whole sweep.
        self._keyframes: list[dict] = []
        self.max_keyframes = max(0, int(max_keyframes))
        self._tracker = TrackingStateMachine(lost_after, relocalize_timeout_s, min_inliers)
        self._intrinsics: dict[str, float] | None = None
        self._K: np.ndarray | None = None
        self._image_size: tuple[int, int] | None = None
        self._frames: list[Frame] = []
        self._poses: list[np.ndarray | None] = []
        self._last_pose = np.eye(4, dtype=np.float32)
        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)

    def init(self, intrinsics: dict[str, float] | None, width: int, height: int) -> None:
        self._intrinsics = dict(intrinsics) if intrinsics else None
        # A 0x0 size means "use the first keyframe's frame size". Building K from it right away gives
        # fx=fy=0.9 and a (0,0) principal point, which flings every back-projected point to one side.
        self._K = intrinsics_matrix(self._intrinsics, width, height) if width > 0 and height > 0 else None
        self._image_size = (height, width) if width > 0 and height > 0 else None
        if self._backend is None:
            self._backend = _load_backend()
        self._tracker.reset()
        self._surface = self._build_surface()
        self._keyframes = []
        self._frames = []
        self._poses = []
        self._last_pose = np.eye(4, dtype=np.float32)
        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)

    def _build_surface(self) -> TsdfSurface | None:
        cfg = self._surface_cfg
        if cfg is None or not cfg.enabled:
            return None
        try:
            return TsdfSurface(
                voxel_ratio=cfg.voxel_ratio,
                sdf_trunc_ratio=cfg.sdf_trunc_ratio,
                depth_trunc_ratio=cfg.depth_trunc_ratio,
                max_integrations=cfg.max_integrations,
                keep_clusters=cfg.keep_clusters,
                min_cluster_ratio=cfg.min_cluster_ratio,
                simplify_triangles=cfg.simplify_triangles,
            )
        except Exception as exc:  # noqa: BLE001 - a broken TSDF must not stop the live preview
            LOG.warning("tsdf surface disabled: %s", exc)
            return None

    def add_keyframe(self, frame: Frame) -> ReconstructionUpdate | None:
        # A resolution switch invalidates K (the depth grid moved with it), so rebuild it from the new
        # frame instead of projecting with stale intrinsics.
        height, width = frame.image.shape[:2]
        if (height, width) != self._image_size:
            self._image_size = (height, width)
            self._K = None
        if self._K is None:
            self._K = intrinsics_matrix(self._intrinsics, width, height)
        if self._backend is None:
            raise RuntimeError("init() must be called before add_keyframe()")

        self._frames.append(frame)
        self._poses.append(None)
        if len(self._frames) < self.min_frames:
            return ReconstructionUpdate(
                pose_wc=self._last_pose,
                tracking=self._tracker.state,
                note=f"vggt warming up ({len(self._frames)}/{self.min_frames})",
            )

        new_points = np.zeros((0, 3), dtype=np.float32)
        new_colors = np.zeros((0, 3), dtype=np.uint8)
        replaced: list[int] = []
        transition = Transition.KEEP
        result = self._backend.infer([item.image for item in self._frames])
        if not result.ok or len(result.poses) != len(self._frames):
            transition = self._tracker.observe(False, 0, now=frame.recv_time)
            if transition is Transition.NEW_SUBMAP:
                # No usable window this round: drop the map and let the next inference re-seed it.
                self._points = np.zeros((0, 3), dtype=np.float32)
                self._colors = np.zeros((0, 3), dtype=np.uint8)
                replaced = [0]
                self._poses = [None] * len(self._poses)
        else:
            aligned, overlap, residual, initial, scale = self._align(result)
            if initial:
                # First window defines the world frame; nothing to relocalise against yet.
                self._tracker.reset()
            else:
                confirmed = overlap >= self.align_min_overlap and residual <= self.align_max_residual
                extrapolated = 0 < overlap < self.align_min_overlap
                ok = result.ok and (confirmed or extrapolated)
                transition = self._tracker.observe(ok, overlap if ok else 0, now=frame.recv_time)

            if transition is Transition.NEW_SUBMAP:
                # Lost for good: the current window becomes the origin of a fresh submap.
                aligned = [np.asarray(pose, dtype=np.float32) for pose in result.poses]
                self._points = np.zeros((0, 3), dtype=np.float32)
                self._colors = np.zeros((0, 3), dtype=np.uint8)
                scale = 1.0
                self._reset_surface()
                replaced = [0]

            self._poses = [np.asarray(pose, dtype=np.float32) for pose in aligned]
            self._last_pose = self._poses[-1]
            # VGGT's own estimate beats the 0.9*long-side fallback: without it the back-projected
            # points land on a wrong frustum and the TSDF fuses them into the wrong place.
            if result.intrinsics is not None and len(result.intrinsics) >= len(self._frames):
                self._K = np.asarray(result.intrinsics[-1], dtype=np.float32)
            # Monocular depth has no absolute scale, so a fixed 0.05–20 m clip silently discards whole
            # windows once the session's scale drifts (the point count then looks frozen). Take the
            # range from this window's own depth distribution instead.
            depth_last = np.asarray(result.depths[-1], dtype=np.float32)
            if abs(scale - 1.0) > 1e-3:
                # The poses were similarity-fitted into the world frame, so the depth must follow.
                depth_last = (depth_last * scale).astype(np.float32, copy=False)
            finite = depth_last[np.isfinite(depth_last) & (depth_last > 0)]
            if finite.size:
                p1, p99 = (float(v) for v in np.percentile(finite, [1.0, 99.0]))
                min_depth = max(1e-4, p1 * 0.5)
                max_depth = max(min_depth * 2.0, p99 * 1.5)
            else:
                min_depth, max_depth = self.min_depth, self.max_depth
            new_points, new_colors = backproject(
                depth_last,
                frame.image,
                self._K,
                self._last_pose,
                stride=self.depth_stride,
                min_depth=min_depth,
                max_depth=max_depth,
                confidence=None if result.confidence is None else result.confidence[-1],
                conf_threshold=self.conf_threshold,
                conf_percentile=self.conf_percentile,
            )
            if new_points.shape[0] == 0:
                conf = None if result.confidence is None else result.confidence[-1]
                cut = (
                    confidence_threshold(conf, self.conf_threshold, self.conf_percentile)
                    if conf is not None
                    else self.conf_threshold
                )
                LOG.warning(
                    "vggt window kept no points: ok=%s frames=%d depth[min=%.3f max=%.3f] conf[min=%.2f max=%.2f] cut=%.2f (p%d)",
                    result.ok,
                    len(self._frames),
                    min_depth,
                    max_depth,
                    float(np.min(conf)) if conf is not None and conf.size else float("nan"),
                    float(np.max(conf)) if conf is not None and conf.size else float("nan"),
                    cut,
                    int(self.conf_percentile),
                )
            self._merge(new_points, new_colors)
            # Fuse the same depth into the TSDF: the cloud is the preview, the mesh is the deliverable.
            if self._surface is not None and new_points.shape[0] > 0:
                try:
                    self._surface.integrate(frame.image, depth_last, self._K, self._last_pose)
                except Exception as exc:  # noqa: BLE001 - never let the surface break the preview
                    LOG.warning("tsdf integrate failed: %s", exc)
                    self._reset_surface()
            self._push_keyframe(frame.image, depth_last, self._K, self._last_pose)
        self._slide()

        tracking = NEW_SUBMAP if transition is Transition.NEW_SUBMAP else self._tracker.state
        return ReconstructionUpdate(
            pose_wc=self._last_pose,
            new_points=new_points,
            new_colors=new_colors,
            tracking=tracking,
            replaced_chunks=replaced,
            keypoints=len(new_points),
            note=result.note or f"vggt window={len(result.poses)}",
        )

    def _align(self, result: WindowResult) -> tuple[list[np.ndarray], int, float, bool, float]:
        """Returns (world poses, overlap count, alignment residual, is_initial_window, scale).

        ``scale`` also rescales the window's depth: VGGT predicts a per-window metric, so poses that
        were similarity-fitted into the world frame and depth that was not would disagree in size.
        """
        poses = [np.asarray(pose, dtype=np.float32) for pose in result.poses]
        known = [
            (index, self._poses[index])
            for index in range(min(len(poses), len(self._poses)))
            if self._poses[index] is not None
        ]
        if not known:
            # First window: its first camera defines the world origin.
            return poses, len(poses), 0.0, True, 1.0

        if len(known) >= self.align_min_overlap:
            src = np.stack([poses[index] for index, _ in known])
            dst = np.stack([np.asarray(pose, dtype=np.float32) for _, pose in known])
            scale, rotation, translation = similarity_transform(src[:, :3, 3], dst[:, :3, 3])
            residual = pose_residual(src, dst, scale, rotation, translation)
            aligned = [transform_pose(scale, rotation, translation, pose) for pose in poses]
            return aligned, len(known), residual, False, float(scale)

        # Too few overlapping frames for a similarity fit: chain the relative motion from the
        # newest known pose instead.  It keeps the render alive but is not trusted as a relocalisation.
        anchor_index, anchor_pose = known[-1]
        relative = np.linalg.inv(poses[anchor_index])
        anchor = np.asarray(anchor_pose, dtype=np.float32)
        return [anchor @ relative @ pose for pose in poses], len(known), float("inf"), False, 1.0

    def _merge(self, points: np.ndarray, colors: np.ndarray) -> None:
        if not len(points):
            return
        self._points, self._colors = voxel_downsample(
            np.vstack([self._points, points]),
            np.vstack([self._colors, colors]),
            self.voxel_size,
            self.max_points,
        )

    def _slide(self) -> None:
        while len(self._frames) > self.window:
            self._frames.pop(0)
            self._poses.pop(0)

    def snapshot(self) -> tuple[np.ndarray, np.ndarray]:
        return self._points, self._colors

    def snapshot_mesh(self, *, plane_distance_ratio: float = 0.0) -> SurfaceMesh | None:
        """Marching Cubes over the fused TSDF; None when no depth reached the surface."""
        if self._surface is None:
            return None
        return self._surface.extract(plane_distance_ratio=plane_distance_ratio)

    def _reset_surface(self) -> None:
        if self._surface is not None:
            self._surface.reset()

    # ------------------------------------------------------------------ texture baking support

    def _push_keyframe(self, image: np.ndarray, depth: np.ndarray, K: np.ndarray, pose: np.ndarray) -> None:
        """Keeps a JPEG-compressed colour frame plus half-resolution depth for the export bake."""
        if self.max_keyframes <= 0 or image is None or depth is None:
            return
        import cv2

        ok, encoded = cv2.imencode(".jpg", image, [int(cv2.IMWRITE_JPEG_QUALITY), 92])
        if not ok:
            return
        # Half-resolution depth: the bake only needs it for occlusion, and this halves the cache.
        small_depth = np.asarray(depth, dtype=np.float32)[::2, ::2].astype(np.float16)
        small_k = np.asarray(K, dtype=np.float32).copy()
        small_k[0, :] /= 2.0
        small_k[1, :] /= 2.0
        self._keyframes.append(
            {
                "jpeg": encoded.tobytes(),
                "depth": small_depth,
                "K": small_k,
                "pose": np.asarray(pose, dtype=np.float32).copy(),
            }
        )
        while len(self._keyframes) > self.max_keyframes:
            # Halve instead of dropping the oldest: the survivors still cover the whole sweep.
            self._keyframes = self._keyframes[::2]

    def snapshot_keyframes(self) -> list[dict]:
        """Decoded keyframes for :func:`recon.output.texture_bake.bake_texture`."""
        if not self._keyframes:
            return []
        import cv2

        out: list[dict] = []
        for entry in self._keyframes:
            image = cv2.imdecode(np.frombuffer(entry["jpeg"], dtype=np.uint8), cv2.IMREAD_COLOR)
            if image is None:
                continue
            out.append(
                {
                    "image": image,
                    "depth": entry["depth"].astype(np.float32),
                    "K": entry["K"],
                    "pose": entry["pose"],
                }
            )
        return out

    @property
    def keyframe_count(self) -> int:
        return len(self._keyframes)

    @property
    def surface_integrations(self) -> int:
        return 0 if self._surface is None else self._surface.integrated

    @property
    def point_count(self) -> int:
        return int(self._points.shape[0])

    def close(self) -> None:
        if self._backend is not None:
            self._backend.close()
            self._backend = None
