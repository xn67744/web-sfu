import cv2
import numpy as np
from recon.config import ModeConfig
from recon.ingest.base import Frame
from recon.pipeline.keyframe import KeyframeGate


def _textured(shift: int = 0) -> np.ndarray:
    image = np.zeros((360, 640, 3), dtype=np.uint8)
    for i in range(0, 640, 40):
        cv2.line(image, (i + shift, 0), (i + shift, 360), (255, 255, 255), 2)
    for j in range(0, 360, 40):
        cv2.line(image, (0, j), (640, j), (120, 200, 255), 2)
    cv2.putText(image, "keyframe", (120 + shift, 200), cv2.FONT_HERSHEY_SIMPLEX, 2.0, (255, 255, 255), 3)
    return image


def _accept(gate: KeyframeGate, image: np.ndarray, t: float) -> bool:
    return gate.accept(Frame(image=image, pts=int(t * 1000), recv_time=t, source_id="test"), now=t)


def test_sharp_moving_frames_accepted():
    gate = KeyframeGate(ModeConfig(fps_max=8, blur_var_min=20, min_motion=1.0, max_gap_s=1.0))
    assert _accept(gate, _textured(0), 0.0)
    assert _accept(gate, _textured(30), 0.5)
    assert gate.stats.accepted == 2


def test_blurry_frames_rejected():
    gate = KeyframeGate(ModeConfig(fps_max=8, blur_var_min=200, min_motion=0.5, max_gap_s=0.2))
    flat = np.full((360, 640, 3), 96, dtype=np.uint8)
    assert not _accept(gate, flat, 0.0)
    assert not _accept(gate, flat, 0.5)
    assert gate.stats.blur_rejected == 2


def test_static_frames_throttled_then_forced_by_gap():
    gate = KeyframeGate(ModeConfig(fps_max=8, blur_var_min=20, min_motion=50, max_gap_s=0.5))
    assert _accept(gate, _textured(0), 0.0)
    assert not _accept(gate, _textured(0), 0.1)  # under the 1/fps_max interval
    assert not _accept(gate, _textured(0), 0.3)  # static, gap not reached
    assert _accept(gate, _textured(0), 0.7)  # max gap forces a keyframe
    assert gate.stats.throttled == 1
    assert gate.stats.static_rejected == 1


def test_frame_rate_cap():
    gate = KeyframeGate(ModeConfig(fps_max=2, blur_var_min=20, min_motion=0.5, max_gap_s=10))
    assert _accept(gate, _textured(0), 0.0)
    assert not _accept(gate, _textured(30), 0.2)
    assert gate.stats.throttled == 1
    assert _accept(gate, _textured(60), 0.6)
