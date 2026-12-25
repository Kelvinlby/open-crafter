"""On-the-fly packet replay, filtering, labeling, encoding, and ML dataloaders.

Streams raw rendered frames directly from headless Minecraft workers without encoding video files
or writing episodes to disk, or commands the offline Java encoder pipeline::

    from opencrafter.replay import FilterConfig, PacketDataset, PreprocessConfig, ReplayConfig

    dataset = PacketDataset(
        packets="/path/to/packets_or_clips.jsonl",
        profile="/path/to/minecraft/profile",
        filter=FilterConfig(quality=True, cache_dir="/path/to/cache"),
        config=ReplayConfig(
            gpu="cpu",
            width=640,
            height=360,
            fps=20,
            streams=("rgb", "optical_flow"),
            preprocess=PreprocessConfig(enabled=True, rotation_merging=True),
        ),
        window_size=16,
    )
    for window in dataset:
        rgb = window["rgb"]            # (16, 360, 640, 3) uint8
        flow = window["optical_flow"]  # (16, 360, 640, 2) float32
"""

from __future__ import annotations

from pathlib import Path
from typing import Any

from .adapters import collate_numpy, iter_batches, to_hf_dataset, to_tf_dataset, to_torch_dataset, torch_collate
from .clips import (
    Clip,
    ClipLabels,
    LabelSpan,
    apply_clip_filters,
    attach_labels,
    load_clips_jsonl,
    load_labels_jsonl_gz,
    write_clips_jsonl,
)
from .config import (
    STREAM_SPECS,
    VALID_BACKENDS,
    VALID_DEPTH_PRECISIONS,
    VALID_DISPLAYS,
    VALID_FLOAT_PRECISIONS,
    VALID_LABELS,
    VALID_STREAMS,
    CutConfig,
    DepthStreamConfig,
    EncodeConfig,
    EncodeOptions,
    FilterConfig,
    FloatStreamConfig,
    LabelConfig,
    PreprocessConfig,
    QualityConfig,
    ReplayConfig,
    RgbCodecConfig,
    ViaConfig,
)
from .dataset import PacketDataset
from .models import FrameWindow, RenderDevice, RenderedFrame
from .pipeline import (
    cut_recordings,
    encode_recordings,
    filter_recordings,
    label_recordings,
    resolve_clips,
    translate_recordings,
)
from .profile import prepare_worker_profile
from .runtime import JavaRuntime, LaunchSpec, resolve_launch_spec
from .worker import RenderedEpisode, ReplayWorker, ReplayWorkerError


def list_render_devices(
    *,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> list[dict[str, Any]]:
    """Returns accessible Linux DRM render devices (``kind``, ``pci``, ``vendor``, ``node``)."""
    return JavaRuntime(resolve_launch_spec(launch_spec, project_dir)).list_devices()


def __getattr__(name: str) -> Any:
    if name == "EncodedDataset":
        from ..episode import EncodedDataset

        return EncodedDataset
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")


__all__ = [
    "Clip",
    "ClipLabels",
    "CutConfig",
    "DepthStreamConfig",
    "EncodeConfig",
    "EncodeOptions",
    "EncodedDataset",
    "FilterConfig",
    "FloatStreamConfig",
    "FrameWindow",
    "JavaRuntime",
    "LabelConfig",
    "LabelSpan",
    "LaunchSpec",
    "PacketDataset",
    "PreprocessConfig",
    "QualityConfig",
    "RenderDevice",
    "RenderedEpisode",
    "RenderedFrame",
    "ReplayConfig",
    "ReplayWorker",
    "ReplayWorkerError",
    "RgbCodecConfig",
    "STREAM_SPECS",
    "VALID_BACKENDS",
    "VALID_DEPTH_PRECISIONS",
    "VALID_DISPLAYS",
    "VALID_FLOAT_PRECISIONS",
    "VALID_LABELS",
    "VALID_STREAMS",
    "ViaConfig",
    "apply_clip_filters",
    "attach_labels",
    "collate_numpy",
    "cut_recordings",
    "encode_recordings",
    "filter_recordings",
    "iter_batches",
    "label_recordings",
    "list_render_devices",
    "load_clips_jsonl",
    "load_labels_jsonl_gz",
    "prepare_worker_profile",
    "resolve_clips",
    "resolve_launch_spec",
    "to_hf_dataset",
    "to_tf_dataset",
    "to_torch_dataset",
    "torch_collate",
    "translate_recordings",
    "write_clips_jsonl",
]
