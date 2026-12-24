"""Adapters connecting ``PacketDataset`` and ``EncodedDataset`` to ML dataloaders.

Supports plain NumPy/JAX batching, PyTorch ``DataLoader`` / ``IterableDataset`` (with automatic
worker & distributed sharding and worker-pool resource sizing), TensorFlow ``tf.data.Dataset``,
and HuggingFace ``datasets``. All ML framework imports are lazy so the core package stays
lightweight (only ``numpy``).
"""

from __future__ import annotations

import json
from typing import Any, Iterable, Iterator, Sequence

import numpy as np

from .config import STREAM_SPECS
from .models import FrameWindow, RenderedFrame, transpose_array_channels

__all__ = [
    "collate_numpy",
    "iter_batches",
    "to_hf_dataset",
    "to_tf_dataset",
    "to_torch_dataset",
    "torch_collate",
]


def _to_plain_dict(sample: Any, *, channels_first: bool = False, include_meta: bool = True) -> dict[str, Any]:
    if isinstance(sample, (RenderedFrame, FrameWindow)) or hasattr(sample, "as_dict"):
        return sample.as_dict(channels_first=channels_first, include_meta=include_meta)
    if isinstance(sample, dict):
        out = dict(sample)
        if not include_meta:
            out.pop("meta", None)
            out.pop("metas", None)
        if channels_first:
            for key, value in list(out.items()):
                if isinstance(value, np.ndarray) and value.ndim in (3, 4):
                    out[key] = transpose_array_channels(value, to_channels_first=True)
        return out
    raise TypeError(f"Expected RenderedFrame, FrameWindow, EpisodeFrame or dict, got {type(sample).__name__}")


def _adapt_sample(
    raw: Any,
    *,
    src_channels_first: bool,
    dst_channels_first: bool,
    include_meta: bool,
    stream_names: Sequence[str] | None = None,
) -> dict[str, Any]:
    """Normalizes any dataset sample to a plain dict with exact target channel layout and metadata."""
    if isinstance(raw, (RenderedFrame, FrameWindow)) or hasattr(raw, "as_dict"):
        # raw's arrays are already in src_channels_first layout; extract without extra transpose first.
        sample = raw.as_dict(channels_first=False, include_meta=include_meta)
    elif isinstance(raw, dict):
        sample = dict(raw)
        if not include_meta:
            sample.pop("meta", None)
            sample.pop("metas", None)
    else:
        raise TypeError(f"Expected RenderedFrame, FrameWindow, EpisodeFrame or dict, got {type(raw).__name__}")

    if src_channels_first != dst_channels_first:
        target_keys = set(stream_names) if stream_names is not None else None
        for key, value in list(sample.items()):
            if not isinstance(value, np.ndarray):
                continue
            if target_keys is not None and key not in target_keys:
                continue
            if value.ndim in (3, 4):
                sample[key] = transpose_array_channels(value, to_channels_first=dst_channels_first)
    return sample


def _union_keys(dicts: Sequence[dict[str, Any]]) -> list[str]:
    return list(dict.fromkeys(key for d in dicts for key in d.keys()))


def collate_numpy(
    samples: Sequence[Any],
    *,
    channels_first: bool = False,
    include_meta: bool = True,
) -> dict[str, Any]:
    """Stacks stream arrays along a new leading batch axis ``(B, ...)`` and keeps metadata as lists."""
    if not samples:
        raise ValueError("cannot collate an empty batch")
    dicts = [_to_plain_dict(s, channels_first=channels_first, include_meta=include_meta) for s in samples]
    keys = _union_keys(dicts)
    batch: dict[str, Any] = {}
    for key in keys:
        values = [d.get(key) for d in dicts]
        if all(isinstance(v, np.ndarray) for v in values):
            batch[key] = np.stack(values, axis=0)
        elif all(isinstance(v, (int, float, np.number)) and not isinstance(v, bool) for v in values):
            batch[key] = np.asarray(values)
        else:
            batch[key] = values
    return batch


def iter_batches(
    samples: Iterable[Any],
    *,
    batch_size: int,
    drop_last: bool = False,
    channels_first: bool | None = None,
    include_meta: bool = True,
) -> Iterator[dict[str, Any]]:
    """Yields collated NumPy batches of size ``batch_size`` (ideal for JAX, Flax and custom loops)."""
    if batch_size < 1:
        raise ValueError("batch_size must be >= 1")
    src_cf = bool(getattr(samples, "channels_first", False))
    dst_cf = src_cf if channels_first is None else bool(channels_first)
    cfg = getattr(samples, "config", None)
    stream_names = (
        tuple(cfg.streams)
        if (cfg is not None and hasattr(cfg, "streams"))
        else getattr(samples, "streams", None)
    )
    buf: list[dict[str, Any]] = []
    for sample in samples:
        buf.append(
            _adapt_sample(
                sample,
                src_channels_first=src_cf,
                dst_channels_first=dst_cf,
                include_meta=include_meta,
                stream_names=stream_names,
            )
        )
        if len(buf) == batch_size:
            yield collate_numpy(buf, channels_first=False, include_meta=include_meta)
            buf.clear()
    if buf and not drop_last:
        yield collate_numpy(buf, channels_first=False, include_meta=include_meta)


def torch_collate(
    samples: Sequence[Any],
    *,
    channels_first: bool = False,
    include_meta: bool = True,
) -> dict[str, Any]:
    """PyTorch ``DataLoader(collate_fn=torch_collate)`` stacking tensors and preserving metadata.

    Accepts dicts, ``RenderedFrame``, ``FrameWindow``, or ``EpisodeFrame`` samples and unions keys
    across all elements so optional fields like ``"label"`` / ``"labels"`` are never dropped.
    """
    import torch

    if not samples:
        raise ValueError("cannot collate an empty batch")
    dicts = [_to_plain_dict(s, channels_first=channels_first, include_meta=include_meta) for s in samples]
    keys = _union_keys(dicts)
    batch: dict[str, Any] = {}
    for key in keys:
        values = [d.get(key) for d in dicts]
        if all(torch.is_tensor(v) for v in values):
            batch[key] = torch.stack(values, dim=0)
        elif all(isinstance(v, np.ndarray) for v in values):
            stacked = np.stack(values, axis=0)
            if not stacked.flags.writeable:
                stacked = stacked.copy()
            batch[key] = torch.from_numpy(stacked)
        elif all(isinstance(v, (int, float, np.number)) and not isinstance(v, bool) for v in values):
            batch[key] = torch.as_tensor(values)
        else:
            batch[key] = values
    return batch


def _distributed_rank_and_world(
    torch_mod: Any,
    rank: int | None,
    world_size: int | None,
) -> tuple[int, int]:
    if rank is not None and world_size is not None:
        return rank, world_size
    dist = getattr(torch_mod, "distributed", None)
    if dist is not None and dist.is_available() and dist.is_initialized():
        return (
            dist.get_rank() if rank is None else rank,
            dist.get_world_size() if world_size is None else world_size,
        )
    return (0 if rank is None else rank), (1 if world_size is None else world_size)


def _dataset_stream_schema(dataset: Any) -> tuple[tuple[str, ...], int | None, int | None]:
    """Extracts ``(streams, height, width)`` from either ``PacketDataset`` or ``EncodedDataset``."""
    cfg = getattr(dataset, "config", None)
    if cfg is not None and hasattr(cfg, "streams"):
        return tuple(cfg.streams), int(cfg.height), int(cfg.width)
    if hasattr(dataset, "stream_schema"):
        return dataset.stream_schema()
    raise TypeError(f"Unsupported dataset type for schema inspection: {type(dataset).__name__}")


def to_torch_dataset(
    dataset: Any,
    *,
    channels_first: bool = True,
    include_meta: bool = True,
    rank: int | None = None,
    world_size: int | None = None,
) -> Any:
    """Returns a picklable ``torch.utils.data.IterableDataset`` backed by ``dataset``.

    Automatically shards clips/episodes across ``DataLoader(num_workers=N)`` workers and
    ``torch.distributed`` ranks, propagating ``total_workers=N`` so each DataLoader worker
    sizes its JVM/llvmpipe thread and heap budgets for ``N`` concurrent workers.
    """
    try:
        import torch  # noqa: F401
    except ImportError as exc:  # pragma: no cover
        raise ImportError('PyTorch adapter requires torch: pip install "opencrafter[torch]"') from exc

    if include_meta and getattr(dataset, "include_meta", True) is False and hasattr(dataset, "_with_include_meta"):
        dataset = dataset._with_include_meta(True)
    # Resolve clips/episodes up front so spawned DataLoader workers never re-run QualityMain / scan.
    if hasattr(dataset, "prepare"):
        dataset.prepare()
    return _make_torch_iterable_dataset(
        dataset=dataset,
        channels_first=channels_first,
        include_meta=include_meta,
        rank=rank,
        world_size=world_size,
    )


class _TorchDatasetState:
    """Picklable factory helper so ``TorchReplayDataset`` works with multiprocessing ``spawn``."""

    def __init__(
        self,
        dataset: Any,
        channels_first: bool,
        include_meta: bool,
        rank: int | None,
        world_size: int | None,
    ):
        self.dataset = dataset
        self.channels_first = channels_first
        self.include_meta = include_meta
        self.rank = rank
        self.world_size = world_size


def _rebuild_torch_dataset(state: _TorchDatasetState) -> Any:
    return _make_torch_iterable_dataset(
        dataset=state.dataset,
        channels_first=state.channels_first,
        include_meta=state.include_meta,
        rank=state.rank,
        world_size=state.world_size,
    )


def _make_torch_iterable_dataset(
    *,
    dataset: Any,
    channels_first: bool,
    include_meta: bool,
    rank: int | None,
    world_size: int | None,
) -> Any:
    import torch
    from torch.utils.data import IterableDataset, get_worker_info

    class TorchReplayDataset(IterableDataset):
        def __init__(self) -> None:
            self.dataset = dataset
            self.channels_first = channels_first
            self.include_meta = include_meta
            self.rank = rank
            self.world_size = world_size

        def set_epoch(self, epoch: int) -> None:
            self.dataset.set_epoch(epoch)

        def __reduce__(self) -> tuple[Any, tuple[Any, ...]]:
            return (
                _rebuild_torch_dataset,
                (_TorchDatasetState(self.dataset, self.channels_first, self.include_meta, self.rank, self.world_size),),
            )

        def __iter__(self) -> Iterator[dict[str, Any]]:
            r, w = _distributed_rank_and_world(torch, self.rank, self.world_size)
            worker_info = get_worker_info()
            if worker_info is not None:
                global_index = r * worker_info.num_workers + worker_info.id
                total_shards = w * worker_info.num_workers
                # Inside a DataLoader worker process, run 1 MC worker per Python worker
                # while sizing JVM/llvmpipe threads and heap for all num_workers peers on this host.
                sharded = self.dataset.shard(
                    global_index,
                    total_shards,
                    workers=1,
                    total_workers=worker_info.num_workers,
                )
            elif w > 1:
                sharded = self.dataset.shard(r, w)
            else:
                sharded = self.dataset

            src_cf = bool(getattr(self.dataset, "channels_first", False))
            stream_names: tuple[str, ...] | None = None
            cfg = getattr(self.dataset, "config", None)
            if cfg is not None and hasattr(cfg, "streams"):
                stream_names = tuple(cfg.streams)
            elif getattr(self.dataset, "streams", None) is not None:
                stream_names = tuple(self.dataset.streams)

            for raw in sharded:
                if isinstance(raw, (RenderedFrame, FrameWindow, dict)) or hasattr(raw, "as_dict"):
                    sample = _adapt_sample(
                        raw,
                        src_channels_first=src_cf,
                        dst_channels_first=self.channels_first,
                        include_meta=self.include_meta,
                        stream_names=stream_names,
                    )
                else:
                    yield raw
                    continue

                converted: dict[str, Any] = {}
                for key, value in sample.items():
                    if isinstance(value, np.ndarray):
                        arr = np.ascontiguousarray(value)
                        if not arr.flags.writeable:
                            arr = arr.copy()
                        converted[key] = torch.from_numpy(arr)
                    else:
                        converted[key] = value
                yield converted

    return TorchReplayDataset()


def to_tf_dataset(
    dataset: Any,
    *,
    channels_first: bool = False,
    include_meta: bool = False,
) -> Any:
    """Returns a ``tf.data.Dataset`` backed by ``dataset`` with static ``tf.TensorSpec`` signatures."""
    try:
        import tensorflow as tf
    except ImportError as exc:  # pragma: no cover
        raise ImportError('TensorFlow adapter requires tensorflow: pip install "opencrafter[tensorflow]"') from exc

    if include_meta and getattr(dataset, "include_meta", True) is False and hasattr(dataset, "_with_include_meta"):
        dataset = dataset._with_include_meta(True)
    streams, height, width = _dataset_stream_schema(dataset)
    window_size = getattr(dataset, "window_size", None)
    signature: dict[str, Any] = {}
    for stream in streams:
        dtype_name, channels = STREAM_SPECS[stream]
        tf_dtype = getattr(tf, dtype_name)
        spatial = (channels, height, width) if channels_first else (height, width, channels)
        shape = (window_size, *spatial) if window_size is not None else spatial
        signature[stream] = tf.TensorSpec(shape=shape, dtype=tf_dtype)

    if include_meta:
        signature["episode_id"] = tf.TensorSpec(shape=(), dtype=tf.string)
        signature["meta_json"] = tf.TensorSpec(shape=(), dtype=tf.string)
        signature["labels_json"] = tf.TensorSpec(shape=(), dtype=tf.string)

    if include_meta and getattr(dataset, "include_meta", True) is False and hasattr(dataset, "_with_include_meta"):
        dataset = dataset._with_include_meta(True)
    src_cf = bool(getattr(dataset, "channels_first", False))

    def generator() -> Iterator[dict[str, Any]]:
        for raw in dataset:
            item = _adapt_sample(
                raw,
                src_channels_first=src_cf,
                dst_channels_first=channels_first,
                include_meta=include_meta,
                stream_names=streams,
            )
            row: dict[str, Any] = {stream: item[stream] for stream in streams}
            if include_meta:
                meta_obj = item.get("metas") if window_size is not None else item.get("meta")
                label_obj = item.get("labels") if window_size is not None else item.get("label")
                row["episode_id"] = str(item.get("episode_id", "")).encode("utf-8")
                row["meta_json"] = json.dumps(meta_obj).encode("utf-8")
                row["labels_json"] = json.dumps(label_obj).encode("utf-8")
            yield row

    return tf.data.Dataset.from_generator(generator, output_signature=signature)


def to_hf_dataset(
    dataset: Any,
    *,
    channels_first: bool = False,
    include_meta: bool = True,
) -> Any:
    """Returns a HuggingFace ``datasets.IterableDataset`` backed by ``dataset``."""
    try:
        from datasets import IterableDataset as HfIterableDataset
    except ImportError as exc:  # pragma: no cover
        raise ImportError('HuggingFace adapter requires datasets: pip install "opencrafter[hf]"') from exc

    if include_meta and getattr(dataset, "include_meta", True) is False and hasattr(dataset, "_with_include_meta"):
        dataset = dataset._with_include_meta(True)
    src_cf = bool(getattr(dataset, "channels_first", False))
    cfg = getattr(dataset, "config", None)
    stream_names = tuple(cfg.streams) if (cfg is not None and hasattr(cfg, "streams")) else getattr(dataset, "streams", None)

    def generator() -> Iterator[dict[str, Any]]:
        for raw in dataset:
            yield _adapt_sample(
                raw,
                src_channels_first=src_cf,
                dst_channels_first=channels_first,
                include_meta=include_meta,
                stream_names=stream_names,
            )

    return HfIterableDataset.from_generator(generator)
