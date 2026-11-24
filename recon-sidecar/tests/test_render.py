import numpy as np
from recon.render.numpy_splat import NumpySplatRenderer
from recon.render.scene import CameraRig, look_at


def _scene(n=4000):
    rng = np.random.default_rng(11)
    points = rng.uniform([-3, 0, -3], [3, 2.5, 3], size=(n, 3)).astype(np.float32)
    colors = rng.integers(40, 255, size=(n, 3), dtype=np.uint8)
    return points, colors


def test_render_shape_and_visible_points():
    renderer = NumpySplatRenderer()
    points, colors = _scene()
    pose = look_at(np.array([0, 2.0, 8.0], np.float32), np.array([0, 0.8, 0], np.float32))
    image = renderer.render(points, colors, pose, 320, 180, fov_deg=60, point_size=2, background=(8, 10, 14), hud="test")
    assert image.shape == (180, 320, 3)
    assert image.dtype == np.uint8
    assert int((image != np.array([8, 10, 14], np.uint8)).any(axis=2).sum()) > 500


def test_render_empty_cloud_keeps_background():
    renderer = NumpySplatRenderer()
    pose = np.eye(4, dtype=np.float32)
    image = renderer.render(np.zeros((0, 3), np.float32), np.zeros((0, 3), np.uint8), pose, 64, 48)
    assert image.shape == (48, 64, 3)
    assert np.array_equal(image, np.tile(np.array([8, 10, 14], np.uint8), (48, 64, 1)))


def test_camera_rig_moves_over_time():
    rig = CameraRig(auto_orbit=True)
    a = rig.pose(0.0)
    b = rig.pose(5.0)
    assert not np.allclose(a, b)


def test_points_behind_camera_are_culled():
    renderer = NumpySplatRenderer()
    # Identity pose looks down -Z, so a point at +Z is behind the camera.
    behind = np.array([[0.0, 0.0, 5.0]], dtype=np.float32)
    image = renderer.render(behind, np.array([[255, 255, 255]], np.uint8), np.eye(4, dtype=np.float32), 32, 32)
    assert np.array_equal(image, np.tile(np.array([8, 10, 14], np.uint8), (32, 32, 1)))
