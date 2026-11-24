"""Frame model, source abstraction and the bounded queue used between stages."""

from __future__ import annotations

import asyncio
from abc import ABC, abstractmethod
from dataclasses import dataclass
from typing import AsyncIterator

import numpy as np


@dataclass(slots=True)
class Frame:
    """One decoded frame in BGR uint8, plus enough timing to align multiple cameras."""

    image: np.ndarray
    pts: int
    recv_time: float
    source_id: str = ""

    @property
    def width(self) -> int:
        return int(self.image.shape[1])

    @property
    def height(self) -> int:
        return int(self.image.shape[0])


class FrameSource(ABC):
    """Produces frames until stop(); implementations must never block the consumer."""

    @abstractmethod
    async def start(self) -> None: ...

    @abstractmethod
    def frames(self) -> AsyncIterator[Frame]: ...

    @abstractmethod
    async def stop(self) -> None: ...

    @property
    def source_id(self) -> str:
        return type(self).__name__


class FrameQueue:
    """Bounded asyncio queue that drops the oldest frame instead of blocking the producer."""

    def __init__(self, maxsize: int = 8) -> None:
        self._queue: asyncio.Queue[Frame] = asyncio.Queue(maxsize=max(1, maxsize))
        self.dropped = 0

    def push_nowait(self, frame: Frame) -> None:
        while True:
            try:
                self._queue.put_nowait(frame)
                return
            except asyncio.QueueFull:
                try:
                    self._queue.get_nowait()
                    self.dropped += 1
                except asyncio.QueueEmpty:  # pragma: no cover - race with a consumer
                    return

    async def get(self) -> Frame:
        return await self._queue.get()

    def qsize(self) -> int:
        return self._queue.qsize()
