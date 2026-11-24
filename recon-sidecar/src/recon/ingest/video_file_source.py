"""Replay a local video file: the offline path that keeps stages 2-4 unblocked without an SFU."""

from __future__ import annotations

import asyncio
import time
from pathlib import Path
from typing import AsyncIterator

import cv2

from .base import Frame, FrameSource


class VideoFileSource(FrameSource):
    def __init__(self, path: str, fps_cap: int = 12, loop: bool = True, source_id: str = "file") -> None:
        if not path:
            raise ValueError("source.file is required when source.kind=file")
        if not Path(path).is_file():
            raise FileNotFoundError(path)
        self.path = path
        self.fps_cap = max(1, int(fps_cap))
        self.loop = loop
        self._source_id = source_id
        self._cap: cv2.VideoCapture | None = None
        self._stopped = False

    @property
    def source_id(self) -> str:
        return self._source_id

    async def start(self) -> None:
        self._cap = await asyncio.to_thread(cv2.VideoCapture, self.path)
        if not self._cap.isOpened():
            raise RuntimeError(f"cannot open video: {self.path}")
        self._stopped = False

    async def frames(self) -> AsyncIterator[Frame]:
        assert self._cap is not None
        source_fps = float(self._cap.get(cv2.CAP_PROP_FPS) or 25.0)
        interval = 1.0 / min(source_fps if source_fps > 1 else 25.0, self.fps_cap)
        pts = 0
        next_at = time.monotonic()
        while not self._stopped:
            ok, image = await asyncio.to_thread(self._cap.read)
            if not ok:
                if not self.loop:
                    break
                await asyncio.to_thread(self._cap.set, cv2.CAP_PROP_POS_FRAMES, 0)
                continue
            now = time.monotonic()
            delay = next_at - now
            if delay > 0:
                await asyncio.sleep(delay)
            next_at = max(next_at + interval, time.monotonic() - interval)
            pts += int(interval * 1000)
            yield Frame(image=image, pts=pts, recv_time=time.monotonic(), source_id=self._source_id)

    async def stop(self) -> None:
        self._stopped = True
        if self._cap is not None:
            await asyncio.to_thread(self._cap.release)
            self._cap = None
