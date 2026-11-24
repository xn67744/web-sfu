"""Multi-camera fusion: time ordering, ARCore pose decoding and alignment priority."""

import numpy as np
import pytest

from recon.config import Config
from recon.ingest.base import Frame
from recon.pipeline.fusion import FusionCoordinator, matrix_from_flat, pose_to_matrix
from recon.pipeline.session import ReconstructionSession, SessionRequest
from recon.reconstruct.base import ReconstructionUpdate


def _frame(source_id: str, recv_time: float) -> Frame:
    return Frame(
        image=np.zeros((4, 4, 3), dtype=np.uint8),
        pts=int(recv_time * 1000),
        recv_time=recv_time,
        source_id=source_id,
    )


def test_pose_to_matrix_identity_quaternion():
    matrix = pose_to_matrix({"q": [0, 0, 0, 1], "p": [1, 2, 3]})
    assert matrix is not None
    assert np.allclose(matrix[:3, :3], np.eye(3), atol=1e-6)
    assert np.allclose(matrix[:3, 3], [1, 2, 3])


def test_pose_to_matrix_rejects_bad_payload():
    assert pose_to_matrix({"q": [0, 0, 1], "p": [0, 0, 0]}) is None
    assert pose_to_matrix({"q": [0, 0, 0, 0], "p": [0, 0, 0]}) is None


def test_manual_extrinsics_win_over_pose():
    coordinator = FusionCoordinator(
        extrinsics={"cam-b": np.eye(4, dtype=np.float32).reshape(-1).tolist()},
        poses={"cam-b": {"q": [0, 0, 0, 1], "p": [5, 0, 0]}},
    )
    assert coordinator.alignment("cam-b").kind == "manual"


def test_transform_applies_pose_translation():
    coordinator = FusionCoordinator(poses={"cam": {"q": [0, 0, 0, 1], "p": [1, 0, 0]}})
    points = np.array([[0.0, 0.0, 0.0], [0.0, 1.0, 0.0]], dtype=np.float32)
    moved = coordinator.transform("cam", points)
    assert np.allclose(moved, [[1, 0, 0], [1, 1, 0]], atol=1e-6)
    assert coordinator.stats.aligned["cam"] == "arcore"


def test_identity_alignment_leaves_points_untouched():
    coordinator = FusionCoordinator()
    points = np.array([[1.0, 2.0, 3.0]], dtype=np.float32)
    assert np.allclose(coordinator.transform("cam", points), points)


def test_pick_returns_frames_in_receive_order():
    coordinator = FusionCoordinator(max_sources=2, backlog_per_source=4)
    coordinator.offer(_frame("a", 2.0))
    coordinator.offer(_frame("b", 1.0))
    assert coordinator.pick().source_id == "b"
    assert coordinator.pick().source_id == "a"
    assert coordinator.pending() == 0


def test_backlog_is_bounded_per_source():
    coordinator = FusionCoordinator(max_sources=1, backlog_per_source=2)
    for index in range(5):
        coordinator.offer(_frame("a", float(index)))
    assert coordinator.pending() == 2
    assert coordinator.stats.dropped == 3


def test_matrix_from_flat_rejects_bad_payload():
    assert matrix_from_flat([1, 2, 3]) is None
    assert matrix_from_flat([float("nan")] * 16) is None
    valid = matrix_from_flat(np.eye(4).reshape(-1).tolist())
    assert valid is not None and valid.shape == (4, 4)


def test_session_merges_sources_into_one_world_frame():
    cfg = Config()
    cfg.reconstructor.max_points = 10000
    shifted = np.eye(4, dtype=np.float32)
    shifted[0, 3] = 1.0
    request = SessionRequest(
        room="unit",
        extrinsics={
            "a": np.eye(4, dtype=np.float32).reshape(-1).tolist(),
            "b": shifted.reshape(-1).tolist(),
        },
    )
    session = ReconstructionSession(cfg, request, "unit1")

    def update(point):
        return ReconstructionUpdate(
            pose_wc=np.eye(4, dtype=np.float32),
            new_points=np.array([point], dtype=np.float32),
            new_colors=np.array([[255, 0, 0]], dtype=np.uint8),
            tracking="tracking",
        )

    session._apply_update(update([0.0, 0.0, 0.0]), "a")
    session._apply_update(update([0.0, 0.0, 0.0]), "b")
    assert session._points.shape[0] == 2
    assert float(session._points[:, 0].max()) == pytest.approx(1.0)

    # A new submap from one camera must not wipe the other camera's chunk.
    session._apply_update(
        ReconstructionUpdate(pose_wc=np.eye(4, dtype=np.float32), tracking="new_submap", replaced_chunks=[0]),
        "a",
    )
    assert session._points.shape[0] == 1
