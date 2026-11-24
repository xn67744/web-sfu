"""Texture baking: a flat wall seen by one camera must come out the colour of that camera's pixels."""

import numpy as np
import pytest

from recon.output.mesh_export import export_textured_glb
from recon.output.texture_bake import bake_texture
from recon.reconstruct.surface import SurfaceMesh

WIDTH, HEIGHT = 64, 48
K = np.array([[100.0, 0.0, 32.0], [0.0, 100.0, 24.0], [0.0, 0.0, 1.0]], dtype=np.float32)


def _wall_mesh() -> SurfaceMesh:
    """A 0.6x0.6 quad sitting at z=2, small enough to project inside the test camera."""
    vertices = np.array(
        [[-0.3, -0.3, 2.0], [0.3, -0.3, 2.0], [0.3, 0.3, 2.0], [-0.3, 0.3, 2.0]], dtype=np.float32
    )
    triangles = np.array([[0, 1, 2], [0, 2, 3]], dtype=np.int32)
    return SurfaceMesh(
        vertices=vertices,
        triangles=triangles,
        colors=np.full((4, 3), 128, dtype=np.uint8),
        scale=2.0,
    )


def _keyframe(color_bgr: tuple[int, int, int], depth_value: float = 2.0) -> dict:
    image = np.zeros((HEIGHT, WIDTH, 3), dtype=np.uint8)
    image[:] = color_bgr
    return {
        "image": image,
        "depth": np.full((HEIGHT, WIDTH), depth_value, dtype=np.float32),
        "K": K.copy(),
        "pose": np.eye(4, dtype=np.float32),
    }


def test_bake_projects_camera_colour_onto_the_atlas():
    pytest.importorskip("xatlas")
    baked = bake_texture(_wall_mesh(), [_keyframe((0, 0, 255))], texture_size=64, max_triangles=0)
    assert baked is not None
    assert baked.covered_ratio > 0.5
    assert baked.uvs.shape[0] == baked.vertices.shape[0]
    # BGR (0,0,255) is red, and the atlas is RGB.
    assert int(baked.image[..., 0].max()) > 200
    assert int(baked.image[..., 2].max()) < 60


def test_occluded_texels_are_not_painted():
    pytest.importorskip("xatlas")
    # The camera thinks the wall is at 1.0, i.e. 1.0 unit in front of the real surface: every texel
    # fails the depth test, so nothing should be observed.
    baked = bake_texture(_wall_mesh(), [_keyframe((0, 0, 255), depth_value=1.0)], texture_size=64, max_triangles=0)
    assert baked is None


def test_bake_without_keyframes_returns_none():
    assert bake_texture(_wall_mesh(), [], texture_size=64, max_triangles=0) is None


def test_grazing_views_are_rejected_by_the_normal_filter():
    from recon.output.texture_bake import _sample_keyframe

    points = np.array([[0.0, 0.0, 2.0]], dtype=np.float32)
    keyframe = _keyframe((0, 0, 255))

    # Normal perpendicular to the view ray: a grazing view, which is what smears one wall onto another.
    grazing = np.array([[1.0, 0.0, 0.0]], dtype=np.float32)
    colors, visible = _sample_keyframe(points, grazing, keyframe, 0.03, 0.2)
    assert not bool(visible.any())
    assert float(colors.sum()) == 0.0

    # Head-on: same point, same frame, only the normal changed.
    facing = np.array([[0.0, 0.0, -1.0]], dtype=np.float32)
    colors, visible = _sample_keyframe(points, facing, keyframe, 0.03, 0.2)
    assert bool(visible.all())
    # BGR in, RGB out: (0, 0, 255) is red, so channel 0 carries the value.
    assert abs(float(colors[0, 0]) - 255.0) < 1e-6


def test_dilation_fills_the_uv_gutter():
    from recon.output.texture_bake import _dilate

    image = np.zeros((8, 8, 3), dtype=np.uint8)
    image[4, 4] = (10, 20, 30)
    mask = np.zeros((8, 8), dtype=bool)
    mask[4, 4] = True

    filled, filled_mask = _dilate(image, mask, iterations=2)
    assert int(filled_mask.sum()) > 1
    assert tuple(int(v) for v in filled[4, 5]) == (10, 20, 30)


def test_bake_dilates_beyond_the_observed_texels():
    pytest.importorskip("xatlas")
    baked = bake_texture(_wall_mesh(), [_keyframe((0, 0, 255))], texture_size=64, max_triangles=0)
    assert baked is not None
    assert baked.filled_ratio >= baked.covered_ratio


def test_frame_gains_pull_exposure_towards_the_clip_average():
    from recon.output.texture_bake import _frame_gains

    bright = {"image": np.full((8, 8, 3), 200, dtype=np.uint8)}
    dark = {"image": np.full((8, 8, 3), 80, dtype=np.uint8)}
    gains = _frame_gains([bright, dark])
    assert gains.shape == (2, 3)
    assert gains[0, 0] < 1.0 < gains[1, 0]
    # Clamped, so a nearly black frame cannot be amplified into noise.
    assert float(gains.min()) >= 0.75 - 1e-5
    assert float(gains.max()) <= 1.33 + 1e-5


def test_split_groups_keeps_disconnected_islands_apart():
    pytest.importorskip("open3d")
    from recon.output.texture_bake import _split_groups

    vertices = np.array(
        [[0.0, 0, 0], [1.0, 0, 0], [0, 1.0, 0], [10.0, 0, 0], [11.0, 0, 0], [10, 1.0, 0]],
        dtype=np.float32,
    )
    triangles = np.array([[0, 1, 2], [3, 4, 5]], dtype=np.int32)
    groups = _split_groups(vertices, triangles, max_triangles=1)
    assert len(groups) == 2
    assert sum(group.shape[0] for group in groups) == 2


def test_bake_textures_returns_a_list():
    pytest.importorskip("xatlas")
    from recon.output.texture_bake import bake_textures

    atlases = bake_textures(_wall_mesh(), [_keyframe((0, 0, 255))], texture_size=64, max_triangles=0)
    assert isinstance(atlases, list)
    assert len(atlases) == 1
    assert atlases[0].triangle_count == 2


def test_textured_glb_is_written(tmp_path):
    pytest.importorskip("xatlas")
    trimesh = pytest.importorskip("trimesh")
    baked = bake_texture(_wall_mesh(), [_keyframe((0, 255, 0))], texture_size=64, max_triangles=0)
    assert baked is not None

    path = export_textured_glb(baked, str(tmp_path / "wall-textured.glb"))
    assert (tmp_path / "wall-textured.glb").stat().st_size > 0
    assert (tmp_path / "wall-textured.png").exists()

    scene = trimesh.load(path)
    geometry = list(scene.geometry.values())[0] if hasattr(scene, "geometry") else scene
    assert len(geometry.visual.uv) == len(geometry.vertices)
