import numpy as np
import pytest
from recon.output.protocol import (
    HEADER_SIZE,
    POINT_SIZE,
    PointChunk,
    ProtocolError,
    chunk_bounds,
    decode_chunk,
    encode_chunk,
)


def _chunk(n=500):
    rng = np.random.default_rng(3)
    points = rng.uniform(-3, 3, size=(n, 3)).astype(np.float32)
    colors = rng.integers(0, 256, size=(n, 3), dtype=np.uint8)
    origin, scale = chunk_bounds(points)
    return PointChunk(seq=7, chunk_id=2, origin=tuple(origin), scale=scale, points=points, colors=colors)


def test_roundtrip_within_quantisation_error():
    chunk = _chunk()
    data = encode_chunk(chunk)
    assert len(data) == HEADER_SIZE + len(chunk) * POINT_SIZE
    decoded = decode_chunk(data)
    assert decoded.seq == chunk.seq
    assert decoded.chunk_id == chunk.chunk_id
    assert len(decoded) == len(chunk)
    error = np.abs(decoded.points - chunk.points).max()
    assert error <= chunk.scale + 1e-5
    assert np.array_equal(decoded.colors, chunk.colors)


def test_empty_chunk_roundtrip():
    empty = PointChunk(seq=1, chunk_id=0, origin=(0.0, 0.0, 0.0), scale=0.01, points=np.zeros((0, 3)), colors=np.zeros((0, 3), np.uint8))
    decoded = decode_chunk(encode_chunk(empty))
    assert len(decoded) == 0


def test_bad_magic_rejected():
    data = bytearray(encode_chunk(_chunk(4)))
    data[0:4] = b"XXXX"
    with pytest.raises(ProtocolError):
        decode_chunk(bytes(data))


def test_truncated_body_rejected():
    data = encode_chunk(_chunk(10))
    with pytest.raises(ProtocolError):
        decode_chunk(data[:-3])


def test_chunk_bounds_fit_int16():
    points = np.array([[0, 0, 0], [100, -50, 25]], dtype=np.float32)
    origin, scale = chunk_bounds(points)
    local = (points - origin) / scale
    assert np.abs(local).max() <= 32767
