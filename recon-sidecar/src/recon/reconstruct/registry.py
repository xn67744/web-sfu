"""Reconstructor factory.

The real adapters (MASt3R-SLAM / VGGT) are imported lazily so the sidecar boots without CUDA or
model weights, and the import error points at the install step.
"""

from __future__ import annotations

from ..config import ReconstructorConfig
from .base import Reconstructor
from .synthetic import SyntheticReconstructor


def create_reconstructor(cfg: ReconstructorConfig) -> Reconstructor:
    kind = (cfg.kind or "synthetic").lower()
    if kind == "synthetic":
        return SyntheticReconstructor()
    if kind == "mast3r_slam":
        from .mast3r_slam import Mast3rSlamReconstructor

        return Mast3rSlamReconstructor(
            max_points=cfg.max_points,
            voxel_size=cfg.voxel_size,
            lost_after=cfg.lost_after,
            relocalize_timeout_s=cfg.relocalize_timeout_s,
            min_inliers=cfg.min_inliers,
            depth_stride=cfg.depth_stride,
            min_depth=cfg.min_depth,
            max_depth=cfg.max_depth,
            conf_percentile=cfg.conf_percentile,
            conf_threshold=cfg.conf_threshold,
        )
    if kind == "vggt_window":
        from .vggt_window import VggtWindowReconstructor

        return VggtWindowReconstructor(
            max_points=cfg.max_points,
            voxel_size=cfg.voxel_size,
            window=cfg.window,
            align_min_overlap=cfg.align_min_overlap,
            align_max_residual=cfg.align_max_residual,
            lost_after=cfg.lost_after,
            relocalize_timeout_s=cfg.relocalize_timeout_s,
            # VGGT has no inlier count: overlap frames are the quality signal.
            min_inliers=max(2, min(cfg.min_inliers, cfg.align_min_overlap)),
            depth_stride=cfg.depth_stride,
            min_depth=cfg.min_depth,
            max_depth=cfg.max_depth,
            conf_percentile=cfg.conf_percentile,
            conf_threshold=cfg.conf_threshold,
            surface=cfg.surface,
            max_keyframes=cfg.surface.texture_keyframes,
        )
    raise ValueError(f"unknown reconstructor: {cfg.kind} (synthetic|mast3r_slam|vggt_window)")
