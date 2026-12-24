"""Configuration dataclasses for on-the-fly packet replay, filtering and preprocessing."""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING, Any, Callable, Mapping, Sequence

if TYPE_CHECKING:
    from .clips import Clip
    from .worker import RenderedFrame

VALID_STREAMS = ("rgb", "optical_flow", "scene_flow", "depth", "flow_occluded")
VALID_BACKENDS = ("profile", "opengl", "vulkan")
VALID_DISPLAYS = ("offscreen", "xvfb", "native")
VALID_LABELS = ("combat", "building", "traveling")

STREAM_SPECS: dict[str, tuple[str, int]] = {
    "rgb": ("uint8", 3),
    "optical_flow": ("float32", 2),
    "scene_flow": ("float32", 3),
    "depth": ("float32", 1),
    "flow_occluded": ("bool", 1),
}


@dataclass(frozen=True)
class PreprocessConfig:
    """Replay preprocessing toggles mirroring Java ``EncodeConfig.Preprocess``."""

    enabled: bool = True
    slot_pruning: bool = True
    rotation_merging: bool = True
    offhand_airplace: bool = True
    silent_swap_expansion: bool = True
    out_of_world_digs: bool = True
    auto_close_inventory: bool = True
    snap_teleports: bool = True

    def to_java_dict(self) -> dict[str, bool]:
        return {
            "enabled": self.enabled,
            "slotPruning": self.slot_pruning,
            "rotationMerging": self.rotation_merging,
            "offhandAirplace": self.offhand_airplace,
            "silentSwapExpansion": self.silent_swap_expansion,
            "outOfWorldDigs": self.out_of_world_digs,
            "autoCloseInventory": self.auto_close_inventory,
            "snapTeleports": self.snap_teleports,
        }

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | PreprocessConfig | None) -> PreprocessConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data

        def pick(snake: str, camel: str, default: bool) -> bool:
            if snake in data:
                return bool(data[snake])
            if camel in data:
                return bool(data[camel])
            return default

        return cls(
            enabled=pick("enabled", "enabled", True),
            slot_pruning=pick("slot_pruning", "slotPruning", True),
            rotation_merging=pick("rotation_merging", "rotationMerging", True),
            offhand_airplace=pick("offhand_airplace", "offhandAirplace", True),
            silent_swap_expansion=pick("silent_swap_expansion", "silentSwapExpansion", True),
            out_of_world_digs=pick("out_of_world_digs", "outOfWorldDigs", True),
            auto_close_inventory=pick("auto_close_inventory", "autoCloseInventory", True),
            snap_teleports=pick("snap_teleports", "snapTeleports", True),
        )


@dataclass(frozen=True)
class ReplayConfig:
    """Capture, device and preprocessing settings for on-the-fly rendering.

    By default ``gpu=None`` runs in CPU-only mode: if the CPU has an accessible integrated GPU
    (consumer Intel/AMD iGPU), it is used automatically to accelerate rendering without touching
    discrete training GPUs; otherwise Mesa software rendering (llvmpipe/Lavapipe) is used.
    Specify ``gpu`` explicitly to target a particular GPU (e.g. ``"discrete"``, ``"integrated"``,
    ``"0000:01:00.0"``, ``"renderD128"``, ``"cuda:0"``, ``0``, or ``"cpu"`` for strict software CPU).
    """

    fps: float = 20.0
    tick_phase: float = 0.5
    width: int = 864
    height: int = 480
    streams: tuple[str, ...] = ("rgb",)
    gpu: str | None = None
    backend: str = "profile"
    display: str = "offscreen"
    chunk_settle_frames: int = 30
    start_seconds: float = 0.0
    max_seconds: float = 0.0
    s2c_delay_millis: int = -1
    server_resource_packs: bool = False
    use_profile_main_hand: bool = True
    preprocess: PreprocessConfig = field(default_factory=PreprocessConfig)
    render_threads: int | None = None
    jvm_threads: int | None = None
    jvm_max_heap: str | None = None

    def __post_init__(self) -> None:
        if not isinstance(self.streams, tuple):
            object.__setattr__(self, "streams", tuple(self.streams))
        if not isinstance(self.preprocess, PreprocessConfig):
            object.__setattr__(self, "preprocess", PreprocessConfig.from_mapping(self.preprocess))
        if isinstance(self.gpu, int) and not isinstance(self.gpu, bool):
            object.__setattr__(self, "gpu", str(self.gpu))
        elif isinstance(self.gpu, str):
            stripped = self.gpu.strip()
            object.__setattr__(self, "gpu", stripped if stripped else None)
        object.__setattr__(self, "backend", self.backend.lower())
        object.__setattr__(self, "display", self.display.lower())
        self.validate()

    def validate(self) -> None:
        if self.backend not in VALID_BACKENDS:
            raise ValueError(f"backend must be one of {VALID_BACKENDS}, got {self.backend!r}")
        if self.display not in VALID_DISPLAYS:
            raise ValueError(f"display must be one of {VALID_DISPLAYS}, got {self.display!r}")
        if self.width <= 0 or self.height <= 0:
            raise ValueError(f"invalid dimensions {self.width}x{self.height}")
        if self.fps <= 0 or not (self.fps < float("inf")):
            raise ValueError(f"invalid fps {self.fps}")
        if self.start_seconds < 0 or self.max_seconds < 0:
            raise ValueError("start_seconds and max_seconds must be non-negative")
        if self.render_threads is not None and self.render_threads < 1:
            raise ValueError("render_threads must be >= 1")
        if self.jvm_threads is not None and self.jvm_threads < 1:
            raise ValueError("jvm_threads must be >= 1")
        if not self.streams or len(set(self.streams)) != len(self.streams):
            raise ValueError("streams must be non-empty and contain no duplicates")
        for name in self.streams:
            if name not in VALID_STREAMS:
                hint = " (renamed to 'optical_flow')" if name == "flow" else ""
                raise ValueError(f"unknown vision stream {name!r}{hint}; valid: {VALID_STREAMS}")

    @property
    def effective_gpu_request(self) -> str:
        """Java ``RenderDevice`` selector: ``cpu-auto`` when ``gpu`` is unspecified."""
        return "cpu-auto" if self.gpu is None else self.gpu

    def to_java_dict(self, *, resolved_gpu: str | None = None) -> dict[str, Any]:
        return {
            "fps": float(self.fps),
            "tickPhase": float(self.tick_phase),
            "width": int(self.width),
            "height": int(self.height),
            "gpu": resolved_gpu if resolved_gpu is not None else self.effective_gpu_request,
            "backend": self.backend,
            "streams": list(self.streams),
            "chunkSettleFrames": int(self.chunk_settle_frames),
            "startSeconds": float(self.start_seconds),
            "maxSeconds": float(self.max_seconds),
            "s2cDelayMillis": int(self.s2c_delay_millis),
            "serverResourcePacks": bool(self.server_resource_packs),
            "useProfileMainHand": bool(self.use_profile_main_hand),
            "preprocess": self.preprocess.to_java_dict(),
        }

    def with_overrides(self, **kwargs: Any) -> ReplayConfig:
        data = {
            "fps": self.fps,
            "tick_phase": self.tick_phase,
            "width": self.width,
            "height": self.height,
            "streams": self.streams,
            "gpu": self.gpu,
            "backend": self.backend,
            "display": self.display,
            "chunk_settle_frames": self.chunk_settle_frames,
            "start_seconds": self.start_seconds,
            "max_seconds": self.max_seconds,
            "s2c_delay_millis": self.s2c_delay_millis,
            "server_resource_packs": self.server_resource_packs,
            "use_profile_main_hand": self.use_profile_main_hand,
            "preprocess": self.preprocess,
            "render_threads": self.render_threads,
            "jvm_threads": self.jvm_threads,
            "jvm_max_heap": self.jvm_max_heap,
        }
        data.update(kwargs)
        return ReplayConfig(**data)

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | ReplayConfig | None) -> ReplayConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data

        def pick(snake: str, camel: str, default: Any) -> Any:
            if snake in data:
                return data[snake]
            if camel in data:
                return data[camel]
            return default

        streams = pick("streams", "streams", ("rgb",))
        if isinstance(streams, str):
            streams = (streams,)
        raw_gpu = pick("gpu", "gpu", None)
        gpu_value = None if raw_gpu is None else str(raw_gpu)
        return cls(
            fps=float(pick("fps", "fps", 20.0)),
            tick_phase=float(pick("tick_phase", "tickPhase", 0.5)),
            width=int(pick("width", "width", 864)),
            height=int(pick("height", "height", 480)),
            streams=tuple(streams),
            gpu=gpu_value,
            backend=str(pick("backend", "backend", "profile")),
            display=str(pick("display", "display", "offscreen")),
            chunk_settle_frames=int(pick("chunk_settle_frames", "chunkSettleFrames", 30)),
            start_seconds=float(pick("start_seconds", "startSeconds", 0.0)),
            max_seconds=float(pick("max_seconds", "maxSeconds", 0.0)),
            s2c_delay_millis=int(pick("s2c_delay_millis", "s2cDelayMillis", -1)),
            server_resource_packs=bool(pick("server_resource_packs", "serverResourcePacks", False)),
            use_profile_main_hand=bool(pick("use_profile_main_hand", "useProfileMainHand", True)),
            preprocess=PreprocessConfig.from_mapping(pick("preprocess", "preprocess", None)),
            render_threads=pick("render_threads", "renderThreads", None),
            jvm_threads=pick("jvm_threads", "jvmThreads", None),
            jvm_max_heap=pick("jvm_max_heap", "jvmMaxHeap", None),
        )

    @classmethod
    def from_json(cls, source: str | Path | Mapping[str, Any]) -> ReplayConfig:
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        path = Path(source)
        return cls.from_mapping(json.loads(path.read_text(encoding="utf-8")))


@dataclass(frozen=True)
class FilterConfig:
    """Packet quality filtering, gameplay labeling and custom clip/frame filters.

    - ``quality=True`` runs ``QualityMain`` (offline 26.3 packet quality filter) when given raw
      packet directories; skipped automatically when the input is already a ``clips.jsonl``.
    - ``label=True`` (or a precomputed ``labels_path``) attaches time-aligned gameplay labels
      (``combat``, ``building``, ``traveling``) and enables ``allowed_labels`` / ``supported_only``
      pre-render span slicing.
    - ``clip_filter`` filters clips *before* launching/replaying them in Minecraft.
    - ``frame_filter`` filters rendered frames on the fly before windowing/collation.
    """

    quality: bool = True
    cache_dir: str | Path | None = None
    output_dir: str | Path | None = None
    workers: int = 2
    label: bool = False
    labels_path: str | Path | None = None
    allowed_labels: tuple[str, ...] | None = None
    supported_only: bool = False
    min_duration_seconds: float = 0.0
    max_duration_seconds: float | None = None
    split_long_clips: bool = False
    clip_filter: Callable[[Clip], bool] | None = None
    frame_filter: Callable[[RenderedFrame], bool] | None = None

    def __post_init__(self) -> None:
        if self.allowed_labels is not None:
            normalized = tuple(lbl.lower() for lbl in self.allowed_labels)
            for lbl in normalized:
                if lbl not in VALID_LABELS:
                    raise ValueError(f"unknown gameplay label {lbl!r}; valid: {VALID_LABELS}")
            object.__setattr__(self, "allowed_labels", normalized)
        if self.workers < 1:
            raise ValueError("filter workers must be >= 1")
        if self.min_duration_seconds < 0:
            raise ValueError("min_duration_seconds must be >= 0")
        if self.max_duration_seconds is not None and self.max_duration_seconds <= 0:
            raise ValueError("max_duration_seconds must be > 0")


def coerce_replay_config(
    config: ReplayConfig | Mapping[str, Any] | str | Path | None,
    preprocess: PreprocessConfig | Mapping[str, Any] | None = None,
    gpu: str | int | None = None,
) -> ReplayConfig:
    if isinstance(config, (str, Path)):
        resolved = ReplayConfig.from_json(config)
    else:
        resolved = ReplayConfig.from_mapping(config)
    overrides: dict[str, Any] = {}
    if preprocess is not None:
        overrides["preprocess"] = PreprocessConfig.from_mapping(preprocess)
    if gpu is not None:
        overrides["gpu"] = str(gpu) if isinstance(gpu, int) and not isinstance(gpu, bool) else gpu
    if overrides:
        resolved = resolved.with_overrides(**overrides)
    return resolved


def coerce_paths(inputs: str | Path | Sequence[str | Path]) -> tuple[Path, ...]:
    if isinstance(inputs, (str, Path)):
        return (Path(inputs),)
    paths = tuple(Path(p) for p in inputs)
    if not paths:
        raise ValueError("at least one packet input path is required")
    return paths
