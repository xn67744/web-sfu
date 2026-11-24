"""TSDF surface fusion on top of the reconstructor's per-keyframe depth.

Why a separate module
    The point cloud path is enough for the live preview, but a cloud of voxel-averaged points is not a
    mesh: it has no connectivity, so you cannot texture it, cut holes for doors, or measure a wall.
    Fusing the same depth maps into a TSDF and running Marching Cubes gives a watertight surface that
    the offline exporters (obj/glb) can hand to any viewer.

Why the voxel size is relative
    VGGT predicts depth in a scale-free frame: the first window fixes the world unit, so "0.02 m"
    would only be right if VGGT happened to output metres.  The fuser therefore derives voxel_length
    from the median depth of the first integrated frame, which keeps the surface resolution
    proportional to the scene whatever scale the model chose.

Open3D is imported lazily: the sidecar must still boot (and the live preview still work) on a machine
that only installed the base requirements.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field

import numpy as np

LOG = logging.getLogger(__name__)


@dataclass(slots=True)
class SurfaceMesh:
    """A triangle mesh in world coordinates, kept as numpy so exporters need no Open3D."""

    vertices: np.ndarray
    triangles: np.ndarray
    colors: np.ndarray | None = None
    planes: list[dict] = field(default_factory=list)
    # Median depth of the first fused frame. VGGT's output is scale-free, so downstream tolerances
    # (plane snapping, voxel sizes) have to be expressed relative to this instead of in metres.
    scale: float = 0.0

    @property
    def vertex_count(self) -> int:
        return int(self.vertices.shape[0])

    @property
    def triangle_count(self) -> int:
        return int(self.triangles.shape[0])

    def to_dict(self) -> dict:
        return {
            "vertices": self.vertex_count,
            "triangles": self.triangle_count,
            "planes": self.planes,
            "scale": round(float(self.scale), 4),
        }


class TsdfSurface:
    """Incrementally fuses (rgb, depth, intrinsics, pose) into a TSDF volume."""

    def __init__(
        self,
        *,
        voxel_ratio: float = 0.010,
        sdf_trunc_ratio: float = 0.040,
        depth_trunc_ratio: float = 6.0,
        max_integrations: int = 2000,
        keep_clusters: int = 3,
        min_cluster_ratio: float = 0.02,
        simplify_triangles: int = 0,
    ) -> None:
        self.voxel_ratio = max(1e-3, float(voxel_ratio))
        self.sdf_trunc_ratio = max(self.voxel_ratio * 2.0, float(sdf_trunc_ratio))
        self.depth_trunc_ratio = max(1.0, float(depth_trunc_ratio))
        self.max_integrations = max(1, int(max_integrations))
        self.keep_clusters = max(0, int(keep_clusters))
        self.min_cluster_ratio = float(min_cluster_ratio)
        self.simplify_triangles = max(0, int(simplify_triangles))

        self._volume = None
        self._voxel_length = 0.0
        self._sdf_trunc = 0.0
        self._depth_trunc = 0.0
        # Median depth of the first fused frame: the scene's natural length unit for VGGT output.
        self._scale_ref = 0.0
        self._integrated = 0
        self._skipped = 0

    # ------------------------------------------------------------------ state

    @property
    def integrated(self) -> int:
        return self._integrated

    @property
    def voxel_length(self) -> float:
        return self._voxel_length

    def reset(self) -> None:
        self._volume = None
        self._voxel_length = 0.0
        self._sdf_trunc = 0.0
        self._depth_trunc = 0.0
        self._scale_ref = 0.0
        self._integrated = 0
        self._skipped = 0

    # ------------------------------------------------------------------ fusion

    def integrate(self, image: np.ndarray, depth: np.ndarray, K: np.ndarray, pose_wc: np.ndarray) -> bool:
        """Fuses one keyframe. Returns False when the frame carries no usable depth."""
        if self._integrated >= self.max_integrations:
            self._skipped += 1
            return False

        depth_map = _as_depth(depth)
        if depth_map is None:
            self._skipped += 1
            return False
        height, width = depth_map.shape
        color = _as_rgb(image, height, width)
        if color is None:
            self._skipped += 1
            return False

        height, width = depth_map.shape
        valid = depth_map[np.isfinite(depth_map) & (depth_map > 0.0)]
        if valid.size < 0.01 * depth_map.size:
            # Almost no finite depth: integrating it would only smear the SDF.
            self._skipped += 1
            return False

        try:
            import open3d as o3d
        except Exception as exc:  # noqa: BLE001 - optional dependency
            raise RuntimeError(
                "TSDF fusion needs Open3D: pip install 'open3d>=0.18' (or set reconstructor.surface.enabled=false)"
            ) from exc

        if self._volume is None:
            reference = float(np.median(valid))
            self._scale_ref = reference
            self._voxel_length = max(1e-5, reference * self.voxel_ratio)
            self._sdf_trunc = max(self._voxel_length * 2.0, reference * self.sdf_trunc_ratio)
            self._depth_trunc = max(self._sdf_trunc * 2.0, reference * self.depth_trunc_ratio)
            self._volume = o3d.pipelines.integration.ScalableTSDFVolume(
                voxel_length=self._voxel_length,
                sdf_trunc=self._sdf_trunc,
                color_type=o3d.pipelines.integration.TSDFVolumeColorType.RGB8,
            )
            LOG.info(
                "tsdf: voxel=%.4f sdf_trunc=%.4f depth_trunc=%.4f (scale ref %.2f)",
                self._voxel_length,
                self._sdf_trunc,
                self._depth_trunc,
                reference,
            )

        intrinsic = o3d.camera.PinholeCameraIntrinsic(
            width,
            height,
            float(K[0, 0]),
            float(K[1, 1]),
            float(K[0, 2]),
            float(K[1, 2]),
        )
        # Open3D wants world -> camera; the reconstructors work in camera -> world.
        extrinsic = np.linalg.inv(np.asarray(pose_wc, dtype=np.float64))
        if not np.all(np.isfinite(extrinsic)):
            self._skipped += 1
            return False

        rgbd = o3d.geometry.RGBDImage.create_from_color_and_depth(
            o3d.geometry.Image(np.ascontiguousarray(color)),
            o3d.geometry.Image(np.ascontiguousarray(depth_map.astype(np.float32))),
            depth_scale=1.0,
            depth_trunc=self._depth_trunc,
            convert_rgb_to_intensity=False,
        )
        try:
            self._volume.integrate(rgbd, intrinsic, extrinsic.astype(np.float64))
        except Exception as exc:  # noqa: BLE001 - a bad frame must not kill the session
            LOG.debug("tsdf integrate failed: %s", exc)
            self._skipped += 1
            return False
        self._integrated += 1
        return True

    # ------------------------------------------------------------------ extraction

    def extract(self, *, plane_distance_ratio: float = 0.0) -> SurfaceMesh | None:
        """Marching Cubes over the fused volume; None when nothing was integrated."""
        if self._volume is None or self._integrated == 0:
            return None
        import open3d as o3d

        try:
            mesh = self._volume.extract_triangle_mesh()
        except Exception as exc:  # noqa: BLE001 - empty/near-empty volume
            LOG.warning("tsdf extraction failed: %s", exc)
            return None
        mesh = self._clean(mesh, o3d)
        if len(mesh.triangles) == 0:
            return None

        vertices = np.asarray(mesh.vertices, dtype=np.float32).reshape(-1, 3)
        planes: list[dict] = []
        if plane_distance_ratio > 0.0:
            planes = _detect_planes(vertices, self._scale_ref * plane_distance_ratio)

        return SurfaceMesh(
            vertices=np.asarray(mesh.vertices, dtype=np.float32).reshape(-1, 3),
            triangles=np.asarray(mesh.triangles, dtype=np.int32).reshape(-1, 3),
            colors=_vertex_colors(mesh),
            planes=planes,
            scale=float(self._scale_ref),
        )

    def _clean(self, mesh, o3d):  # noqa: ANN001 - o3d.geometry.TriangleMesh, imported lazily
        # Deliberately skips remove_duplicated_vertices/remove_duplicated_triangles: on the Open3D
        # 0.19 Windows build they renumber the vertex buffer without fixing the triangle index array,
        # which scatters the surface into disconnected shards.
        for name in ("remove_degenerate_triangles", "remove_unreferenced_vertices"):
            helper = getattr(mesh, name, None)
            if helper is not None:
                helper()
        if self.keep_clusters > 0:
            mesh = _keep_largest_clusters(mesh, self.keep_clusters, self.min_cluster_ratio)
        if self.simplify_triangles > 0 and len(mesh.triangles) > self.simplify_triangles:
            mesh = mesh.simplify_quadric_decimation(target_number_of_triangles=self.simplify_triangles)
        mesh.compute_vertex_normals()
        return mesh


# ---------------------------------------------------------------------- helpers


def _as_depth(depth: np.ndarray) -> np.ndarray | None:
    arr = np.asarray(depth, dtype=np.float32)
    if arr.ndim == 3:
        arr = arr[..., 0]
    if arr.ndim != 2 or arr.size == 0:
        return None
    return arr


def _as_rgb(image: np.ndarray, height: int, width: int) -> np.ndarray | None:
    """BGR uint8 -> contiguous RGB uint8, resampled onto the depth grid when they disagree."""
    if image is None:
        return None
    arr = np.asarray(image)
    if arr.ndim == 2:
        arr = np.repeat(arr[..., None], 3, axis=2)
    if arr.shape[2] == 4:
        arr = arr[..., :3]
    if arr.shape[0] != height or arr.shape[1] != width:
        import cv2

        arr = cv2.resize(arr, (width, height), interpolation=cv2.INTER_AREA)
    return np.ascontiguousarray(arr[..., ::-1])


def _vertex_colors(mesh) -> np.ndarray | None:  # noqa: ANN001
    colors = np.asarray(mesh.vertex_colors)
    if colors.size == 0 or colors.shape[0] != len(mesh.vertices):
        return None
    # Open3D accumulates in [0, 1] floats.
    return np.clip(colors * 255.0, 0, 255).astype(np.uint8)


def _keep_largest_clusters(mesh, keep: int, min_ratio: float):  # noqa: ANN001, ANN202
    """Drops floating fragments: TSDF noise usually shows up as tiny islands."""
    try:
        labels, counts, _ = mesh.cluster_connected_triangles()
    except Exception:  # noqa: BLE001 - Open3D version differences
        return mesh
    counts = np.asarray(counts, dtype=np.int64)
    labels = np.asarray(labels, dtype=np.int64)
    if counts.size == 0:
        return mesh
    order = np.argsort(counts)[::-1][:keep]
    floor = max(1.0, counts.max() * min_ratio)
    keep_labels = {int(index) for index in order if counts[index] >= floor}
    if not keep_labels or len(keep_labels) == counts.size:
        return mesh
    mask = np.array([int(label) in keep_labels for label in labels], dtype=bool)
    mesh.remove_triangles_by_mask(~mask)
    mesh.remove_unreferenced_vertices()
    return mesh


def _detect_planes(vertices: np.ndarray, tolerance: float, max_planes: int = 12, min_points: int = 200) -> list[dict]:
    """Iterative RANSAC over the mesh vertices, biggest plane first.

    ``TriangleMesh.detect_planar_patches`` only exists in Open3D 0.20, whose TSDF backend is broken on
    Windows, so this uses the point-cloud RANSAC that has been stable since 0.13.  The output is the
    raw material for wall/floor/ceiling regularisation: normal, centre and extent per plane.
    """
    import open3d as o3d

    verts = np.asarray(vertices, dtype=np.float64).reshape(-1, 3)
    if verts.shape[0] < min_points:
        return []
    cloud = o3d.geometry.PointCloud(o3d.utility.Vector3dVector(verts))
    step = max(1, verts.shape[0] // 120_000)
    if step > 1:
        # RANSAC is O(iterations * points): cap the working set, the plane is the same either way.
        cloud = cloud.uniform_down_sample(step)

    planes: list[dict] = []
    work = cloud
    for _ in range(max_planes):
        count = len(work.points)
        if count < min_points:
            break
        try:
            result = work.segment_plane(distance_threshold=float(tolerance), ransac_n=3, num_iterations=500)
        except Exception:  # noqa: BLE001 - older/newer Open3D return different tuples
            break
        model, inliers = result[0], np.asarray(result[1], dtype=np.int64)
        if inliers.size < max(min_points, int(0.02 * count)):
            break
        normal = np.array([float(v) for v in model[:3]], dtype=np.float64)
        norm = float(np.linalg.norm(normal))
        if norm < 1e-9:
            break
        normal /= norm
        points = np.asarray(work.points, dtype=np.float64)[inliers]
        centre = points.mean(axis=0)
        axis_u = np.cross(normal, np.array([1.0, 0.0, 0.0]))
        if float(np.linalg.norm(axis_u)) < 1e-6:
            axis_u = np.cross(normal, np.array([0.0, 1.0, 0.0]))
        axis_u /= max(1e-12, float(np.linalg.norm(axis_u)))
        axis_v = np.cross(normal, axis_u)
        projected = np.stack([points @ axis_u, points @ axis_v], axis=1)
        extent = projected.max(axis=0) - projected.min(axis=0)
        planes.append(
            {
                "area": round(float(extent[0] * extent[1]), 4),
                "normal": [round(float(v), 4) for v in normal],
                "center": [round(float(v), 4) for v in centre],
                "points": int(inliers.size),
            }
        )
        work = work.select_by_index(inliers.tolist(), invert=True)

    planes.sort(key=lambda item: item["area"], reverse=True)
    return planes
