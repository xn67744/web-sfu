"""Camera rig and HUD helpers for the 3D preview."""

from __future__ import annotations

import math

import numpy as np


class CameraRig:
    """Slow auto-orbit around the reconstruction centre; replace with operator control later.

    A monocular reconstruction fixes its world scale from the first window, so the map can be a few
    centimetres or tens of metres wide and centred wherever that window happened to look. A hard-coded
    orbit then either sits inside the cloud (one wall filling the frame) or aims past it (a speck in the
    corner), which is what a fixed radius=5.2 does to VGGT output. fit() keeps the camera proportional to
    the map the session actually produced, smoothed so the view does not jump as points stream in.
    """

    #: Orbit distance the renderer's near/fog distances were tuned for (see NumpySplatRenderer).
    DEFAULT_RADIUS = 5.2

    def __init__(self, auto_orbit: bool = True, radius: float = 5.2, height: float = 2.6, speed: float = 0.15) -> None:
        self.auto_orbit = auto_orbit
        self.radius = radius
        self.height = height
        self.speed = speed
        self._manual_yaw: float | None = None
        self._center = np.array([0.0, 0.9, 0.0], dtype=np.float32)
        self._fitted = False

    def set_yaw(self, yaw: float | None) -> None:
        self._manual_yaw = yaw

    @property
    def scene_scale(self) -> float:
        """World units per room-sized unit; scales the renderer's near/fog planes."""
        return float(np.clip(self.radius / self.DEFAULT_RADIUS, 0.02, 50.0))

    def fit(self, points: np.ndarray, alpha: float = 0.2) -> bool:
        """Refits centre and orbit distance to the cloud; False while the map is still too small."""
        pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
        if pts.shape[0] < 64:
            return False
        sample = pts[:: max(1, pts.shape[0] // 20000)]
        sample = sample[np.isfinite(sample).all(axis=1)]
        if sample.shape[0] < 64:
            return False
        # Percentiles instead of min/max: a few flying points must not blow up the framing.
        lo, hi = np.percentile(sample, [2.0, 98.0], axis=0)
        center = ((lo + hi) * 0.5).astype(np.float32)
        extent = float(np.linalg.norm(hi - lo))
        if not np.isfinite(extent) or extent <= 1e-5:
            return False
        radius = max(0.4, extent)
        height = max(0.05, 0.4 * extent)
        if not self._fitted:
            self._center, self.radius, self.height = center, radius, height
            self._fitted = True
            return True
        a = float(np.clip(alpha, 0.01, 1.0))
        self._center = (1.0 - a) * self._center + a * center
        self.radius = (1.0 - a) * self.radius + a * radius
        self.height = (1.0 - a) * self.height + a * height
        return True

    def pose(self, elapsed_s: float) -> np.ndarray:
        yaw = self._manual_yaw if self._manual_yaw is not None else elapsed_s * self.speed
        eye = self._center + np.array(
            [self.radius * math.sin(yaw), self.height, self.radius * math.cos(yaw)],
            dtype=np.float32,
        )
        return look_at(eye, self._center)


def look_at(eye: np.ndarray, target: np.ndarray) -> np.ndarray:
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


def hud_text(
    tracking: str,
    points: int,
    fps_in: float,
    fps_out: float,
    latency_s: float,
    extra: str = "",
) -> str:
    line = f"3D  {tracking}  pts {points / 1000:.1f}k  in {fps_in:.1f}fps  out {fps_out:.1f}fps  lag {latency_s * 1000:.0f}ms"
    return f"{line}  {extra}".strip()


#: Minimum surface growth, in voxels per second, that still counts as "this view is new".
NOVELTY_MIN = 5.0
#: Share of frames rejected for blur above which the operator is simply moving too fast.
BLUR_SHARE_MAX = 0.5
#: Share of frames the gate accepts below which the window is starved.
ACCEPT_SHARE_MIN = 0.2


def photo_hint(
    *,
    tracking: str,
    points: int,
    coverage: float,
    novelty: float,
    seen: int,
    accepted: int,
    blur_rejected: int,
) -> str:
    """One short instruction for whoever holds the camera, drawn under the HUD.

    VGGT is sampled at roughly one window every few seconds, so the usual failure is the operator
    walking faster than the sampler: consecutive keyframes then share too little view and each
    window fuses into its own shard. These rules turn the counters we already keep into the single
    action that helps, instead of leaving the operator to interpret raw numbers.
    """
    if tracking in ("lost", "relocalizing", "new_submap"):
        return "HOLD STILL - TRACKING LOST"
    if points < 5000:
        return "HOLD STILL, THEN WALK SLOWLY"
    if seen >= 20 and blur_rejected / max(1, seen) > BLUR_SHARE_MAX:
        return "TOO FAST - SLOW DOWN"
    if seen >= 20 and accepted / max(1, seen) < ACCEPT_SHARE_MIN:
        return "TOO FAST - SLOW DOWN"
    if coverage >= 0.9:
        return "SCAN LOOKS COMPLETE"
    if novelty < NOVELTY_MIN:
        return "SAME VIEW - MOVE TO A NEW WALL"
    return "GOOD - KEEP THIS PACE"
