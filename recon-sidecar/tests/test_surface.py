"""TSDF fusion and mesh writers.

The fusion tests need Open3D (skipped otherwise); the writers are pure numpy/pathlib and always run.
"""

import numpy as np
import pytest

from recon.output.mesh_export import export_surface
from recon.reconstruct.surface import SurfaceMesh, TsdfSurface

WIDTH, HEIGHT = 64, 48
K = np.array([[100.0, 0.0, 32.0], [0.0, 100.0, 24.0], [0.0, 0.0, 1.0]], dtype=np.float64)


def _plane_frame(offset: float) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """A flat wall 2 units in front of the camera, seen from a camera shifted along x."""
    image = np.full((HEIGHT, WIDTH, 3), 120, dtype=np.uint8)
    depth = np.full((HEIGHT, WIDTH), 2.0, dtype=np.float32)
    pose = np.eye(4, dtype=np.float32)
    pose[0, 3] = offset
    return image, depth, K, pose


def _tiny_mesh() -> SurfaceMesh:
    vertices = np.array([[0.0, 0.0, 0.0], [1.0, 0.0, 0.0], [0.0, 1.0, 0.0]], dtype=np.float32)
    triangles = np.array([[0, 1, 2]], dtype=np.int32)
    colors = np.array([[255, 0, 0], [0, 255, 0], [0, 0, 255]], dtype=np.uint8)
    return SurfaceMesh(vertices=vertices, triangles=triangles, colors=colors)


# --------------------------------------------------------------------------- fusion


def test_tsdf_fuses_a_plane_into_a_mesh():
    pytest.importorskip("open3d")
    surface = TsdfSurface(voxel_ratio=0.01, sdf_trunc_ratio=0.04)
    for index in range(5):
        assert surface.integrate(*_plane_frame(0.02 * index)) is True

    mesh = surface.extract(plane_distance_ratio=0.02)
    assert mesh is not None
    assert mesh.triangle_count > 0
    assert mesh.vertex_count > 0
    # Every triangle index must address a real vertex.
    assert int(mesh.triangles.max()) < mesh.vertex_count
    assert mesh.colors is not None and mesh.colors.shape == (mesh.vertex_count, 3)
    # The plane sits ~2 units away, so the surface must too (VGGT scale is arbitrary, ratio is not).
    centre = np.median(mesh.vertices[:, 2])
    assert 1.5 < centre < 2.5


def test_tsdf_rejects_empty_depth():
    pytest.importorskip("open3d")
    surface = TsdfSurface()
    image, depth, intrinsic, pose = _plane_frame(0.0)
    depth[:] = 0.0
    assert surface.integrate(image, depth, intrinsic, pose) is False
    assert surface.extract() is None


def test_tsdf_reset_drops_the_volume():
    pytest.importorskip("open3d")
    surface = TsdfSurface()
    surface.integrate(*_plane_frame(0.0))
    assert surface.integrated == 1
    surface.reset()
    assert surface.integrated == 0
    assert surface.extract() is None


# --------------------------------------------------------------------------- writers


def test_export_obj_carries_vertex_colours(tmp_path):
    path = export_surface(_tiny_mesh(), str(tmp_path / "m.obj"))
    text = (tmp_path / "m.obj").read_text(encoding="ascii")
    assert path.endswith("m.obj")
    assert text.count("v ") == 3
    assert "f 1 2 3" in text
    # Vertex-colour extension: 3 (xyz) + 3 (rgb) floats per vertex line.
    vertex_line = next(line for line in text.splitlines() if line.startswith("v "))
    assert len(vertex_line.split()) == 7


def test_export_ply_has_faces_and_colours(tmp_path):
    export_surface(_tiny_mesh(), str(tmp_path / "m.ply"))
    data = (tmp_path / "m.ply").read_bytes()
    header = data.split(b"end_header\n", 1)[0].decode("ascii")
    assert "element vertex 3" in header
    assert "element face 1" in header
    assert "property uchar red" in header


def test_export_glb_falls_back_to_obj_without_trimesh(tmp_path, monkeypatch):
    import builtins


    real_import = builtins.__import__

    def fake_import(name, *args, **kwargs):
        if name == "trimesh":
            raise ImportError("no trimesh")
        return real_import(name, *args, **kwargs)

    monkeypatch.setattr(builtins, "__import__", fake_import)
    path = export_surface(_tiny_mesh(), str(tmp_path / "m.glb"))
    assert path.endswith("m.obj")
    assert (tmp_path / "m.obj").exists()


# --------------------------------------------------------------------------- end to end


class _PlaneWindow:
    """Stands in for VGGT: every frame sees the same 2-unit wall from a slightly different spot."""

    def infer(self, images):  # noqa: ANN001, ANN201
        from recon.reconstruct.vggt_window import WindowResult

        count = len(images)
        poses = []
        for index in range(count):
            pose = np.eye(4, dtype=np.float32)
            pose[0, 3] = 0.05 * index
            pose[1, 3] = 0.01 * index * index
            pose[2, 3] = 0.02 * index
            poses.append(pose)
        height, width = images[0].shape[:2]
        depths = np.full((count, height, width), 2.0, dtype=np.float32)
        return WindowResult(ok=True, poses=np.stack(poses), depths=depths, inliers=count)

    def close(self) -> None:
        pass


def test_vggt_reconstructor_fuses_a_exportable_surface(tmp_path):
    pytest.importorskip("open3d")
    from pathlib import Path

    from recon.config import SurfaceConfig
    from recon.ingest.base import Frame
    from recon.reconstruct.vggt_window import VggtWindowReconstructor

    recon = VggtWindowReconstructor(
        max_points=50_000,
        voxel_size=0.02,
        backend=_PlaneWindow(),
        window=4,
        align_min_overlap=3,
        align_max_residual=0.5,
        lost_after=2,
        relocalize_timeout_s=1.0,
        min_inliers=2,
        depth_stride=2,
        surface=SurfaceConfig(voxel_ratio=0.01, sdf_trunc_ratio=0.04),
    )
    recon.init(None, WIDTH, HEIGHT)
    for index in range(6):
        image = np.full((HEIGHT, WIDTH, 3), 120, dtype=np.uint8)
        recon.add_keyframe(Frame(image=image, pts=index * 500, recv_time=0.5 * index, source_id="unit"))

    assert recon.surface_integrations > 0
    mesh = recon.snapshot_mesh(plane_distance_ratio=0.02)
    assert mesh is not None
    assert mesh.triangle_count > 0

    path = Path(export_surface(mesh, str(tmp_path / "scene.glb")))
    assert path.exists() and path.stat().st_size > 0


def test_reconstructor_without_surface_config_stays_point_only():
    from recon.ingest.base import Frame
    from recon.reconstruct.vggt_window import VggtWindowReconstructor

    recon = VggtWindowReconstructor(
        max_points=10_000,
        voxel_size=0.02,
        backend=_PlaneWindow(),
        window=4,
        min_inliers=2,
        depth_stride=4,
    )
    recon.init(None, WIDTH, HEIGHT)
    for index in range(4):
        image = np.full((HEIGHT, WIDTH, 3), 120, dtype=np.uint8)
        recon.add_keyframe(Frame(image=image, pts=index * 500, recv_time=0.5 * index, source_id="unit"))
    assert recon.surface_integrations == 0
    assert recon.snapshot_mesh() is None
