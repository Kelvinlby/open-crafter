"""On-the-fly packet replay, filtering, preprocessing and CPU/GPU rendering for ML dataloaders.

Streams raw rendered frames directly from headless Minecraft workers without encoding video files
or writing episodes to disk::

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
        rgb = window["rgb"]        # (16, 360, 640, 3) uint8
        flow = window["optical_flow"]  # (16, 360, 640, 2) float32
"""

from pathlib import Path
from typing import Any

from .adapters import collate_numpy, iter_batches, to_hf_dataset, to_tf_dataset, to_torch_dataset, torch_collate
from .clips import (
    Clip,
    ClipLabels,
    LabelSpan,
    apply_clip_filters,
    attach_labels,
    filter_recordings,
    label_recordings,
    load_clips_jsonl,
    load_labels_jsonl_gz,
)
from .config import (
    STREAM_SPECS,
    VALID_BACKENDS,
    VALID_DISPLAYS,
    VALID_LABELS,
    VALID_STREAMS,
    FilterConfig,
    PreprocessConfig,
    ReplayConfig,
)
from .dataset import FrameWindow, PacketDataset
from .runtime import JavaRuntime, LaunchSpec, resolve_launch_spec
from .worker import RenderedEpisode, RenderedFrame, ReplayWorker, ReplayWorkerError


def list_render_devices(
    *,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> list[dict[str, Any]]:
    """Returns accessible Linux DRM render devices (``kind``, ``pci``, ``vendor``, ``node``)."""
    return JavaRuntime(resolve_launch_spec(launch_spec, project_dir)).list_devices()


__all__ = [
    "Clip",
    "ClipLabels",
    "FilterConfig",
    "FrameWindow",
    "JavaRuntime",
    "LabelSpan",
    "LaunchSpec",
    "PacketDataset",
    "PreprocessConfig",
    "RenderedEpisode",
    "RenderedFrame",
    "ReplayConfig",
    "ReplayWorker",
    "ReplayWorkerError",
    "STREAM_SPECS",
    "VALID_BACKENDS",
    "VALID_DISPLAYS",
    "VALID_LABELS",
    "VALID_STREAMS",
    "apply_clip_filters",
    "attach_labels",
    "collate_numpy",
    "filter_recordings",
    "iter_batches",
    "label_recordings",
    "list_render_devices",
    "load_clips_jsonl",
    "load_labels_jsonl_gz",
    "resolve_launch_spec",
    "to_hf_dataset",
    "to_tf_dataset",
    "to_torch_dataset",
    "torch_collate",
]
