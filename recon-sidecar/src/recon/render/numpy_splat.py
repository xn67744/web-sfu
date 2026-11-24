"""Pure numpy point splatting: no OpenGL context, works headless on every GPU/CPU.

Pipeline per frame: world -> camera, perspective divide, depth sort (far to near), depth fog,
then a point_size x point_size brush written with fancy indexing.
"""

from __future__ import annotations

import math
import time

import cv2
import numpy as np

from .base import Renderer


class NumpySplatRenderer(Renderer):
    name = "numpy"

    def __init__(self, near: float = 0.2, fog_start: float = 3.0, fog_end: float = 26.0) -> None:
        self.near = near
        self.fog_start = fog_start
        self.fog_end = fog_end
        self._last_render_ms = 0.0

    def render(
        self,
        points: np.ndarray,
        colors: np.ndarray,
        pose_wc: np.ndarray,
        width: int,
        height: int,
        fov_deg: float = 60.0,
        point_size: int = 2,
        background: tuple[int, int, int] = (8, 10, 14),
        hud: str = "",
        scene_scale: float = 1.0,
    ) -> np.ndarray:
        started = time.perf_counter()
        image = np.empty((height, width, 3), dtype=np.uint8)
        image[:] = np.asarray(background, dtype=np.uint8)

        # The clip/fog distances are tuned for a room-sized map; a reconstruction in an arbitrary
        # scale (VGGT fixes it from its first window) needs them scaled the same way as the camera.
        span = max(1e-3, float(scene_scale))
        near = self.near * span
        fog_start = self.fog_start * span
        fog_end = max(fog_start + 1e-3, self.fog_end * span)

        pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
        if pts.shape[0]:
            clr = np.asarray(colors, dtype=np.uint8).reshape(-1, 3)
            rotation = np.asarray(pose_wc, dtype=np.float32)[:3, :3]
            origin = np.asarray(pose_wc, dtype=np.float32)[:3, 3]
            # look_at() columns are (right, up, backward), so depth = -z and image y grows downwards.
            cam = (pts - origin) @ rotation  # == R^T (p - t)
            depth = -cam[:, 2]
            visible = depth > near
            if np.any(visible):
                cam = cam[visible]
                depth = depth[visible]
                clr = clr[visible]

                focal = 0.5 * width / math.tan(math.radians(fov_deg) * 0.5)
                u = np.rint(focal * cam[:, 0] / depth + width * 0.5).astype(np.int32)
                v = np.rint(height * 0.5 - focal * cam[:, 1] / depth).astype(np.int32)
                inside = (u >= 0) & (u < width) & (v >= 0) & (v < height)
                if np.any(inside):
                    u, v, depth, clr = u[inside], v[inside], depth[inside], clr[inside]
                    order = np.argsort(-depth)  # far to near
                    u, v, depth, clr = u[order], v[order], depth[order], clr[order]

                    fog = np.clip(1.0 - (depth - fog_start) / max(1e-3, fog_end - fog_start), 0.18, 1.0)
                    bg = np.asarray(background, dtype=np.float32)
                    clr = (clr.astype(np.float32) * fog[:, None] + bg * (1.0 - fog)[:, None]).astype(np.uint8)

                    for dy, dx in _brush_offsets(point_size):
                        yy = np.clip(v + dy, 0, height - 1)
                        xx = np.clip(u + dx, 0, width - 1)
                        image[yy, xx] = clr

        if hud:
            # Line 0 is the metrics row; anything below is the capture hint, drawn brighter so the
            # operator reads the instruction instead of the numbers.
            for index, line in enumerate(hud.split("\n")):
                if not line:
                    continue
                color = (230, 235, 240) if index == 0 else (70, 200, 255)
                cv2.putText(
                    image,
                    line,
                    (14, 26 + index * 28),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    0.62 if index == 0 else 0.72,
                    color,
                    1 if index == 0 else 2,
                    cv2.LINE_AA,
                )
        self._last_render_ms = (time.perf_counter() - started) * 1000.0
        return image

    @property
    def last_render_ms(self) -> float:
        return round(self._last_render_ms, 2)


def _brush_offsets(size: int) -> list[tuple[int, int]]:
    size = max(1, int(size))
    if size == 1:
        return [(0, 0)]
    half = size // 2
    return [(dy, dx) for dy in range(-half, size - half) for dx in range(-half, size - half)]
