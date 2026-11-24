"""One reconstruction session: sources -> keyframes -> map -> render -> WHIP.

Threading model:
    asyncio task per source  ->  FusionCoordinator  ->  bounded FrameQueue
    one recon coroutine      ->  asyncio.to_thread(reconstructor.add_keyframe)
    one render coroutine     ->  asyncio.to_thread(renderer.render) -> RealtimeVideoTrack

Nothing on the receive path awaits the GPU: the queue drops the oldest frame when full.
"""

from __future__ import annotations

import asyncio
import json
import logging
import threading
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import numpy as np

from ..auth import make_token
from ..config import Config, ModeConfig
from ..ingest.base import FrameQueue, FrameSource
from ..ingest.tick_source import TickSource
from ..ingest.video_file_source import VideoFileSource
from ..ingest.whep_source import WhepSource
from ..publish.video_track import RealtimeVideoTrack
from ..publish.whip_publisher import WhipPublisher
from ..output.mesh_export import export_surface
from ..output.metrics import GLOBAL
from ..reconstruct.base import Reconstructor
from ..reconstruct.offline_dump import export_ply
from ..reconstruct.registry import create_reconstructor
from ..render.numpy_splat import NumpySplatRenderer
from ..render.scene import CameraRig, hud_text, photo_hint
from .fusion import FusionCoordinator
from .keyframe import KeyframeGate
from .state import RateMeter, SessionStatus, TrackingState
from .voxelmap import ScanProgress, VoxelMap

LOG = logging.getLogger(__name__)

# Publisher health probe cadence. The SFU recycles a WHIP peer whenever the network blips or the
# room is re-created, and the sidecar otherwise keeps rendering into a dead peer forever.
PUBLISH_WATCH_INTERVAL_S = 2.0
PUBLISH_MAX_BACKOFF_S = 15.0
#: ICE gathering + WHIP POST + answer, with headroom; a silent SFU must not hang the supervisor.
PUBLISH_START_TIMEOUT_S = 25.0
#: Seconds a capture hint stays on screen before it may change; novelty flickers while walking.
HINT_HOLD_S = 3.0


@dataclass(slots=True)
class SessionRequest:
    room: str
    target_peer_id: str | None = None
    mode: str = "phone"
    sources: list[str] = field(default_factory=list)
    intrinsics: dict[str, float] | None = None
    publish: bool | None = None
    auto_pin: bool = True
    # Per-target source -> shared-world transforms (16 floats, row-major); wins over poses.
    extrinsics: dict[str, list[float]] = field(default_factory=dict)
    # Per-target ARCore poses ({q:[x,y,z,w], p:[x,y,z]}); used when no extrinsic is configured.
    poses: dict[str, dict] = field(default_factory=dict)

    @classmethod
    def from_payload(cls, payload: dict[str, Any]) -> SessionRequest:
        room = str(payload.get("room") or "").strip()
        if not room:
            raise ValueError("room is required")
        sources = [str(s) for s in (payload.get("sources") or []) if str(s).strip()]
        target = payload.get("target_peer_id") or payload.get("targetPeerId")
        mode = str(payload.get("mode") or "phone").lower()
        if mode not in ("phone", "drone"):
            raise ValueError("mode must be phone or drone")
        intrinsics = payload.get("intrinsics")
        if intrinsics is not None and not isinstance(intrinsics, dict):
            raise ValueError("intrinsics must be an object")
        extrinsics = {
            str(key): list(value)
            for key, value in (payload.get("extrinsics") or {}).items()
            if isinstance(value, (list, tuple))
        }
        poses = {
            str(key): value
            for key, value in (payload.get("poses") or {}).items()
            if isinstance(value, dict)
        }
        return cls(
            room=room,
            target_peer_id=str(target) if target else None,
            mode=mode,
            sources=sources,
            intrinsics={k: float(v) for k, v in (intrinsics or {}).items() if isinstance(v, (int, float))} or None,
            publish=payload.get("publish"),
            auto_pin=bool(payload.get("auto_pin", payload.get("autoPin", True))),
            extrinsics=extrinsics,
            poses=poses,
        )


class ReconstructionSession:
    def __init__(self, cfg: Config, request: SessionRequest, session_id: str | None = None) -> None:
        self.cfg = cfg
        self.request = request
        self.id = session_id or uuid.uuid4().hex[:8]
        self.status = SessionStatus(
            session_id=self.id,
            room=request.room,
            mode=request.mode,
            targets=list(request.sources) or ([request.target_peer_id] if request.target_peer_id else []),
        )

        self._mode: ModeConfig = cfg.mode_defaults.get(request.mode) or next(iter(cfg.mode_defaults.values()))
        self._gate = KeyframeGate(self._mode)
        self._fusion = FusionCoordinator(
            max_sources=cfg.reconstructor.max_sources,
            extrinsics=request.extrinsics,
            poses=request.poses,
        )
        self._queue = FrameQueue(cfg.source.queue_size)

        self._in_rate = RateMeter()
        self._recon_rate = RateMeter()
        self._out_rate = RateMeter()

        self._points = np.zeros((0, 3), dtype=np.float32)
        self._colors = np.zeros((0, 3), dtype=np.uint8)
        self._lock = threading.Lock()

        self._recons: dict[str, Reconstructor] = {}
        self._voxel_maps: dict[str, VoxelMap] = {}
        self._scan = ScanProgress()
        self._renderer: NumpySplatRenderer | None = None
        self._rig: CameraRig | None = None
        self._track: RealtimeVideoTrack | None = None
        self._publisher: WhipPublisher | None = None
        self._publish_task: asyncio.Task | None = None
        self._sources: list[FrameSource] = []

        self._task: asyncio.Task | None = None
        self._worker_tasks: list[asyncio.Task] = []
        self._started_at = time.monotonic()
        self._latency_s = 0.0
        self._hint = ""
        self._hint_at = 0.0
        self._cleaned = False

    # ------------------------------------------------------------------ lifecycle

    async def start(self) -> str:
        self._task = asyncio.create_task(self._run(), name=f"recon-{self.id}")
        return self.id

    async def _run(self) -> None:
        try:
            self.status.state = TrackingState.STARTING
            self._renderer = NumpySplatRenderer()
            self._rig = CameraRig(self.cfg.render.auto_orbit)
            self._track = RealtimeVideoTrack(
                fps=self.cfg.render.fps,
                width=self.cfg.render.width,
                height=self.cfg.render.height,
            )

            await self._start_publisher()
            self._sources = self._build_sources()
            if len(self._sources) > 1 and self.cfg.reconstructor.kind != "synthetic":
                LOG.warning(
                    "session %s runs %d %s reconstructors; 8 GB cards should keep max_sources=1",
                    self.id,
                    len(self._sources),
                    self.cfg.reconstructor.kind,
                )
            for source in self._sources:
                await source.start()
            # init() loads the model weights (torch + VGGT, ~15 s). It must not run on the event loop:
            # the WHIP/WHEP transports started above are still negotiating ICE/DTLS, and a blocked loop
            # stalls their STUN replies until the SFU drops the session (fpsIn stays 0, state stays init).
            self._recons = await asyncio.to_thread(self._create_reconstructors)
            self.status.state = TrackingState.INIT
            LOG.info(
                "session %s started room=%s sources=%s reconstructor=%s render=%dx%d@%d",
                self.id,
                self.request.room,
                self.status.targets,
                self.cfg.reconstructor.kind,
                self.cfg.render.width,
                self.cfg.render.height,
                self.cfg.render.fps,
            )

            self._worker_tasks = [asyncio.create_task(self._ingest(s), name=f"ingest-{s.source_id}") for s in self._sources]
            self._worker_tasks.append(asyncio.create_task(self._recon_loop(), name="recon"))
            self._worker_tasks.append(asyncio.create_task(self._render_loop(), name="render"))
            await asyncio.gather(*self._worker_tasks)
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # noqa: BLE001 - surface to REST/status instead of dying silently
            self.status.state = TrackingState.ERROR
            self.status.error = f"{type(exc).__name__}: {exc}"
            LOG.exception("session %s failed", self.id)
        finally:
            await self._cleanup()

    async def stop(self) -> None:
        self.status.state = TrackingState.STOPPED
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            except Exception:  # noqa: BLE001 - already logged in _run
                pass
            self._task = None
        await self._cleanup()

    async def _cleanup(self) -> None:
        if self._cleaned:
            return
        self._cleaned = True
        if self.cfg.output.export_on_stop:
            try:
                await asyncio.to_thread(self.export_model)
            except Exception as exc:  # noqa: BLE001 - a failed dump must not block teardown
                LOG.warning("session %s export failed: %s", self.id, exc)
        for worker in self._worker_tasks:
            worker.cancel()
        self._worker_tasks.clear()
        watch, self._publish_task = self._publish_task, None
        if watch is not None and not watch.done():
            watch.cancel()
            try:
                await watch
            except asyncio.CancelledError:
                pass
        if self._publisher is not None:
            await self._publisher.close()
            self._publisher = None
        for source in self._sources:
            try:
                await source.stop()
            except Exception as exc:  # noqa: BLE001 - cleanup only
                LOG.debug("source stop failed: %s", exc)
        self._sources.clear()
        if self._track is not None:
            self._track.stop()
        for recon in self._recons.values():
            try:
                recon.close()
            except Exception as exc:  # noqa: BLE001
                LOG.debug("reconstructor close failed: %s", exc)
        self._recons.clear()
        if self._renderer is not None:
            self._renderer.close()

    def export_model(self) -> str:
        """Writes the cloud as PLY plus the TSDF surface as glTF/OBJ.

        The point cloud and the mesh have independent thresholds: a session can fuse a usable surface
        even when the voxel-averaged cloud is still below output.min_points.
        """
        target = self._output_dir()
        with self._lock:
            points = self._points.copy()
            colors = self._colors.copy()

        cloud_path = ""
        if points.shape[0] >= max(1, int(self.cfg.output.min_points)):
            cloud_path = export_ply(points, colors, str(target / f"{self.id}.ply"))
            self.status.model_path = cloud_path
            LOG.info("session %s exported %d points to %s", self.id, int(points.shape[0]), cloud_path)

        meshes = self.export_surfaces(target)
        if meshes:
            self.status.mesh_path = meshes[0]
        return cloud_path or (meshes[0] if meshes else "")

    def export_surfaces(self, target: Path | None = None) -> list[str]:
        """Exports one mesh per source from the fused TSDF; empty when fusion produced nothing."""
        cfg = self.cfg.reconstructor.surface
        if not cfg.enabled:
            return []
        target = target or self._output_dir()
        written: list[str] = []
        for source_id, recon in self._recons.items():
            try:
                mesh = recon.snapshot_mesh(plane_distance_ratio=cfg.plane_distance_ratio)
            except Exception as exc:  # noqa: BLE001 - one bad source must not stop the export
                LOG.warning("session %s surface extraction failed for %s: %s", self.id, source_id, exc)
                continue
            if mesh is None or mesh.triangle_count == 0:
                LOG.info("session %s has no TSDF surface for %s yet", self.id, source_id)
                continue
            suffix = cfg.export_format if cfg.export_format.startswith(".") else f".{cfg.export_format}"
            safe = "".join(ch if ch.isalnum() or ch in "-_" else "_" for ch in source_id)
            stem = f"{self.id}-{safe}"
            path = export_surface(mesh, str(target / f"{stem}{suffix}"))
            written.append(path)
            LOG.info(
                "session %s exported surface %s: %d vertices, %d triangles, %d planar patches",
                self.id,
                path,
                mesh.vertex_count,
                mesh.triangle_count,
                len(mesh.planes),
            )
            written.extend(self._export_derived(recon, mesh, target, stem, suffix))
        return written

    def _export_derived(self, recon, mesh, target: Path, stem: str, suffix: str) -> list[str]:  # noqa: ANN001
        """Everything downstream of the raw mesh: room skeleton, snapped mesh, baked texture."""
        cfg = self.cfg.reconstructor.surface
        from ..reconstruct.manhattan import build_room_mesh, regularize_room, snap_mesh_to_planes

        written: list[str] = []
        structure = None
        if cfg.regularize or cfg.snap_vertices:
            try:
                structure = regularize_room(
                    mesh.vertices,
                    mesh.colors,
                    list(mesh.planes),
                    scale=float(getattr(mesh, "scale", 0.0)) or 1.0,
                    distance_ratio=cfg.plane_snap_ratio,
                )
            except Exception as exc:  # noqa: BLE001 - regularisation is a bonus, never a blocker
                LOG.warning("session %s regularisation failed: %s", self.id, exc)
                structure = None
            if structure is not None:
                structure_path = target / f"{stem}-structure.json"
                structure_path.write_text(json.dumps(structure.to_dict(), indent=2), encoding="utf-8")
                LOG.info(
                    "session %s: %d room surfaces, dimensions %s",
                    self.id,
                    len(structure.planes),
                    structure.dimensions,
                )
                if cfg.regularize:
                    walls = build_room_mesh(structure)
                    written.append(export_surface(walls, str(target / f"{stem}-walls{suffix}")))
                if cfg.snap_vertices:
                    snapped, moved = snap_mesh_to_planes(mesh, structure, distance_ratio=cfg.snap_ratio)
                    if moved > 0:
                        LOG.info("session %s: snapped %d vertices onto the room planes", self.id, moved)
                        written.append(export_surface(snapped, str(target / f"{stem}-fixed{suffix}")))

        if cfg.bake_texture:
            keyframes = recon.snapshot_keyframes()
            if keyframes:
                from ..output.mesh_export import export_textured_glb
                from ..output.texture_bake import bake_textures

                atlases = bake_textures(
                    mesh,
                    keyframes,
                    texture_size=cfg.texture_size,
                    max_triangles=cfg.texture_max_atlas_triangles,
                    min_view_cosine=cfg.texture_min_view_cosine,
                    dilate_pixels=cfg.texture_dilate_pixels,
                    color_correction=cfg.texture_color_correction,
                )
                if atlases:
                    written.append(export_textured_glb(atlases, str(target / f"{stem}-textured.glb")))
                else:
                    LOG.info("session %s: texture bake produced nothing", self.id)
            else:
                LOG.info("session %s: no keyframes retained, skipping texture bake", self.id)
        return written

    def _output_dir(self) -> Path:
        target = Path(self.cfg.output.dir).expanduser()
        return target if target.is_absolute() else Path.cwd() / target

    # ------------------------------------------------------------------ setup helpers

    def _sfu_token(self) -> str | None:
        if self.cfg.auth.sfu_token:
            return self.cfg.auth.sfu_token
        if self.cfg.auth.secret:
            return make_token(
                self.cfg.auth.secret,
                room=self.request.room,
                permissions=("publish", "subscribe"),
                ttl_s=self.cfg.auth.token_ttl_s,
            )
        return None

    async def _start_publisher(self) -> None:
        if not self._publish_enabled() or self._track is None:
            LOG.info("session %s publish disabled", self.id)
            return
        await self._connect_publisher()
        # The WHIP peer is not self-healing: once it fails the SFU keeps forwarding the last frame
        # (or nothing at all), so a supervisor re-publishes with the same peer id.
        self._publish_task = asyncio.create_task(self._publish_watch(), name=f"publish-{self.id}")

    def _publish_enabled(self) -> bool:
        return self.cfg.publish.enabled if self.request.publish is None else bool(self.request.publish)

    async def _connect_publisher(self) -> bool:
        """(Re)creates the WHIP peer; returns False when the SFU is unreachable."""
        if self._track is None:
            return False
        publisher = WhipPublisher(
            sfu=self.cfg.sfu,
            publish=self.cfg.publish,
            room=self.request.room,
            session_id=self.id,
            token=self._sfu_token(),
            target_peer_id=self.request.target_peer_id or "",
        )
        try:
            peer_id = await asyncio.wait_for(publisher.start(self._track), timeout=PUBLISH_START_TIMEOUT_S)
        except asyncio.TimeoutError:
            await publisher.close()
            self.status.publish_error = "whip offer timed out"
            LOG.warning("session %s publish stalled for %.0fs", self.id, PUBLISH_START_TIMEOUT_S)
            return False
        except asyncio.CancelledError:
            # Cancelled mid-offer (session stop): the peer connection must not outlive the task.
            await publisher.close()
            raise
        except Exception as exc:  # noqa: BLE001 - keep rendering even when the SFU is down
            await publisher.close()
            self.status.publish_error = str(exc)
            LOG.warning("session %s publish failed: %s", self.id, exc)
            return False
        self._publisher = publisher
        self.status.publisher = peer_id
        self.status.publish_error = ""
        LOG.info("session %s publishing as %s", self.id, peer_id)
        return True

    async def _publish_watch(self) -> None:
        """Re-publishes after the WHIP transport dies (network blip, SFU restart, peer replaced)."""
        attempt = 0
        while True:
            await asyncio.sleep(PUBLISH_WATCH_INTERVAL_S)
            current = self._publisher
            if current is not None and not current.closed:
                attempt = 0
                continue
            if current is not None:
                LOG.warning("session %s publisher disconnected; re-publishing", self.id)
                self._publisher = None
                await current.close()
            attempt += 1
            if await self._connect_publisher():
                LOG.info("session %s re-published after %d attempt(s)", self.id, attempt)
                attempt = 0
                continue
            # Exponential backoff keeps a downed SFU from being hammered with offers.
            await asyncio.sleep(min(PUBLISH_MAX_BACKOFF_S, 0.5 * 2 ** min(attempt, 5)))

    def _create_reconstructors(self) -> dict[str, Reconstructor]:
        """Builds one reconstructor per source; called from a worker thread because init() blocks."""
        # They share the render map, not the model weights.
        # 0x0 = "infer from the first keyframe"; intrinsics come from the REST payload.
        recons: dict[str, Reconstructor] = {}
        for source in self._sources:
            recon = create_reconstructor(self.cfg.reconstructor)
            recon.init(self.request.intrinsics, 0, 0)
            recons[source.source_id] = recon
        return recons

    def _build_sources(self) -> list[FrameSource]:
        kind = self.cfg.source.kind
        if kind == "file":
            return [
                VideoFileSource(
                    self.cfg.source.file,
                    fps_cap=self._mode.fps_max,
                    loop=self.cfg.source.loop_file,
                    source_id="file",
                )
            ]
        if kind == "tick":
            return [TickSource(fps=self._mode.fps_max)]

        targets = self.request.sources or ([self.request.target_peer_id] if self.request.target_peer_id else [""])
        max_sources = max(1, self.cfg.reconstructor.max_sources)
        if len(targets) > max_sources:
            LOG.warning("session %s requested %d sources, capped to %d", self.id, len(targets), max_sources)
            targets = targets[:max_sources]
        return [
            WhepSource(
                sfu=self.cfg.sfu,
                room=self.request.room,
                target_peer_id=target,
                token=self._sfu_token(),
                queue_size=self.cfg.source.queue_size,
                source_id=f"whep:{target or 'speaker'}",
                max_fps=self._mode.fps_max,
            )
            for target in targets
        ]

    # ------------------------------------------------------------------ workers

    async def _ingest(self, source: FrameSource) -> None:
        async for frame in source.frames():
            self._in_rate.tick()
            GLOBAL.inc("frames.in")
            self._fusion.offer(frame)
            picked = self._fusion.pick() or frame
            self._queue.push_nowait(picked)
            await asyncio.sleep(0)

    async def _recon_loop(self) -> None:
        if not self._recons:
            LOG.warning("session %s started without a reconstructor", self.id)
            return
        while True:
            frame = await self._queue.get()
            if not self._gate.accept(frame):
                continue
            recon = self._recons.get(frame.source_id)
            if recon is None:
                LOG.debug("session %s has no reconstructor for %s", self.id, frame.source_id)
                continue
            try:
                update = await asyncio.to_thread(recon.add_keyframe, frame)
            except Exception as exc:  # noqa: BLE001 - one bad window must not kill the video stream
                LOG.warning("session %s keyframe failed: %s: %s", self.id, type(exc).__name__, exc)
                continue
            if update is None:
                continue
            self._apply_update(update, frame.source_id)
            self._recon_rate.tick()
            GLOBAL.inc("keyframes")
            self._latency_s = max(0.0, time.monotonic() - frame.recv_time)
            self.status.keyframes += 1
            try:
                self.status.state = TrackingState(update.tracking)
            except ValueError:
                self.status.state = TrackingState.TRACKING

    def _apply_update(self, update: Any, source_id: str) -> None:
        with self._lock:
            vox = self._voxel_maps.get(source_id)
            # A new submap only invalidates this source's chunk; other cameras keep their geometry.
            if vox is None or update.replaced_chunks:
                if update.replaced_chunks:
                    LOG.info("session %s source %s starting a new submap", self.id, source_id)
                vox = VoxelMap(self.cfg.reconstructor.voxel_size, self.cfg.reconstructor.max_points)
                self._voxel_maps[source_id] = vox

            added = 0
            if update.new_points is not None and len(update.new_points):
                # Each reconstructor lives in its own first-frame world; map it into the shared one.
                points = self._fusion.transform(source_id, update.new_points)
                colors = np.asarray(update.new_colors, dtype=np.uint8)
                # Folding into voxels (instead of appending) is what makes a second pass refine the
                # surface it already saw rather than duplicate it.
                added = vox.merge(points, colors)

            maps = [item for item in self._voxel_maps.values() if item.voxel_count]
            if not maps:
                self._points = np.zeros((0, 3), dtype=np.float32)
                self._colors = np.zeros((0, 3), dtype=np.uint8)
                return
            self._points = np.vstack([item.points for item in maps])
            self._colors = np.vstack([item.colors for item in maps])
            limit = max(1000, self.cfg.reconstructor.max_points)
            if self._points.shape[0] > limit:
                stride = int(np.ceil(self._points.shape[0] / limit))
                self._points = self._points[::stride]
                self._colors = self._colors[::stride]

            self._scan.observe(
                center=self._points.mean(axis=0),
                eye=np.asarray(update.pose_wc, dtype=np.float64)[:3, 3] if update.pose_wc is not None else None,
                new_voxels=added,
                counts=vox.counts,
            )

    async def _render_loop(self) -> None:
        assert self._renderer is not None and self._rig is not None and self._track is not None
        interval = 1.0 / max(1, self.cfg.render.fps)
        while True:
            started = time.monotonic()
            with self._lock:
                points = self._points
                colors = self._colors
            # VGGT fixes the world scale from its first window, so the map's size and centre vary per
            # session: keep the orbit glued to the cloud instead of hoping it sits around the origin.
            self._rig.fit(points)
            pose = self._rig.pose(started - self._started_at)
            scan = self._scan.summary()
            gate = self._gate.stats
            hint = photo_hint(
                tracking=self.status.state.value,
                points=int(points.shape[0]),
                coverage=scan["coverage"],
                novelty=scan["novelty"],
                seen=gate.seen,
                accepted=gate.accepted,
                blur_rejected=gate.blur_rejected,
            )
            # Hysteresis: novelty swings between 0 and a few hundred voxels/s while walking, so an
            # unsmoothed hint would flash. Keep each instruction on screen long enough to read.
            if hint != self._hint and started - self._hint_at >= HINT_HOLD_S:
                self._hint, self._hint_at = hint, started
            hud = (
                hud_text(
                    self.status.state.value,
                    int(points.shape[0]),
                    self._in_rate.rate,
                    self._out_rate.rate,
                    self._latency_s,
                    # Live scan feedback: how much of the scene was photographed, and whether this view
                    # still adds surface (new≈0 means move to a new angle instead of standing still).
                    extra=(
                        f"kf {gate.accepted} cover {scan['coverage']:.0%} "
                        f"new {scan['novelty']:.0f}/s x2 {scan['multiView']:.0%}"
                        + ("  SCAN OK" if scan["complete"] else "")
                    ),
                )
                + "\n"
                + self._hint
            )
            image = await asyncio.to_thread(
                self._renderer.render,
                points,
                colors,
                pose,
                self.cfg.render.width,
                self.cfg.render.height,
                self.cfg.render.fov_deg,
                self.cfg.render.point_size,
                tuple(self.cfg.render.background),
                hud,
                self._rig.scene_scale,
            )
            self._track.push(image)
            self._out_rate.tick()
            GLOBAL.inc("frames.out")
            await asyncio.sleep(max(0.0, interval - (time.monotonic() - started)))

    # ------------------------------------------------------------------ status

    def status_dict(self) -> dict[str, Any]:
        status = self.status
        status.points = int(self._points.shape[0])
        status.fps_in = self._in_rate.rate
        status.fps_recon = self._recon_rate.rate
        status.fps_out = self._out_rate.rate
        status.queue = self._queue.qsize()
        status.dropped = self._queue.dropped + self._fusion.stats.dropped
        status.latency_ms = round(self._latency_s * 1000.0, 1)
        status.skew_ms = round(self._fusion.stats.skew_ms, 1)
        scan = self._scan.summary()
        status.coverage = scan["coverage"]
        status.novelty = scan["novelty"]
        status.multi_view = scan["multiView"]
        status.scan_complete = scan["complete"]
        status.gate = self._gate.stats.to_dict()
        if self._recons:
            status.gpu_mem_mb = sum(recon.gpu_memory_mb for recon in self._recons.values())
            status.tsdf_integrations = sum(
                int(getattr(recon, "surface_integrations", 0)) for recon in self._recons.values()
            )
        if self._publisher is not None and self._publisher.closed:
            status.publish_error = status.publish_error or "publisher disconnected"

        prefix = f"session.{self.id}"
        GLOBAL.set(f"{prefix}.points", status.points)
        GLOBAL.set(f"{prefix}.fpsIn", status.fps_in)
        GLOBAL.set(f"{prefix}.fpsOut", status.fps_out)
        GLOBAL.set(f"{prefix}.latencyMs", status.latency_ms)
        GLOBAL.set(f"{prefix}.queue", status.queue)
        GLOBAL.set(f"{prefix}.dropped", status.dropped)
        GLOBAL.set(f"{prefix}.gpuMemMb", status.gpu_mem_mb)
        return status.to_dict()

    @property
    def alive(self) -> bool:
        return self._task is not None and not self._task.done()
