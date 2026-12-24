"""Reads pre-encoded episode directories written by the recording encoder.

An episode folder holds:

- ``episode.json``      what was replayed and how (written last: its presence means complete)
- ``rgb.mkv``           the RGB video (decode with any video library, e.g. PyAV or imageio-ffmpeg)
- ``optical_flow.ocs``  optical flow, float pixels (+x right, +y down), on the previous frame's grid
- ``scene_flow.ocs``    scene flow on the same grid: the surface point's own 3D motion in blocks, in
                        the previous camera's axes (x right, y down, z forward; still terrain = 0);
                        HUD pixels hold (dx, dy, 0) in pixels
- ``depth.ocs``         planar view depth of this frame in blocks (``inf`` = nothing rendered, e.g.
                        sky; ``0`` = HUD)
- ``flow_occluded.ocs`` occlusion mask of both flows (True = ignore that pixel's flow)
- ``frames.jsonl.zst``  one JSON object per frame: camera, ticks, sensors, the recorded client's
                        input since the previous frame (``replay``), interaction events, ...

Only the streams the episode was encoded with are there. ``.ocs`` streams are random access::

    with Episode("datasets/2026-08-29_10-43-24_Noth1ngLeft-...") as ep:
        flow = ep.stream("optical_flow")[42]  # (H, W, 2) float32
        depth = ep.stream("depth")[42]        # (H, W, 1) float32
        for frame in ep:
            rgb, meta = frame["rgb"], frame.meta
"""

from __future__ import annotations

import contextlib
import io
import json
import logging
import random
import shutil
import struct
import subprocess
import threading
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Iterator, Literal, Sequence

import numpy as np

from .replay.config import VALID_STREAMS, coerce_paths
from .replay.models import FrameWindow, build_window, transpose_array_channels, transpose_item

__all__ = ["ArrayStream", "EncodedDataset", "Episode", "EpisodeFrame"]

_LOGGER = logging.getLogger(__name__)
_MAGIC = b"OCSTREAM1\n"
_INDEX_MAGIC = b"OCSINDEX"
_OCS_STREAM_ORDER = ("optical_flow", "scene_flow", "depth", "flow_occluded")


def _zstd():
    try:
        import zstandard
    except ImportError as e:  # pragma: no cover - depends on the environment
        raise ImportError('reading episodes needs zstandard: pip install "opencrafter[episodes]"') from e
    return zstandard


class ArrayStream:
    """One ``.ocs`` stream: ``len(stream)`` frames, ``stream[i]`` decodes frame i to numpy.

    Float encodings decode to float32 (``inf`` and ``0`` exactly as stored), ``bits`` to bool.
    Supports the context-manager protocol (``with ep.stream("optical_flow") as flow:``).
    """

    def __init__(self, path: str | Path):
        self.path = Path(path)
        self._file = open(self.path, "rb")
        try:
            if self._file.read(len(_MAGIC)) != _MAGIC:
                raise ValueError(f"{self.path} is not an open-crafter array stream")
            (header_length,) = struct.unpack(">I", self._file.read(4))
            self.header = json.loads(self._file.read(header_length))
            self._file.seek(-(4 + 8 + len(_INDEX_MAGIC)), io.SEEK_END)
            frames, index_offset = struct.unpack(">IQ", self._file.read(12))
            if self._file.read(len(_INDEX_MAGIC)) != _INDEX_MAGIC:
                raise ValueError(f"{self.path} has no index (unfinished?)")
            self._file.seek(index_offset)
            self._offsets = np.frombuffer(self._file.read(8 * frames), dtype=">u8")
            self._decompressor = _zstd().ZstdDecompressor()
            self.width = int(self.header["width"])
            self.height = int(self.header["height"])
            self.channels = int(self.header["channels"])
        except BaseException:
            self._file.close()
            raise

    def __len__(self) -> int:
        return len(self._offsets)

    def __getitem__(self, index: int) -> np.ndarray:
        if index < 0:
            index += len(self)
        if not (0 <= index < len(self)):
            raise IndexError(f"frame index {index} out of range for length {len(self)}")
        self._file.seek(int(self._offsets[index]))
        (length,) = struct.unpack(">I", self._file.read(4))
        packed = self._decompressor.decompress(self._file.read(length))
        return self._decode(packed)

    def __iter__(self) -> Iterator[np.ndarray]:
        for i in range(len(self)):
            yield self[i]

    def _decode(self, packed: bytes) -> np.ndarray:
        h, w, c = self.height, self.width, self.channels
        raw = np.frombuffer(packed, dtype=np.uint8)
        encoding = self.header["encoding"]
        if encoding == "bits":
            return np.unpackbits(raw)[: h * w * c].astype(bool).reshape(h, w, c)
        size = {"f16-delta": 2, "q16-delta": 2, "f32-delta": 4}[encoding]
        utype = np.dtype("<u2") if size == 2 else np.dtype("<u4")
        # Byte planes -> per-channel planes of row deltas -> running sum along each row (mod 2^bits).
        deltas = raw.reshape(c, size, h * w).transpose(0, 2, 1).copy().view(utype).reshape(c, h, w)
        values = np.cumsum(deltas, axis=2, dtype=utype).transpose(1, 2, 0)
        if encoding == "f16-delta":
            return values.view("<f2").astype(np.float32)
        if encoding == "f32-delta":
            return values.view("<f4")
        return values.view("<i2").astype(np.float32) / self.header["scale"]

    @property
    def closed(self) -> bool:
        return self._file.closed

    def close(self) -> None:
        if not self._file.closed:
            self._file.close()

    def __enter__(self) -> ArrayStream:
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()


@dataclass
class EpisodeFrame:
    """One synchronized frame read from an encoded episode directory on disk."""

    index: int
    streams: dict[str, np.ndarray]
    meta: dict[str, Any]
    episode_id: str

    def __getitem__(self, name: str) -> np.ndarray:
        return self.streams[name]

    def __contains__(self, name: str) -> bool:
        return name in self.streams

    def as_dict(self, *, channels_first: bool = False, include_meta: bool = True) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for name, array in self.streams.items():
            out[name] = transpose_array_channels(array, to_channels_first=True) if channels_first else array
        out["frame_index"] = self.index
        out["episode_id"] = self.episode_id
        if include_meta:
            out["meta"] = self.meta
        return out


class Episode:
    """An encoded episode folder on disk.

    Usable as a context manager (``with Episode(path) as ep:``) and iterable (``for frame in ep:``).
    """

    def __init__(self, path: str | Path):
        self.path = Path(path)
        summary = self.path / "episode.json"
        if not summary.exists():
            raise FileNotFoundError(f"{self.path} is not a finished episode (no episode.json)")
        self.info: dict[str, Any] = json.loads(summary.read_text(encoding="utf-8"))
        self._open_streams: list[ArrayStream] = []
        self._closed = False

    @property
    def episode_id(self) -> str:
        return str(self.info.get("name") or self.path.name)

    @property
    def fps(self) -> float:
        return float(self.info["config"]["fps"])

    @property
    def width(self) -> int:
        return int(self.info["config"]["width"])

    @property
    def height(self) -> int:
        return int(self.info["config"]["height"])

    @property
    def video(self) -> Path:
        rgb_cfg = self.info.get("config", {}).get("rgb") or {}
        return self.path / (rgb_cfg.get("file") or "rgb.mkv")

    @property
    def available_streams(self) -> tuple[str, ...]:
        """Streams physically present in this episode folder, in canonical order."""
        found: list[str] = []
        if self.video.is_file():
            found.append("rgb")
        for name in _OCS_STREAM_ORDER:
            if (self.path / f"{name}.ocs").is_file():
                found.append(name)
        return tuple(found)

    def __len__(self) -> int:
        if "frames" in self.info and self.info["frames"] is not None:
            return int(self.info["frames"])
        stats = self.info.get("stats")
        if isinstance(stats, dict) and stats.get("frames") is not None:
            return int(stats["frames"])
        for name in _OCS_STREAM_ORDER:
            ocs = self.path / f"{name}.ocs"
            if ocs.is_file():
                with ArrayStream(ocs) as stream:
                    return len(stream)
        meta_file = self.path / "frames.jsonl.zst"
        if meta_file.is_file():
            return sum(1 for _ in self.frames())
        return 0

    def stream(self, name: str) -> ArrayStream:
        """``optical_flow``, ``scene_flow``, ``depth`` or ``flow_occluded`` (as encoded)."""
        arr_stream = ArrayStream(self.path / f"{name}.ocs")
        self._open_streams.append(arr_stream)
        return arr_stream

    def frames(self) -> Iterator[dict[str, Any]]:
        """Per-frame metadata, in frame order."""
        with open(self.path / "frames.jsonl.zst", "rb") as raw:
            with _zstd().ZstdDecompressor().stream_reader(raw) as decompressed:
                reader = io.TextIOWrapper(decompressed, encoding="utf-8")
                for line in reader:
                    line = line.strip()
                    if line:
                        yield json.loads(line)

    def iter_frames(
        self,
        streams: Sequence[str] | None = None,
        *,
        include_meta: bool = True,
        max_frames: int | None = None,
    ) -> Iterator[EpisodeFrame]:
        """Yields synchronized ``EpisodeFrame`` objects across requested streams and metadata."""
        requested = tuple(self.available_streams if streams is None else streams)
        for name in requested:
            if name not in VALID_STREAMS:
                raise ValueError(f"unknown stream {name!r}; valid: {VALID_STREAMS}")
            if name == "rgb" and not self.video.is_file():
                raise FileNotFoundError(f"RGB video missing in episode {self.path}: {self.video}")
            if name != "rgb" and not (self.path / f"{name}.ocs").is_file():
                raise FileNotFoundError(f"stream {name!r} missing in episode {self.path}")

        wants_rgb = "rgb" in requested
        ocs_names = [name for name in requested if name != "rgb"]
        meta_path = self.path / "frames.jsonl.zst"
        has_meta = include_meta and meta_path.is_file()

        with contextlib.ExitStack() as stack:
            ocs_streams = {name: stack.enter_context(ArrayStream(self.path / f"{name}.ocs")) for name in ocs_names}
            rgb_iter: Iterator[np.ndarray] | None = None
            if wants_rgb:
                rgb_gen = self.rgb_frames()
                stack.callback(rgb_gen.close)
                rgb_iter = rgb_gen
            meta_iter: Iterator[dict[str, Any]] | None = None
            if has_meta:
                meta_gen = self.frames()
                stack.callback(meta_gen.close)
                meta_iter = meta_gen

            ocs_limit = min((len(s) for s in ocs_streams.values()), default=None)
            index = 0
            while max_frames is None or index < max_frames:
                if ocs_limit is not None and index >= ocs_limit:
                    break
                frame_streams: dict[str, np.ndarray] = {}
                if rgb_iter is not None:
                    try:
                        frame_streams["rgb"] = next(rgb_iter)
                    except StopIteration:
                        break
                for name, stream in ocs_streams.items():
                    frame_streams[name] = stream[index]
                if meta_iter is not None:
                    try:
                        meta = next(meta_iter)
                    except StopIteration:
                        if not wants_rgb and not ocs_streams:
                            break
                        meta = {}
                else:
                    meta = {}
                if not wants_rgb and not ocs_streams and not has_meta:
                    break
                yield EpisodeFrame(index=index, streams=frame_streams, meta=meta, episode_id=self.episode_id)
                index += 1

    def __iter__(self) -> Iterator[EpisodeFrame]:
        return self.iter_frames()

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        for arr_stream in self._open_streams:
            arr_stream.close()
        self._open_streams.clear()

    def __enter__(self) -> Episode:
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()

    @classmethod
    def from_packets(
        cls,
        recording: str | Path,
        profile: str | Path,
        *,
        config: Any = None,
        gpu: str | int | None = None,
        preprocess: Any = None,
        max_frames: int | None = None,
        launch_spec: str | Path | None = None,
        project_dir: str | Path | None = None,
        work_dir: str | Path | None = None,
        translation_cache_dir: str | Path | None = None,
    ):
        """Renders a packet recording on the fly (default CPU, using an accessible iGPU if present)
        and returns a ``RenderedEpisode``.

        Use as a context manager (``with Episode.from_packets(...) as ep:``) so the headless worker
        exits cleanly once iteration finishes or stops early. For multi-recording datasets, filtering
        and dataloaders, use ``opencrafter.replay.PacketDataset``.
        """
        from .replay.worker import ReplayWorker

        worker = ReplayWorker(
            profile,
            config,
            gpu=gpu,
            preprocess=preprocess,
            launch_spec=launch_spec,
            project_dir=project_dir,
            work_dir=work_dir,
            translation_cache_dir=translation_cache_dir,
        )
        return worker.replay(recording, max_frames=max_frames, owns_worker=True)

    def rgb_frames(self) -> Iterator[np.ndarray]:
        """Decodes the video with ffmpeg: (H, W, 3) uint8 frames, in frame order.

        The video is stored as full-range BT.709 YUV and tagged so; decoders that ignore the tags
        (BT.601 limited range is a common default) get wrong colours, so decode through this or make
        sure your decoder honours the stream's colour tags.
        """
        if shutil.which("ffmpeg") is None:
            raise RuntimeError("ffmpeg is needed to decode episode RGB video")
        if not self.video.is_file():
            raise FileNotFoundError(f"episode RGB video not found: {self.video}")

        width, height = self.width, self.height
        command = [
            "ffmpeg",
            "-v",
            "error",
            "-i",
            str(self.video),
            "-vf",
            "scale=in_color_matrix=auto:in_range=auto,format=rgb24",
            "-f",
            "rawvideo",
            "-",
        ]
        frame_bytes = width * height * 3
        completed_eof = False
        stderr_chunks: list[bytes] = []

        def _drain_stderr(pipe: Any) -> None:
            try:
                while True:
                    chunk = pipe.read(8192)
                    if not chunk:
                        break
                    stderr_chunks.append(chunk)
            except OSError:
                pass

        with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as ffmpeg:
            assert ffmpeg.stdout is not None and ffmpeg.stderr is not None
            stderr_thread = threading.Thread(target=_drain_stderr, args=(ffmpeg.stderr,), daemon=True)
            stderr_thread.start()
            try:
                while True:
                    data = ffmpeg.stdout.read(frame_bytes)
                    if len(data) < frame_bytes:
                        completed_eof = True
                        break
                    yield np.frombuffer(data, dtype=np.uint8).reshape(height, width, 3)
            finally:
                if not completed_eof and ffmpeg.poll() is None:
                    try:
                        ffmpeg.kill()
                    except OSError:
                        pass
                ffmpeg.stdout.close()
                returncode = ffmpeg.wait()
                stderr_thread.join(timeout=5.0)
                ffmpeg.stderr.close()
            if completed_eof and returncode != 0:
                detail = b"".join(stderr_chunks).decode("utf-8", errors="replace").strip()
                raise RuntimeError(f"ffmpeg failed decoding {self.video} (exit {returncode}): {detail}")


def _discover_episode_dirs(roots: Sequence[Path]) -> list[Path]:
    found: list[Path] = []
    seen: set[Path] = set()
    for root in roots:
        resolved = root.expanduser().resolve()
        if (resolved / "episode.json").is_file():
            if resolved not in seen:
                seen.add(resolved)
                found.append(resolved)
            continue
        if resolved.is_dir():
            for summary in sorted(resolved.rglob("episode.json")):
                ep_dir = summary.parent.resolve()
                if ep_dir not in seen:
                    seen.add(ep_dir)
                    found.append(ep_dir)
    return found


class EncodedDataset:
    """Dataset over pre-encoded episode directories on disk matching the ``PacketDataset`` API.

    Supports sliding temporal windows (``FrameWindow``), ``channels_first``, ``as_dict``,
    ``include_meta``, ``transform``, deterministic shuffling/sharding, ``iter_batches``,
    ``to_torch``, ``to_tf_dataset``, and ``to_hf_dataset``.
    """

    def __init__(
        self,
        episodes: str | Path | Sequence[str | Path],
        *,
        streams: Sequence[str] | None = None,
        window_size: int | None = None,
        window_stride: int | None = None,
        max_frames_per_episode: int | None = None,
        channels_first: bool = False,
        as_dict: bool = False,
        include_meta: bool = True,
        transform: Callable[[Any], Any] | None = None,
        shuffle: bool = False,
        seed: int = 0,
        epoch: int = 0,
        on_error: Literal["skip", "raise"] = "raise",
        _resolved_episodes: tuple[Path, ...] | None = None,
    ):
        self.roots = coerce_paths(episodes)
        if streams is not None:
            normalized = tuple(streams)
            if not normalized or len(set(normalized)) != len(normalized):
                raise ValueError("streams must be non-empty and contain no duplicates")
            for name in normalized:
                if name not in VALID_STREAMS:
                    raise ValueError(f"unknown vision stream {name!r}; valid: {VALID_STREAMS}")
            self.streams: tuple[str, ...] | None = normalized
        else:
            self.streams = None
        if window_size is not None and window_size < 1:
            raise ValueError("window_size must be >= 1")
        if window_stride is not None and window_stride < 1:
            raise ValueError("window_stride must be >= 1")
        if max_frames_per_episode is not None and max_frames_per_episode < 1:
            raise ValueError("max_frames_per_episode must be >= 1")
        if on_error not in ("skip", "raise"):
            raise ValueError("on_error must be 'skip' or 'raise'")

        self.window_size = window_size
        self.window_stride = window_stride if window_stride is not None else window_size
        self.max_frames_per_episode = max_frames_per_episode
        self.channels_first = channels_first
        self.as_dict = as_dict
        self.include_meta = include_meta
        self.transform = transform
        self.shuffle = shuffle
        self.seed = seed
        self.epoch = epoch
        self.on_error = on_error
        self._resolved_episodes: tuple[Path, ...] | None = _resolved_episodes

    @property
    def episodes(self) -> list[Path]:
        return self.prepare()

    def prepare(self) -> list[Path]:
        if self._resolved_episodes is None:
            self._resolved_episodes = tuple(_discover_episode_dirs(self.roots))
        return list(self._resolved_episodes)

    def stream_schema(self) -> tuple[tuple[str, ...], int, int]:
        """Returns ``(streams, height, width)`` inspected from the first discovered episode."""
        eps = self.prepare()
        if not eps:
            raise ValueError("EncodedDataset contains no episodes")
        with Episode(eps[0]) as ep:
            streams = self.streams if self.streams is not None else ep.available_streams
            return streams, ep.height, ep.width

    def set_epoch(self, epoch: int) -> None:
        self.epoch = int(epoch)

    def shard(
        self,
        index: int,
        count: int,
        *,
        workers: int | None = None,
        total_workers: int | None = None,
    ) -> EncodedDataset:
        """Returns a sharded view over ``episodes[index::count]``."""
        del workers, total_workers  # unused for disk-backed episodes; kept for API parity
        if count < 1 or not (0 <= index < count):
            raise ValueError(f"invalid shard {index}/{count}")
        ordered = self._ordered_episodes()
        return EncodedDataset(
            self.roots,
            streams=self.streams,
            window_size=self.window_size,
            window_stride=self.window_stride,
            max_frames_per_episode=self.max_frames_per_episode,
            channels_first=self.channels_first,
            as_dict=self.as_dict,
            include_meta=self.include_meta,
            transform=self.transform,
            shuffle=False,
            seed=self.seed + index + 1,
            epoch=self.epoch,
            on_error=self.on_error,
            _resolved_episodes=tuple(ordered[index::count]),
        )

    def __iter__(self) -> Iterator[Any]:
        for ep_dir in self._ordered_episodes():
            try:
                with Episode(ep_dir) as ep:
                    yield from self._consume_episode(ep)
            except Exception as err:  # noqa: BLE001
                if self.on_error == "raise":
                    raise
                _LOGGER.warning("Skipping encoded episode %s: %s", ep_dir, err)

    def iter_batches(self, batch_size: int, *, drop_last: bool = False) -> Iterator[dict[str, Any]]:
        from .replay.adapters import iter_batches

        return iter_batches(
            self,
            batch_size=batch_size,
            drop_last=drop_last,
            channels_first=self.channels_first,
            include_meta=self.include_meta,
        )

    def _with_include_meta(self, include_meta: bool) -> EncodedDataset:
        if include_meta == self.include_meta:
            return self
        return EncodedDataset(
            self.roots,
            streams=self.streams,
            window_size=self.window_size,
            window_stride=self.window_stride,
            max_frames_per_episode=self.max_frames_per_episode,
            channels_first=self.channels_first,
            as_dict=self.as_dict,
            include_meta=include_meta,
            transform=self.transform,
            shuffle=self.shuffle,
            seed=self.seed,
            epoch=self.epoch,
            on_error=self.on_error,
            _resolved_episodes=self._resolved_episodes,
        )

    def to_torch(
        self,
        *,
        channels_first: bool | None = None,
        include_meta: bool | None = None,
        rank: int | None = None,
        world_size: int | None = None,
    ) -> Any:
        from .replay.adapters import to_torch_dataset

        effective_meta = self.include_meta if include_meta is None else include_meta
        src = self._with_include_meta(True) if effective_meta and not self.include_meta else self
        return to_torch_dataset(
            src,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=effective_meta,
            rank=rank,
            world_size=world_size,
        )

    def to_tf_dataset(
        self,
        *,
        channels_first: bool | None = None,
        include_meta: bool = False,
    ) -> Any:
        from .replay.adapters import to_tf_dataset

        src = self._with_include_meta(True) if include_meta and not self.include_meta else self
        return to_tf_dataset(
            src,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=include_meta,
        )

    def to_hf_dataset(
        self,
        *,
        channels_first: bool | None = None,
        include_meta: bool | None = None,
    ) -> Any:
        from .replay.adapters import to_hf_dataset

        effective_meta = self.include_meta if include_meta is None else include_meta
        src = self._with_include_meta(True) if effective_meta and not self.include_meta else self
        return to_hf_dataset(
            src,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=effective_meta,
        )

    # ---- internals -------------------------------------------------------------------------------

    def _ordered_episodes(self) -> list[Path]:
        eps = list(self.prepare())
        if self.shuffle:
            rng = random.Random(self.seed + self.epoch * 1_000_003)
            rng.shuffle(eps)
        return eps

    def _consume_episode(self, ep: Episode) -> Iterator[Any]:
        frame_iter = ep.iter_frames(
            streams=self.streams,
            include_meta=self.include_meta,
            max_frames=self.max_frames_per_episode,
        )
        if self.window_size is None:
            for frame in frame_iter:
                yield self._format_sample(frame)
            return

        size = self.window_size
        stride = self.window_stride or size
        buf: deque[EpisodeFrame] = deque()
        for frame in frame_iter:
            buf.append(frame)
            if len(buf) == size:
                yield self._format_sample(build_window(list(buf)))
                for _ in range(min(stride, len(buf))):
                    buf.popleft()

    def _format_sample(self, item: EpisodeFrame | FrameWindow) -> Any:
        sample: Any
        if self.as_dict:
            sample = item.as_dict(channels_first=self.channels_first, include_meta=self.include_meta)
        elif self.channels_first:
            if isinstance(item, EpisodeFrame):
                sample = EpisodeFrame(
                    index=item.index,
                    streams={k: transpose_array_channels(v, to_channels_first=True) for k, v in item.streams.items()},
                    meta=item.meta,
                    episode_id=item.episode_id,
                )
            else:
                sample = transpose_item(item, to_channels_first=True)
        else:
            sample = item
        if self.transform is not None:
            return self.transform(sample)
        return sample
