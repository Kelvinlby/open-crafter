"""Adapters connecting ``PacketDataset`` to dataloaders of all kinds.

Supports plain NumPy/JAX batching, PyTorch ``DataLoader`` / ``IterableDataset`` (with automatic
worker & distributed sharding), TensorFlow ``tf.data.Dataset`` and HuggingFace ``datasets``.
All ML framework imports are lazy so the core package stays lightweight (only ``numpy``).
"""

from __future__ import annotations

import json
from typing import TYPE_CHECKING, Any, Iterable, Iterator, Sequence

import numpy as np

from .config import STREAM_SPECS
from .dataset import FrameWindow
from .worker import RenderedFrame

if TYPE_CHECKING:
    from .dataset import PacketDataset


def _to_plain_dict(sample: Any, *, channels_first: bool, include_meta: bool) -> dict[str, Any]:
    if isinstance(sample, (RenderedFrame, FrameWindow)):
        return sample.as_dict(channels_first=channels_first, include_meta=include_meta)
    if isinstance(sample, dict):
        return sample
    raise TypeError(f"Expected RenderedFrame, FrameWindow or dict, got {type(sample).__name__}")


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
    keys = list(dicts[0].keys())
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
    channels_first: bool = False,
    include_meta: bool = True,
) -> Iterator[dict[str, Any]]:
    """Yields collated NumPy batches of size ``batch_size`` (ideal for JAX, Flax and custom loops)."""
    if batch_size < 1:
        raise ValueError("batch_size must be >= 1")
    buf: list[Any] = []
    for sample in samples:
        buf.append(sample)
        if len(buf) == batch_size:
            yield collate_numpy(buf, channels_first=channels_first, include_meta=include_meta)
            buf.clear()
    if buf and not drop_last:
        yield collate_numpy(buf, channels_first=channels_first, include_meta=include_meta)


def torch_collate(samples: Sequence[dict[str, Any]]) -> dict[str, Any]:
    """PyTorch ``DataLoader(collate_fn=torch_collate)`` that stacks tensors and preserves variable-length metadata."""
    import torch

    if not samples:
        raise ValueError("cannot collate an empty batch")
    batch: dict[str, Any] = {}
    for key in samples[0].keys():
        values = [s.get(key) for s in samples]
        if all(torch.is_tensor(v) for v in values):
            batch[key] = torch.stack(values, dim=0)
        elif all(isinstance(v, np.ndarray) for v in values):
            batch[key] = torch.from_numpy(np.stack(values, axis=0))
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


def to_torch_dataset(
    dataset: PacketDataset,
    *,
    channels_first: bool = True,
    include_meta: bool = True,
    rank: int | None = None,
    world_size: int | None = None,
) -> Any:
    """Returns a picklable ``torch.utils.data.IterableDataset`` backed by ``dataset``.

    Automatically shards clips across ``DataLoader(num_workers=N)`` workers and ``torch.distributed``
    ranks so each PyTorch worker owns one persistent Minecraft CPU renderer without duplicating clips.
    """
    try:
        import torch  # noqa: F401
    except ImportError as exc:  # pragma: no cover
        raise ImportError('PyTorch adapter requires torch: pip install "opencrafter[torch]"') from exc

    # Resolve clips up front so spawned DataLoader workers never re-run QualityMain / scan.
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
        dataset: PacketDataset,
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
    dataset: PacketDataset,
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
                # Inside a DataLoader worker process, default to 1 MC worker per Python worker.
                sharded = self.dataset.shard(global_index, total_shards, workers=1)
            elif w > 1:
                sharded = self.dataset.shard(r, w)
            else:
                sharded = self.dataset

            transpose = self.channels_first and not self.dataset.channels_first
            for raw in sharded:
                if isinstance(raw, (RenderedFrame, FrameWindow)):
                    sample = raw.as_dict(channels_first=transpose, include_meta=self.include_meta)
                elif isinstance(raw, dict):
                    sample = dict(raw)
                else:
                    yield raw
                    continue

                converted: dict[str, Any] = {}
                for key, value in sample.items():
                    if isinstance(value, np.ndarray):
                        converted[key] = torch.from_numpy(np.ascontiguousarray(value))
                    else:
                        converted[key] = value
                yield converted

    return TorchReplayDataset()


def to_tf_dataset(
    dataset: PacketDataset,
    *,
    channels_first: bool = False,
    include_meta: bool = False,
) -> Any:
    """Returns a ``tf.data.Dataset`` backed by ``dataset`` with static ``tf.TensorSpec`` shapes."""
    try:
        import tensorflow as tf
    except ImportError as exc:  # pragma: no cover
        raise ImportError('TensorFlow adapter requires tensorflow: pip install "opencrafter[tensorflow]"') from exc

    cfg = dataset.config
    signature: dict[str, Any] = {}
    for stream in cfg.streams:
        dtype_name, channels = STREAM_SPECS[stream]
        tf_dtype = getattr(tf, dtype_name)
        spatial = (channels, cfg.height, cfg.width) if channels_first else (cfg.height, cfg.width, channels)
        shape = (dataset.window_size, *spatial) if dataset.window_size is not None else spatial
        signature[stream] = tf.TensorSpec(shape=shape, dtype=tf_dtype)

    if include_meta:
        signature["meta_json"] = tf.TensorSpec(shape=(), dtype=tf.string)

    transpose = channels_first and not dataset.channels_first

    def generator() -> Iterator[dict[str, Any]]:
        for raw in dataset:
            item = _to_plain_dict(raw, channels_first=transpose, include_meta=include_meta)
            row: dict[str, Any] = {stream: item[stream] for stream in cfg.streams}
            if include_meta:
                meta_obj = item.get("metas") if dataset.window_size is not None else item.get("meta")
                row["meta_json"] = json.dumps(meta_obj).encode("utf-8")
            yield row

    return tf.data.Dataset.from_generator(generator, output_signature=signature)


def to_hf_dataset(
    dataset: PacketDataset,
    *,
    channels_first: bool = False,
    include_meta: bool = True,
) -> Any:
    """Returns a HuggingFace ``datasets.IterableDataset`` backed by ``dataset``."""
    try:
        from datasets import IterableDataset as HfIterableDataset
    except ImportError as exc:  # pragma: no cover
        raise ImportError('HuggingFace adapter requires datasets: pip install "opencrafter[hf]"') from exc

    transpose = channels_first and not dataset.channels_first

    def generator() -> Iterator[dict[str, Any]]:
        for raw in dataset:
            yield _to_plain_dict(raw, channels_first=transpose, include_meta=include_meta)

    return HfIterableDataset.from_generator(generator)
