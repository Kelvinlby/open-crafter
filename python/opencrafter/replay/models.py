"""Shared data models for rendered frames, temporal windows, and render devices."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping, Sequence

import numpy as np

from .clips import Clip

__all__ = [
    "FrameWindow",
    "RenderDevice",
    "RenderedFrame",
    "build_window",
    "transpose_array_channels",
    "transpose_item",
]


@dataclass(frozen=True)
class RenderDevice:
    """Resolved rendering device metadata returned by ``StreamPrepMain resolve-device``."""

    kind: str
    pci: str = ""
    vendor: str = ""
    node: str = ""
    worker_gpu: str = "cpu"
    env: Mapping[str, str] = field(default_factory=dict)
    unset: tuple[str, ...] = ()
    data_version: int | None = None
    native_protocol: int | None = None
    minecraft_version: str | None = None

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> RenderDevice:
        kind = str(data.get("kind", "cpu"))
        pci = str(data.get("pci", ""))
        return cls(
            kind=kind,
            pci=pci,
            vendor=str(data.get("vendor", "")),
            node=str(data.get("node", "")),
            worker_gpu=str(data.get("workerGpu") or pci or kind or "cpu"),
            env=dict(data.get("env") or {}),
            unset=tuple(data.get("unset") or ()),
            data_version=int(data["dataVersion"]) if data.get("dataVersion") is not None else None,
            native_protocol=int(data["nativeProtocol"]) if data.get("nativeProtocol") is not None else None,
            minecraft_version=str(data["minecraftVersion"]) if data.get("minecraftVersion") is not None else None,
        )


@dataclass
class RenderedFrame:
    """One frame rendered on the fly from a packet recording.

    Access streams with ``frame["rgb"]``, ``frame["optical_flow"]``, ``frame["depth"]``,
    ``frame["scene_flow"]`` or ``frame["flow_occluded"]``.
    """

    index: int
    capture_nanos: int
    streams: dict[str, np.ndarray]
    meta: dict[str, Any]
    episode_id: str
    clip: Clip | None = None
    label: dict[str, Any] | None = None

    def __getitem__(self, name: str) -> np.ndarray:
        return self.streams[name]

    def __contains__(self, name: str) -> bool:
        return name in self.streams

    def as_dict(self, *, channels_first: bool = False, include_meta: bool = True) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for name, array in self.streams.items():
            out[name] = transpose_array_channels(array, to_channels_first=True) if channels_first else array
        out["frame_index"] = self.index
        out["capture_nanos"] = self.capture_nanos
        out["episode_id"] = self.episode_id
        if self.label is not None:
            out["label"] = self.label
        if include_meta:
            out["meta"] = self.meta
        return out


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
            out[name] = transpose_array_channels(array, to_channels_first=True) if channels_first else array
        out["episode_id"] = self.episode_id
        out["start_frame"] = self.start_frame
        out["frame_indices"] = self.frame_indices
        if any(lbl is not None for lbl in self.labels):
            out["labels"] = self.labels
        if include_meta:
            out["metas"] = self.metas
        return out


def transpose_array_channels(array: np.ndarray, *, to_channels_first: bool) -> np.ndarray:
    """Transposes an image ``(H, W, C)`` or window ``(T, H, W, C)`` array between channels-last and channels-first."""
    if array.ndim == 3:
        axes = (2, 0, 1) if to_channels_first else (1, 2, 0)
        return np.ascontiguousarray(np.transpose(array, axes))
    if array.ndim == 4:
        axes = (0, 3, 1, 2) if to_channels_first else (0, 2, 3, 1)
        return np.ascontiguousarray(np.transpose(array, axes))
    return array


def build_window(frames: Sequence[Any]) -> FrameWindow:
    """Stacks ``T`` consecutive frame-like objects into a ``FrameWindow``."""
    stream_names = list(frames[0].streams.keys())
    stacked = {name: np.stack([f.streams[name] for f in frames], axis=0) for name in stream_names}
    return FrameWindow(
        streams=stacked,
        metas=[f.meta for f in frames],
        labels=[getattr(f, "label", None) for f in frames],
        episode_id=frames[0].episode_id,
        start_frame=frames[0].index,
        frame_indices=[f.index for f in frames],
        clip=getattr(frames[0], "clip", None),
    )


def transpose_item(item: RenderedFrame | FrameWindow, *, to_channels_first: bool = True) -> RenderedFrame | FrameWindow:
    """Returns a copy of a ``RenderedFrame`` or ``FrameWindow`` with transposed stream axes."""
    if isinstance(item, RenderedFrame):
        return RenderedFrame(
            index=item.index,
            capture_nanos=item.capture_nanos,
            streams={k: transpose_array_channels(v, to_channels_first=to_channels_first) for k, v in item.streams.items()},
            meta=item.meta,
            episode_id=item.episode_id,
            clip=item.clip,
            label=item.label,
        )
    return FrameWindow(
        streams={k: transpose_array_channels(v, to_channels_first=to_channels_first) for k, v in item.streams.items()},
        metas=item.metas,
        labels=item.labels,
        episode_id=item.episode_id,
        start_frame=item.start_frame,
        frame_indices=item.frame_indices,
        clip=item.clip,
    )
