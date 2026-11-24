import numpy as np

from recon.reconstruct.geometry import backproject


def test_backproject_tolerates_resolution_switch():
    """Phones renegotiate resolution mid-stream; depth and colour no longer share a grid."""
    depth = np.full((120, 160), 2.0, dtype=np.float32)
    image = np.full((60, 80, 3), 200, dtype=np.uint8)  # half the depth resolution
    pose = np.eye(4, dtype=np.float32)
    K = np.array([[100.0, 0.0, 80.0], [0.0, 100.0, 60.0], [0.0, 0.0, 1.0]], dtype=np.float32)

    points, colors = backproject(depth, image, K, pose, stride=4)

    assert points.shape[0] > 0
    assert points.shape == (30 * 40, 3)
    assert colors.shape[0] == points.shape[0]
