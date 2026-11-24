"""Renderer contract: world points + camera pose -> BGR frame."""

from __future__ import annotations

from abc import ABC, abstractmethod

import numpy as np


class Renderer(ABC):
    name = "base"

    @abstractmethod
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
        """Returns a (height, width, 3) uint8 BGR image; scene_scale adapts clip/fog to the map's scale."""

    def close(self) -> None:
        """Releases GL contexts."""
