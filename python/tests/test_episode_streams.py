"""Decodes the streams the Java encoder tests wrote and compares them with the reference frames.

Run ``./gradlew encoderTest`` first, then ``python -m pytest python/tests/test_episode_streams.py``
(or run this file directly).
"""

from pathlib import Path

import numpy as np

from opencrafter.episode import ArrayStream

RUN = Path(__file__).resolve().parents[2] / "build" / "encoder-test-run"
STREAMS = RUN / "streams"
EPISODE = RUN / "episode"
W, H, FRAMES = 37, 11, 3


def _reference(path: Path, channels: int) -> np.ndarray:
    return np.fromfile(path, dtype="<f4").reshape(H, W, channels)


def _flow(frame: int) -> np.ndarray:
    return _reference(STREAMS / f"flow-{frame}.f32", 2)


def _depth(frame: int) -> np.ndarray:
    return _reference(STREAMS / f"depth-{frame}.f32", 1)


def _scene_flow(frame: int) -> np.ndarray:
    return _reference(EPISODE / f"scene_flow-{frame}.f32", 3)


def _mask(frame: int) -> np.ndarray:
    return np.fromfile(STREAMS / f"mask-{frame}.u8", dtype=np.uint8).reshape(H, W, 1).astype(bool)


def _as_half(values: np.ndarray) -> np.ndarray:
    return values.astype(np.float16).astype(np.float32)


def test_f32_is_exact():
    with ArrayStream(STREAMS / "f32.ocs") as stream:
        assert len(stream) == FRAMES
        for f in range(FRAMES):
            assert np.array_equal(stream[f], _flow(f))


def test_f16_is_half_precision():
    with ArrayStream(STREAMS / "f16.ocs") as stream:
        for f in range(FRAMES):
            assert np.array_equal(stream[f], _as_half(_flow(f)))


def test_q16_is_sixteenth_pixel():
    with ArrayStream(STREAMS / "q16.ocs") as stream:
        for f in range(FRAMES):
            assert np.abs(stream[f] - _flow(f)).max() <= 0.5 / 16 + 1e-6


def test_bits():
    with ArrayStream(STREAMS / "bits.ocs") as stream:
        for f in range(FRAMES):
            assert np.array_equal(stream[f], _mask(f))


def test_depth_keeps_inf_and_zero():
    for name, expected in (("depth-f32.ocs", _depth), ("depth-f16.ocs", lambda f: _as_half(_depth(f)))):
        with ArrayStream(STREAMS / name) as stream:
            for f in range(FRAMES):
                depth, reference = stream[f], _depth(f)
                assert depth.shape == (H, W, 1) and depth.dtype == np.float32
                assert np.isposinf(reference).any() and (reference == 0).any()
                assert np.array_equal(np.isposinf(depth), np.isposinf(reference)), name
                assert np.array_equal(depth == 0, reference == 0), name
                assert not np.signbit(depth[reference == 0]).any(), name
                assert np.array_equal(depth, expected(f)), name


def test_episode_writer_streams():
    names = ("optical_flow", "scene_flow", "depth", "flow_occluded")
    streams = {name: ArrayStream(EPISODE / f"{name}.ocs") for name in names}
    try:
        assert [streams[name].header["name"] for name in names] == list(names)
        for f in range(FRAMES):
            assert np.array_equal(streams["optical_flow"][f], _as_half(_flow(f)))
            assert np.array_equal(streams["scene_flow"][f], _as_half(_scene_flow(f)))
            assert np.array_equal(streams["depth"][f], _as_half(_depth(f)))
            assert np.array_equal(streams["flow_occluded"][f], _mask(f))
    finally:
        for s in streams.values():
            s.close()


if __name__ == "__main__":
    for test in (test_f32_is_exact, test_f16_is_half_precision, test_q16_is_sixteenth_pixel, test_bits,
                 test_depth_keeps_inf_and_zero, test_episode_writer_streams):
        test()
        print("ok", test.__name__)
