"""Tracking / relocalisation policy shared by the real reconstructors.

Model adapters only report "did this keyframe track" plus a coarse inlier count.  All policy lives
here — how many misses mean lost, how long to try relocalising, when to start a new submap — so it
can be exercised without CUDA or model weights.
"""

from __future__ import annotations

import time
from enum import Enum

from .base import LOST, RELOCALIZING, TRACKING


class Transition(str, Enum):
    """What the adapter should do after one observation."""

    KEEP = "keep"
    LOST = "lost"
    RELOCALIZED = "relocalized"
    NEW_SUBMAP = "new_submap"


class TrackingStateMachine:
    """TRACKING -> LOST -> RELOCALIZING -> TRACKING (or NEW_SUBMAP on timeout)."""

    def __init__(self, lost_after: int = 3, relocalize_timeout_s: float = 3.0, min_inliers: int = 20) -> None:
        self.lost_after = max(1, int(lost_after))
        self.relocalize_timeout_s = max(0.1, float(relocalize_timeout_s))
        self.min_inliers = max(0, int(min_inliers))
        self.state = TRACKING
        self._misses = 0
        self._lost_since: float | None = None

    @property
    def tracking(self) -> bool:
        return self.state == TRACKING

    @property
    def misses(self) -> int:
        return self._misses

    def observe(self, ok: bool, inliers: int = 0, now: float | None = None) -> Transition:
        """Feeds one keyframe result and returns the transition, updating :attr:`state` first."""
        now = time.monotonic() if now is None else float(now)
        good = bool(ok) and int(inliers) >= self.min_inliers

        if good:
            self._misses = 0
            recovered = self.state in (LOST, RELOCALIZING)
            self.state = TRACKING
            self._lost_since = None
            return Transition.RELOCALIZED if recovered else Transition.KEEP

        self._misses += 1
        if self.state == TRACKING:
            if self._misses < self.lost_after:
                return Transition.KEEP
            self.state = LOST
            self._lost_since = now
            return Transition.LOST

        if self.state == LOST:
            self.state = RELOCALIZING
        if self._lost_since is None:
            self._lost_since = now
        if now - self._lost_since >= self.relocalize_timeout_s:
            # Give up on the old map: the adapter resets its map and restarts in the new frame.
            self.state = TRACKING
            self._misses = 0
            self._lost_since = None
            return Transition.NEW_SUBMAP
        return Transition.KEEP

    def reset(self) -> None:
        self.state = TRACKING
        self._misses = 0
        self._lost_since = None
