import asyncio

import pytest
from recon.config import Config
from recon.pipeline.session import ReconstructionSession, SessionRequest


def _offline_config() -> Config:
    cfg = Config()
    cfg.source.kind = "tick"
    cfg.publish.enabled = False
    cfg.reconstructor.kind = "synthetic"
    cfg.render.width = 160
    cfg.render.height = 90
    cfg.render.fps = 8
    cfg.reconstructor.max_points = 50_000
    cfg.mode_defaults["phone"].fps_max = 8
    cfg.mode_defaults["phone"].min_motion = 0.5
    cfg.mode_defaults["phone"].blur_var_min = 1.0
    return cfg


@pytest.mark.asyncio
async def test_tick_session_grows_map_and_renders():
    session = ReconstructionSession(_offline_config(), SessionRequest(room="unit-room"))
    await session.start()
    try:
        await asyncio.sleep(2.0)
        status = session.status_dict()
    finally:
        await session.stop()
    assert status["points"] > 0
    assert status["keyframes"] > 0
    assert status["fpsOut"] > 0
    assert status["state"] != "error"
    assert status["publishError"] == ""


@pytest.mark.asyncio
async def test_stop_is_idempotent():
    session = ReconstructionSession(_offline_config(), SessionRequest(room="unit-room"))
    await session.start()
    await asyncio.sleep(0.3)
    await session.stop()
    await session.stop()
    assert session.status.state.value == "stopped"


@pytest.mark.asyncio
async def test_publisher_is_recreated_after_disconnect(monkeypatch):
    """A failed WHIP peer must be replaced, not just reported in the status payload."""
    from recon.pipeline import session as session_mod

    created = []

    class FakePublisher:
        def __init__(self, **kwargs):  # noqa: ANN003 - mirrors WhipPublisher's kwargs
            self.closed = False
            created.append(self)

        async def start(self, track):  # noqa: ANN001, ARG002
            return "recon-unit"

        async def close(self):
            self.closed = True

    monkeypatch.setattr(session_mod, "WhipPublisher", FakePublisher)
    cfg = _offline_config()
    cfg.publish.enabled = True
    session = ReconstructionSession(cfg, SessionRequest(room="unit-room", publish=True))
    await session.start()
    try:
        await asyncio.sleep(0.4)
        assert len(created) == 1
        created[0].closed = True
        await asyncio.sleep(session_mod.PUBLISH_WATCH_INTERVAL_S + 1.0)
        assert len(created) == 2
        assert session._publisher is created[1]
        assert session.status_dict()["publishError"] == ""
    finally:
        await session.stop()


def test_photo_hint_maps_counters_onto_one_action():
    from recon.render.scene import photo_hint

    assert photo_hint(
        tracking="tracking", points=100, coverage=0.0, novelty=0.0, seen=0, accepted=0, blur_rejected=0
    ) == "HOLD STILL, THEN WALK SLOWLY"
    # 6 of 10 frames rejected for blur: the operator is walking faster than the sampler.
    assert photo_hint(
        tracking="tracking", points=50_000, coverage=0.3, novelty=80.0, seen=10, accepted=4, blur_rejected=6
    ) == "TOO FAST - SLOW DOWN"
    # Sharp frames but nothing new in view: standing still in front of a finished wall.
    assert photo_hint(
        tracking="tracking", points=50_000, coverage=0.3, novelty=0.0, seen=40, accepted=38, blur_rejected=1
    ) == "SAME VIEW - MOVE TO A NEW WALL"
    assert photo_hint(
        tracking="tracking", points=50_000, coverage=0.3, novelty=120.0, seen=40, accepted=38, blur_rejected=1
    ) == "GOOD - KEEP THIS PACE"
    assert photo_hint(
        tracking="lost", points=50_000, coverage=0.3, novelty=120.0, seen=40, accepted=38, blur_rejected=1
    ) == "HOLD STILL - TRACKING LOST"


def test_request_requires_room():
    with pytest.raises(ValueError):
        SessionRequest.from_payload({"mode": "phone"})


def test_request_parses_alias_fields():
    req = SessionRequest.from_payload({"room": "r", "targetPeerId": "p1", "sources": ["a", "b"], "autoPin": False})
    assert req.target_peer_id == "p1"
    assert req.sources == ["a", "b"]
    assert req.auto_pin is False
