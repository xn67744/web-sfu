"""Small geometry helpers shared by the MASt3R-SLAM and VGGT adapters.

Everything is numpy only: the adapters stay importable (and unit testable) on machines without
torch, and the same code path is used for real model output and for fake test backends.
"""

from __future__ import annotations

import numpy as np


def intrinsics_matrix(intrinsics: dict[str, float] | None, width: int, height: int) -> np.ndarray:
    """Builds K from the app payload; falls back to a 0.9*long-side focal estimate."""
    data = {k: float(v) for k, v in (intrinsics or {}).items() if isinstance(v, (int, float))}
    w = int(data.get("width") or width or 0)
    h = int(data.get("height") or height or 0)
    if (w <= 0 or h <= 0) and "sensor_width" in data and "focal" in data:
        # Focal in millimetres plus sensor width: fx = f_px = f_mm / sensor_mm * width_px.
        w = w or 1920
        h = h or 1080
    fx = data.get("fx") or data.get("focal_x") or data.get("focal") or 0.0
    fy = data.get("fy") or data.get("focal_y") or fx
    if fx <= 0:
        long_side = max(1, w, h)
        fx = fy = 0.9 * long_side
    cx = data.get("cx")
    cy = data.get("cy")
    cx = w / 2.0 if cx is None else cx
    cy = h / 2.0 if cy is None else cy
    return np.array([[fx, 0.0, cx], [0.0, fy, cy], [0.0, 0.0, 1.0]], dtype=np.float32)


def confidence_threshold(
    confidence: np.ndarray,
    conf_threshold: float = 0.0,
    conf_percentile: float = 0.0,
) -> float:
    """Resolves one window's confidence cut.

    VGGT and MASt3R both emit *relative* confidence: the absolute range follows the model and the
    scene (VGGT routinely tops out around 1.3), so a fixed constant silently rejects every pixel and
    the map stops growing. A percentile of this window's own distribution always keeps the best
    ``100 - conf_percentile``%. ``conf_threshold`` stays as an optional floor for callers that know
    their model's units; 0 disables it.
    """
    cut = max(0.0, float(conf_threshold))
    if conf_percentile <= 0.0:
        return cut
    values = np.asarray(confidence, dtype=np.float32).reshape(-1)
    values = values[np.isfinite(values)]
    if values.size == 0:
        return cut
    return max(cut, float(np.percentile(values, min(100.0, float(conf_percentile)))))


def backproject(
    depth: np.ndarray,
    image: np.ndarray,
    K: np.ndarray,
    pose_wc: np.ndarray,
    *,
    stride: int = 1,
    min_depth: float = 0.05,
    max_depth: float = 20.0,
    confidence: np.ndarray | None = None,
    conf_threshold: float = 0.0,
    conf_percentile: float = 0.0,
) -> tuple[np.ndarray, np.ndarray]:
    """Turns a depth map into world-space RGB points.

    ``pose_wc`` maps camera coordinates to world coordinates (column 3 is the camera centre), the
    same convention as :class:`~recon.reconstruct.base.ReconstructionUpdate`.
    """
    depth = np.asarray(depth, dtype=np.float32)
    if depth.ndim == 3:
        depth = depth[..., 0]
    if depth.ndim != 2 or depth.size == 0:
        return np.zeros((0, 3), dtype=np.float32), np.zeros((0, 3), dtype=np.uint8)

    height, width = depth.shape
    if image is not None and (image.shape[0] != height or image.shape[1] != width):
        # Phones renegotiate resolution mid-stream; resample the colour map onto the depth grid
        # instead of indexing past it.
        image = _resize_nearest(image, height, width)
    step = max(1, int(stride))
    ys = np.arange(0, height, step)
    xs = np.arange(0, width, step)
    grid_y, grid_x = np.meshgrid(ys, xs, indexing="ij")
    z = depth[grid_y, grid_x]
    valid = np.isfinite(z) & (z > min_depth) & (z < max_depth)
    if confidence is not None:
        conf = np.asarray(confidence, dtype=np.float32)
        if conf.ndim == 3:
            conf = conf[..., 0]
        if conf.shape == depth.shape:
            sampled = conf[grid_y, grid_x]
            # Percentiles come from the pixels that survived the depth gate: sky and invalid depth
            # carry the lowest confidence and would otherwise drag the cut below the real signal.
            cut = confidence_threshold(sampled[valid], conf_threshold, conf_percentile)
            valid &= sampled >= cut
    if not np.any(valid):
        return np.zeros((0, 3), dtype=np.float32), np.zeros((0, 3), dtype=np.uint8)

    fx, fy = float(K[0, 0]), float(K[1, 1])
    cx, cy = float(K[0, 2]), float(K[1, 2])
    zz = z[valid]
    cam = np.stack(
        [
            (grid_x[valid] - cx) * zz / max(1e-6, fx),
            (grid_y[valid] - cy) * zz / max(1e-6, fy),
            zz,
        ],
        axis=1,
    ).astype(np.float32)

    rotation = np.asarray(pose_wc, dtype=np.float32)[:3, :3]
    translation = np.asarray(pose_wc, dtype=np.float32)[:3, 3]
    world = cam @ rotation.T + translation

    rgb = _rgb(image)[grid_y[valid], grid_x[valid]]
    return world.astype(np.float32), rgb.astype(np.uint8)


def _resize_nearest(image: np.ndarray, height: int, width: int) -> np.ndarray:
    """Nearest-neighbour resample without OpenCV, so this module stays numpy-only."""
    src_h, src_w = image.shape[:2]
    ys = (np.arange(height) * src_h // max(1, height)).clip(0, src_h - 1)
    xs = (np.arange(width) * src_w // max(1, width)).clip(0, src_w - 1)
    return image[ys][:, xs]


def _rgb(image: np.ndarray) -> np.ndarray:
    """BGR (OpenCV) to RGB, tolerating grey input."""
    arr = np.asarray(image)
    if arr.ndim == 2:
        return np.repeat(arr[..., None], 3, axis=2)
    if arr.shape[2] == 4:
        arr = arr[..., :3]
    return arr[..., ::-1]


def voxel_downsample(
    points: np.ndarray,
    colors: np.ndarray,
    voxel_size: float,
    max_points: int = 0,
) -> tuple[np.ndarray, np.ndarray]:
    """Keeps one point per voxel, then strides down to ``max_points`` if still too dense."""
    pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
    clr = np.asarray(colors, dtype=np.uint8).reshape(-1, 3)
    if pts.shape[0] == 0:
        return pts, clr
    if pts.shape[0] != clr.shape[0]:
        raise ValueError("points/colors length mismatch")

    voxel = max(1e-4, float(voxel_size))
    keys = np.floor(pts / voxel).astype(np.int64)
    _, keep = np.unique(keys, axis=0, return_index=True)
    keep.sort()
    pts = pts[keep]
    clr = clr[keep]

    limit = int(max_points or 0)
    if limit > 0 and pts.shape[0] > limit:
        step = int(np.ceil(pts.shape[0] / limit))
        pts = pts[::step]
        clr = clr[::step]
    return pts, clr


def similarity_transform(src: np.ndarray, dst: np.ndarray) -> tuple[float, np.ndarray, np.ndarray]:
    """Umeyama: finds ``s, R, t`` so that ``dst ~= s * R @ src + t`` (least squares, no reflection)."""
    src = np.asarray(src, dtype=np.float64).reshape(-1, 3)
    dst = np.asarray(dst, dtype=np.float64).reshape(-1, 3)
    if src.shape != dst.shape or src.shape[0] < 3:
        raise ValueError("similarity_transform needs >= 3 matching 3xN points")

    mu_src = src.mean(axis=0)
    mu_dst = dst.mean(axis=0)
    src_c = src - mu_src
    dst_c = dst - mu_dst
    cov = dst_c.T @ src_c / src.shape[0]
    u, singular, vt = np.linalg.svd(cov)
    sign = np.sign(np.linalg.det(u @ vt))
    d = np.diag([1.0, 1.0, sign if sign != 0 else 1.0])
    rotation = u @ d @ vt
    var_src = float((src_c**2).sum() / src.shape[0])
    scale = float(np.trace(np.diag(singular) @ d) / max(var_src, 1e-12))
    translation = mu_dst - scale * rotation @ mu_src
    return scale, rotation.astype(np.float32), translation.astype(np.float32)


def apply_similarity(scale: float, rotation: np.ndarray, translation: np.ndarray, points: np.ndarray) -> np.ndarray:
    """Applies ``s*R*p + t`` to an Nx3 array."""
    pts = np.asarray(points, dtype=np.float32).reshape(-1, 3)
    return (scale * (pts @ np.asarray(rotation, dtype=np.float32).T) + translation).astype(np.float32)


def transform_pose(scale: float, rotation: np.ndarray, translation: np.ndarray, pose: np.ndarray) -> np.ndarray:
    """Rewrites a camera-to-world pose into another world frame (rigid part only for R)."""
    pose = np.asarray(pose, dtype=np.float32)
    out = np.eye(4, dtype=np.float32)
    out[:3, :3] = np.asarray(rotation, dtype=np.float32) @ pose[:3, :3]
    out[:3, 3] = scale * (np.asarray(rotation, dtype=np.float32) @ pose[:3, 3]) + translation
    return out


def pose_residual(
    src_poses: np.ndarray,
    dst_poses: np.ndarray,
    scale: float,
    rotation: np.ndarray,
    translation: np.ndarray,
) -> float:
    """Mean camera-centre error of the alignment, used as the relocalisation quality signal."""
    src_centres = np.asarray(src_poses, dtype=np.float32)[:, :3, 3]
    dst_centres = np.asarray(dst_poses, dtype=np.float32)[:, :3, 3]
    moved = apply_similarity(scale, rotation, translation, src_centres)
    return float(np.linalg.norm(moved - dst_centres, axis=1).mean())
