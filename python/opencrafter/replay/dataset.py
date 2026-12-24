"""On-the-fly streaming dataset over Minecraft packet recordings for ML dataloaders."""

from __future__ import annotations

import logging
import random
import shutil
import tempfile
import threading
from collections import deque
from pathlib import Path
from typing import Any, Callable, Iterator, Literal, Mapping, Sequence

from .adapters import iter_batches as _iter_batches
from .adapters import to_hf_dataset as _to_hf_dataset
from .adapters import to_tf_dataset as _to_tf_dataset
from .adapters import to_torch_dataset as _to_torch_dataset
from .clips import Clip
from .config import (
    FilterConfig,
    PreprocessConfig,
    ReplayConfig,
    coerce_paths,
    coerce_replay_config,
)
from .models import FrameWindow, RenderedFrame, build_window, transpose_item
from .pipeline import resolve_clips
from .pool import default_worker_count, run_worker_pool
from .runtime import JavaRuntime, LaunchSpec, resolve_launch_spec
from .worker import RenderedEpisode, ReplayWorker, ReplayWorkerError

__all__ = ["FrameWindow", "PacketDataset"]

_LOGGER = logging.getLogger(__name__)
_MICROS_PER_SECOND = 1_000_000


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
        total_workers: int | None = None,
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
        if total_workers is not None and total_workers < 1:
            raise ValueError("total_workers must be >= 1")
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
        self.total_workers = total_workers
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

    def shard(
        self,
        index: int,
        count: int,
        *,
        workers: int | None = None,
        total_workers: int | None = None,
    ) -> PacketDataset:
        """Returns a sharded view over ``clips[index::count]`` for multi-worker / distributed loading."""
        if count < 1 or not (0 <= index < count):
            raise ValueError(f"invalid shard {index}/{count}")
        clips = self._ordered_clips()
        sharded = tuple(clips[index::count])
        effective_total = total_workers if total_workers is not None else self.total_workers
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
            total_workers=effective_total,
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
        pool_workers = max(1, self.total_workers or 1)
        worker, temp_dir = self._make_worker(0, pool_workers=pool_workers)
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
            if temp_dir is not None:
                shutil.rmtree(temp_dir, ignore_errors=True)

    def __iter__(self) -> Iterator[Any]:
        clips = self._ordered_clips()
        if not clips:
            return
        runtime = self._shared_runtime()
        effective_workers = self._resolve_worker_count(runtime, len(clips))
        pool_workers = max(effective_workers, self.total_workers or effective_workers)
        if effective_workers == 1:
            yield from self._iter_single_worker(clips, worker_id=0, runtime=runtime, pool_workers=pool_workers)
        else:
            active_lock = threading.Lock()
            active_workers: set[ReplayWorker] = set()

            def _stop_active_workers() -> None:
                with active_lock:
                    workers_snapshot = list(active_workers)
                for w in workers_snapshot:
                    try:
                        w.close()
                    except Exception:  # noqa: BLE001
                        pass

            yield from run_worker_pool(
                clips,
                effective_workers=effective_workers,
                prefetch_size=self.prefetch_size,
                worker_iter_fn=lambda wid, shard_clips, stop_event: self._iter_single_worker(
                    shard_clips,
                    worker_id=wid,
                    runtime=runtime,
                    pool_workers=pool_workers,
                    stop_event=stop_event,
                    active_workers=active_workers,
                    active_lock=active_lock,
                ),
                on_stop=_stop_active_workers,
            )

    def _with_include_meta(self, include_meta: bool) -> PacketDataset:
        if include_meta == self.include_meta:
            return self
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
            include_meta=include_meta,
            transform=self.transform,
            shuffle=self.shuffle,
            seed=self.seed,
            epoch=self.epoch,
            workers=self.workers,
            total_workers=self.total_workers,
            prefetch_size=self.prefetch_size,
            on_error=self.on_error,
            launch_spec=self.launch_spec,
            project_dir=self.project_dir,
            work_dir=self.work_dir,
            translation_cache_dir=self.translation_cache_dir,
            startup_timeout=self.startup_timeout,
            frame_timeout=self.frame_timeout,
            _resolved_clips=self._resolved_clips,
            _worker_factory=self._worker_factory,
        )

    def iter_batches(self, batch_size: int, *, drop_last: bool = False) -> Iterator[dict[str, Any]]:
        """Yields collated NumPy batches ``(B, ...)`` suitable for JAX, Flax or custom loops."""
        return _iter_batches(
            self,
            batch_size=batch_size,
            drop_last=drop_last,
            channels_first=self.channels_first,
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
        effective_meta = self.include_meta if include_meta is None else include_meta
        src = self._with_include_meta(True) if effective_meta and not self.include_meta else self
        return _to_torch_dataset(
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
        """Wraps this dataset as a ``tf.data.Dataset`` with typed ``TensorSpec`` signatures."""
        src = self._with_include_meta(True) if include_meta and not self.include_meta else self
        return _to_tf_dataset(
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
        """Wraps this dataset as a HuggingFace ``datasets.IterableDataset``."""
        effective_meta = self.include_meta if include_meta is None else include_meta
        src = self._with_include_meta(True) if effective_meta and not self.include_meta else self
        return _to_hf_dataset(
            src,
            channels_first=self.channels_first if channels_first is None else channels_first,
            include_meta=effective_meta,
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
        auto = default_worker_count(device.get("kind", "cpu"))
        return min(auto, clip_count)

    def _make_worker(
        self,
        worker_id: int,
        *,
        runtime: JavaRuntime | None = None,
        pool_workers: int = 1,
    ) -> tuple[ReplayWorker, Path | None]:
        if self._worker_factory is not None:
            if self.work_dir is None:
                temp_dir = Path(tempfile.mkdtemp(prefix=f"opencrafter-w{worker_id}-"))
                try:
                    return self._worker_factory(worker_id, temp_dir), temp_dir
                except BaseException:
                    shutil.rmtree(temp_dir, ignore_errors=True)
                    raise
            return self._worker_factory(worker_id, self.work_dir / f"worker-{worker_id}"), None
        slot_dir = None if self.work_dir is None else self.work_dir / f"worker-{worker_id}"
        return (
            ReplayWorker(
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
            ),
            None,
        )

    def _iter_single_worker(
        self,
        clips: Sequence[Clip],
        *,
        worker_id: int,
        runtime: JavaRuntime | None = None,
        pool_workers: int = 1,
        stop_event: threading.Event | None = None,
        active_workers: set[ReplayWorker] | None = None,
        active_lock: threading.Lock | None = None,
    ) -> Iterator[Any]:
        rng = random.Random(self.seed + self.epoch * 1_000_003 + worker_id * 97)
        frame_filter = self.filter.frame_filter if self.filter is not None else None
        worker, temp_dir = self._make_worker(worker_id, runtime=runtime, pool_workers=pool_workers)
        if active_workers is not None and active_lock is not None:
            with active_lock:
                active_workers.add(worker)
        try:
            for clip in clips:
                if stop_event is not None and stop_event.is_set():
                    return
                cropped = self._maybe_crop(clip, rng)
                try:
                    episode = worker.replay(cropped, max_frames=self.max_frames_per_clip)
                except ReplayWorkerError as err:
                    if stop_event is not None and stop_event.is_set():
                        return
                    if self.on_error == "raise":
                        raise
                    _LOGGER.warning("Skipping clip %s: %s", cropped.name, err)
                    continue

                with episode:
                    try:
                        yield from self._consume_episode(episode, frame_filter, stop_event)
                    except ReplayWorkerError as err:
                        if stop_event is not None and stop_event.is_set():
                            return
                        if self.on_error == "raise":
                            raise
                        _LOGGER.warning("Aborted clip %s: %s", cropped.name, err)
        finally:
            if active_workers is not None and active_lock is not None:
                with active_lock:
                    active_workers.discard(worker)
            worker.close()
            if temp_dir is not None:
                shutil.rmtree(temp_dir, ignore_errors=True)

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
                window = build_window(list(buf))
                yield self._format_sample(window)
                for _ in range(min(stride, len(buf))):
                    buf.popleft()

    def _format_sample(self, item: RenderedFrame | FrameWindow) -> Any:
        sample: Any
        if self.as_dict:
            sample = item.as_dict(channels_first=self.channels_first, include_meta=self.include_meta)
        elif self.channels_first:
            sample = transpose_item(item, to_channels_first=True)
        else:
            sample = item
        if self.transform is not None:
            return self.transform(sample)
        return sample
