"""On-the-fly streaming dataset over Minecraft packet recordings for ML dataloaders."""

from __future__ import annotations

import logging
import os
import queue
import random
import shutil
import tempfile
import threading
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Iterator, Literal, Mapping, Sequence

import numpy as np

from .clips import Clip, resolve_clips
from .config import (
    FilterConfig,
    PreprocessConfig,
    ReplayConfig,
    coerce_paths,
    coerce_replay_config,
)
from .runtime import JavaRuntime, LaunchSpec, resolve_launch_spec
from .worker import RenderedEpisode, RenderedFrame, ReplayWorker, ReplayWorkerError

_LOGGER = logging.getLogger(__name__)
_MICROS_PER_SECOND = 1_000_000


@dataclass
class FrameWindow:
    """A contiguous temporal window of ``T`` consecutive rendered frames from one episode."""

    streams: dict[str, np.ndarray]
    metas: list[dict[str, Any]]
    labels: list[dict[str, Any] | None]
    episode_id: str
    start_frame: int
    frame_indices: list[int]
    clip: Clip | None = None

    def __len__(self) -> int:
        return len(self.metas)

    def __getitem__(self, name: str) -> np.ndarray:
        return self.streams[name]

    def __contains__(self, name: str) -> bool:
        return name in self.streams

    def as_dict(self, *, channels_first: bool = False, include_meta: bool = True) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for name, array in self.streams.items():
            out[name] = np.ascontiguousarray(np.transpose(array, (0, 3, 1, 2))) if channels_first else array
        out["episode_id"] = self.episode_id
        out["start_frame"] = self.start_frame
        out["frame_indices"] = self.frame_indices
        if any(lbl is not None for lbl in self.labels):
            out["labels"] = self.labels
        if include_meta:
            out["metas"] = self.metas
        return out


class PacketDataset:
    """Streams on-the-fly rendered frames or temporal windows directly from packet recordings.

    Supports raw ``.mcrec`` / ``.tar`` / session folders or pre-filtered ``clips.jsonl`` manifests,
    offline packet quality filtering, gameplay labeling, user-supplied preprocessing configurations,
    user-provided Minecraft profiles, CPU (or GPU) rendering, multi-worker prefetching, shuffling,
    distributed sharding, and adapters for PyTorch, TensorFlow, HuggingFace and NumPy/JAX loops.
    """

    def __init__(
        self,
        packets: str | Path | Sequence[str | Path],
        profile: str | Path,
        *,
        config: ReplayConfig | Mapping[str, Any] | str | Path | None = None,
        gpu: str | int | None = None,
        preprocess: PreprocessConfig | Mapping[str, Any] | None = None,
        filter: FilterConfig | None = None,
        window_size: int | None = None,
        window_stride: int | None = None,
        max_frames_per_clip: int | None = None,
        random_crop: bool = False,
        channels_first: bool = False,
        as_dict: bool = False,
        include_meta: bool = True,
        transform: Callable[[Any], Any] | None = None,
        shuffle: bool = False,
        seed: int = 0,
        epoch: int = 0,
        workers: int | None = None,
        prefetch_size: int | None = None,
        on_error: Literal["skip", "raise"] = "skip",
        launch_spec: str | Path | LaunchSpec | None = None,
        project_dir: str | Path | None = None,
        work_dir: str | Path | None = None,
        translation_cache_dir: str | Path | None = None,
        startup_timeout: float = 180.0,
        frame_timeout: float = 300.0,
        _resolved_clips: tuple[Clip, ...] | None = None,
        _worker_factory: Callable[[int, Path], ReplayWorker] | None = None,
    ):
        self.packets = coerce_paths(packets)
        self.profile = Path(profile).expanduser().resolve()
        self.config = coerce_replay_config(config, preprocess, gpu=gpu)
        self.filter = filter
        if window_size is not None and window_size < 1:
            raise ValueError("window_size must be >= 1")
        if window_stride is not None and window_stride < 1:
            raise ValueError("window_stride must be >= 1")
        if max_frames_per_clip is not None and max_frames_per_clip < 1:
            raise ValueError("max_frames_per_clip must be >= 1")
        if workers is not None and workers < 1:
            raise ValueError("workers must be >= 1")
        if prefetch_size is not None and prefetch_size < 1:
            raise ValueError("prefetch_size must be >= 1")
        if on_error not in ("skip", "raise"):
            raise ValueError("on_error must be 'skip' or 'raise'")

        self.window_size = window_size
        self.window_stride = window_stride if window_stride is not None else window_size
        self.max_frames_per_clip = max_frames_per_clip
        self.random_crop = random_crop
        self.channels_first = channels_first
        self.as_dict = as_dict
        self.include_meta = include_meta
        self.transform = transform
        self.shuffle = shuffle
        self.seed = seed
        self.epoch = epoch
        self.workers = workers
        self.prefetch_size = prefetch_size
        self.on_error = on_error
        self.launch_spec = launch_spec
        self.project_dir = Path(project_dir).expanduser().resolve() if project_dir is not None else None
        self.work_dir = Path(work_dir).expanduser().resolve() if work_dir is not None else None
        self.translation_cache_dir = (
            Path(translation_cache_dir).expanduser().resolve() if translation_cache_dir is not None else None
        )
        self.startup_timeout = startup_timeout
        self.frame_timeout = frame_timeout
        self._resolved_clips: tuple[Clip, ...] | None = _resolved_clips
        self._worker_factory = _worker_factory

    @property
    def clips(self) -> list[Clip]:
        return self.prepare()

    def prepare(self) -> list[Clip]:
        """Discovers, filters and optionally labels all clips once and caches them on this dataset."""
        if self._resolved_clips is not None:
            return list(self._resolved_clips)
        spec = resolve_launch_spec(self.launch_spec, self.project_dir)
        runtime = JavaRuntime(spec)
        owns_tmp = self.work_dir is None
        prep_dir = Path(tempfile.mkdtemp(prefix="opencrafter-prep-")) if owns_tmp else self.work_dir / "prep"
        assert prep_dir is not None
        prep_dir.mkdir(parents=True, exist_ok=True)
        try:
            clips = resolve_clips(self.packets, filter_config=self.filter, runtime=runtime, work_dir=prep_dir)
            self._resolved_clips = tuple(clips)
            self.launch_spec = spec
            return clips
        finally:
            if owns_tmp:
                shutil.rmtree(prep_dir, ignore_errors=True)

    def set_epoch(self, epoch: int) -> None:
        """Sets the epoch index used to seed deterministic per-epoch shuffling and random crops."""
        self.epoch = int(epoch)

    def shard(self, index: int, count: int, *, workers: int | None = None) -> PacketDataset:
        """Returns a sharded view over ``clips[index::count]`` for multi-worker / distributed loading."""
        if count < 1 or not (0 <= index < count):
            raise ValueError(f"invalid shard {index}/{count}")
        clips = self._ordered_clips()
        sharded = tuple(clips[index::count])
        return PacketDataset(
            self.packets,
            self.profile,
            config=self.config,
            filter=self.filter,
            window_size=self.window_size,
            window_stride=self.window_stride,
            max_frames_per_clip=self.max_frames_per_clip,
            random_crop=self.random_crop,
            channels_first=self.channels_first,
            as_dict=self.as_dict,
            include_meta=self.include_meta,
            transform=self.transform,
            shuffle=False,  # already shuffled deterministically before sharding
            seed=self.seed + index + 1,
            epoch=self.epoch,
            workers=self.workers if workers is None else workers,
            prefetch_size=self.prefetch_size,
            on_error=self.on_error,
            launch_spec=self.launch_spec,
            project_dir=self.project_dir,
            work_dir=None if self.work_dir is None else self.work_dir / f"shard-{index}",
            translation_cache_dir=self.translation_cache_dir,
            startup_timeout=self.startup_timeout,
            frame_timeout=self.frame_timeout,
            _resolved_clips=sharded,
            _worker_factory=self._worker_factory,
        )

    def iter_episodes(self) -> Iterator[RenderedEpisode]:
        """Yields one ``RenderedEpisode`` at a time from a persistent worker."""
        clips = self._ordered_clips()
        if not clips:
            return
        rng = random.Random(self.seed + self.epoch * 1_000_003)
        worker = self._make_worker(0)
        try:
            for clip in clips:
                cropped = self._maybe_crop(clip, rng)
                try:
                    episode = worker.replay(cropped, max_frames=self.max_frames_per_clip)
                except ReplayWorkerError as err:
                    if self.on_error == "raise":
                        raise
                    _LOGGER.warning("Skipping clip %s: %s", cropped.name, err)
                    continue
                with episode:
                    yield episode
        finally:
            worker.close()

    def __iter__(self) -> Iterator[Any]:
        clips = self._ordered_clips()
        if not clips:
            return
        runtime = self._shared_runtime()
        effective_workers = self._resolve_worker_count(runtime, len(clips))
        if effective_workers == 1:
            yield from self._iter_single_worker(clips, worker_id=0, runtime=runtime, pool_workers=1)
        else:
            yield from self._iter_multi_worker(clips, effective_workers=effective_workers, runtime=runtime)

    def iter_batches(self, batch_size: int, *, drop_last: bool = False) -> Iterator[dict[str, Any]]:
        """Yields collated NumPy batches ``(B, ...)`` suitable for JAX, Flax or custom loops."""
        from .adapters import iter_batches

        # self.__iter__() already applies self.channels_first; avoid transposing twice.
        return iter_batches(
            self,
            batch_size=batch_size,
            drop_last=drop_last,
            channels_first=False,
            include_meta=self.include_meta,
        )

    def to_torch(
        self,
        *,
        channels_first: bool | None = None,
        include_meta: bool | None = None,
        rank: int | None = None,
        world_size: int | None = None,
    ) -> Any:
        """Wraps this dataset as a picklable ``torch.utils.data.IterableDataset``."""
        from .adapters import to_torch_dataset

        return to_torch_dataset(
            self,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=self.include_meta if include_meta is None else include_meta,
            rank=rank,
            world_size=world_size,
        )

    def to_tf_dataset(
        self,
        *,
        channels_first: bool | None = None,
        include_meta: bool = False,
    ) -> Any:
        """Wraps this dataset as a ``tf.data.Dataset`` with typed ``TensorSpec`` signatures."""
        from .adapters import to_tf_dataset

        return to_tf_dataset(
            self,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=include_meta,
        )

    def to_hf_dataset(
        self,
        *,
        channels_first: bool | None = None,
        include_meta: bool | None = None,
    ) -> Any:
        """Wraps this dataset as a HuggingFace ``datasets.IterableDataset``."""
        from .adapters import to_hf_dataset

        return to_hf_dataset(
            self,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=self.include_meta if include_meta is None else include_meta,
        )

    # ---- internals -------------------------------------------------------------------------------

    def _ordered_clips(self) -> list[Clip]:
        clips = list(self.prepare())
        if self.shuffle:
            rng = random.Random(self.seed + self.epoch * 1_000_003)
            rng.shuffle(clips)
        return clips

    def _maybe_crop(self, clip: Clip, rng: random.Random) -> Clip:
        if not self.random_crop or not clip.has_interval:
            return clip
        target_seconds = None
        if self.max_frames_per_clip is not None:
            target_seconds = self.max_frames_per_clip / self.config.fps
        elif self.config.max_seconds > 0:
            target_seconds = self.config.max_seconds
        if target_seconds is None:
            return clip
        assert clip.start_micros is not None and clip.end_micros is not None
        target_us = int(round(target_seconds * _MICROS_PER_SECOND))
        span_us = clip.end_micros - clip.start_micros
        if target_us <= 0 or span_us <= target_us:
            return clip
        offset = rng.randint(0, span_us - target_us)
        return clip.sliced(clip.start_micros + offset, clip.start_micros + offset + target_us)

    def _shared_runtime(self) -> JavaRuntime | None:
        if self._worker_factory is not None:
            return None
        spec = resolve_launch_spec(self.launch_spec, self.project_dir)
        self.launch_spec = spec
        runtime = JavaRuntime(spec)
        # Resolve the target device once so all workers share the cached env & dataVersion.
        runtime.resolve_device(self.config.effective_gpu_request)
        return runtime

    def _resolve_worker_count(self, runtime: JavaRuntime | None, clip_count: int) -> int:
        if self.workers is not None:
            return min(self.workers, clip_count)
        if runtime is None:
            return 1
        device = runtime.resolve_device(self.config.effective_gpu_request)
        auto = _default_worker_count(device.get("kind", "cpu"))
        return min(auto, clip_count)

    def _make_worker(
        self,
        worker_id: int,
        *,
        runtime: JavaRuntime | None = None,
        pool_workers: int = 1,
    ) -> ReplayWorker:
        slot_dir = None if self.work_dir is None else self.work_dir / f"worker-{worker_id}"
        if self._worker_factory is not None:
            return self._worker_factory(worker_id, slot_dir or Path(tempfile.mkdtemp(prefix=f"opencrafter-w{worker_id}-")))
        return ReplayWorker(
            self.profile,
            self.config,
            launch_spec=self.launch_spec,
            project_dir=self.project_dir,
            work_dir=slot_dir,
            translation_cache_dir=self.translation_cache_dir,
            startup_timeout=self.startup_timeout,
            frame_timeout=self.frame_timeout,
            pool_workers=pool_workers,
            _runtime=runtime,
        )

    def _iter_single_worker(
        self,
        clips: Sequence[Clip],
        *,
        worker_id: int,
        runtime: JavaRuntime | None = None,
        pool_workers: int = 1,
        stop_event: threading.Event | None = None,
    ) -> Iterator[Any]:
        rng = random.Random(self.seed + self.epoch * 1_000_003 + worker_id * 97)
        frame_filter = self.filter.frame_filter if self.filter is not None else None
        worker = self._make_worker(worker_id, runtime=runtime, pool_workers=pool_workers)
        try:
            for clip in clips:
                if stop_event is not None and stop_event.is_set():
                    return
                cropped = self._maybe_crop(clip, rng)
                try:
                    episode = worker.replay(cropped, max_frames=self.max_frames_per_clip)
                except ReplayWorkerError as err:
                    if self.on_error == "raise":
                        raise
                    _LOGGER.warning("Skipping clip %s: %s", cropped.name, err)
                    continue

                with episode:
                    try:
                        yield from self._consume_episode(episode, frame_filter, stop_event)
                    except ReplayWorkerError as err:
                        if self.on_error == "raise":
                            raise
                        _LOGGER.warning("Aborted clip %s: %s", cropped.name, err)
        finally:
            worker.close()

    def _consume_episode(
        self,
        episode: RenderedEpisode,
        frame_filter: Callable[[RenderedFrame], bool] | None,
        stop_event: threading.Event | None,
    ) -> Iterator[Any]:
        if self.window_size is None:
            for frame in episode.iter_frames():
                if stop_event is not None and stop_event.is_set():
                    return
                if frame_filter is not None and not frame_filter(frame):
                    continue
                yield self._format_sample(frame)
            return

        size = self.window_size
        stride = self.window_stride or size
        buf: deque[RenderedFrame] = deque()
        for frame in episode.iter_frames():
            if stop_event is not None and stop_event.is_set():
                return
            if frame_filter is not None and not frame_filter(frame):
                # Keep windows temporally contiguous across filtered gaps.
                buf.clear()
                continue
            buf.append(frame)
            if len(buf) == size:
                window = _build_window(list(buf))
                yield self._format_sample(window)
                for _ in range(min(stride, len(buf))):
                    buf.popleft()

    def _format_sample(self, item: RenderedFrame | FrameWindow) -> Any:
        sample: Any
        if self.as_dict:
            sample = item.as_dict(channels_first=self.channels_first, include_meta=self.include_meta)
        elif self.channels_first:
            sample = _transpose_item(item)
        else:
            sample = item
        if self.transform is not None:
            return self.transform(sample)
        return sample

    def _iter_multi_worker(
        self,
        clips: Sequence[Clip],
        *,
        effective_workers: int,
        runtime: JavaRuntime | None,
    ) -> Iterator[Any]:
        num_workers = min(effective_workers, len(clips))
        queue_size = self.prefetch_size if self.prefetch_size is not None else max(16, num_workers * 4)
        out_queue: queue.Queue[tuple[str, Any]] = queue.Queue(maxsize=queue_size)
        stop_event = threading.Event()
        threads: list[threading.Thread] = []

        def run_worker(wid: int, shard_clips: list[Clip]) -> None:
            try:
                for sample in self._iter_single_worker(
                    shard_clips,
                    worker_id=wid,
                    runtime=runtime,
                    pool_workers=num_workers,
                    stop_event=stop_event,
                ):
                    while not stop_event.is_set():
                        try:
                            out_queue.put(("item", sample), timeout=0.1)
                            break
                        except queue.Full:
                            continue
                    if stop_event.is_set():
                        break
            except BaseException as exc:
                while not stop_event.is_set():
                    try:
                        out_queue.put(("error", exc), timeout=0.1)
                        break
                    except queue.Full:
                        continue
            finally:
                out_queue.put(("done", wid))

        for wid in range(num_workers):
            shard_clips = list(clips[wid::num_workers])
            t = threading.Thread(target=run_worker, args=(wid, shard_clips), name=f"opencrafter-replay-{wid}", daemon=True)
            t.start()
            threads.append(t)

        remaining = num_workers
        try:
            while remaining > 0:
                kind, payload = out_queue.get()
                if kind == "item":
                    yield payload
                elif kind == "error":
                    stop_event.set()
                    raise payload
                elif kind == "done":
                    remaining -= 1
        finally:
            stop_event.set()
            # Drain any items blocking worker put() calls so threads exit promptly.
            for t in threads:
                while t.is_alive():
                    try:
                        out_queue.get_nowait()
                    except queue.Empty:
                        t.join(timeout=0.05)


def _available_ram_gib() -> float:
    try:
        with open("/proc/meminfo", "r", encoding="utf-8") as handle:
            for line in handle:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1]) / (1024 * 1024)
    except OSError:
        pass
    return 64.0


def _default_worker_count(device_kind: str) -> int:
    cpus = os.cpu_count() or 4
    ram_cap = max(1, int(_available_ram_gib() // 3.5))
    if device_kind == "cpu":
        # Empirically optimal on 32t Ryzen 9 9950X: cpus//4 workers x 4 llvmpipe threads matches
        # 16-worker sustained throughput (~50 fps with flow) at 42% faster startup and half the RAM.
        return max(1, min(12, cpus // 4, ram_cap))
    if device_kind == "integrated":
        # Empirically optimal across Ryzen 5 9600X (12t -> 3w, ~76 fps) and Ryzen 9 9950X
        # (32t -> 8w, ~41 fps with Iris shaders / 89-105 fps Sodium no-shaders).
        return max(1, min(8, cpus // 4, ram_cap))
    return max(1, min(8, cpus // 3, ram_cap))


def _build_window(frames: list[RenderedFrame]) -> FrameWindow:
    stream_names = list(frames[0].streams.keys())
    stacked = {name: np.stack([f.streams[name] for f in frames], axis=0) for name in stream_names}
    return FrameWindow(
        streams=stacked,
        metas=[f.meta for f in frames],
        labels=[f.label for f in frames],
        episode_id=frames[0].episode_id,
        start_frame=frames[0].index,
        frame_indices=[f.index for f in frames],
        clip=frames[0].clip,
    )


def _transpose_item(item: RenderedFrame | FrameWindow) -> RenderedFrame | FrameWindow:
    if isinstance(item, RenderedFrame):
        return RenderedFrame(
            index=item.index,
            capture_nanos=item.capture_nanos,
            streams={k: np.ascontiguousarray(np.transpose(v, (2, 0, 1))) for k, v in item.streams.items()},
            meta=item.meta,
            episode_id=item.episode_id,
            clip=item.clip,
            label=item.label,
        )
    return FrameWindow(
        streams={k: np.ascontiguousarray(np.transpose(v, (0, 3, 1, 2))) for k, v in item.streams.items()},
        metas=item.metas,
        labels=item.labels,
        episode_id=item.episode_id,
        start_frame=item.start_frame,
        frame_indices=item.frame_indices,
        clip=item.clip,
    )
