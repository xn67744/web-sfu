"""WHIP publisher: joins the room as an ordinary publisher and pushes the rendered 3D track.

    POST   /whip/{room}?peerId={peer}&name={name}   Content-Type: application/sdp
    DELETE /whip/{room}/{peerId}

The peer id uses the configured "recon-" prefix so the frontend can recognise the 3D tile even
before peer metadata support lands.
"""

from __future__ import annotations

import asyncio
import logging
import time
import urllib.parse

from aiortc import RTCPeerConnection, RTCSessionDescription
from aiortc.mediastreams import VideoStreamTrack

from ..config import PublishConfig, SfuConfig
from ..net import SdpHttpError, absolute_url, http_delete, post_sdp

LOG = logging.getLogger(__name__)

#: Seconds to wait for aiortc before giving up on a dead transport.
CLOSE_TIMEOUT_S = 5.0


class WhipPublisher:
    def __init__(
        self,
        sfu: SfuConfig,
        publish: PublishConfig,
        room: str,
        session_id: str,
        token: str | None = None,
        target_peer_id: str = "",
    ) -> None:
        self.sfu = sfu
        self.publish = publish
        self.room = room
        self.session_id = session_id
        self.token = token
        self.target_peer_id = target_peer_id
        self.peer_id = f"{publish.peer_prefix}{session_id}"
        self._pc: RTCPeerConnection | None = None
        self._location: str | None = None
        self._closed = False

    async def start(self, track: VideoStreamTrack) -> str:
        pc = RTCPeerConnection()
        self._pc = pc
        pc.addTrack(track)

        @pc.on("connectionstatechange")
        def on_state() -> None:  # noqa: ANN202
            LOG.info("WHIP %s connection=%s", self.peer_id, pc.connectionState)
            if pc.connectionState in ("failed", "closed"):
                self._closed = True

        await pc.setLocalDescription(await pc.createOffer())
        await self._wait_ice(pc)

        # Metadata lets every client recognise the 3D tile (and hide it from the member list)
        # without depending on the peer-id prefix.
        meta = {"kind": "reconstruction", "session": self.session_id}
        if self.target_peer_id:
            meta["target"] = self.target_peer_id
        query = urllib.parse.urlencode({
            "peerId": self.peer_id,
            "name": self.publish.name,
            "meta": ",".join(f"{key}={value}" for key, value in meta.items()),
        })
        url = f"{self.sfu.base_url}/whip/{urllib.parse.quote(self.room)}?{query}"
        try:
            status, answer, location = await asyncio.to_thread(
                post_sdp, url, pc.localDescription.sdp, self.token, self.sfu.request_timeout_s
            )
        except SdpHttpError as exc:
            await self.close()
            raise RuntimeError(str(exc)) from exc
        if status not in (200, 201):
            await self.close()
            raise RuntimeError(f"WHIP expected 201, got {status}")
        self._location = absolute_url(url, location)
        await pc.setRemoteDescription(RTCSessionDescription(sdp=answer, type="answer"))
        LOG.info("WHIP %s publishing room=%s codec=VP8 bitrate<=%dkbps", self.peer_id, self.room, self.publish.max_bitrate_kbps)
        return self.peer_id

    async def _wait_ice(self, pc: RTCPeerConnection) -> None:
        deadline = time.monotonic() + self.sfu.ice_gather_timeout_s
        while pc.iceGatheringState != "complete" and time.monotonic() < deadline:
            await asyncio.sleep(0.05)
        if pc.iceGatheringState != "complete":
            LOG.warning("WHIP %s ICE gathering timeout, sending partial SDP", self.peer_id)

    @property
    def closed(self) -> bool:
        return self._closed

    async def close(self) -> None:
        if self._location:
            try:
                await asyncio.to_thread(http_delete, self._location, self.token, self.sfu.request_timeout_s)
            except Exception as exc:  # noqa: BLE001 - cleanup only
                LOG.debug("WHIP delete failed: %s", exc)
            self._location = None
        pc, self._pc = self._pc, None
        if pc is not None:
            try:
                # aiortc's close() waits for the RTP/RTCP tasks to drain. After an ICE consent
                # timeout those tasks can never exit, so an unbounded await wedges the publisher
                # supervisor and the stream never comes back.
                await asyncio.wait_for(pc.close(), timeout=CLOSE_TIMEOUT_S)
            except Exception as exc:  # noqa: BLE001 - a stuck transport must not block re-publishing
                LOG.warning("WHIP %s previous peer connection close failed: %s", self.peer_id, exc)
