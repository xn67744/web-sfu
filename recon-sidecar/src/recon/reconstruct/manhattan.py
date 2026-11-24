"""Manhattan-world regularisation: RANSAC planes -> a clean wall/floor/ceiling skeleton.

The TSDF mesh is honest but noisy: walls wobble, one wall arrives as three patches, and the floor
merges into the furniture.  This module snaps the detected planes onto three orthogonal axes and
rebuilds each surface as one flat rectangle, which is what makes the result read as "a room" instead
of "a point blob".

Everything is axis-aligned in a **Manhattan frame** that is estimated from the planes themselves, not
from world gravity: VGGT's world frame is an arbitrary camera pose, so assuming +Y is up would tilt
every wall.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field

import numpy as np

from .surface import SurfaceMesh

LOG = logging.getLogger(__name__)


@dataclass
class RoomPlane:
    """One regularised surface: axis index + signed offset along that axis."""

    axis: int
    offset: float
    kind: str  # "floor" | "ceiling" | "wall"
    # In-plane extents along the two remaining axes, as (u_min, u_max, v_min, v_max).
    bounds: tuple[float, float, float, float]
    color: list[int]
    points: int
    area: float

    def to_dict(self) -> dict:
        return {
            "axis": self.axis,
            "offset": round(float(self.offset), 4),
            "kind": self.kind,
            "bounds": [round(float(v), 4) for v in self.bounds],
            "color": [int(v) for v in self.color],
            "points": int(self.points),
            "area": round(float(self.area), 4),
        }


@dataclass
class RoomOpening:
    """A hole in a wall: a bare region of the plane that is surrounded by geometry."""

    axis: int
    offset: float
    bounds: tuple[float, float, float, float]
    kind: str  # "door" | "window" | "opening"
    area: float

    def to_dict(self) -> dict:
        return {
            "axis": self.axis,
            "offset": round(float(self.offset), 4),
            "bounds": [round(float(v), 4) for v in self.bounds],
            "kind": self.kind,
            "area": round(float(self.area), 4),
        }


@dataclass
class RoomStructure:
    axes: list[list[float]]
    up_axis: int
    planes: list[RoomPlane] = field(default_factory=list)
    # Extent along each Manhattan axis: (min, max) pairs.
    spans: list[list[float]] = field(default_factory=list)
    openings: list[RoomOpening] = field(default_factory=list)

    @property
    def dimensions(self) -> dict[str, float]:
        if not self.spans:
            return {}
        sizes = [abs(hi - lo) for lo, hi in self.spans]
        names = ["width", "depth", "height"]
        # The vertical axis is whatever up_axis ended up being, so report it as height regardless.
        ordered = [sizes[self.axes_order()[0]], sizes[self.axes_order()[1]], sizes[self.up_axis]]
        return dict(zip(names, [round(float(v), 3) for v in ordered], strict=False))

    def axes_order(self) -> list[int]:
        return [index for index in range(3) if index != self.up_axis]

    def to_dict(self) -> dict:
        return {
            "upAxis": self.up_axis,
            "axes": [[round(float(v), 4) for v in row] for row in self.axes],
            "dimensions": self.dimensions,
            "spans": [[round(float(v), 4) for v in span] for span in self.spans],
            "planes": [plane.to_dict() for plane in self.planes],
            "openings": [opening.to_dict() for opening in self.openings],
        }


def _unit(vector: np.ndarray) -> np.ndarray:
    norm = float(np.linalg.norm(vector))
    return vector / norm if norm > 1e-9 else vector


def estimate_axes(
    normals: np.ndarray, areas: np.ndarray, *, angle_tol_deg: float = 20.0
) -> np.ndarray | None:
    """Three orthonormal axes greedily fitted to the area-weighted plane normals."""
    if normals.shape[0] < 2:
        return None
    cos_tol = float(np.cos(np.radians(angle_tol_deg)))
    order = np.argsort(-areas)

    seed = normals[order[0]]
    aligned = np.abs(normals @ seed) >= cos_tol
    axis0 = _unit((normals[aligned] * areas[aligned, None]).sum(axis=0))
    if float(np.linalg.norm(axis0)) < 0.5:
        axis0 = _unit(seed)

    # Second axis: the plane least parallel to axis0, weighted by how much of the scene it covers.
    residual = normals - np.outer(normals @ axis0, axis0)
    perpendicular = np.linalg.norm(residual, axis=1)
    if float(perpendicular.max()) < 0.05:
        # Everything is one plane (a wall only): fabricate an arbitrary perpendicular pair.
        helper = np.array([0.0, 1.0, 0.0]) if abs(axis0[1]) < 0.9 else np.array([1.0, 0.0, 0.0])
        axis1 = _unit(np.cross(axis0, helper))
    else:
        score = areas * perpendicular
        seed1 = normals[int(np.argmax(score))]
        axis1 = _unit(seed1 - axis0 * float(seed1 @ axis0))
    axis2 = _unit(np.cross(axis0, axis1))
    axis1 = _unit(np.cross(axis2, axis0))
    return np.stack([axis0, axis1, axis2])


def _cluster_offsets(entries: list[dict], tolerance: float) -> list[list[dict]]:
    entries = sorted(entries, key=lambda item: item["offset"])
    groups: list[list[dict]] = []
    for entry in entries:
        if groups and abs(entry["offset"] - groups[-1][-1]["offset"]) <= tolerance:
            groups[-1].append(entry)
        else:
            groups.append([entry])
    return groups


def regularize_room(
    points: np.ndarray,
    colors: np.ndarray,
    planes: list[dict],
    *,
    scale: float,
    angle_tol_deg: float = 20.0,
    distance_ratio: float = 0.01,
    min_plane_ratio: float = 0.01,
    min_points: int = 150,
) -> RoomStructure | None:
    """Snaps ``planes`` onto a Manhattan frame and rebuilds each as one rectangle.

    ``scale`` is the reconstruction's median depth: VGGT output is scale-free, so every tolerance is
    expressed relative to it rather than in metres.
    """
    pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
    if pts.shape[0] < min_points or len(planes) < 2:
        return None
    clr = np.asarray(colors, dtype=np.uint8).reshape(-1, 3)
    if clr.shape[0] != pts.shape[0]:
        clr = np.full((pts.shape[0], 3), 200, dtype=np.uint8)

    tolerance = max(1e-6, float(scale) * distance_ratio)
    min_area = max(1e-6, float(scale) ** 2 * min_plane_ratio)
    candidates = [
        {
            "normal": _unit(np.asarray(plane["normal"], dtype=np.float64)),
            "area": float(plane.get("area", 0.0)),
            "center": np.asarray(plane.get("center", [0.0, 0.0, 0.0]), dtype=np.float64),
            "points": int(plane.get("points", 0)),
        }
        for plane in planes
        if int(plane.get("points", 0)) >= min_points and float(plane.get("area", 0.0)) >= min_area
    ]
    if len(candidates) < 2:
        return None

    normals = np.stack([item["normal"] for item in candidates])
    areas = np.array([item["area"] for item in candidates], dtype=np.float64)
    axes = estimate_axes(normals, areas, angle_tol_deg=angle_tol_deg)
    if axes is None:
        return None

    cos_tol = float(np.cos(np.radians(angle_tol_deg)))
    buckets: dict[int, list[dict]] = {0: [], 1: [], 2: []}
    for item in candidates:
        dots = np.abs(axes @ item["normal"])  # (3,)
        axis = int(np.argmax(dots))
        if float(dots[axis]) < cos_tol:
            continue
        buckets[axis].append({**item, "axis": axis, "offset": float(item["center"] @ axes[axis])})

    room_planes: list[RoomPlane] = []
    spans: list[list[float]] = []
    for axis in range(3):
        merged: list[RoomPlane] = []
        for group in _cluster_offsets(buckets[axis], tolerance * 3.0):
            weight = sum(max(1e-6, entry["area"]) for entry in group)
            offset = sum(entry["offset"] * max(1e-6, entry["area"]) for entry in group) / weight
            # Re-select the actual points: clustering only fixed the offset, the extent still has to
            # come from the data or the merged patch would be a guess.
            plane_coord = pts @ axes[axis]
            mask = np.abs(plane_coord - offset) <= max(tolerance * 3.0, 1e-6)
            if int(mask.sum()) < min_points:
                continue
            selected = pts[mask]
            selected_colors = clr[mask]
            u_index, v_index = (axis + 1) % 3, (axis + 2) % 3
            u_values = selected @ axes[u_index]
            v_values = selected @ axes[v_index]
            u0, u1 = float(np.percentile(u_values, 1.0)), float(np.percentile(u_values, 99.0))
            v0, v1 = float(np.percentile(v_values, 1.0)), float(np.percentile(v_values, 99.0))
            area = max(0.0, (u1 - u0) * (v1 - v0))
            if area < min_area:
                continue
            colour = np.median(selected_colors, axis=0).astype(int).tolist()
            merged.append(
                RoomPlane(
                    axis=axis,
                    offset=offset,
                    kind="wall",
                    bounds=(u0, u1, v0, v1),
                    color=colour,
                    points=int(mask.sum()),
                    area=area,
                )
            )
        merged.sort(key=lambda plane: plane.offset)
        room_planes.extend(merged)
        # Span from the observed extent, not from the plane offsets: an axis that only got one wall
        # would otherwise collapse to zero width and make the reported dimensions meaningless.
        projected = pts @ axes[axis]
        spans.append(
            [float(np.percentile(projected, 1.0)), float(np.percentile(projected, 99.0))]
        )

    if len(room_planes) < 3:
        return None

    # The vertical axis is the one with the fewest distinct surfaces: rooms have one floor and one
    # ceiling but several walls.  Ties (a floor-only scan, or a symmetric capture) fall back to the
    # smallest span, which is the room height far more often than it is a side.
    counts = [len([p for p in room_planes if p.axis == axis]) for axis in range(3)]
    fewest = min(counts)
    tied = [axis for axis in range(3) if counts[axis] == fewest]
    up_axis = tied[0] if len(tied) == 1 else min(tied, key=lambda axis: abs(spans[axis][1] - spans[axis][0]))
    up_planes = [plane for plane in room_planes if plane.axis == up_axis]
    if up_planes:
        # The surface holding the most points is the floor: it is the one the operator walked on.
        floor = max(up_planes, key=lambda plane: plane.points)
        for plane in up_planes:
            plane.kind = "floor" if plane is floor else "ceiling"

    LOG.info(
        "manhattan: %d planes, up axis %d, spans %s",
        len(room_planes),
        up_axis,
        [[round(float(v), 2) for v in span] for span in spans],
    )
    structure = RoomStructure(
        axes=[[float(v) for v in row] for row in axes],
        up_axis=up_axis,
        planes=room_planes,
        spans=spans,
    )
    structure.openings = detect_openings(pts, structure, scale=scale)
    return structure


def _surrounded_gaps(occupied: np.ndarray) -> np.ndarray:
    """Empty cells that sit between occupied cells, scanned along both image axes.

    A doorway touches the floor, so "empty region enclosed on all sides" would never fire.  Scanning
    rows and columns separately and taking the union catches a hole that is bounded along at least one
    direction, while a wall that was simply never observed is bounded along neither and drops out.
    """
    rows, columns = occupied.shape
    gaps = np.zeros_like(occupied)
    for row in range(rows):
        filled = np.flatnonzero(occupied[row])
        if filled.size >= 2:
            gaps[row, filled[0] : filled[-1] + 1] = True
    for column in range(columns):
        filled = np.flatnonzero(occupied[:, column])
        if filled.size >= 2:
            gaps[filled[0] : filled[-1] + 1, column] = True
    return gaps & ~occupied


def _erode(mask: np.ndarray, iterations: int = 1) -> np.ndarray:
    """Shrinks the mask by one cell, cutting the one-cell bridges that glue a hole to stray gaps."""
    out = mask.copy()
    for _ in range(max(0, int(iterations))):
        if not bool(out.any()):
            return out
        padded = np.pad(out, 1, constant_values=False)
        height, width = out.shape
        shrunk = out.copy()
        for shift_y in (-1, 0, 1):
            for shift_x in (-1, 0, 1):
                shrunk &= padded[1 + shift_y : 1 + shift_y + height, 1 + shift_x : 1 + shift_x + width]
        out = shrunk
    return out


def _components(mask: np.ndarray) -> list[tuple[int, int, int, int, int]]:
    """4-connected components as (cells, i0, i1, j0, j1). Grids here are a few hundred cells wide."""
    from collections import deque

    height, width = mask.shape
    seen = np.zeros_like(mask)
    components: list[tuple[int, int, int, int, int]] = []
    for start_i in range(height):
        for start_j in np.flatnonzero(mask[start_i] & ~seen[start_i]):
            queue = deque([(int(start_i), int(start_j))])
            seen[start_i, start_j] = True
            cells = 0
            i0 = i1 = int(start_i)
            j0 = j1 = int(start_j)
            while queue:
                i, j = queue.popleft()
                cells += 1
                i0, i1 = min(i0, i), max(i1, i)
                j0, j1 = min(j0, j), max(j1, j)
                for ni, nj in ((i - 1, j), (i + 1, j), (i, j - 1), (i, j + 1)):
                    if 0 <= ni < height and 0 <= nj < width and mask[ni, nj] and not seen[ni, nj]:
                        seen[ni, nj] = True
                        queue.append((ni, nj))
            components.append((cells, i0, i1, j0, j1))
    return components


def detect_openings(
    points: np.ndarray,
    structure: RoomStructure,
    *,
    scale: float,
    distance_ratio: float = 0.02,
    cell_ratio: float = 0.02,
    min_area_ratio: float = 0.015,
    fill_ratio: float = 0.7,
) -> list[RoomOpening]:
    """Finds door/window holes by looking for bare patches *surrounded* by wall geometry.

    Deliberately geometric instead of semantic: a doorway is where the surface stops and starts again,
    so this needs no segmentation weights and no classifier, and it works the same for windows, open
    archways and unobserved corners.
    """
    pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
    if pts.shape[0] < 100 or not structure.planes:
        return []
    axes = np.asarray(structure.axes, dtype=np.float64)
    tolerance = max(1e-6, float(scale) * distance_ratio)
    cell = max(1e-6, float(scale) * cell_ratio)
    min_area = max(1e-9, float(scale) ** 2 * min_area_ratio)

    openings: list[RoomOpening] = []
    for plane in structure.planes:
        if plane.kind != "wall":
            continue
        u_axis = axes[(plane.axis + 1) % 3]
        v_axis = axes[(plane.axis + 2) % 3]
        on_plane = np.abs(pts @ axes[plane.axis] - plane.offset) <= tolerance
        if int(on_plane.sum()) < 100:
            continue
        selected = pts[on_plane]
        u_values = selected @ u_axis
        v_values = selected @ v_axis
        u0, u1, v0, v1 = plane.bounds
        columns = max(3, int(round((u1 - u0) / cell)))
        rows = max(3, int(round((v1 - v0) / cell)))
        iu = np.clip(((u_values - u0) / cell).astype(np.int64), 0, columns - 1)
        iv = np.clip(((v_values - v0) / cell).astype(np.int64), 0, rows - 1)
        occupied = np.zeros((rows, columns), dtype=bool)
        occupied[iv, iu] = True

        holes = _erode(_surrounded_gaps(occupied))
        wall_area = max(1e-9, (u1 - u0) * (v1 - v0))
        for cells, i0, i1, j0, j1 in _components(holes):
            area = cells * cell * cell
            if area < min_area or area > 0.5 * wall_area:
                continue
            box_cells = max(1, (i1 - i0 + 1) * (j1 - j0 + 1))
            if cells / box_cells < fill_ratio:
                continue
            covers_everything = (
                i0 == 0 and i1 == rows - 1 and j0 == 0 and j1 == columns - 1
            )
            if covers_everything:
                continue
            # The erosion above shrank the region by one cell, so grow the box back before reporting.
            plane_u = (u0 + (j0 - 1) * cell, u0 + (j1 + 2) * cell)
            plane_v = (v0 + (i0 - 1) * cell, v0 + (i1 + 2) * cell)
            # A hole that reaches the floor line is a doorway; one floating mid-wall is a window.
            # Which of (u, v) is the vertical one depends on the axis ordering, so ask the structure.
            vertical_is_u = abs(float(u_axis @ axes[structure.up_axis])) > 0.9
            floor_gap = abs(plane_u[0] - u0) if vertical_is_u else abs(plane_v[0] - v0)
            kind = "door" if floor_gap < cell * 2.0 else "window"
            openings.append(
                RoomOpening(
                    axis=plane.axis,
                    offset=plane.offset,
                    bounds=(plane_u[0], plane_u[1], plane_v[0], plane_v[1]),
                    kind=kind,
                    area=area,
                )
            )

    openings.sort(key=lambda item: item.area, reverse=True)
    if openings:
        LOG.info("manhattan: %d openings (%s)", len(openings), [o.kind for o in openings])
    return openings


def build_room_mesh(structure: RoomStructure, *, openings_per_side: int = 16) -> SurfaceMesh:
    """One flat quad per surface, cut open where a hole was detected.

    Surfaces with openings are subdivided into a grid and the cells inside the hole are skipped, which
    is enough to read as a doorway without a polygon-with-holes triangulator.
    """
    axes = np.asarray(structure.axes, dtype=np.float32)
    room_centre = np.mean(
        [
            axes[plane.axis] * plane.offset
            + axes[(plane.axis + 1) % 3] * ((plane.bounds[0] + plane.bounds[1]) * 0.5)
            + axes[(plane.axis + 2) % 3] * ((plane.bounds[2] + plane.bounds[3]) * 0.5)
            for plane in structure.planes
        ],
        axis=0,
    )

    vertices: list[np.ndarray] = []
    triangles: list[list[int]] = []
    colors: list[list[int]] = []

    def add_quad(plane: RoomPlane, u_vector: np.ndarray, v_vector: np.ndarray, u_range, v_range) -> None:  # noqa: ANN001
        centre = (
            axes[plane.axis] * plane.offset
            + u_vector * ((u_range[0] + u_range[1]) * 0.5)
            + v_vector * ((v_range[0] + v_range[1]) * 0.5)
        )
        half_u = (u_range[1] - u_range[0]) * 0.5
        half_v = (v_range[1] - v_range[0]) * 0.5
        base = len(vertices)
        vertices.extend(
            [
                centre - u_vector * half_u - v_vector * half_v,
                centre + u_vector * half_u - v_vector * half_v,
                centre + u_vector * half_u + v_vector * half_v,
                centre - u_vector * half_u + v_vector * half_v,
            ]
        )
        # cross(u, v) is +-axis; flip so the quad faces the interior, otherwise three.js culls it.
        facing = np.cross(u_vector, v_vector)
        if float(facing @ (room_centre - centre)) < 0.0:
            triangles.extend([[base, base + 2, base + 1], [base, base + 3, base + 2]])
        else:
            triangles.extend([[base, base + 1, base + 2], [base, base + 2, base + 3]])
        colors.extend([list(plane.color)] * 4)

    for plane in structure.planes:
        u_vector = axes[(plane.axis + 1) % 3]
        v_vector = axes[(plane.axis + 2) % 3]
        u0, u1, v0, v1 = plane.bounds
        holes = [
            opening.bounds
            for opening in structure.openings
            if opening.axis == plane.axis and abs(opening.offset - plane.offset) < 1e-3
        ]
        if not holes:
            add_quad(plane, u_vector, v_vector, (u0, u1), (v0, v1))
            continue

        span = max(u1 - u0, v1 - v0)
        step = span / max(2, int(openings_per_side)) if span > 0 else 0.0
        if step <= 0:
            continue
        columns = max(1, int(np.ceil((u1 - u0) / step)))
        rows = max(1, int(np.ceil((v1 - v0) / step)))
        for row in range(rows):
            cell_v0 = v0 + row * step
            cell_v1 = min(v1, cell_v0 + step)
            for column in range(columns):
                cell_u0 = u0 + column * step
                cell_u1 = min(u1, cell_u0 + step)
                centre_u = (cell_u0 + cell_u1) * 0.5
                centre_v = (cell_v0 + cell_v1) * 0.5
                if any(
                    hole[0] <= centre_u <= hole[1] and hole[2] <= centre_v <= hole[3]
                    for hole in holes
                ):
                    continue
                add_quad(plane, u_vector, v_vector, (cell_u0, cell_u1), (cell_v0, cell_v1))

    return SurfaceMesh(
        vertices=np.asarray(vertices, dtype=np.float32),
        triangles=np.asarray(triangles, dtype=np.int32),
        colors=np.asarray(colors, dtype=np.uint8),
        planes=[plane.to_dict() for plane in structure.planes],
    )


def snap_mesh_to_planes(
    mesh: SurfaceMesh, structure: RoomStructure, *, distance_ratio: float = 0.03
) -> tuple[SurfaceMesh, int]:
    """Slides near-planar vertices onto their regularised plane, leaving everything else alone.

    This is the middle ground between the raw TSDF mesh (wobbly walls, noisy floor) and the pure
    panel skeleton (perfect walls, furniture gone): walls and floor become flat, furniture keeps its
    shape because it is farther from any plane than the tolerance.

    Returns the new mesh and how many vertices moved.
    """
    axes = np.asarray(structure.axes, dtype=np.float32)
    vertices = np.asarray(mesh.vertices, dtype=np.float32).reshape(-1, 3).copy()
    if vertices.shape[0] == 0 or not structure.planes:
        return mesh, 0

    scale = float(getattr(mesh, "scale", 0.0)) or 1.0
    tolerance = max(1e-6, scale * distance_ratio)

    offsets = np.array([plane.offset for plane in structure.planes], dtype=np.float32)
    # residual[i, j] = signed distance of vertex i beyond plane j along that plane's axis.
    residual = np.stack([vertices @ axes[plane.axis] - plane.offset for plane in structure.planes], axis=1)
    nearest = np.abs(residual).argmin(axis=1)
    nearest_distance = np.abs(residual)[np.arange(vertices.shape[0]), nearest]
    movable = nearest_distance <= tolerance

    for plane_index in np.unique(nearest[movable]):
        selected = movable & (nearest == plane_index)
        axis_vector = axes[structure.planes[int(plane_index)].axis]
        vertices[selected] -= residual[selected, int(plane_index) : int(plane_index) + 1] * axis_vector

    snapped = SurfaceMesh(
        vertices=vertices.astype(np.float32),
        triangles=np.asarray(mesh.triangles, dtype=np.int32),
        colors=mesh.colors,
        planes=mesh.planes,
        scale=mesh.scale,
    )
    return snapped, int(movable.sum())


def structure_to_dict(structure: RoomStructure) -> dict:
    return structure.to_dict()


__all__ = [
    "RoomPlane",
    "RoomStructure",
    "asdict",
    "build_room_mesh",
    "estimate_axes",
    "regularize_room",
    "structure_to_dict",
]
