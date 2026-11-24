"""Manhattan regularisation: a synthetic 4-wall room must come back as six flat surfaces."""

import numpy as np

from recon.reconstruct.manhattan import (
    RoomPlane,
    RoomStructure,
    build_room_mesh,
    estimate_axes,
    regularize_room,
    snap_mesh_to_planes,
)
from recon.reconstruct.surface import SurfaceMesh

WIDTH, HEIGHT, DEPTH = 4.0, 3.0, 5.0


def _grid(count: int, rng) -> np.ndarray:  # noqa: ANN001
    return rng.uniform(0.0, 1.0, count)


def _room_cloud(noise: float = 0.008, door: bool = False):
    """Six faces of an axis-aligned room, plus the plane detections RANSAC would have produced.

    ``door`` blanks a 1.0 x 2.0 rectangle out of the z=0 wall, which is what an unobserved doorway
    looks like to the fusion: geometry simply stops.
    """
    rng = np.random.default_rng(7)
    per_face = 5000
    points: list[np.ndarray] = []
    colors: list[np.ndarray] = []
    planes: list[dict] = []

    def add(cloud: np.ndarray, normal: list[float], centre: list[float], area: float) -> None:
        cloud = cloud + rng.normal(0.0, noise, cloud.shape)
        points.append(cloud)
        colors.append(np.full((cloud.shape[0], 3), 180, dtype=np.uint8))
        planes.append(
            {"normal": normal, "area": area, "center": centre, "points": int(cloud.shape[0])}
        )

    u, v = _grid(per_face, rng), _grid(per_face, rng)
    add(np.stack([u * WIDTH, np.zeros(per_face), v * DEPTH], 1), [0, 1, 0], [WIDTH / 2, 0, DEPTH / 2], WIDTH * DEPTH)
    add(np.stack([u * WIDTH, np.full(per_face, HEIGHT), v * DEPTH], 1), [0, -1, 0], [WIDTH / 2, HEIGHT, DEPTH / 2], WIDTH * DEPTH)
    add(np.stack([np.zeros(per_face), u * HEIGHT, v * DEPTH], 1), [1, 0, 0], [0, HEIGHT / 2, DEPTH / 2], DEPTH * HEIGHT)
    add(np.stack([np.full(per_face, WIDTH), u * HEIGHT, v * DEPTH], 1), [-1, 0, 0], [WIDTH, HEIGHT / 2, DEPTH / 2], DEPTH * HEIGHT)
    add(np.stack([u * WIDTH, v * HEIGHT, np.full(per_face, DEPTH)], 1), [0, 0, -1], [WIDTH / 2, HEIGHT / 2, DEPTH], WIDTH * HEIGHT)

    wall_x, wall_y = u * WIDTH, v * HEIGHT
    keep = np.ones(per_face, dtype=bool)
    if door:
        keep = ~((wall_x > 1.5) & (wall_x < 2.5) & (wall_y < 2.0))
    add(np.stack([wall_x[keep], wall_y[keep], np.zeros(int(keep.sum()))], 1), [0, 0, 1], [WIDTH / 2, HEIGHT / 2, 0], WIDTH * HEIGHT)

    return np.vstack(points), np.vstack(colors), planes


def test_estimate_axes_returns_an_orthonormal_basis():
    normals = np.array([[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]], dtype=np.float64)
    areas = np.array([10.0, 20.0, 15.0])
    axes = estimate_axes(normals, areas)
    assert axes is not None
    assert np.allclose(axes @ axes.T, np.eye(3), atol=1e-5)
    assert abs(float(np.linalg.det(axes)) - 1.0) < 1e-5


def test_room_is_regularised_into_six_surfaces():
    points, colors, planes = _room_cloud()
    structure = regularize_room(points, colors, planes, scale=3.0)
    assert structure is not None
    assert len(structure.planes) == 6

    axes = np.asarray(structure.axes)
    up = np.abs(axes[structure.up_axis])
    # The vertical axis must be the one the floor and ceiling belong to.
    assert up[1] > 0.98

    dimensions = structure.dimensions
    assert abs(dimensions["height"] - HEIGHT) < 0.1
    assert abs(sorted([dimensions["width"], dimensions["depth"]])[0] - WIDTH) < 0.1

    kinds = sorted(plane.kind for plane in structure.planes)
    assert kinds.count("floor") == 1
    assert kinds.count("ceiling") == 1
    # Offsets must land on the real wall positions, not somewhere in between.
    up_offsets = sorted(plane.offset for plane in structure.planes if plane.axis == structure.up_axis)
    assert abs(up_offsets[1] - up_offsets[0] - HEIGHT) < 0.1


def test_room_mesh_is_one_quad_per_surface():
    points, colors, planes = _room_cloud()
    structure = regularize_room(points, colors, planes, scale=3.0)
    mesh = build_room_mesh(structure)
    assert mesh.vertex_count == 24
    assert mesh.triangle_count == 12
    assert mesh.colors is not None


def test_doorway_is_detected_and_cut_out_of_the_wall():
    points, colors, planes = _room_cloud(door=True)
    structure = regularize_room(points, colors, planes, scale=3.0)
    assert structure is not None
    assert len(structure.openings) >= 1

    doorway = structure.openings[0]
    assert doorway.kind == "door"
    u0, u1, v0, v1 = doorway.bounds
    # Which of (u, v) is height depends on the estimated axis order, so compare as a set.
    spans = sorted([u1 - u0, v1 - v0])
    assert abs(spans[0] - 1.0) < 0.35
    assert abs(spans[1] - 2.0) < 0.35

    mesh = build_room_mesh(structure)
    # A hole forces the wall onto a grid, so the triangle count jumps well past the plain 12.
    assert mesh.triangle_count > 100


def test_wall_without_holes_keeps_the_single_quad():
    points, colors, planes = _room_cloud()
    structure = regularize_room(points, colors, planes, scale=3.0)
    assert structure is not None
    assert structure.openings == []
    assert build_room_mesh(structure).triangle_count == 12


def _wavy_floor_mesh(amplitude: float = 0.02) -> SurfaceMesh:
    """A floor grid whose height wobbles by ``amplitude``: what a TSDF floor actually looks like."""
    grid = 6
    axis = np.linspace(0.0, 2.0, grid)
    xs, zs = np.meshgrid(axis, axis)
    ys = amplitude * np.sin(xs * 3.0)
    vertices = np.stack([xs.ravel(), ys.ravel(), zs.ravel()], axis=1).astype(np.float32)
    triangles = []
    for row in range(grid - 1):
        for column in range(grid - 1):
            a = row * grid + column
            b, c, d = a + 1, a + grid, a + grid + 1
            triangles.extend([[a, b, d], [a, d, c]])
    colors = np.full((vertices.shape[0], 3), 180, dtype=np.uint8)
    return SurfaceMesh(
        vertices=vertices,
        triangles=np.asarray(triangles, dtype=np.int32),
        colors=colors,
        planes=[],
        scale=1.0,
    )


def _floor_and_ceiling() -> RoomStructure:
    return RoomStructure(
        axes=[[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]],
        up_axis=1,
        spans=[[0.0, 2.0], [0.0, 1.0], [0.0, 2.0]],
        planes=[
            RoomPlane(axis=1, offset=0.0, kind="floor", bounds=(0, 2, 0, 2), color=[180] * 3, points=36, area=4.0),
            RoomPlane(axis=1, offset=1.0, kind="ceiling", bounds=(0, 2, 0, 2), color=[180] * 3, points=36, area=4.0),
        ],
    )


def test_snap_flattens_near_planar_vertices():
    mesh = _wavy_floor_mesh(amplitude=0.02)
    snapped, moved = snap_mesh_to_planes(mesh, _floor_and_ceiling(), distance_ratio=0.03)
    assert moved == mesh.vertex_count
    # The wobble is inside the tolerance, so every vertex lands exactly on the floor plane.
    assert float(np.abs(snapped.vertices[:, 1]).max()) < 1e-5
    # Geometry connectivity must survive: snapping moves vertices, it never re-indexes them.
    assert np.array_equal(snapped.triangles, mesh.triangles)


def test_snap_leaves_distant_vertices_alone():
    vertices = np.array([[0.0, 0.0, 0.0], [1.0, 0.0, 0.0], [0.0, 0.0, 1.0], [0.0, 0.5, 0.0]], dtype=np.float32)
    mesh = SurfaceMesh(
        vertices=vertices,
        triangles=np.array([[0, 1, 2]], dtype=np.int32),
        colors=np.full((4, 3), 180, dtype=np.uint8),
        scale=1.0,
    )
    snapped, moved = snap_mesh_to_planes(mesh, _floor_and_ceiling(), distance_ratio=0.03)
    # 0.5 is far from both planes (0.0 and 1.0), so the furniture-like vertex must not move.
    assert moved == 3
    assert abs(float(snapped.vertices[3, 1]) - 0.5) < 1e-6


def test_degenerate_input_is_rejected():
    points = np.zeros((10, 3), dtype=np.float32)
    colors = np.zeros((10, 3), dtype=np.uint8)
    assert regularize_room(points, colors, [], scale=1.0) is None
    assert regularize_room(points, colors, [{"normal": [0, 1, 0], "area": 1.0, "center": [0, 0, 0], "points": 5}], scale=1.0) is None
