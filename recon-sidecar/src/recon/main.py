"""FastAPI entrypoint: session control REST, health and metrics.

The SFU calls these endpoints; browsers never talk to the sidecar directly.
"""

from __future__ import annotations

import asyncio
import logging
import time
from contextlib import asynccontextmanager

import uvicorn
from fastapi import FastAPI, HTTPException, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from . import __version__
from .auth import AuthError, verify_token
from .config import Config, load_config
from .output.metrics import GLOBAL
from .pipeline.session import ReconstructionSession, SessionRequest

LOG = logging.getLogger("recon")

SESSIONS: dict[str, ReconstructionSession] = {}


class SessionCreate(BaseModel):
    room: str
    target_peer_id: str | None = None
    targetPeerId: str | None = None
    mode: str = "phone"
    sources: list[str] = Field(default_factory=list)
    intrinsics: dict[str, float] | None = None
    publish: bool | None = None
    auto_pin: bool = True
    autoPin: bool | None = None


def _bearer(request: Request) -> str | None:
    header = request.headers.get("authorization", "")
    if header.lower().startswith("bearer "):
        return header[7:].strip()
    return None


def _authorize(request: Request, cfg: Config, room: str | None = None) -> None:
    try:
        verify_token(_bearer(request), cfg.auth.secret, room=room, required="reconstruct")
    except AuthError as exc:
        status = 403 if "permission" in str(exc) else 401
        raise HTTPException(status_code=status, detail=str(exc)) from exc
    GLOBAL.inc("http.requests")


def _gpu_info() -> dict:
    try:
        import torch  # noqa: PLC0415 - optional

        if torch.cuda.is_available():
            return {
                "available": True,
                "name": torch.cuda.get_device_name(0),
                "memoryMb": round(torch.cuda.get_device_properties(0).total_memory / (1024 * 1024)),
            }
    except Exception:  # noqa: BLE001 - no torch / no GPU is a valid state
        pass
    return {"available": False}


async def _metrics_logger(cfg: Config) -> None:
    interval = max(1.0, cfg.metrics.log_interval_s)
    while True:
        await asyncio.sleep(interval)
        for session in list(SESSIONS.values()):
            LOG.info("status %s", session.status_dict())


def create_app(cfg: Config | None = None) -> FastAPI:
    config = cfg or load_config()

    @asynccontextmanager
    async def lifespan(app: FastAPI):  # noqa: ARG001
        LOG.info(
            "recon-sidecar %s listening on %s:%d sfu=%s publish=%s reconstructor=%s source=%s",
            __version__,
            config.server.host,
            config.server.port,
            config.sfu.base_url,
            config.publish.enabled,
            config.reconstructor.kind,
            config.source.kind,
        )
        logger_task = asyncio.create_task(_metrics_logger(config))
        try:
            yield
        finally:
            logger_task.cancel()
            try:
                await logger_task
            except asyncio.CancelledError:
                pass
            for session in list(SESSIONS.values()):
                await session.stop()
            SESSIONS.clear()

    app = FastAPI(title="MTI recon sidecar", version=__version__, lifespan=lifespan)
    app.state.config = config

    @app.exception_handler(RequestValidationError)
    async def validation_error(request: Request, exc: RequestValidationError) -> JSONResponse:
        """Log the raw body of rejected requests: the SFU sends them, so the browser cannot help."""
        raw = await request.body()
        LOG.warning("422 %s %s body=%s", request.method, request.url.path,
                    raw[:800].decode("utf-8", "replace"))
        return JSONResponse(status_code=422, content={"detail": jsonable_encoder(exc.errors())})

    @app.get("/healthz")
    async def healthz() -> dict:
        return {
            "status": "ok",
            "version": __version__,
            "uptimeS": round(time.time() - _STARTED_AT, 1),
            "sessions": len(SESSIONS),
            "gpu": _gpu_info(),
            "sfu": config.sfu.base_url,
            "publish": config.publish.enabled,
            "reconstructor": config.reconstructor.kind,
            "source": config.source.kind,
        }

    @app.get("/metrics")
    async def metrics() -> dict:
        snapshot = GLOBAL.snapshot()
        snapshot["sessions"] = {sid: session.status_dict() for sid, session in SESSIONS.items()}
        return snapshot

    @app.get("/v1/sessions")
    async def list_sessions(request: Request) -> dict:
        _authorize(request, config)
        return {"sessions": [session.status_dict() for session in SESSIONS.values()]}

    @app.post("/v1/sessions", status_code=201)
    async def create_session(payload: SessionCreate, request: Request) -> dict:
        data = payload.model_dump(exclude_none=True)
        data["auto_pin"] = payload.autoPin if payload.autoPin is not None else payload.auto_pin
        _authorize(request, config, room=payload.room)
        try:
            session_request = SessionRequest.from_payload(data)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        session = ReconstructionSession(config, session_request)
        SESSIONS[session.id] = session
        await session.start()
        GLOBAL.inc("sessions.started")
        GLOBAL.set("sessions.active", len(SESSIONS))
        return {
            "sessionId": session.id,
            "state": "starting",
            "publisher": f"{config.publish.peer_prefix}{session.id}",
        }

    @app.get("/v1/sessions/{session_id}")
    async def get_session(session_id: str, request: Request) -> dict:
        session = SESSIONS.get(session_id)
        if session is None:
            raise HTTPException(status_code=404, detail="session not found")
        _authorize(request, config, room=session.request.room)
        return session.status_dict()

    @app.delete("/v1/sessions/{session_id}")
    async def delete_session(session_id: str, request: Request) -> dict:
        session = SESSIONS.get(session_id)
        if session is None:
            raise HTTPException(status_code=404, detail="session not found")
        _authorize(request, config, room=session.request.room)
        await session.stop()
        SESSIONS.pop(session_id, None)
        GLOBAL.inc("sessions.stopped")
        GLOBAL.set("sessions.active", len(SESSIONS))
        # Stopping also dumps the cloud and the surface (output.export_on_stop), so the caller learns
        # where they landed.
        return {
            "sessionId": session_id,
            "state": "stopped",
            "modelPath": session.status.model_path,
            "meshPath": session.status.mesh_path,
        }

    @app.post("/v1/sessions/{session_id}/export")
    async def export_session(session_id: str, request: Request) -> dict:
        """Dumps the current cloud without stopping the session (mid-scan checkpoints)."""
        session = SESSIONS.get(session_id)
        if session is None:
            raise HTTPException(status_code=404, detail="session not found")
        _authorize(request, config, room=session.request.room)
        path = await asyncio.to_thread(session.export_model)
        if not path:
            raise HTTPException(status_code=409, detail="not enough geometry yet")
        return {
            "sessionId": session_id,
            "path": path,
            "meshPath": session.status.mesh_path,
            "points": session.status.points,
            "tsdfIntegrations": session.status.tsdf_integrations,
        }

    return app


_STARTED_AT = time.time()
app = create_app()


def main() -> None:
    cfg: Config = app.state.config
    logging.basicConfig(
        level=getattr(logging, cfg.metrics.log_level.upper(), logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )
    uvicorn.run(app, host=cfg.server.host, port=cfg.server.port, log_level=cfg.metrics.log_level.lower())


if __name__ == "__main__":
    main()
