"""Session state machine, rolling rate meter and the status payload returned by the REST API."""

from __future__ import annotations

import time
from collections import deque
from dataclasses import dataclass, field
from enum import Enum


class TrackingState(str, Enum):
    STARTING = "starting"
    INIT = "init"
    TRACKING = "tracking"
    LOST = "lost"
    RELOCALIZING = "relocalizing"
    NEW_SUBMAP = "new_submap"
    STOPPED = "stopped"
    ERROR = "error"


class RateMeter:
    """Frames per second over a sliding window; cheap and monotonic-clock based."""

    def __init__(self, window_s: float = 3.0) -> None:
        self.window_s = window_s
        self._events: deque[tuple[float, int]] = deque()

    def tick(self, count: int = 1) -> None:
        now = time.monotonic()
        self._events.append((now, count))
        self._prune(now)

    def _prune(self, now: float) -> None:
        while self._events and now - self._events[0][0] > self.window_s:
            self._events.popleft()

    @property
    def rate(self) -> float:
        now = time.monotonic()
        self._prune(now)
        if not self._events:
            return 0.0
        span = max(1e-3, now - self._events[0][0])
        total = sum(n for _, n in self._events)
        return round(total / span, 2)


@dataclass(slots=True)
class SessionStatus:
    session_id: str
    room: str
    targets: list[str] = field(default_factory=list)
    mode: str = "phone"
    state: TrackingState = TrackingState.STARTING
    points: int = 0
    keyframes: int = 0
    fps_in: float = 0.0
    fps_recon: float = 0.0
    fps_out: float = 0.0
    queue: int = 0
    dropped: int = 0
    latency_ms: float = 0.0
    gpu_mem_mb: float = 0.0
    skew_ms: float = 0.0
    # Scan feedback: how much of the scene has been photographed, whether new surface is still appearing
    # and how much of it was seen from a single viewpoint only.
    coverage: float = 0.0
    novelty: float = 0.0
    multi_view: float = 0.0
    scan_complete: bool = False
    # Absolute path of the last written .ply, empty until a session is exported.
    model_path: str = ""
    # Absolute path of the last written surface (.glb/.obj), empty when no TSDF mesh exists yet.
    mesh_path: str = ""
    # Keyframes fused into the TSDF volume; 0 while surface.enabled is false.
    tsdf_integrations: int = 0
    # Keyframe gate counters (seen/accepted/blurRejected/staticRejected/throttled): a frozen map is
    # almost always "frames were rejected", and the split says which rule did it.
    gate: dict = field(default_factory=dict)
    publisher: str = ""
    publish_error: str = ""
    error: str = ""
    started_at: float = field(default_factory=time.time)

    def to_dict(self) -> dict:
        return {
            "sessionId": self.session_id,
            "room": self.room,
            "targets": list(self.targets),
            "mode": self.mode,
            "state": self.state.value if isinstance(self.state, TrackingState) else str(self.state),
            "points": self.points,
            "keyframes": self.keyframes,
            "fpsIn": self.fps_in,
            "fpsRecon": self.fps_recon,
            "fpsOut": self.fps_out,
            "queue": self.queue,
            "dropped": self.dropped,
            "latencyMs": self.latency_ms,
            "gpuMemMb": self.gpu_mem_mb,
            "skewMs": self.skew_ms,
            "coverage": self.coverage,
            "novelty": self.novelty,
            "multiView": self.multi_view,
            "scanComplete": self.scan_complete,
            "modelPath": self.model_path,
            "meshPath": self.mesh_path,
            "tsdfIntegrations": self.tsdf_integrations,
            "gate": dict(self.gate),
            "publisher": self.publisher,
            "publishError": self.publish_error,
            "error": self.error,
            "uptimeS": round(time.time() - self.started_at, 1),
        }
