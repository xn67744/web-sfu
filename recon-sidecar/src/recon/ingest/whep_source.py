"""WHEP subscriber: pulls one publisher's video out of the SFU with aiortc.

The SFU's WHEP endpoint expects a full SDP offer (no trickle) and answers with 201 + answer SDP:
    POST /whep/{room}?peerId={publisherPeerId}   Content-Type: application/sdp
Deleting the returned Location stops the session.
"""

from __future__ import annotations

import asyncio
import logging
import time
import urllib.parse
from typing import AsyncIterator

from aiortc import RTCPeerConnection, RTCSessionDescription

from ..config import SfuConfig
from ..net import SdpHttpError, absolute_url, http_delete, post_sdp
from .base import Frame, FrameSource, FrameQueue

LOG = logging.getLogger(__name__)


class WhepError(RuntimeError):
    pass


class WhepSource(FrameSource):
    def __init__(
        self,
        sfu: SfuConfig,
        room: str,
        target_peer_id: str,
        token: str | None = None,
        queue_size: int = 8,
        source_id: str | None = None,
        max_fps: float = 0.0,
    ) -> None:
        self.sfu = sfu
        self.room = room
        self.target_peer_id = target_peer_id
        self.token = token
        # Phones happily publish 60–90 fps; converting every frame to BGR starves the loop, so drop
        # the surplus before the (comparatively expensive) to_ndarray call.
        self._max_fps = max(0.0, float(max_fps))
        self._source_id = source_id or f"whep:{target_peer_id or 'speaker'}"
        self._pc: RTCPeerConnection | None = None
        self._queue = FrameQueue(queue_size)
        self._location: str | None = None
        self._pump_tasks: set[asyncio.Task] = set()
        self._closing = False
        self._reconnect_task: asyncio.Task | None = None
        self._started_at = time.monotonic()
        self._first_frame_at: float | None = None
        self.negotiated = False

    @property
    def source_id(self) -> str:
        return self._source_id

    async def start(self) -> None:
        pc = RTCPeerConnection()
        self._pc = pc

        @pc.on("track")
        def on_track(track):  # noqa: ANN001 - aiortc callback
            if track.kind == "video":
                task = asyncio.create_task(self._pump(track))
                self._pump_tasks.add(task)
                task.add_done_callback(self._pump_tasks.discard)
            else:
                asyncio.create_task(self._drain(track))

        @pc.on("connectionstatechange")
        def on_state() -> None:  # noqa: ANN202
            LOG.info("WHEP %s connection=%s", self._source_id, pc.connectionState)
            if pc.connectionState in ("failed", "closed") and not self._closing:
                # The SFU drops this peer when the phone re-publishes (camera switch, rejoin). Without
                # a re-subscribe the pipeline keeps rendering the last map forever with fpsIn=0.
                self._schedule_reconnect(f"connection={pc.connectionState}")

        pc.addTransceiver("video", direction="recvonly")
        pc.addTransceiver("audio", direction="recvonly")
        await pc.setLocalDescription(await pc.createOffer())
        await self._wait_ice(pc)

        query = f"?peerId={urllib.parse.quote(self.target_peer_id)}" if self.target_peer_id else ""
        url = f"{self.sfu.base_url}/whep/{urllib.parse.quote(self.room)}{query}"
        try:
            status, answer, location = await asyncio.to_thread(
                post_sdp, url, pc.localDescription.sdp, self.token, self.sfu.request_timeout_s
            )
        except SdpHttpError as exc:
            await self._close_transport()
            raise WhepError(str(exc)) from exc
        if status not in (200, 201):
            await self._close_transport()
            raise WhepError(f"WHEP expected 201, got {status}")
        self._location = absolute_url(url, location)
        await pc.setRemoteDescription(RTCSessionDescription(sdp=answer, type="answer"))
        self.negotiated = True
        LOG.info("WHEP %s subscribed room=%s target=%s", self._source_id, self.room, self.target_peer_id or "<speaker>")

    async def _wait_ice(self, pc: RTCPeerConnection) -> None:
        deadline = time.monotonic() + self.sfu.ice_gather_timeout_s
        while pc.iceGatheringState != "complete" and time.monotonic() < deadline:
            await asyncio.sleep(0.05)
        if pc.iceGatheringState != "complete":
            LOG.warning("WHEP %s ICE gathering timeout, sending partial SDP", self._source_id)

    async def _pump(self, track) -> None:  # noqa: ANN001 - aiortc MediaStreamTrack
        min_interval = 1.0 / self._max_fps if self._max_fps > 0 else 0.0
        last_kept = 0.0
        try:
            while not self._closing:
                frame = await track.recv()
                now = time.monotonic()
                if min_interval and now - last_kept < min_interval:
                    continue
                last_kept = now
                image = frame.to_ndarray(format="bgr24")
                if self._first_frame_at is None:
                    self._first_frame_at = time.monotonic()
                self._queue.push_nowait(
                    Frame(
                        image=image,
                        pts=int(frame.pts or 0),
                        recv_time=time.monotonic(),
                        source_id=self._source_id,
                    )
                )
        except Exception as exc:  # noqa: BLE001 - MediaStreamError on close, network errors
            if not self._closing:
                LOG.info("WHEP %s track ended: %s", self._source_id, exc)
        finally:
            if not self._closing:
                self._schedule_reconnect("track ended")

    async def _drain(self, track) -> None:  # noqa: ANN001 - audio is not used by the pipeline yet
        try:
            while not self._closing:
                await track.recv()
        except Exception:  # noqa: BLE001
            pass

    async def frames(self) -> AsyncIterator[Frame]:
        while not self._closing or self._queue.qsize() > 0:
            try:
                frame = await asyncio.wait_for(self._queue.get(), timeout=0.5)
            except asyncio.TimeoutError:
                continue
            yield frame

    def _schedule_reconnect(self, reason: str) -> None:
        if self._closing or (self._reconnect_task is not None and not self._reconnect_task.done()):
            return
        LOG.warning("WHEP %s %s; re-subscribing", self._source_id, reason)
        self._reconnect_task = asyncio.create_task(self._resubscribe())

    async def _resubscribe(self) -> None:
        """The SFU drops this peer whenever the phone re-publishes; get the stream back, with backoff."""
        for attempt in range(1, 7):
            await asyncio.sleep(min(10.0, 0.5 * 2**attempt))
            if self._closing:
                return
            try:
                await self._close_transport()
                await self.start()
            except Exception as exc:  # noqa: BLE001 - retried below
                LOG.warning("WHEP %s re-subscribe attempt %d failed: %s", self._source_id, attempt, exc)
                continue
            LOG.info("WHEP %s re-subscribed after %d attempt(s)", self._source_id, attempt)
            return
        LOG.error("WHEP %s gave up re-subscribing to %s", self._source_id, self.target_peer_id or self.room)

    async def _close_transport(self) -> None:
        for task in list(self._pump_tasks):
            task.cancel()
        self._pump_tasks.clear()
        if self._location:
            try:
                await asyncio.to_thread(http_delete, self._location, self.token, self.sfu.request_timeout_s)
            except Exception as exc:  # noqa: BLE001 - cleanup must never mask the real error
                LOG.debug("WHEP delete failed: %s", exc)
            self._location = None
        pc, self._pc = self._pc, None
        if pc is not None:
            try:
                await pc.close()
            except Exception:  # noqa: BLE001 - already gone
                pass

    async def stop(self) -> None:
        self._closing = True
        task, self._reconnect_task = self._reconnect_task, None
        if task is not None and not task.done():
            task.cancel()
        await self._close_transport()

    @property
    def first_frame_latency_s(self) -> float | None:
        return None if self._first_frame_at is None else round(self._first_frame_at - self._started_at, 3)
