"""CLI: video -> VGGT -> TSDF -> triangle mesh, without starting the server.

    python scripts/build_mesh.py --video third_party/vggt-main/examples/videos/kitchen.mp4
    python scripts/build_mesh.py --video D:/samples/room.mp4 --out-dir runs/room --format obj
    python scripts/build_mesh.py --video room.mp4 --frames 16 --voxel-ratio 0.006

This is the same code path the live session uses (VggtWindowReconstructor with
reconstructor.surface enabled), so what you get here is what /v1/sessions/{id}/export writes.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

import cv2  # noqa: E402
import numpy as np  # noqa: E402

from recon.config import ReconstructorConfig, SurfaceConfig  # noqa: E402
from recon.ingest.base import Frame  # noqa: E402
from recon.output.mesh_export import export_surface  # noqa: E402
from recon.reconstruct.registry import create_reconstructor  # noqa: E402


def _sample(
    video: str, count: int, max_long_side: int, interval_s: float = 0.0
) -> tuple[list[np.ndarray], float, int, int]:
    """Frames for VGGT.

    ``interval_s`` beats even spacing across the whole clip: VGGT needs consecutive views to share
    enough scene to register, and a 1 s gap during a fast phone pan is already too much (the poses come
    back inconsistent and the TSDF fuses the same wall into two places).
    """
    capture = cv2.VideoCapture(video)
    if not capture.isOpened():
        raise SystemExit(f"cannot open video: {video}")
    height = int(capture.get(cv2.CAP_PROP_FRAME_HEIGHT) or 0)
    width = int(capture.get(cv2.CAP_PROP_FRAME_WIDTH) or 0)
    fps = float(capture.get(cv2.CAP_PROP_FPS) or 25.0)
    total = int(capture.get(cv2.CAP_PROP_FRAME_COUNT) or 0)

    if total <= 0:
        frames = []
        while len(frames) < count:
            ok, image = capture.read()
            if not ok:
                break
            frames.append(image)
        capture.release()
        step = 1
    else:
        step = max(1, int(round(interval_s * fps))) if interval_s > 0 else max(1, total // max(1, count))
        indices = list(range(0, total, step))[:count]
        frames = []
        for index in indices:
            capture.set(cv2.CAP_PROP_POS_FRAMES, index)
            ok, image = capture.read()
            if ok:
                frames.append(image)
        capture.release()

    if not frames:
        raise SystemExit(f"no frames decoded from {video}")

    long_side = max(frames[0].shape[:2])
    if max_long_side and long_side > max_long_side:
        scale = max_long_side / long_side
        frames = [
            cv2.resize(frame, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA) for frame in frames
        ]
        height = int(round(height * scale))
        width = int(round(width * scale))
    else:
        height, width = frames[0].shape[:2]

    # Frames are strided by `step`, so their capture interval is step/fps seconds.
    interval = (step / fps) if total > 0 else 1.0 / max(1.0, fps)
    return frames, interval, width, height


def _rasterize(mesh, pose: np.ndarray, width: int, height: int, fov_deg: float = 60.0) -> np.ndarray:
    """Flat CPU rasteriser (scanline + z-buffer) for meshes with few, very large triangles.

    Splatting vertices is fine for a 300k-triangle TSDF mesh but turns a 12-triangle room skeleton
    into 24 invisible dots, so the wall preview needs real triangle fill.
    """
    vertices = np.asarray(mesh.vertices, dtype=np.float32).reshape(-1, 3)
    triangles = np.asarray(mesh.triangles, dtype=np.int32).reshape(-1, 3)
    if mesh.colors is None:
        colors = np.full((vertices.shape[0], 3), 200, dtype=np.uint8)
    else:
        colors = np.asarray(mesh.colors, dtype=np.uint8).reshape(-1, 3)

    rotation = np.asarray(pose, dtype=np.float32)[:3, :3]
    origin = np.asarray(pose, dtype=np.float32)[:3, 3]
    camera = (vertices - origin) @ rotation
    depth = -camera[:, 2]
    visible = depth > 1e-4
    focal = 0.5 * height / float(np.tan(np.radians(fov_deg) * 0.5))
    safe_depth = np.maximum(depth, 1e-6)
    screen_u = focal * camera[:, 0] / safe_depth + width * 0.5
    screen_v = height * 0.5 - focal * camera[:, 1] / safe_depth

    image = np.zeros((height, width, 3), dtype=np.uint8)
    zbuffer = np.full((height, width), np.inf, dtype=np.float32)
    for triangle in triangles:
        if not bool(visible[triangle].all()):
            continue
        xs, ys, zs = screen_u[triangle], screen_v[triangle], depth[triangle]
        x0, x1 = int(np.floor(xs.min())), int(np.ceil(xs.max()))
        y0, y1 = int(np.floor(ys.min())), int(np.ceil(ys.max()))
        x0, y0 = max(0, x0), max(0, y0)
        x1, y1 = min(width - 1, x1), min(height - 1, y1)
        if x1 < x0 or y1 < y0:
            continue
        determinant = (ys[1] - ys[2]) * (xs[0] - xs[2]) + (xs[2] - xs[1]) * (ys[0] - ys[2])
        if abs(float(determinant)) < 1e-9:
            continue
        grid_x, grid_y = np.meshgrid(
            np.arange(x0, x1 + 1) + 0.5, np.arange(y0, y1 + 1) + 0.5
        )
        alpha = ((ys[1] - ys[2]) * (grid_x - xs[2]) + (xs[2] - xs[1]) * (grid_y - ys[2])) / determinant
        beta = ((ys[2] - ys[0]) * (grid_x - xs[2]) + (xs[0] - xs[2]) * (grid_y - ys[2])) / determinant
        gamma = 1.0 - alpha - beta
        inside = (alpha >= 0.0) & (beta >= 0.0) & (gamma >= 0.0)
        if not bool(inside.any()):
            continue
        z_values = alpha * zs[0] + beta * zs[1] + gamma * zs[2]
        window_z = zbuffer[y0 : y1 + 1, x0 : x1 + 1]
        closer = inside & (z_values < window_z)
        if not bool(closer.any()):
            continue
        blended = (
            colors[triangle[0]] * alpha[..., None]
            + colors[triangle[1]] * beta[..., None]
            + colors[triangle[2]] * gamma[..., None]
        )
        window = image[y0 : y1 + 1, x0 : x1 + 1]
        window[closer] = blended[closer].astype(np.uint8)
        window_z[closer] = z_values[closer]
        zbuffer[y0 : y1 + 1, x0 : x1 + 1] = window_z
        image[y0 : y1 + 1, x0 : x1 + 1] = window
    return image


def _render_preview(mesh, path: str) -> str:  # noqa: ANN001
    """Two-view PNG through the sidecar's own numpy renderer.

    Open3D's OffscreenRenderer needs EGL, which is unavailable on Windows, so the mesh vertices are
    splatted with the same code the live preview uses.  Enough to judge the shape; three.js is where
    the real glb gets inspected.
    """
    from recon.render.numpy_splat import NumpySplatRenderer
    from recon.render.scene import CameraRig

    vertices = np.asarray(mesh.vertices, dtype=np.float32)
    colors = np.asarray(mesh.colors, dtype=np.uint8) if mesh.colors is not None else None
    if colors is None or colors.shape[0] != vertices.shape[0]:
        colors = np.full((vertices.shape[0], 3), 190, dtype=np.uint8)

    rig = CameraRig(auto_orbit=False)
    rig.fit(vertices)
    renderer = NumpySplatRenderer()
    width, height = 640, 800
    # A dense TSDF mesh is fine as splatted vertices; a 12-triangle skeleton is not.
    use_rasteriser = mesh.triangle_count <= 20_000
    views = []
    for yaw in (0.8, 2.4):
        rig.set_yaw(yaw)
        pose = rig.pose(0.0)
        if use_rasteriser:
            views.append(_rasterize(mesh, pose, width, height, 60.0))
        else:
            views.append(
                renderer.render(
                    vertices,
                    colors,
                    pose,
                    width,
                    height,
                    60.0,
                    2,
                    (8, 10, 14),
                    "",
                    rig.scene_scale,
                )
            )
    # The renderer works in RGB and cv2 writes BGR.
    cv2.imwrite(path, np.hstack(views)[..., ::-1])
    return path


def _safe_preview(mesh, path: str) -> list[str]:  # noqa: ANN001
    try:
        return [_render_preview(mesh, path)]
    except Exception as exc:  # noqa: BLE001 - rendering is best effort only
        print(f"preview {path} skipped: {type(exc).__name__}: {exc}", file=sys.stderr)
        return []


def _regularize(mesh, keyframes: list[dict], out_dir: Path, stem: str, args):  # noqa: ANN001, ANN202
    """Room skeleton, snapped mesh and baked texture, all derived from the raw TSDF mesh."""
    from recon.reconstruct.manhattan import build_room_mesh, regularize_room, snap_mesh_to_planes

    vertices = np.asarray(mesh.vertices, dtype=np.float32)
    colors = np.asarray(mesh.colors, dtype=np.uint8) if mesh.colors is not None else None
    if colors is None or colors.shape[0] != vertices.shape[0]:
        colors = np.full((vertices.shape[0], 3), 200, dtype=np.uint8)
    scale = float(getattr(mesh, "scale", 0.0)) or float(np.median(np.linalg.norm(vertices, axis=1)))

    written: list[str] = []
    structure = regularize_room(
        vertices,
        colors,
        list(mesh.planes),
        scale=scale,
        distance_ratio=args.plane_snap_ratio,
    )
    walls_mesh = None
    if structure is None:
        print("regularisation skipped: the planes did not agree on three orthogonal axes", file=sys.stderr)
    else:
        walls_mesh = build_room_mesh(structure)
        written.append(export_surface(walls_mesh, str(out_dir / f"{stem}-walls.{args.format}")))
        (out_dir / f"{stem}-structure.json").write_text(
            json.dumps(structure.to_dict(), indent=2), encoding="utf-8"
        )
        print(f"room {structure.dimensions} m, {len(structure.planes)} surfaces")
        if not args.no_snap:
            snapped, moved = snap_mesh_to_planes(mesh, structure, distance_ratio=args.snap_ratio)
            if moved > 0:
                written.append(export_surface(snapped, str(out_dir / f"{stem}-fixed.{args.format}")))
                print(f"snapped {moved} vertices onto the room planes")

    if not args.no_texture and keyframes:
        from recon.output.mesh_export import export_textured_glb
        from recon.output.texture_bake import bake_textures

        atlases = bake_textures(mesh, keyframes, texture_size=args.texture_size)
        if not atlases:
            print("texture bake produced nothing", file=sys.stderr)
        else:
            written.append(export_textured_glb(atlases, str(out_dir / f"{stem}-textured.glb")))
            covered = float(np.mean([item.covered_ratio for item in atlases])) * 100.0
            print(f"texture: {len(atlases)} atlas sheet(s), {covered:.1f}% observed")

    return written, (None if structure is None else structure.to_dict()), walls_mesh


def _run_batch(images: list[np.ndarray], surface: SurfaceConfig):  # noqa: ANN202
    """One VGGT pass over the whole clip, then TSDF.

    This is the mode the sales-tour products use offline: VGGT sees every frame at once, so its poses
    are globally consistent instead of drifting window by window.  Costs more VRAM, no accumulation.
    """
    from recon.reconstruct.geometry import intrinsics_matrix
    from recon.reconstruct.surface import TsdfSurface
    from recon.reconstruct.vggt_window import load_backend

    backend = load_backend()
    try:
        result = backend.infer(images)
    finally:
        backend.close()
    if not result.ok or len(result.poses) != len(images):
        raise SystemExit("vggt batch inference failed")

    fuser = TsdfSurface(
        voxel_ratio=surface.voxel_ratio,
        sdf_trunc_ratio=surface.sdf_trunc_ratio,
        depth_trunc_ratio=surface.depth_trunc_ratio,
        max_integrations=surface.max_integrations,
        keep_clusters=surface.keep_clusters,
        min_cluster_ratio=surface.min_cluster_ratio,
        simplify_triangles=surface.simplify_triangles,
    )
    keyframes: list[dict] = []
    for index, image in enumerate(images):
        height, width = image.shape[:2]
        if result.intrinsics is not None:
            intrinsic = np.asarray(result.intrinsics[index], dtype=np.float32)
        else:
            intrinsic = intrinsics_matrix(None, width, height)
        fuser.integrate(image, result.depths[index], intrinsic, result.poses[index])
        keyframes.append(
            {
                "image": image,
                "depth": np.asarray(result.depths[index], dtype=np.float32),
                "K": intrinsic,
                "pose": np.asarray(result.poses[index], dtype=np.float32),
            }
        )
    return fuser.extract(plane_distance_ratio=surface.plane_distance_ratio), fuser.integrated, keyframes


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--video", required=True)
    parser.add_argument("--out-dir", default="runs/mesh")
    parser.add_argument("--name", default="", help="output stem, defaults to the video name")
    parser.add_argument("--format", default="glb", choices=["glb", "obj", "ply"])
    parser.add_argument("--frames", type=int, default=24, help="max frames to reconstruct")
    parser.add_argument(
        "--interval",
        type=float,
        default=0.25,
        help="seconds between sampled frames (0 = spread evenly over the whole clip)",
    )
    parser.add_argument("--max-long-side", type=int, default=1280, help="downscale above this before VGGT")
    parser.add_argument(
        "--mode",
        default="batch",
        choices=["batch", "window"],
        help="batch = one VGGT pass, globally consistent (offline); window = the live sliding window",
    )
    parser.add_argument("--window", type=int, default=6)
    parser.add_argument("--stride", type=int, default=2, help="depth stride for the preview cloud")
    parser.add_argument("--voxel-ratio", type=float, default=0.010)
    parser.add_argument("--sdf-trunc-ratio", type=float, default=0.040)
    parser.add_argument("--plane-distance-ratio", type=float, default=0.02)
    parser.add_argument("--simplify", type=int, default=0, help="target triangle count, 0 = keep all")
    parser.add_argument("--no-preview", action="store_true", help="skip the offscreen PNG render")
    parser.add_argument(
        "--no-regularize",
        action="store_true",
        help="keep only the raw TSDF mesh, skip the Manhattan wall/floor/ceiling rebuild",
    )
    parser.add_argument(
        "--plane-snap-ratio",
        type=float,
        default=0.01,
        help="distance (as a ratio of the scene depth) within which vertices belong to one plane",
    )
    parser.add_argument("--no-snap", action="store_true", help="skip pulling vertices onto the planes")
    parser.add_argument(
        "--snap-ratio",
        type=float,
        default=0.03,
        help="how far a vertex may move to reach its plane, as a ratio of the scene depth",
    )
    parser.add_argument("--no-texture", action="store_true", help="skip the multi-view texture bake")
    parser.add_argument("--texture-size", type=int, default=1024, help="texture atlas edge in pixels")
    args = parser.parse_args()

    os.environ.setdefault("HF_HUB_OFFLINE", "1")

    started = time.perf_counter()
    frames, interval, width, height = _sample(args.video, args.frames, args.max_long_side, args.interval)
    print(f"sampled {len(frames)} frames {width}x{height} every {interval:.2f}s from {args.video}")

    surface = SurfaceConfig(
        enabled=True,
        voxel_ratio=args.voxel_ratio,
        sdf_trunc_ratio=args.sdf_trunc_ratio,
        plane_distance_ratio=args.plane_distance_ratio,
        simplify_triangles=max(0, args.simplify),
        export_format=args.format,
    )
    cfg = ReconstructorConfig(kind="vggt_window", window=args.window, depth_stride=args.stride, surface=surface)

    points = 0
    keyframes: list[dict] = []
    if args.mode == "batch":
        print(f"batch mode: one VGGT pass over all {len(frames)} frames")
        mesh, integrations, keyframes = _run_batch(frames, surface)
    else:
        recon = create_reconstructor(cfg)
        recon.init(None, width, height)
        try:
            for index, image in enumerate(frames):
                update = recon.add_keyframe(
                    Frame(image=image, pts=int(index * interval * 1000), recv_time=index * interval, source_id="file")
                )
                note = "" if update is None else update.note
                print(f"  [{index + 1}/{len(frames)}] state={None if update is None else update.tracking} {note}")

            mesh = recon.snapshot_mesh(plane_distance_ratio=surface.plane_distance_ratio)
            integrations = int(getattr(recon, "surface_integrations", 0))
            points = int(recon.snapshot()[0].shape[0])
            keyframes = recon.snapshot_keyframes()
        finally:
            recon.close()

    if mesh is None or mesh.triangle_count == 0:
        print("no surface: the TSDF stayed empty (no usable depth, or no parallax)", file=sys.stderr)
        return 2

    out_dir = Path(args.out_dir)
    stem = args.name or Path(args.video).stem
    path = export_surface(mesh, str(out_dir / f"{stem}.{args.format}"))
    derived: list[str] = []
    structure = None
    walls_mesh = None
    if not args.no_regularize:
        derived, structure, walls_mesh = _regularize(mesh, keyframes, out_dir, stem, args)

    previews: list[str] = []
    if not args.no_preview:
        previews.extend(_safe_preview(mesh, str(out_dir / f"{stem}.png")))
        if walls_mesh is not None:
            previews.extend(_safe_preview(walls_mesh, str(out_dir / f"{stem}-walls.png")))
    elapsed = time.perf_counter() - started
    summary = {
        "mesh": path,
        "derived": derived,
        "dimensions": None if structure is None else structure["dimensions"],
        "surfaces": None if structure is None else len(structure["planes"]),
        "previews": previews,
        "vertices": mesh.vertex_count,
        "triangles": mesh.triangle_count,
        "planes": len(mesh.planes),
        "topPlanes": mesh.planes[:5],
        "points": points,
        "tsdfIntegrations": integrations,
        "elapsedS": round(elapsed, 1),
    }
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
