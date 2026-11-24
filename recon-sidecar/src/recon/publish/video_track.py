"""aiortc video track fed by the renderer.

The render thread pushes BGR frames; recv() paces them at a fixed rate and always emits the newest
frame, so a slow reconstruction never stalls the RTP pipeline (the viewer sees the last good frame).
"""

from __future__ import annotations

import asyncio
import threading
import time
from fractions import Fraction

import av
import numpy as np
from aiortc.mediastreams import MediaStreamError, VideoStreamTrack

CLOCK_RATE = 90000


class RealtimeVideoTrack(VideoStreamTrack):
    kind = "video"

    def __init__(self, fps: int = 12, width: int = 960, height: int = 540) -> None:
        super().__init__()
        self.fps = max(1, int(fps))
        self.width = int(width)
        self.height = int(height)
        self._interval = 1.0 / self.fps
        self._lock = threading.Lock()
        self._frame: np.ndarray | None = None
        self._stopped = False
        self._pts = 0
        self._next_at = time.monotonic()
        self.pushed = 0

    def push(self, image: np.ndarray) -> None:
        if image is None:
            return
        with self._lock:
            self._frame = image
            self.pushed += 1

    def stop(self) -> None:
        self._stopped = True

    async def recv(self) -> av.VideoFrame:
        if self._stopped:
            raise MediaStreamError
        now = time.monotonic()
        delay = self._next_at - now
        if delay > 0:
            await asyncio.sleep(delay)
        self._next_at = max(self._next_at + self._interval, time.monotonic())

        with self._lock:
            image = self._frame
        if image is None:
            image = np.zeros((self.height, self.width, 3), dtype=np.uint8)

        frame = av.VideoFrame.from_ndarray(np.ascontiguousarray(image), format="bgr24")
        frame.pts = self._pts
        frame.time_base = Fraction(1, CLOCK_RATE)
        self._pts += max(1, int(CLOCK_RATE * self._interval))
        return frame
