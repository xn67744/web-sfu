import numpy as np

from recon.pipeline.voxelmap import ScanProgress, VoxelMap


def _cloud(offset, n=100):
    """A tight patch (well inside one 0.1 m voxel) centred on ``offset``."""
    rng = np.random.default_rng(3)
    return (rng.uniform(-0.005, 0.005, size=(n, 3)) + np.asarray(offset, np.float32)).astype(np.float32)


def test_voxel_map_refines_instead_of_appending():
    vox = VoxelMap(voxel_size=0.1, max_points=10_000)
    blue = np.zeros((100, 3), np.uint8)
    blue[:, 0] = 200
    assert vox.merge(_cloud((0.05, 0.05, 0.05)), blue) == 1  # one voxel, first observation
    # The same surface seen again refines that voxel rather than duplicating it.
    assert vox.merge(_cloud((0.053, 0.05, 0.05)), blue) == 0
    assert vox.voxel_count == 1
    assert int(vox.counts[0]) == 200


def test_voxel_map_reports_new_voxels_only():
    vox = VoxelMap(voxel_size=0.1, max_points=10_000)
    white = np.full((100, 3), 255, np.uint8)
    assert vox.merge(_cloud((0.05, 0.05, 0.05)), white) == 1
    assert vox.merge(_cloud((5.05, 0.05, 0.05)), white) == 1
    assert vox.voxel_count == 2


def test_scan_progress_counts_visited_sectors():
    scan = ScanProgress(sectors=12)
    center = np.array([0.0, 0.0, 0.0])
    counts = np.ones(64, dtype=np.int32)
    # Camera at four cardinal positions around the scene.
    for eye in ([0, 0, 5], [5, 0, 0], [0, 0, -5], [-5, 0, 0]):
        scan.observe(center, np.asarray(eye, np.float64), new_voxels=10, counts=counts)
    summary = scan.summary()
    assert summary["sectors"] == 4
    assert summary["coverage"] == 0.333
    assert summary["novelty"] > 0
    assert summary["complete"] is False
