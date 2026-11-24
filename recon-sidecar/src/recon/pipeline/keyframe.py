"""Keyframe gate: blur + motion + max-gap, so the GPU only sees frames worth reconstructing."""

from __future__ import annotations

import time
from dataclasses import dataclass

import cv2
import numpy as np

from ..config import ModeConfig
from ..ingest.base import Frame

ANALYSIS_WIDTH = 160


@dataclass(slots=True)
class KeyframeStats:
    seen: int = 0
    accepted: int = 0
    blur_rejected: int = 0
    static_rejected: int = 0
    throttled: int = 0

    def to_dict(self) -> dict[str, int]:
        return {
            "seen": self.seen,
            "accepted": self.accepted,
            "blurRejected": self.blur_rejected,
            "staticRejected": self.static_rejected,
            "throttled": self.throttled,
        }


class KeyframeGate:
    """Accepts a frame when it is sharp and either moved enough or the max gap elapsed.

    motion = percentage of pixels whose grey level changed by more than 8, measured on a 160 px
    wide copy.  Percentage-of-changed-pixels survives slow pans far better than the mean absolute
    difference (a 2 px pan only shifts a thin edge, so the mean stays near zero while ~2% of the
    pixels do change).
    """

    def __init__(self, mode: ModeConfig) -> None:
        self.mode = mode
        self.stats = KeyframeStats()
        self._prev: np.ndarray | None = None
        self._last_accept: float | None = None
        self.last_blur = 0.0
        self.last_motion = 0.0

    def accept(self, frame: Frame, now: float | None = None) -> bool:
        now = time.monotonic() if now is None else now
        self.stats.seen += 1

        gray = cv2.cvtColor(frame.image, cv2.COLOR_BGR2GRAY)
        scale = self.mode.long_side / max(1, max(gray.shape[:2]))
        work = cv2.resize(gray, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA) if abs(scale - 1.0) > 0.01 else gray

        self.last_blur = float(cv2.Laplacian(work, cv2.CV_64F).var())

        small = cv2.resize(work, (ANALYSIS_WIDTH, max(1, round(work.shape[0] * ANALYSIS_WIDTH / work.shape[1]))))
        small = cv2.GaussianBlur(small, (5, 5), 0)
        if self._prev is None or self._prev.shape != small.shape:
            self.last_motion = 0.0
        else:
            changed = cv2.absdiff(small, self._prev) > 8
            self.last_motion = float(changed.mean() * 100.0)
        self._prev = small

        first = self._last_accept is None
        min_interval = 1.0 / max(1, self.mode.fps_max)
        since_last = float("inf") if first else now - self._last_accept
        if not first and since_last < min_interval:
            self.stats.throttled += 1
            return False

        if self.last_blur < self.mode.blur_var_min:
            self.stats.blur_rejected += 1
            return False

        moved = self.last_motion >= self.mode.min_motion
        stale = first or since_last >= self.mode.max_gap_s
        if not moved and not stale:
            self.stats.static_rejected += 1
            return False

        self._last_accept = now
        self.stats.accepted += 1
        return True
