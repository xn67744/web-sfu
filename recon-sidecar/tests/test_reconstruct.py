"""Offline tests for the model adapters: tracking policy, geometry and incremental maps.

No torch / model weights: the adapters take an injected backend, which is exactly the contract the
real MASt3R/VGGT wrappers implement.
"""

import numpy as np
import pytest

from recon.ingest.base import Frame
from recon.reconstruct.base import NEW_SUBMAP, TRACKING
from recon.reconstruct.geometry import (
    backproject,
    confidence_threshold,
    intrinsics_matrix,
    similarity_transform,
    voxel_downsample,
)
from recon.reconstruct.mast3r_slam import Mast3rSlamReconstructor, TrackResult
from recon.reconstruct.tracking import TrackingStateMachine, Transition
from recon.reconstruct.vggt_window import VggtWindowReconstructor, WindowResult

WIDTH, HEIGHT = 64, 48
K = np.array([[100.0, 0.0, 32.0], [0.0, 100.0, 24.0], [0.0, 0.0, 1.0]], dtype=np.float32)


def _frame(recv_time: float = 0.0, source_id: str = "unit") -> Frame:
    image = np.zeros((HEIGHT, WIDTH, 3), dtype=np.uint8)
    image[..., 1] = 200  # green, so colours are easy to reason about
    return Frame(image=image, pts=int(recv_time * 1000), recv_time=recv_time, source_id=source_id)


# --------------------------------------------------------------------------- tracking


def test_tracking_state_machine_lost_then_new_submap():
    machine = TrackingStateMachine(lost_after=2, relocalize_timeout_s=1.0, min_inliers=10)

    assert machine.observe(True, 50, now=100.0) is Transition.KEEP
    assert machine.observe(False, 0, now=100.5) is Transition.KEEP
    assert machine.observe(False, 0, now=101.0) is Transition.LOST
    assert machine.state == "lost"
    assert machine.observe(False, 0, now=103.0) is Transition.NEW_SUBMAP
    assert machine.state == TRACKING


def test_tracking_state_machine_relocalizes():
    machine = TrackingStateMachine(lost_after=2, relocalize_timeout_s=5.0, min_inliers=10)
    machine.observe(True, 50, now=0.0)
    machine.observe(False, 0, now=0.5)
    machine.observe(False, 0, now=0.6)
    assert machine.observe(True, 40, now=1.0) is Transition.RELOCALIZED
    assert machine.state == TRACKING


def test_tracking_state_machine_ignores_low_inliers():
    machine = TrackingStateMachine(lost_after=2, min_inliers=30)
    machine.observe(True, 5, now=0.0)
    assert machine.state == TRACKING
    assert machine.misses == 1


# --------------------------------------------------------------------------- geometry


def test_intrinsics_from_payload_and_defaults():
    explicit = intrinsics_matrix({"fx": 500, "fy": 500, "cx": 320, "cy": 240}, 640, 480)
    assert explicit[0, 0] == 500
    assert explicit[0, 2] == 320

    fallback = intrinsics_matrix(None, 640, 480)
    assert fallback[0, 0] == pytest.approx(0.9 * 640)
    assert fallback[0, 2] == pytest.approx(320)
    assert fallback[1, 2] == pytest.approx(240)


def test_backproject_identity_pose_and_colors():
    depth = np.full((HEIGHT, WIDTH), 2.0, dtype=np.float32)
    image = np.zeros((HEIGHT, WIDTH, 3), dtype=np.uint8)
    image[0, 0] = (10, 20, 30)  # BGR

    points, colors = backproject(depth, image, K, np.eye(4, dtype=np.float32))
    assert points.shape == (HEIGHT * WIDTH, 3)
    assert colors.shape == (HEIGHT * WIDTH, 3)
    assert points[0, 2] == pytest.approx(2.0)
    # Camera at the origin looking down +Z: top-left pixel lands left of centre and above centre.
    assert points[0, 0] < 0
    assert points[0, 1] < 0
    assert colors[0].tolist() == [30, 20, 10]


def test_backproject_respects_confidence_and_stride():
    depth = np.full((HEIGHT, WIDTH), 2.0, dtype=np.float32)
    image = np.zeros((HEIGHT, WIDTH, 3), dtype=np.uint8)
    confidence = np.zeros((HEIGHT, WIDTH), dtype=np.float32)
    confidence[: HEIGHT // 2] = 5.0

    points, _ = backproject(
        depth, image, K, np.eye(4, dtype=np.float32), stride=2, confidence=confidence, conf_threshold=1.0
    )
    assert points.shape[0] == (HEIGHT // 2 // 2) * (WIDTH // 2)


def test_backproject_percentile_keeps_points_from_a_low_confidence_window():
    """Regression: VGGT confidences sit near 1.0-1.3, so a fixed 1.5 cut rejected the whole window."""
    depth = np.full((HEIGHT, WIDTH), 2.0, dtype=np.float32)
    image = np.zeros((HEIGHT, WIDTH, 3), dtype=np.uint8)
    confidence = np.linspace(1.0, 1.3, HEIGHT * WIDTH, dtype=np.float32).reshape(HEIGHT, WIDTH)

    cut_everything, _ = backproject(
        depth, image, K, np.eye(4, dtype=np.float32), confidence=confidence, conf_threshold=1.5
    )
    assert cut_everything.shape[0] == 0

    kept, _ = backproject(
        depth, image, K, np.eye(4, dtype=np.float32), confidence=confidence, conf_percentile=30.0
    )
    assert 0.6 * HEIGHT * WIDTH <= kept.shape[0] < HEIGHT * WIDTH


def test_confidence_threshold_combines_percentile_and_absolute_floor():
    conf = np.linspace(1.0, 2.0, 101, dtype=np.float32)

    assert confidence_threshold(conf) == pytest.approx(0.0)
    assert confidence_threshold(conf, conf_percentile=50.0) == pytest.approx(1.5)
    # A stricter absolute floor still wins over the window percentile.
    assert confidence_threshold(conf, conf_threshold=1.8, conf_percentile=50.0) == pytest.approx(1.8)
    # No usable confidences leaves only the floor.
    assert confidence_threshold(np.array([np.nan], dtype=np.float32), conf_percentile=50.0) == pytest.approx(0.0)


def test_voxel_downsample_keeps_one_point_per_voxel():
    points = np.array([[0.01, 0.0, 0.0], [0.02, 0.0, 0.0], [1.0, 0.0, 0.0]], dtype=np.float32)
    colors = np.array([[255, 0, 0], [0, 255, 0], [0, 0, 255]], dtype=np.uint8)
    merged, merged_colors = voxel_downsample(points, colors, voxel_size=0.1)
    assert merged.shape[0] == 2
    assert merged_colors.shape[0] == 2


def test_similarity_transform_recovers_scale_rotation_translation():
    rng = np.random.default_rng(3)
    src = rng.normal(size=(24, 3)).astype(np.float32)
    angle = np.deg2rad(35.0)
    rotation = np.array(
        [[np.cos(angle), -np.sin(angle), 0.0], [np.sin(angle), np.cos(angle), 0.0], [0.0, 0.0, 1.0]],
        dtype=np.float32,
    )
    scale, translation = 1.7, np.array([1.0, -2.0, 0.5], dtype=np.float32)
    dst = scale * (src @ rotation.T) + translation

    found_scale, found_rotation, found_translation = similarity_transform(src, dst)
    assert found_scale == pytest.approx(scale, rel=1e-3)
    assert np.allclose(found_rotation, rotation, atol=1e-3)
    assert np.allclose(found_translation, translation, atol=1e-2)


# --------------------------------------------------------------------------- MASt3R adapter


class FakeSlam:
    def __init__(self) -> None:
        self.ok = True
        self.inliers = 100
        self.calls = 0
        self.closed = False

    def track(self, image: np.ndarray, K: np.ndarray) -> TrackResult:
        self.calls += 1
        pose = np.eye(4, dtype=np.float32)
        pose[0, 3] = 0.1 * self.calls
        depth = np.full(image.shape[:2], 2.0, dtype=np.float32)
        return TrackResult(ok=self.ok, pose_wc=pose, depth=depth, inliers=self.inliers if self.ok else 0)

    def close(self) -> None:
        self.closed = True


def _mast3r(backend: FakeSlam) -> Mast3rSlamReconstructor:
    recon = Mast3rSlamReconstructor(
        max_points=20_000,
        voxel_size=0.05,
        backend=backend,
        lost_after=2,
        relocalize_timeout_s=1.0,
        min_inliers=10,
        depth_stride=4,
    )
    recon.init(None, WIDTH, HEIGHT)
    return recon


def test_mast3r_accumulates_points_across_keyframes():
    backend = FakeSlam()
    recon = _mast3r(backend)
    first = recon.add_keyframe(_frame(0.0))
    second = recon.add_keyframe(_frame(0.5))

    assert first is not None and second is not None
    assert first.tracking == TRACKING
    assert len(first.new_points) > 0
    assert recon.point_count > 0
    assert second.pose_wc[0, 3] == pytest.approx(0.2)
    assert backend.calls == 2


def test_mast3r_new_submap_drops_the_old_map():
    backend = FakeSlam()
    recon = _mast3r(backend)
    recon.add_keyframe(_frame(0.0))
    assert recon.point_count > 0

    backend.ok = False
    recon.add_keyframe(_frame(10.0))
    recon.add_keyframe(_frame(10.2))
    dropped = recon.add_keyframe(_frame(11.5))

    assert dropped is not None
    assert dropped.replaced_chunks == [0]
    assert recon.point_count == 0
    assert dropped.tracking == NEW_SUBMAP or dropped.tracking == TRACKING

    backend.ok = True
    grown = recon.add_keyframe(_frame(12.0))
    assert grown is not None and recon.point_count > 0


def test_mast3r_close_releases_backend():
    backend = FakeSlam()
    recon = _mast3r(backend)
    recon.close()
    assert backend.closed is True


# --------------------------------------------------------------------------- VGGT adapter


class FakeWindow:
    def __init__(self) -> None:
        self.ok = True

    def infer(self, images: list[np.ndarray]) -> WindowResult:
        count = len(images)
        poses = []
        for index in range(count):
            pose = np.eye(4, dtype=np.float32)
            pose[:3, 3] = (0.2 * index, 0.01 * index * index, 0.1 * index)
            poses.append(pose)
        depths = np.full((count, images[0].shape[0], images[0].shape[1]), 2.0, dtype=np.float32)
        return WindowResult(ok=self.ok, poses=np.stack(poses), depths=depths, inliers=count)

    def close(self) -> None:
        pass


def _vggt(backend: FakeWindow) -> VggtWindowReconstructor:
    recon = VggtWindowReconstructor(
        max_points=20_000,
        voxel_size=0.05,
        backend=backend,
        window=4,
        align_min_overlap=3,
        align_max_residual=0.5,
        lost_after=2,
        relocalize_timeout_s=1.0,
        min_inliers=2,
        depth_stride=4,
    )
    recon.init(None, WIDTH, HEIGHT)
    return recon


def test_vggt_window_grows_and_aligns_to_world():
    recon = _vggt(FakeWindow())
    updates = [recon.add_keyframe(_frame(0.5 * index)) for index in range(5)]

    assert updates[0] is not None  # warming up frame
    assert updates[1] is not None and updates[1].tracking == TRACKING
    assert recon.point_count > 0
    # Window slid: the second infer call sees frames 1..2, aligned back onto the world poses.
    world_centres = [update.pose_wc[:3, 3] for update in updates[2:] if update is not None]
    assert np.all(np.isfinite(np.stack(world_centres)))
    assert float(world_centres[-1][0]) > 0.0


def test_vggt_new_submap_clears_geometry():
    backend = FakeWindow()
    recon = _vggt(backend)
    for index in range(3):
        recon.add_keyframe(_frame(0.5 * index))
    assert recon.point_count > 0

    backend.ok = False
    recon.add_keyframe(_frame(20.0))
    recon.add_keyframe(_frame(20.2))
    dropped = recon.add_keyframe(_frame(21.5))

    assert dropped is not None
    assert dropped.replaced_chunks == [0]
    assert recon.point_count == 0

    backend.ok = True
    recon.add_keyframe(_frame(22.0))
    assert recon.point_count > 0
