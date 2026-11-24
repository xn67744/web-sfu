from pathlib import Path

import numpy as np
from recon.config import ModeConfig
from recon.reconstruct.offline_dump import (
    dump_frames,
    export_ply,
    make_walkthrough_video,
    write_colmap,
)


def test_sample_video_dump_and_colmap(tmp_path: Path):
    video = tmp_path / "walk.mp4"
    make_walkthrough_video(str(video), seconds=2.0, fps=12, size=(320, 180))
    assert video.is_file() and video.stat().st_size > 0

    result = dump_frames(str(video), str(tmp_path / "out"), mode=ModeConfig(fps_max=6, blur_var_min=1.0, min_motion=0.5))
    assert result.frames > 0
    assert result.accepted > 0
    assert (tmp_path / "out" / "dump.json").is_file()
    assert any((tmp_path / "out" / "keyframes").glob("*.jpg"))

    colmap = write_colmap(str(tmp_path / "out"), result.width or 320, result.height or 180)
    assert (colmap / "cameras.txt").is_file()
    assert "PINHOLE" in (colmap / "cameras.txt").read_text(encoding="utf-8")


def test_export_ply(tmp_path: Path):
    points = np.array([[0, 0, 0], [1, 1, 1]], dtype=np.float32)
    colors = np.array([[255, 0, 0], [0, 255, 0]], dtype=np.uint8)
    path = export_ply(points, colors, str(tmp_path / "scene.ply"))
    data = Path(path).read_bytes()
    assert data.startswith(b"ply\n")
    assert b"element vertex 2" in data
    assert len(data) > 100
