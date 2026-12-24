"""Pure-Python unit tests for ArrayStream, Episode, EncodedDataset, and flowviz resource hygiene."""

from __future__ import annotations

import json
import struct
from pathlib import Path
from typing import Any

import numpy as np
import pytest

from opencrafter import EncodedDataset, Episode, EpisodeFrame
from opencrafter.episode import ArrayStream
from opencrafter.replay import FrameWindow, collate_numpy

zstandard = pytest.importorskip("zstandard")


def _encode_ocs(path: Path, name: str, frames: list[np.ndarray], *, encoding: str, scale: float | None = None) -> None:
    """Writes a valid OCSTREAM1 .ocs file matching Java ArrayStreamWriter."""
    h, w, c = frames[0].shape
    header: dict[str, Any] = {
        "name": name,
        "width": w,
        "height": h,
        "channels": c,
        "encoding": encoding,
    }
    if scale is not None:
        header["scale"] = scale
    header_bytes = json.dumps(header).encode("utf-8")
    comp = zstandard.ZstdCompressor(level=1)

    with path.open("wb") as f:
        f.write(b"OCSTREAM1\n")
        f.write(struct.pack(">I", len(header_bytes)))
        f.write(header_bytes)
        offsets: list[int] = []
        for arr in frames:
            offsets.append(f.tell())
            if encoding == "bits":
                packed = np.packbits(arr.astype(np.uint8).reshape(-1)).tobytes()
            else:
                if encoding == "f16-delta":
                    raw_u = arr.astype("<f2").view("<u2")
                    size = 2
                elif encoding == "f32-delta":
                    raw_u = arr.astype("<f4").view("<u4")
                    size = 4
                elif encoding == "q16-delta":
                    assert scale is not None
                    q = np.clip(np.round(arr * scale), -32767, 32767).astype("<i2")
                    raw_u = q.view("<u2")
                    size = 2
                else:
                    raise AssertionError(encoding)
                # (H, W, C) -> (C, H, W), row deltas mod 2^bits, then byte planes (C, size, H*W)
                chw = np.ascontiguousarray(raw_u.transpose(2, 0, 1))
                deltas = np.empty_like(chw)
                deltas[:, :, 0] = chw[:, :, 0]
                deltas[:, :, 1:] = chw[:, :, 1:] - chw[:, :, :-1]
                byte_view = deltas.reshape(c, h * w).view(np.uint8).reshape(c, h * w, size)
                packed = np.ascontiguousarray(byte_view.transpose(0, 2, 1)).tobytes()
            compressed = comp.compress(packed)
            f.write(struct.pack(">I", len(compressed)))
            f.write(compressed)
        index_offset = f.tell()
        for off in offsets:
            f.write(struct.pack(">Q", off))
        f.write(struct.pack(">IQ", len(offsets), index_offset))
        f.write(b"OCSINDEX")


def _make_synthetic_episode(ep_dir: Path, *, num_frames: int = 5, width: int = 8, height: int = 6) -> None:
    ep_dir.mkdir(parents=True, exist_ok=True)
    info = {
        "name": ep_dir.name,
        "frames": num_frames,
        "config": {
            "fps": 20.0,
            "width": width,
            "height": height,
            "streams": ["optical_flow", "depth", "flow_occluded"],
            "rgb": {"file": "rgb.mkv"},
        },
    }
    (ep_dir / "episode.json").write_text(json.dumps(info), encoding="utf-8")

    flows = [np.full((height, width, 2), float(i) + 0.5, dtype=np.float32) for i in range(num_frames)]
    depths = []
    for i in range(num_frames):
        d = np.full((height, width, 1), float(i + 1), dtype=np.float32)
        d[0, 0, 0] = np.inf
        d[0, 1, 0] = 0.0
        depths.append(d)
    occs = [np.zeros((height, width, 1), dtype=np.bool_) for _ in range(num_frames)]
    occs[0][0, 0, 0] = True

    _encode_ocs(ep_dir / "optical_flow.ocs", "optical_flow", flows, encoding="f16-delta")
    _encode_ocs(ep_dir / "depth.ocs", "depth", depths, encoding="f32-delta")
    _encode_ocs(ep_dir / "flow_occluded.ocs", "flow_occluded", occs, encoding="bits")

    comp = zstandard.ZstdCompressor(level=1)
    lines = "\n".join(json.dumps({"frame_index": i, "tick": i * 2}) for i in range(num_frames)) + "\n"
    (ep_dir / "frames.jsonl.zst").write_bytes(comp.compress(lines.encode("utf-8")))


def test_array_stream_context_manager_and_encodings(tmp_path: Path):
    f1 = np.arange(4 * 5 * 2, dtype=np.float32).reshape(4, 5, 2) / 4.0
    p_q16 = tmp_path / "q16.ocs"
    _encode_ocs(p_q16, "optical_flow", [f1], encoding="q16-delta", scale=16.0)
    with ArrayStream(p_q16) as stream:
        assert len(stream) == 1
        assert not stream.closed
        assert np.allclose(stream[0], f1, atol=1.0 / 16.0)
        assert np.allclose(stream[-1], f1, atol=1.0 / 16.0)
        with pytest.raises(IndexError):
            _ = stream[1]
    assert stream.closed

    bad = tmp_path / "bad.ocs"
    bad.write_bytes(b"NOT_AN_OCS")
    with pytest.raises(ValueError, match="not an open-crafter array stream"):
        ArrayStream(bad)


def test_episode_context_manager_iteration_and_ffmpeg_checks(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    ep_dir = tmp_path / "ep-01"
    _make_synthetic_episode(ep_dir, num_frames=4, width=8, height=6)

    with Episode(ep_dir) as ep:
        assert ep.episode_id == "ep-01"
        assert ep.fps == 20.0
        assert (ep.width, ep.height) == (8, 6)
        assert ep.available_streams == ("optical_flow", "depth", "flow_occluded")
        assert len(ep) == 4

        opened = ep.stream("depth")
        assert not opened.closed

        frames = list(ep)
        assert len(frames) == 4
        assert all(isinstance(f, EpisodeFrame) for f in frames)
        assert frames[0]["optical_flow"].shape == (6, 8, 2)
        assert np.isposinf(frames[0]["depth"][0, 0, 0])
        assert frames[0]["depth"][0, 1, 0] == 0.0
        assert bool(frames[0]["flow_occluded"][0, 0, 0]) is True
        assert frames[2].meta == {"frame_index": 2, "tick": 4}
        d = frames[0].as_dict(channels_first=True, include_meta=False)
        assert d["optical_flow"].shape == (2, 6, 8)
        assert "meta" not in d
    # Streams opened via ep.stream() are closed on Episode.__exit__
    assert opened.closed

    # Missing ffmpeg check
    monkeypatch.setattr("shutil.which", lambda name: None)
    with Episode(ep_dir) as ep:
        with pytest.raises(RuntimeError, match="ffmpeg is needed"):
            list(ep.rgb_frames())


def test_encoded_dataset_windowing_sharding_and_batches(tmp_path: Path):
    for i in range(3):
        _make_synthetic_episode(tmp_path / f"ep-{i}", num_frames=5, width=8, height=6)

    ds = EncodedDataset(
        tmp_path,
        streams=("optical_flow", "depth"),
        window_size=3,
        window_stride=2,
        channels_first=True,
    )
    assert len(ds.episodes) == 3
    assert ds.stream_schema() == (("optical_flow", "depth"), 6, 8)

    windows = list(ds)
    assert len(windows) == 6  # 2 windows per 5-frame episode * 3 episodes
    assert all(isinstance(w, FrameWindow) for w in windows)
    assert windows[0]["optical_flow"].shape == (3, 2, 6, 8)
    assert windows[0]["depth"].shape == (3, 1, 6, 8)

    batches = list(ds.iter_batches(batch_size=4))
    assert [b["optical_flow"].shape for b in batches] == [(4, 3, 2, 6, 8), (2, 3, 2, 6, 8)]

    s0 = ds.shard(0, 2)
    s1 = ds.shard(1, 2)
    ids0 = {w.episode_id for w in s0}
    ids1 = {w.episode_id for w in s1}
    assert ids0.isdisjoint(ids1)
    assert ids0 | ids1 == {"ep-0", "ep-1", "ep-2"}

    # Plain dict mode + collate_numpy
    dict_ds = EncodedDataset(tmp_path, streams=("optical_flow",), as_dict=True, include_meta=False)
    samples = list(dict_ds)
    assert len(samples) == 15
    assert "meta" not in samples[0]
    batch = collate_numpy(samples[:3])
    assert batch["optical_flow"].shape == (3, 6, 8, 2)


def test_flowviz_closes_streams_on_error(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    from opencrafter import flowviz

    ep_dir = tmp_path / "ep-viz"
    _make_synthetic_episode(ep_dir, num_frames=2, width=8, height=6)

    opened_streams: list[ArrayStream] = []
    orig_stream = Episode.stream

    def tracking_stream(self: Episode, name: str) -> ArrayStream:
        s = orig_stream(self, name)
        opened_streams.append(s)
        return s

    monkeypatch.setattr(Episode, "stream", tracking_stream)
    monkeypatch.setattr("shutil.which", lambda name: "/usr/bin/ffmpeg")
    monkeypatch.setattr(flowviz, "_video_encoder", lambda: ["-c:v", "libx264"])

    def failing_popen(*args: Any, **kwargs: Any):
        raise RuntimeError("boom popen")

    monkeypatch.setattr("subprocess.Popen", failing_popen)
    with pytest.raises(RuntimeError, match="boom popen"):
        flowviz.render(ep_dir, tmp_path / "out.mp4")

    assert len(opened_streams) >= 1
    assert all(s.closed for s in opened_streams)


def test_episode_len_stats_frames_null_video_and_stderr_drain(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    ep_dir = tmp_path / "ep-stats"
    ep_dir.mkdir()
    info = {
        "name": "ep-stats",
        "stats": {"frames": 42},
        "config": {
            "fps": 20.0,
            "width": 2,
            "height": 2,
            "rgb": {"file": None},
        },
    }
    (ep_dir / "episode.json").write_text(json.dumps(info), encoding="utf-8")
    (ep_dir / "rgb.mkv").write_bytes(b"fake-video")

    with Episode(ep_dir) as ep:
        assert len(ep) == 42
        assert ep.video == ep_dir / "rgb.mkv"

    # Verify rgb_frames drains >64 KiB of stderr without deadlocking and reports error cleanly.
    import subprocess as sp
    import sys

    script = (
        "import sys; "
        "sys.stderr.buffer.write(b'E' * (128 * 1024)); sys.stderr.buffer.flush(); "
        "sys.stdout.buffer.write(bytes(2 * 2 * 3)); sys.stdout.buffer.flush(); "
        "sys.exit(1)"
    )
    real_popen = sp.Popen

    def fake_popen(cmd: Any, **kwargs: Any):
        return real_popen([sys.executable, "-c", script], **kwargs)

    monkeypatch.setattr("shutil.which", lambda name: "/usr/bin/ffmpeg")
    monkeypatch.setattr("subprocess.Popen", fake_popen)
    with Episode(ep_dir) as ep:
        gen = ep.rgb_frames()
        first = next(gen)
        assert first.shape == (2, 2, 3)
        with pytest.raises(RuntimeError, match="ffmpeg failed decoding"):
            next(gen)


def test_encoded_dataset_include_meta_override_in_adapters(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    import sys
    import types

    ep_dir = tmp_path / "ep-meta"
    _make_synthetic_episode(ep_dir, num_frames=3, width=4, height=3)

    # Install lightweight fake torch/tf/hf modules
    class _FakeTensor:
        def __init__(self, arr: np.ndarray):
            self.arr = arr

    torch_mod = types.ModuleType("torch")
    torch_mod.from_numpy = lambda arr: _FakeTensor(arr)
    torch_mod.distributed = types.SimpleNamespace(is_available=lambda: False, is_initialized=lambda: False)
    utils_mod = types.ModuleType("torch.utils")
    data_mod = types.ModuleType("torch.utils.data")

    class _IterableDataset:
        pass

    data_mod.IterableDataset = _IterableDataset
    data_mod.get_worker_info = lambda: None
    utils_mod.data = data_mod
    torch_mod.utils = utils_mod
    monkeypatch.setitem(sys.modules, "torch", torch_mod)
    monkeypatch.setitem(sys.modules, "torch.utils", utils_mod)
    monkeypatch.setitem(sys.modules, "torch.utils.data", data_mod)

    tf_mod = types.ModuleType("tensorflow")
    tf_mod.uint8 = "uint8"
    tf_mod.float32 = "float32"
    tf_mod.bool = "bool"
    tf_mod.string = "string"
    tf_mod.TensorSpec = lambda shape, dtype: {"shape": shape, "dtype": dtype}
    tf_mod.data = types.SimpleNamespace(
        Dataset=types.SimpleNamespace(from_generator=lambda gen, output_signature: list(gen()))
    )
    monkeypatch.setitem(sys.modules, "tensorflow", tf_mod)

    hf_mod = types.ModuleType("datasets")
    hf_mod.IterableDataset = types.SimpleNamespace(from_generator=lambda gen: list(gen()))
    monkeypatch.setitem(sys.modules, "datasets", hf_mod)

    ds = EncodedDataset(ep_dir, streams=("optical_flow",), include_meta=False, as_dict=True)
    # Overriding include_meta=True on adapters must actually load frames.jsonl.zst metadata!
    torch_rows = list(ds.to_torch(include_meta=True))
    assert torch_rows[0]["meta"] == {"frame_index": 0, "tick": 0}

    tf_rows = list(ds.to_tf_dataset(include_meta=True))
    assert json.loads(tf_rows[1]["meta_json"]) == {"frame_index": 1, "tick": 2}

    hf_rows = list(ds.to_hf_dataset(include_meta=True))
    assert hf_rows[2]["meta"] == {"frame_index": 2, "tick": 4}
