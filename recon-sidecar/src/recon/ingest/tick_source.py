"""Offline tick source: synthetic moving frames so render/publish can be tested without any camera."""

from __future__ import annotations

import asyncio
import time
from typing import AsyncIterator

import cv2
import numpy as np

from .base import Frame, FrameSource


class TickSource(FrameSource):
    def __init__(self, fps: int = 8, width: int = 640, height: int = 360, source_id: str = "tick") -> None:
        self.fps = max(1, fps)
        self.width = width
        self.height = height
        self._source_id = source_id
        self._stopped = False
        self._frame_index = 0

    @property
    def source_id(self) -> str:
        return self._source_id

    async def start(self) -> None:
        self._stopped = False

    def _render(self) -> np.ndarray:
        self._frame_index += 1
        shift = (self._frame_index * 6) % self.width
        x = np.arange(self.width, dtype=np.int32)
        y = np.arange(self.height, dtype=np.int32)[:, None]
        image = np.empty((self.height, self.width, 3), dtype=np.uint8)
        image[..., 0] = ((x + shift) % 255).astype(np.uint8)
        image[..., 1] = ((y + (self._frame_index * 3)) % 255).astype(np.uint8)
        image[..., 2] = 90
        cv2.circle(image, (self.width // 2, self.height // 2), 40, (240, 240, 240), 2)
        return image

    async def frames(self) -> AsyncIterator[Frame]:
        interval = 1.0 / self.fps
        pts = 0
        while not self._stopped:
            started = time.monotonic()
            yield Frame(image=self._render(), pts=pts, recv_time=started, source_id=self._source_id)
            pts += int(interval * 1000)
            await asyncio.sleep(max(0.0, interval - (time.monotonic() - started)))

    async def stop(self) -> None:
        self._stopped = True
