"""Serializable configuration dataclasses for packet replay, filtering, labeling, and encoding."""

from __future__ import annotations

import json
import math
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import TYPE_CHECKING, Any, Callable, Mapping, Sequence

if TYPE_CHECKING:
    from .clips import Clip
    from .models import RenderedFrame

VALID_STREAMS = ("rgb", "optical_flow", "scene_flow", "depth", "flow_occluded")
VALID_BACKENDS = ("profile", "opengl", "vulkan")
VALID_DISPLAYS = ("offscreen", "xvfb", "native")
VALID_LABELS = ("combat", "building", "traveling")
VALID_FLOAT_PRECISIONS = ("f16", "f32", "q16")
VALID_DEPTH_PRECISIONS = ("f16", "f32")

STREAM_SPECS: dict[str, tuple[str, int]] = {
    "rgb": ("uint8", 3),
    "optical_flow": ("float32", 2),
    "scene_flow": ("float32", 3),
    "depth": ("float32", 1),
    "flow_occluded": ("bool", 1),
}


def _pick(data: Mapping[str, Any], snake: str, camel: str, default: Any) -> Any:
    if snake in data:
        return data[snake]
    if camel in data:
        return data[camel]
    return default


def _normalize_gpu(gpu: str | int | None) -> str | None:
    if isinstance(gpu, int) and not isinstance(gpu, bool):
        return str(gpu)
    if isinstance(gpu, str):
        stripped = gpu.strip()
        return stripped if stripped else None
    return gpu


def _validate_capture_common(
    *,
    fps: float,
    tick_phase: float,
    width: int,
    height: int,
    backend: str,
    streams: tuple[str, ...],
    start_seconds: float,
    max_seconds: float,
) -> None:
    if backend not in VALID_BACKENDS:
        raise ValueError(f"backend must be one of {VALID_BACKENDS}, got {backend!r}")
    if width <= 0 or height <= 0:
        raise ValueError(f"invalid dimensions {width}x{height}")
    if fps <= 0 or not math.isfinite(fps):
        raise ValueError(f"invalid fps {fps}")
    if not math.isfinite(tick_phase):
        raise ValueError(f"invalid tick_phase {tick_phase}")
    if start_seconds < 0 or max_seconds < 0 or not math.isfinite(start_seconds) or not math.isfinite(max_seconds):
        raise ValueError("start_seconds and max_seconds must be finite and non-negative")
    if not streams or len(set(streams)) != len(streams):
        raise ValueError("streams must be non-empty and contain no duplicates")
    for name in streams:
        if name not in VALID_STREAMS:
            hint = " (renamed to 'optical_flow')" if name == "flow" else ""
            raise ValueError(f"unknown vision stream {name!r}{hint}; valid: {VALID_STREAMS}")


@dataclass(frozen=True)
class ViaConfig:
    """ViaVersion protocol translation settings mirroring Java ``ViaConfig``."""

    enabled: bool = True
    max_failure_share: float = 0.001
    min_failure_allowance: int = 10
    cache_dir: str | Path | None = None

    def __post_init__(self) -> None:
        if not (0.0 <= self.max_failure_share <= 1.0):
            raise ValueError(f"max_failure_share must be in [0, 1], got {self.max_failure_share}")
        if self.min_failure_allowance < 0:
            raise ValueError(f"min_failure_allowance must be >= 0, got {self.min_failure_allowance}")

    def to_java_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "enabled": bool(self.enabled),
            "maxFailureShare": float(self.max_failure_share),
            "minFailureAllowance": int(self.min_failure_allowance),
            "cacheDir": str(Path(self.cache_dir).expanduser()) if self.cache_dir is not None else None,
        }
        return out

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | ViaConfig | None) -> ViaConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            enabled=bool(_pick(data, "enabled", "enabled", True)),
            max_failure_share=float(_pick(data, "max_failure_share", "maxFailureShare", 0.001)),
            min_failure_allowance=int(_pick(data, "min_failure_allowance", "minFailureAllowance", 10)),
            cache_dir=_pick(data, "cache_dir", "cacheDir", None),
        )


@dataclass(frozen=True)
class PreprocessConfig:
    """Replay preprocessing toggles and thresholds mirroring Java ``EncodeConfig.Preprocess``."""

    enabled: bool = True
    slot_pruning: bool = True
    rotation_merging: bool = True
    offhand_airplace: bool = True
    silent_swap_expansion: bool = True
    out_of_world_digs: bool = True
    auto_close_inventory: bool = True
    snap_teleports: bool = True
    max_dig_reach_blocks: float = 10.0
    max_active_dig_distance: float = 8.0
    max_idle_dig_ticks: int = 40
    inventory_close_grace_ticks: int = 20
    rotation_lookahead_ticks: int = 20
    teleport_snap_distance: float = 5.0
    min_world_y: int = -64
    max_world_y: int = 320

    def __post_init__(self) -> None:
        if self.max_dig_reach_blocks <= 0 or not math.isfinite(self.max_dig_reach_blocks):
            raise ValueError("max_dig_reach_blocks must be positive and finite")
        if self.max_active_dig_distance <= 0 or not math.isfinite(self.max_active_dig_distance):
            raise ValueError("max_active_dig_distance must be positive and finite")
        if self.max_idle_dig_ticks < 0:
            raise ValueError("max_idle_dig_ticks must be >= 0")
        if self.inventory_close_grace_ticks < 0:
            raise ValueError("inventory_close_grace_ticks must be >= 0")
        if self.rotation_lookahead_ticks < 1:
            raise ValueError("rotation_lookahead_ticks must be >= 1")
        if self.teleport_snap_distance <= 0 or not math.isfinite(self.teleport_snap_distance):
            raise ValueError("teleport_snap_distance must be positive and finite")
        if self.min_world_y >= self.max_world_y:
            raise ValueError(f"min_world_y ({self.min_world_y}) must be < max_world_y ({self.max_world_y})")

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "enabled": bool(self.enabled),
            "slotPruning": bool(self.slot_pruning),
            "rotationMerging": bool(self.rotation_merging),
            "offhandAirplace": bool(self.offhand_airplace),
            "silentSwapExpansion": bool(self.silent_swap_expansion),
            "outOfWorldDigs": bool(self.out_of_world_digs),
            "autoCloseInventory": bool(self.auto_close_inventory),
            "snapTeleports": bool(self.snap_teleports),
            "maxDigReachBlocks": float(self.max_dig_reach_blocks),
            "maxActiveDigDistance": float(self.max_active_dig_distance),
            "maxIdleDigTicks": int(self.max_idle_dig_ticks),
            "inventoryCloseGraceTicks": int(self.inventory_close_grace_ticks),
            "rotationLookaheadTicks": int(self.rotation_lookahead_ticks),
            "teleportSnapDistance": float(self.teleport_snap_distance),
            "minWorldY": int(self.min_world_y),
            "maxWorldY": int(self.max_world_y),
        }

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | PreprocessConfig | None) -> PreprocessConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            enabled=bool(_pick(data, "enabled", "enabled", True)),
            slot_pruning=bool(_pick(data, "slot_pruning", "slotPruning", True)),
            rotation_merging=bool(_pick(data, "rotation_merging", "rotationMerging", True)),
            offhand_airplace=bool(_pick(data, "offhand_airplace", "offhandAirplace", True)),
            silent_swap_expansion=bool(_pick(data, "silent_swap_expansion", "silentSwapExpansion", True)),
            out_of_world_digs=bool(_pick(data, "out_of_world_digs", "outOfWorldDigs", True)),
            auto_close_inventory=bool(_pick(data, "auto_close_inventory", "autoCloseInventory", True)),
            snap_teleports=bool(_pick(data, "snap_teleports", "snapTeleports", True)),
            max_dig_reach_blocks=float(_pick(data, "max_dig_reach_blocks", "maxDigReachBlocks", 10.0)),
            max_active_dig_distance=float(_pick(data, "max_active_dig_distance", "maxActiveDigDistance", 8.0)),
            max_idle_dig_ticks=int(_pick(data, "max_idle_dig_ticks", "maxIdleDigTicks", 40)),
            inventory_close_grace_ticks=int(_pick(data, "inventory_close_grace_ticks", "inventoryCloseGraceTicks", 20)),
            rotation_lookahead_ticks=int(_pick(data, "rotation_lookahead_ticks", "rotationLookaheadTicks", 20)),
            teleport_snap_distance=float(_pick(data, "teleport_snap_distance", "teleportSnapDistance", 5.0)),
            min_world_y=int(_pick(data, "min_world_y", "minWorldY", -64)),
            max_world_y=int(_pick(data, "max_world_y", "maxWorldY", 320)),
        )


@dataclass(frozen=True)
class QualityConfig:
    """Offline packet quality filter settings for ``QualityMain --config <file>``."""

    min_session_seconds: int = 120
    idle_cut_seconds: int = 30
    min_clip_seconds: int = 5
    window_seconds: int = 60
    window_step_seconds: int = 5
    route_window_seconds: int = 180
    quiet_path_blocks: float = 0.08
    quiet_turn_degrees: float = 1.0
    strict_metadata: bool = True
    check_idle: bool = True
    check_discontinuity: bool = True
    check_tick_rate: bool = True
    check_spin: bool = True
    check_action_flood: bool = True
    check_periodic_speed: bool = True
    check_loops: bool = True
    check_regular_actions: bool = True
    check_stationary_farming: bool = True
    max_path_per_second: float = 150.0
    max_server_corrections_per_second: int = 4
    min_ticks_per_window: int = 600
    max_ticks_per_window: int = 1800
    extreme_turn_deg_per_second: float = 720.0
    constant_turn_min_deg_per_tick: float = 1.0
    action_flood_per_second: int = 40
    periodic_speed_autocorr: float = 0.85
    loop_tolerance_blocks: float = 1.0
    loop_match_ratio: float = 0.90
    via: ViaConfig = field(default_factory=ViaConfig)

    def __post_init__(self) -> None:
        if not isinstance(self.via, ViaConfig):
            object.__setattr__(self, "via", ViaConfig.from_mapping(self.via))
        if self.min_session_seconds < 0:
            raise ValueError("min_session_seconds must be >= 0")
        if self.idle_cut_seconds < 1:
            raise ValueError("idle_cut_seconds must be >= 1")
        if self.min_clip_seconds < 0:
            raise ValueError("min_clip_seconds must be >= 0")
        if self.window_seconds < 1 or self.window_step_seconds < 1 or self.route_window_seconds < 1:
            raise ValueError("window second parameters must be >= 1")
        if not math.isfinite(self.quiet_path_blocks) or self.quiet_path_blocks < 0.0:
            raise ValueError("quiet_path_blocks must be finite and >= 0")
        if not math.isfinite(self.quiet_turn_degrees) or self.quiet_turn_degrees < 0.0:
            raise ValueError("quiet_turn_degrees must be finite and >= 0")
        if not math.isfinite(self.max_path_per_second) or self.max_path_per_second <= 0.0:
            raise ValueError("max_path_per_second must be finite and > 0")
        if self.max_server_corrections_per_second < 1:
            raise ValueError("max_server_corrections_per_second must be >= 1")
        if self.min_ticks_per_window < 0 or self.max_ticks_per_window < self.min_ticks_per_window:
            raise ValueError("invalid tick window bounds")
        if not math.isfinite(self.extreme_turn_deg_per_second) or self.extreme_turn_deg_per_second <= 0.0:
            raise ValueError("extreme_turn_deg_per_second must be finite and > 0")
        if not math.isfinite(self.constant_turn_min_deg_per_tick) or self.constant_turn_min_deg_per_tick <= 0.0:
            raise ValueError("constant_turn_min_deg_per_tick must be finite and > 0")
        if self.action_flood_per_second < 1:
            raise ValueError("action_flood_per_second must be >= 1")
        if not math.isfinite(self.periodic_speed_autocorr) or not (0.0 < self.periodic_speed_autocorr <= 1.0):
            raise ValueError("periodic_speed_autocorr must be finite and in (0, 1]")
        if not math.isfinite(self.loop_tolerance_blocks) or self.loop_tolerance_blocks < 0.0:
            raise ValueError("loop_tolerance_blocks must be finite and >= 0")
        if not math.isfinite(self.loop_match_ratio) or not (0.0 < self.loop_match_ratio <= 1.0):
            raise ValueError("loop_match_ratio must be finite and in (0, 1]")

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "minSessionSeconds": int(self.min_session_seconds),
            "idleCutSeconds": int(self.idle_cut_seconds),
            "minClipSeconds": int(self.min_clip_seconds),
            "windowSeconds": int(self.window_seconds),
            "windowStepSeconds": int(self.window_step_seconds),
            "routeWindowSeconds": int(self.route_window_seconds),
            "quietPathBlocks": float(self.quiet_path_blocks),
            "quietTurnDegrees": float(self.quiet_turn_degrees),
            "strictMetadata": bool(self.strict_metadata),
            "checkIdle": bool(self.check_idle),
            "checkDiscontinuity": bool(self.check_discontinuity),
            "checkTickRate": bool(self.check_tick_rate),
            "checkSpin": bool(self.check_spin),
            "checkActionFlood": bool(self.check_action_flood),
            "checkPeriodicSpeed": bool(self.check_periodic_speed),
            "checkLoops": bool(self.check_loops),
            "checkRegularActions": bool(self.check_regular_actions),
            "checkStationaryFarming": bool(self.check_stationary_farming),
            "maxPathPerSecond": float(self.max_path_per_second),
            "maxServerCorrectionsPerSecond": int(self.max_server_corrections_per_second),
            "minTicksPerWindow": int(self.min_ticks_per_window),
            "maxTicksPerWindow": int(self.max_ticks_per_window),
            "extremeTurnDegPerSecond": float(self.extreme_turn_deg_per_second),
            "constantTurnMinDegPerTick": float(self.constant_turn_min_deg_per_tick),
            "actionFloodPerSecond": int(self.action_flood_per_second),
            "periodicSpeedAutocorr": float(self.periodic_speed_autocorr),
            "loopToleranceBlocks": float(self.loop_tolerance_blocks),
            "loopMatchRatio": float(self.loop_match_ratio),
            "via": self.via.to_java_dict(),
        }

    def to_json(self) -> str:
        return json.dumps(self.to_java_dict(), indent=2)

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | QualityConfig | None) -> QualityConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            min_session_seconds=int(_pick(data, "min_session_seconds", "minSessionSeconds", 120)),
            idle_cut_seconds=int(_pick(data, "idle_cut_seconds", "idleCutSeconds", 30)),
            min_clip_seconds=int(_pick(data, "min_clip_seconds", "minClipSeconds", 5)),
            window_seconds=int(_pick(data, "window_seconds", "windowSeconds", 60)),
            window_step_seconds=int(_pick(data, "window_step_seconds", "windowStepSeconds", 5)),
            route_window_seconds=int(_pick(data, "route_window_seconds", "routeWindowSeconds", 180)),
            quiet_path_blocks=float(_pick(data, "quiet_path_blocks", "quietPathBlocks", 0.08)),
            quiet_turn_degrees=float(_pick(data, "quiet_turn_degrees", "quietTurnDegrees", 1.0)),
            strict_metadata=bool(_pick(data, "strict_metadata", "strictMetadata", True)),
            check_idle=bool(_pick(data, "check_idle", "checkIdle", True)),
            check_discontinuity=bool(_pick(data, "check_discontinuity", "checkDiscontinuity", True)),
            check_tick_rate=bool(_pick(data, "check_tick_rate", "checkTickRate", True)),
            check_spin=bool(_pick(data, "check_spin", "checkSpin", True)),
            check_action_flood=bool(_pick(data, "check_action_flood", "checkActionFlood", True)),
            check_periodic_speed=bool(_pick(data, "check_periodic_speed", "checkPeriodicSpeed", True)),
            check_loops=bool(_pick(data, "check_loops", "checkLoops", True)),
            check_regular_actions=bool(_pick(data, "check_regular_actions", "checkRegularActions", True)),
            check_stationary_farming=bool(_pick(data, "check_stationary_farming", "checkStationaryFarming", True)),
            max_path_per_second=float(_pick(data, "max_path_per_second", "maxPathPerSecond", 150.0)),
            max_server_corrections_per_second=int(
                _pick(data, "max_server_corrections_per_second", "maxServerCorrectionsPerSecond", 4)
            ),
            min_ticks_per_window=int(_pick(data, "min_ticks_per_window", "minTicksPerWindow", 600)),
            max_ticks_per_window=int(_pick(data, "max_ticks_per_window", "maxTicksPerWindow", 1800)),
            extreme_turn_deg_per_second=float(_pick(data, "extreme_turn_deg_per_second", "extremeTurnDegPerSecond", 720.0)),
            constant_turn_min_deg_per_tick=float(
                _pick(data, "constant_turn_min_deg_per_tick", "constantTurnMinDegPerTick", 1.0)
            ),
            action_flood_per_second=int(_pick(data, "action_flood_per_second", "actionFloodPerSecond", 40)),
            periodic_speed_autocorr=float(_pick(data, "periodic_speed_autocorr", "periodicSpeedAutocorr", 0.85)),
            loop_tolerance_blocks=float(_pick(data, "loop_tolerance_blocks", "loopToleranceBlocks", 1.0)),
            loop_match_ratio=float(_pick(data, "loop_match_ratio", "loopMatchRatio", 0.90)),
            via=ViaConfig.from_mapping(_pick(data, "via", "via", None)),
        )

    @classmethod
    def from_json(cls, source: str | Path | Mapping[str, Any]) -> QualityConfig:
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        return cls.from_mapping(json.loads(Path(source).read_text(encoding="utf-8")))


@dataclass(frozen=True)
class CutConfig:
    """In-place clip cutter settings for ``CutMain --config <file>``."""

    preroll_seconds: float = 2.0
    postroll_seconds: float = 2.0
    default_tps: float = 20.0
    verify_output: bool = True
    prune_zero_clip_recordings: bool = True
    via: ViaConfig = field(default_factory=ViaConfig)

    def __post_init__(self) -> None:
        if not isinstance(self.via, ViaConfig):
            object.__setattr__(self, "via", ViaConfig.from_mapping(self.via))
        if not math.isfinite(self.preroll_seconds) or not (0.0 <= self.preroll_seconds <= 300.0):
            raise ValueError(f"preroll_seconds must be in [0, 300], got {self.preroll_seconds}")
        if not math.isfinite(self.postroll_seconds) or not (0.0 <= self.postroll_seconds <= 300.0):
            raise ValueError(f"postroll_seconds must be in [0, 300], got {self.postroll_seconds}")
        if not math.isfinite(self.default_tps) or not (0.0 < self.default_tps <= 1000.0):
            raise ValueError(f"default_tps must be in (0, 1000], got {self.default_tps}")

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "prerollSeconds": float(self.preroll_seconds),
            "postrollSeconds": float(self.postroll_seconds),
            "defaultTps": float(self.default_tps),
            "verifyOutput": bool(self.verify_output),
            "pruneZeroClipRecordings": bool(self.prune_zero_clip_recordings),
            "via": self.via.to_java_dict(),
        }

    def to_json(self) -> str:
        return json.dumps(self.to_java_dict(), indent=2)

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | CutConfig | None) -> CutConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            preroll_seconds=float(_pick(data, "preroll_seconds", "prerollSeconds", 2.0)),
            postroll_seconds=float(_pick(data, "postroll_seconds", "postrollSeconds", 2.0)),
            default_tps=float(_pick(data, "default_tps", "defaultTps", 20.0)),
            verify_output=bool(_pick(data, "verify_output", "verifyOutput", True)),
            prune_zero_clip_recordings=bool(_pick(data, "prune_zero_clip_recordings", "pruneZeroClipRecordings", True)),
            via=ViaConfig.from_mapping(_pick(data, "via", "via", None)),
        )

    @classmethod
    def from_json(cls, source: str | Path | Mapping[str, Any]) -> CutConfig:
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        return cls.from_mapping(json.loads(Path(source).read_text(encoding="utf-8")))


@dataclass(frozen=True)
class LabelConfig:
    """Heuristic gameplay labeler settings for ``LabelMain --config <file>``."""

    window_radius_seconds: int = 4
    context_radius_seconds: int = 5
    enable_context_fallback: bool = True
    enable_clip_prior_fallback: bool = True
    require_second_aligned_clips: bool = False
    movement_step_blocks: float = 0.5
    travel_net_blocks: float = 4.0
    travel_path_blocks: float = 12.0
    dig_max_net_blocks: float = 8.0
    slight_motion_blocks: float = 1.0
    placement_confirm_micros: int = 500_000
    min_world_y: int = -64
    max_world_y: int = 320
    via: ViaConfig = field(default_factory=ViaConfig)

    def __post_init__(self) -> None:
        if not isinstance(self.via, ViaConfig):
            object.__setattr__(self, "via", ViaConfig.from_mapping(self.via))
        if self.window_radius_seconds < 0 or self.context_radius_seconds < 0:
            raise ValueError("window_radius_seconds and context_radius_seconds must be >= 0")
        for field_name, value in (
            ("movement_step_blocks", self.movement_step_blocks),
            ("travel_net_blocks", self.travel_net_blocks),
            ("travel_path_blocks", self.travel_path_blocks),
            ("dig_max_net_blocks", self.dig_max_net_blocks),
            ("slight_motion_blocks", self.slight_motion_blocks),
        ):
            if not math.isfinite(value) or value < 0.0:
                raise ValueError(f"{field_name} must be finite and >= 0")
        if self.placement_confirm_micros < 0:
            raise ValueError("placement_confirm_micros must be >= 0")
        if self.min_world_y > self.max_world_y:
            raise ValueError(f"min_world_y ({self.min_world_y}) must be <= max_world_y ({self.max_world_y})")

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "windowRadiusSeconds": int(self.window_radius_seconds),
            "contextRadiusSeconds": int(self.context_radius_seconds),
            "enableContextFallback": bool(self.enable_context_fallback),
            "enableClipPriorFallback": bool(self.enable_clip_prior_fallback),
            "requireSecondAlignedClips": bool(self.require_second_aligned_clips),
            "movementStepBlocks": float(self.movement_step_blocks),
            "travelNetBlocks": float(self.travel_net_blocks),
            "travelPathBlocks": float(self.travel_path_blocks),
            "digMaxNetBlocks": float(self.dig_max_net_blocks),
            "slightMotionBlocks": float(self.slight_motion_blocks),
            "placementConfirmMicros": int(self.placement_confirm_micros),
            "minWorldY": int(self.min_world_y),
            "maxWorldY": int(self.max_world_y),
            "via": self.via.to_java_dict(),
        }

    def to_json(self) -> str:
        return json.dumps(self.to_java_dict(), indent=2)

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | LabelConfig | None) -> LabelConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            window_radius_seconds=int(_pick(data, "window_radius_seconds", "windowRadiusSeconds", 4)),
            context_radius_seconds=int(_pick(data, "context_radius_seconds", "contextRadiusSeconds", 5)),
            enable_context_fallback=bool(_pick(data, "enable_context_fallback", "enableContextFallback", True)),
            enable_clip_prior_fallback=bool(_pick(data, "enable_clip_prior_fallback", "enableClipPriorFallback", True)),
            require_second_aligned_clips=bool(
                _pick(data, "require_second_aligned_clips", "requireSecondAlignedClips", False)
            ),
            movement_step_blocks=float(_pick(data, "movement_step_blocks", "movementStepBlocks", 0.5)),
            travel_net_blocks=float(_pick(data, "travel_net_blocks", "travelNetBlocks", 4.0)),
            travel_path_blocks=float(_pick(data, "travel_path_blocks", "travelPathBlocks", 12.0)),
            dig_max_net_blocks=float(_pick(data, "dig_max_net_blocks", "digMaxNetBlocks", 8.0)),
            slight_motion_blocks=float(_pick(data, "slight_motion_blocks", "slightMotionBlocks", 1.0)),
            placement_confirm_micros=int(_pick(data, "placement_confirm_micros", "placementConfirmMicros", 500_000)),
            min_world_y=int(_pick(data, "min_world_y", "minWorldY", -64)),
            max_world_y=int(_pick(data, "max_world_y", "maxWorldY", 320)),
            via=ViaConfig.from_mapping(_pick(data, "via", "via", None)),
        )

    @classmethod
    def from_json(cls, source: str | Path | Mapping[str, Any]) -> LabelConfig:
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        return cls.from_mapping(json.loads(Path(source).read_text(encoding="utf-8")))


@dataclass(frozen=True)
class RgbCodecConfig:
    """RGB video encoding parameters mirroring Java ``EncodeConfig.Rgb``."""

    encoder: str = "auto"
    quality: int = 8
    preset: str = ""
    pixel_format: str = "yuv444p10le"
    file: str = "rgb.mkv"
    extra_args: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        if not isinstance(self.extra_args, tuple):
            object.__setattr__(self, "extra_args", tuple(self.extra_args))

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "encoder": self.encoder,
            "quality": int(self.quality),
            "preset": self.preset,
            "pixelFormat": self.pixel_format,
            "file": self.file,
            "extraArgs": list(self.extra_args),
        }

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | RgbCodecConfig | None) -> RgbCodecConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        extra = _pick(data, "extra_args", "extraArgs", ())
        if extra is None:
            extra = ()
        file_name = _pick(data, "file", "file", "rgb.mkv")
        return cls(
            encoder=str(_pick(data, "encoder", "encoder", "auto")),
            quality=int(_pick(data, "quality", "quality", 8)),
            preset=str(_pick(data, "preset", "preset", "")),
            pixel_format=str(_pick(data, "pixel_format", "pixelFormat", "yuv444p10le")),
            file=str("rgb.mkv" if file_name is None else file_name),
            extra_args=tuple(str(x) for x in extra),
        )


@dataclass(frozen=True)
class FloatStreamConfig:
    """Float vector stream storage parameters mirroring Java ``EncodeConfig.FloatStream``."""

    precision: str = "f16"
    q16_scale: float = 16.0
    zstd_level: int = 3

    def __post_init__(self) -> None:
        if self.precision not in VALID_FLOAT_PRECISIONS:
            raise ValueError(f"precision must be one of {VALID_FLOAT_PRECISIONS}, got {self.precision!r}")
        if self.q16_scale <= 0 or not math.isfinite(self.q16_scale):
            raise ValueError(f"q16_scale must be positive and finite, got {self.q16_scale}")

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "precision": self.precision,
            "q16Scale": float(self.q16_scale),
            "zstdLevel": int(self.zstd_level),
        }

    @classmethod
    def from_mapping(
        cls,
        data: Mapping[str, Any] | FloatStreamConfig | None,
        *,
        default_scale: float = 16.0,
    ) -> FloatStreamConfig:
        if data is None:
            return cls(q16_scale=default_scale)
        if isinstance(data, cls):
            return data
        return cls(
            precision=str(_pick(data, "precision", "precision", "f16")),
            q16_scale=float(_pick(data, "q16_scale", "q16Scale", default_scale)),
            zstd_level=int(_pick(data, "zstd_level", "zstdLevel", 3)),
        )


@dataclass(frozen=True)
class DepthStreamConfig:
    """Depth stream storage parameters mirroring Java ``EncodeConfig.Depth``."""

    precision: str = "f16"
    zstd_level: int = 3

    def __post_init__(self) -> None:
        if self.precision not in VALID_DEPTH_PRECISIONS:
            raise ValueError(f"depth precision must be one of {VALID_DEPTH_PRECISIONS}, got {self.precision!r}")

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "precision": self.precision,
            "zstdLevel": int(self.zstd_level),
        }

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | DepthStreamConfig | None) -> DepthStreamConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            precision=str(_pick(data, "precision", "precision", "f16")),
            zstd_level=int(_pick(data, "zstd_level", "zstdLevel", 3)),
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
    gpu: str | int | None = None
    backend: str = "profile"
    display: str = "offscreen"
    chunk_settle_frames: int = 30
    start_seconds: float = 0.0
    max_seconds: float = 0.0
    s2c_delay_millis: int = -1
    server_resource_packs: bool = False
    use_profile_main_hand: bool = True
    preprocess: PreprocessConfig = field(default_factory=PreprocessConfig)
    via: ViaConfig = field(default_factory=ViaConfig)
    render_threads: int | None = None
    jvm_threads: int | None = None
    jvm_max_heap: str | None = None

    def __post_init__(self) -> None:
        if not isinstance(self.streams, tuple):
            object.__setattr__(self, "streams", tuple(self.streams))
        if not isinstance(self.preprocess, PreprocessConfig):
            object.__setattr__(self, "preprocess", PreprocessConfig.from_mapping(self.preprocess))
        if not isinstance(self.via, ViaConfig):
            object.__setattr__(self, "via", ViaConfig.from_mapping(self.via))
        object.__setattr__(self, "gpu", _normalize_gpu(self.gpu))
        object.__setattr__(self, "backend", self.backend.lower())
        object.__setattr__(self, "display", self.display.lower())
        self.validate()

    def validate(self) -> None:
        _validate_capture_common(
            fps=self.fps,
            tick_phase=self.tick_phase,
            width=self.width,
            height=self.height,
            backend=self.backend,
            streams=self.streams,
            start_seconds=self.start_seconds,
            max_seconds=self.max_seconds,
        )
        if self.display not in VALID_DISPLAYS:
            raise ValueError(f"display must be one of {VALID_DISPLAYS}, got {self.display!r}")
        if self.render_threads is not None and self.render_threads < 1:
            raise ValueError("render_threads must be >= 1")
        if self.jvm_threads is not None and self.jvm_threads < 1:
            raise ValueError("jvm_threads must be >= 1")

    @property
    def effective_gpu_request(self) -> str:
        """Java ``RenderDevice`` selector: ``cpu-auto`` when ``gpu`` is unspecified."""
        return "cpu-auto" if self.gpu is None else str(self.gpu)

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
            "via": self.via.to_java_dict(),
        }

    def with_overrides(self, **kwargs: Any) -> ReplayConfig:
        return replace(self, **kwargs)

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | ReplayConfig | None) -> ReplayConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        streams = _pick(data, "streams", "streams", ("rgb",))
        if streams is None:
            streams = ("rgb",)
        elif isinstance(streams, str):
            streams = (streams,)
        return cls(
            fps=float(_pick(data, "fps", "fps", 20.0)),
            tick_phase=float(_pick(data, "tick_phase", "tickPhase", 0.5)),
            width=int(_pick(data, "width", "width", 864)),
            height=int(_pick(data, "height", "height", 480)),
            streams=tuple(streams),
            gpu=_pick(data, "gpu", "gpu", None),
            backend=str(_pick(data, "backend", "backend", "profile")),
            display=str(_pick(data, "display", "display", "offscreen")),
            chunk_settle_frames=int(_pick(data, "chunk_settle_frames", "chunkSettleFrames", 30)),
            start_seconds=float(_pick(data, "start_seconds", "startSeconds", 0.0)),
            max_seconds=float(_pick(data, "max_seconds", "maxSeconds", 0.0)),
            s2c_delay_millis=int(_pick(data, "s2c_delay_millis", "s2cDelayMillis", -1)),
            server_resource_packs=bool(_pick(data, "server_resource_packs", "serverResourcePacks", False)),
            use_profile_main_hand=bool(_pick(data, "use_profile_main_hand", "useProfileMainHand", True)),
            preprocess=PreprocessConfig.from_mapping(_pick(data, "preprocess", "preprocess", None)),
            via=ViaConfig.from_mapping(_pick(data, "via", "via", None)),
            render_threads=_pick(data, "render_threads", "renderThreads", None),
            jvm_threads=_pick(data, "jvm_threads", "jvmThreads", None),
            jvm_max_heap=_pick(data, "jvm_max_heap", "jvmMaxHeap", None),
        )

    @classmethod
    def from_json(cls, source: str | Path | Mapping[str, Any]) -> ReplayConfig:
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        return cls.from_mapping(json.loads(Path(source).read_text(encoding="utf-8")))


@dataclass(frozen=True)
class EncodeConfig:
    """Full offline recording encoder settings mirroring Java ``EncodeConfig``."""

    fps: float = 20.0
    tick_phase: float = 0.5
    width: int = 864
    height: int = 480
    gpu: str | int | None = "auto"
    backend: str = "profile"
    streams: tuple[str, ...] = ("rgb",)
    rgb: RgbCodecConfig = field(default_factory=RgbCodecConfig)
    optical_flow: FloatStreamConfig = field(default_factory=lambda: FloatStreamConfig(q16_scale=16.0))
    scene_flow: FloatStreamConfig = field(default_factory=lambda: FloatStreamConfig(q16_scale=64.0))
    depth: DepthStreamConfig = field(default_factory=DepthStreamConfig)
    chunk_settle_frames: int = 30
    start_seconds: float = 0.0
    max_seconds: float = 0.0
    s2c_delay_millis: int = -1
    server_resource_packs: bool = False
    use_profile_main_hand: bool = True
    preprocess: PreprocessConfig = field(default_factory=PreprocessConfig)
    via: ViaConfig = field(default_factory=ViaConfig)

    def __post_init__(self) -> None:
        if not isinstance(self.streams, tuple):
            object.__setattr__(self, "streams", tuple(self.streams))
        if not isinstance(self.rgb, RgbCodecConfig):
            object.__setattr__(self, "rgb", RgbCodecConfig.from_mapping(self.rgb))
        if not isinstance(self.optical_flow, FloatStreamConfig):
            object.__setattr__(
                self, "optical_flow", FloatStreamConfig.from_mapping(self.optical_flow, default_scale=16.0)
            )
        if not isinstance(self.scene_flow, FloatStreamConfig):
            object.__setattr__(
                self, "scene_flow", FloatStreamConfig.from_mapping(self.scene_flow, default_scale=64.0)
            )
        if not isinstance(self.depth, DepthStreamConfig):
            object.__setattr__(self, "depth", DepthStreamConfig.from_mapping(self.depth))
        if not isinstance(self.preprocess, PreprocessConfig):
            object.__setattr__(self, "preprocess", PreprocessConfig.from_mapping(self.preprocess))
        if not isinstance(self.via, ViaConfig):
            object.__setattr__(self, "via", ViaConfig.from_mapping(self.via))
        normalized_gpu = _normalize_gpu(self.gpu)
        object.__setattr__(self, "gpu", "auto" if normalized_gpu is None else normalized_gpu)
        object.__setattr__(self, "backend", self.backend.lower())
        self.validate()

    def validate(self) -> None:
        _validate_capture_common(
            fps=self.fps,
            tick_phase=self.tick_phase,
            width=self.width,
            height=self.height,
            backend=self.backend,
            streams=self.streams,
            start_seconds=self.start_seconds,
            max_seconds=self.max_seconds,
        )

    def to_java_dict(self) -> dict[str, Any]:
        return {
            "fps": float(self.fps),
            "tickPhase": float(self.tick_phase),
            "width": int(self.width),
            "height": int(self.height),
            "gpu": str(self.gpu),
            "backend": self.backend,
            "streams": list(self.streams),
            "rgb": self.rgb.to_java_dict(),
            "opticalFlow": self.optical_flow.to_java_dict(),
            "sceneFlow": self.scene_flow.to_java_dict(),
            "depth": self.depth.to_java_dict(),
            "chunkSettleFrames": int(self.chunk_settle_frames),
            "startSeconds": float(self.start_seconds),
            "maxSeconds": float(self.max_seconds),
            "s2cDelayMillis": int(self.s2c_delay_millis),
            "serverResourcePacks": bool(self.server_resource_packs),
            "useProfileMainHand": bool(self.use_profile_main_hand),
            "preprocess": self.preprocess.to_java_dict(),
            "via": self.via.to_java_dict(),
        }

    def to_json(self) -> str:
        return json.dumps(self.to_java_dict(), indent=2)

    def with_overrides(self, **kwargs: Any) -> EncodeConfig:
        return replace(self, **kwargs)

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | EncodeConfig | None) -> EncodeConfig:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        streams = _pick(data, "streams", "streams", ("rgb",))
        if streams is None:
            streams = ("rgb",)
        elif isinstance(streams, str):
            streams = (streams,)
        return cls(
            fps=float(_pick(data, "fps", "fps", 20.0)),
            tick_phase=float(_pick(data, "tick_phase", "tickPhase", 0.5)),
            width=int(_pick(data, "width", "width", 864)),
            height=int(_pick(data, "height", "height", 480)),
            gpu=_pick(data, "gpu", "gpu", "auto"),
            backend=str(_pick(data, "backend", "backend", "profile")),
            streams=tuple(streams),
            rgb=RgbCodecConfig.from_mapping(_pick(data, "rgb", "rgb", None)),
            optical_flow=FloatStreamConfig.from_mapping(
                _pick(data, "optical_flow", "opticalFlow", None), default_scale=16.0
            ),
            scene_flow=FloatStreamConfig.from_mapping(
                _pick(data, "scene_flow", "sceneFlow", None), default_scale=64.0
            ),
            depth=DepthStreamConfig.from_mapping(_pick(data, "depth", "depth", None)),
            chunk_settle_frames=int(_pick(data, "chunk_settle_frames", "chunkSettleFrames", 30)),
            start_seconds=float(_pick(data, "start_seconds", "startSeconds", 0.0)),
            max_seconds=float(_pick(data, "max_seconds", "maxSeconds", 0.0)),
            s2c_delay_millis=int(_pick(data, "s2c_delay_millis", "s2cDelayMillis", -1)),
            server_resource_packs=bool(_pick(data, "server_resource_packs", "serverResourcePacks", False)),
            use_profile_main_hand=bool(_pick(data, "use_profile_main_hand", "useProfileMainHand", True)),
            preprocess=PreprocessConfig.from_mapping(_pick(data, "preprocess", "preprocess", None)),
            via=ViaConfig.from_mapping(_pick(data, "via", "via", None)),
        )

    @classmethod
    def from_json(cls, source: str | Path | Mapping[str, Any]) -> EncodeConfig:
        if isinstance(source, Mapping):
            return cls.from_mapping(source)
        return cls.from_mapping(json.loads(Path(source).read_text(encoding="utf-8")))


@dataclass(frozen=True)
class EncodeOptions:
    """Process-level runner options for ``EncodeMain``."""

    workers: int | None = None
    display: str = "offscreen"
    retries: int = 1
    stall_minutes: int = 10
    force: bool = False
    reserve_gb: int = 20
    resume_command: str = ""

    def __post_init__(self) -> None:
        object.__setattr__(self, "display", self.display.lower())
        if self.display not in VALID_DISPLAYS:
            raise ValueError(f"display must be one of {VALID_DISPLAYS}, got {self.display!r}")
        if self.workers is not None and self.workers < 1:
            raise ValueError("workers must be >= 1")
        if self.retries < 0:
            raise ValueError("retries must be >= 0")
        if self.stall_minutes < 1:
            raise ValueError("stall_minutes must be >= 1")
        if self.reserve_gb < 0:
            raise ValueError("reserve_gb must be >= 0")

    @classmethod
    def from_mapping(cls, data: Mapping[str, Any] | EncodeOptions | None) -> EncodeOptions:
        if data is None:
            return cls()
        if isinstance(data, cls):
            return data
        return cls(
            workers=_pick(data, "workers", "workers", None),
            display=str(_pick(data, "display", "display", "offscreen")),
            retries=int(_pick(data, "retries", "retries", 1)),
            stall_minutes=int(_pick(data, "stall_minutes", "stallMinutes", 10)),
            force=bool(_pick(data, "force", "force", False)),
            reserve_gb=int(_pick(data, "reserve_gb", "reserveGb", 20)),
            resume_command=str(_pick(data, "resume_command", "resumeCommand", "")),
        )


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
    quality_config: QualityConfig | None = None
    label_config: LabelConfig | None = None
    via: ViaConfig | None = None

    def __post_init__(self) -> None:
        if self.allowed_labels is not None:
            normalized = tuple(lbl.lower() for lbl in self.allowed_labels)
            for lbl in normalized:
                if lbl not in VALID_LABELS:
                    raise ValueError(f"unknown gameplay label {lbl!r}; valid: {VALID_LABELS}")
            object.__setattr__(self, "allowed_labels", normalized)
        if self.quality_config is not None and not isinstance(self.quality_config, QualityConfig):
            object.__setattr__(self, "quality_config", QualityConfig.from_mapping(self.quality_config))
        if self.label_config is not None and not isinstance(self.label_config, LabelConfig):
            object.__setattr__(self, "label_config", LabelConfig.from_mapping(self.label_config))
        if self.via is not None and not isinstance(self.via, ViaConfig):
            object.__setattr__(self, "via", ViaConfig.from_mapping(self.via))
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
        overrides["gpu"] = _normalize_gpu(gpu)
    if overrides:
        resolved = resolved.with_overrides(**overrides)
    return resolved


def coerce_encode_config(
    config: EncodeConfig | Mapping[str, Any] | str | Path | None,
) -> EncodeConfig:
    if isinstance(config, (str, Path)):
        return EncodeConfig.from_json(config)
    return EncodeConfig.from_mapping(config)


def coerce_paths(inputs: str | Path | Sequence[str | Path]) -> tuple[Path, ...]:
    if isinstance(inputs, (str, Path)):
        return (Path(inputs),)
    paths = tuple(Path(p) for p in inputs)
    if not paths:
        raise ValueError("at least one packet input path is required")
    return paths
