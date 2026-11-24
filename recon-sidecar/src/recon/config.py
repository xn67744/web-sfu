"""Configuration loading: YAML file + RECON_* environment overrides."""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any, Literal

import yaml
from pydantic import BaseModel, Field, field_validator

ENV_PREFIX = "RECON_"


class ServerConfig(BaseModel):
    host: str = "0.0.0.0"
    port: int = 9200


class AuthConfig(BaseModel):
    secret: str = ""
    sfu_token: str = ""
    token_ttl_s: int = 3600

    @property
    def enabled(self) -> bool:
        return bool(self.secret.strip())


class SfuConfig(BaseModel):
    base_url: str = "http://127.0.0.1:8092"
    ws_url: str = "ws://127.0.0.1:8092/ws"
    announced_ip: str = "127.0.0.1"
    request_timeout_s: float = 10.0
    ice_gather_timeout_s: float = 3.0

    @field_validator("base_url", "ws_url")
    @classmethod
    def _strip_slash(cls, value: str) -> str:
        return value.rstrip("/")


class SourceConfig(BaseModel):
    kind: Literal["whep", "file", "tick"] = "whep"
    file: str = ""
    loop_file: bool = True
    queue_size: int = 8


class ModeConfig(BaseModel):
    fps_max: int = 8
    blur_var_min: float = 60.0
    # Percentage of changed pixels on a 160 px wide copy; a slow pan is typically 1-5%.
    min_motion: float = 1.5
    max_gap_s: float = 1.0
    long_side: int = 640


class SurfaceConfig(BaseModel):
    """TSDF mesh on top of the per-keyframe depth; the point cloud stays the live preview."""

    enabled: bool = True
    # Ratios of the first fused frame's median depth. VGGT output is scale-free, so absolute metres
    # would be meaningless; express the resolution relative to the scene instead.
    voxel_ratio: float = 0.010
    sdf_trunc_ratio: float = 0.040
    depth_trunc_ratio: float = 6.0
    # Cap on fused keyframes (GPU/CPU memory); later frames are dropped, not the whole surface.
    max_integrations: int = 2000
    # Fragments to keep after Marching Cubes, and the size below which one counts as noise.
    keep_clusters: int = 3
    min_cluster_ratio: float = 0.02
    simplify_triangles: int = 0
    # Planar patch detection: the raw material for wall/floor/ceiling regularisation.
    plane_distance_ratio: float = 0.02
    # Rebuild the detected planes as a clean Manhattan skeleton (extra *-walls.glb + *-structure.json).
    regularize: bool = True
    # Distance, as a ratio of the scene depth, within which vertices count as lying on one plane.
    plane_snap_ratio: float = 0.01
    # Pull near-planar vertices onto those planes: flat walls, furniture kept (*-fixed.glb).
    snap_vertices: bool = True
    snap_ratio: float = 0.03
    # Multi-view texture baking into a real UV atlas (*-textured.glb + *-textured.png).
    bake_texture: bool = True
    texture_size: int = 1024
    # Colour frames kept for the bake. Each is one JPEG + half-res depth, so ~0.6 MB per frame.
    texture_keyframes: int = 40
    # Minimum |cos| between the texel normal and the view ray. Below this the view is too grazing to
    # trust; it is the main cause of one wall picking up the colour of the object in front of it.
    texture_min_view_cosine: float = 0.2
    # Pixels the observed texels bleed outwards, so bilinear sampling never reads xatlas's gutter.
    texture_dilate_pixels: int = 4
    # Triangles per atlas. Above this the surface is split into several sheets so each one keeps its
    # resolution (a whole flat on one 1024 atlas leaves ~200 px per wall).
    texture_max_atlas_triangles: int = 80000
    # Normalise each frame against the clip average before it votes, killing exposure/white balance
    # drift that would otherwise show up as bands along the seams.
    texture_color_correction: bool = True
    # glb = three.js, obj/ply = Blender/CloudCompare.
    export_format: str = "glb"


class ReconstructorConfig(BaseModel):
    kind: str = "synthetic"
    voxel_size: float = 0.02
    max_points: int = 800_000
    max_sources: int = 1
    surface: SurfaceConfig = Field(default_factory=SurfaceConfig)

    # Real adapters (mast3r_slam / vggt_window).  Defaults fit one 8 GB GPU at 640 px long side.
    window: int = 6
    depth_stride: int = 1
    min_depth: float = 0.05
    max_depth: float = 20.0
    # Confidence gate. Both real adapters emit *relative* confidences whose absolute range follows
    # the model and the scene (VGGT often tops out near 1.3), so a fixed cut silently filters out
    # the whole window and the map freezes. Keep the best (100 - conf_percentile)% of each window;
    # conf_threshold is an optional absolute floor in the model's own units, 0 = disabled.
    conf_percentile: float = 30.0
    conf_threshold: float = 0.0
    lost_after: int = 3
    relocalize_timeout_s: float = 3.0
    min_inliers: int = 20
    align_min_overlap: int = 3
    align_max_residual: float = 0.25


class RenderConfig(BaseModel):
    width: int = 960
    height: int = 540
    fps: int = 12
    point_size: int = 2
    fov_deg: float = 60.0
    background: list[int] = Field(default_factory=lambda: [8, 10, 14])
    auto_orbit: bool = True

    @field_validator("background")
    @classmethod
    def _rgb(cls, value: list[int]) -> list[int]:
        if len(value) != 3:
            raise ValueError("background must be [b, g, r]")
        return [max(0, min(255, int(v))) for v in value]


class PublishConfig(BaseModel):
    enabled: bool = True
    peer_prefix: str = "recon-"
    # ASCII on purpose: the SFU query-string decoding turns non-ASCII names into mojibake.
    name: str = "3D Recon"
    max_bitrate_kbps: int = 2000


class OutputConfig(BaseModel):
    # The WHIP stream is only a preview; without a dump the points live in memory and die with the
    # session. Relative paths are resolved against the working directory (recon-sidecar/).
    dir: str = "output/models"
    export_on_stop: bool = True
    # Below this many points the map is noise, so stopping a bad session does not litter the folder.
    min_points: int = 1000


class MetricsConfig(BaseModel):
    log_interval_s: float = 5.0
    log_level: str = "INFO"


class Config(BaseModel):
    server: ServerConfig = Field(default_factory=ServerConfig)
    auth: AuthConfig = Field(default_factory=AuthConfig)
    sfu: SfuConfig = Field(default_factory=SfuConfig)
    source: SourceConfig = Field(default_factory=SourceConfig)
    mode_defaults: dict[str, ModeConfig] = Field(
        default_factory=lambda: {"phone": ModeConfig(), "drone": ModeConfig(fps_max=12, blur_var_min=40, min_motion=3.0, max_gap_s=0.7)}
    )
    reconstructor: ReconstructorConfig = Field(default_factory=ReconstructorConfig)
    render: RenderConfig = Field(default_factory=RenderConfig)
    publish: PublishConfig = Field(default_factory=PublishConfig)
    output: OutputConfig = Field(default_factory=OutputConfig)
    metrics: MetricsConfig = Field(default_factory=MetricsConfig)


def _apply_env(tree: dict[str, Any], environ: dict[str, str]) -> dict[str, Any]:
    """RECON_SERVER__PORT=9300 -> tree["server"]["port"] = 9300 (YAML scalars allowed)."""
    for key, raw in environ.items():
        if not key.startswith(ENV_PREFIX):
            continue
        path = key[len(ENV_PREFIX):].lower().split("__")
        node = tree
        for part in path[:-1]:
            child = node.get(part)
            if not isinstance(child, dict):
                child = {}
                node[part] = child
            node = child
        try:
            node[path[-1]] = yaml.safe_load(raw)
        except yaml.YAMLError:
            node[path[-1]] = raw
    return tree


def load_config(path: str | os.PathLike[str] | None = None) -> Config:
    """Loads config.yaml, then applies RECON_* overrides (env wins over the file)."""
    env_path = path or os.environ.get("RECON_CONFIG") or "config.yaml"
    candidate = Path(env_path)
    raw: dict[str, Any] = {}
    if candidate.is_file():
        with candidate.open("r", encoding="utf-8") as fh:
            raw = yaml.safe_load(fh) or {}
    raw = _apply_env(raw, dict(os.environ))
    return Config.model_validate(raw)


def apply_overrides(cfg: Config, **kwargs: Any) -> Config:
    """Small helper for tests/CLI: shallow-overrides top-level sections."""
    data = cfg.model_dump()
    data.update({k: v for k, v in kwargs.items() if v is not None})
    return Config.model_validate(data)
