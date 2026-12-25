"""High-level commander functions for filtering, labeling, translating, and encoding recordings."""

from __future__ import annotations

import uuid
from dataclasses import replace
from pathlib import Path
from typing import Any, Mapping, Sequence

from .clips import (
    Clip,
    ClipLabels,
    apply_clip_filters,
    attach_labels,
    load_clips_jsonl,
    load_labels_jsonl_gz,
    write_clips_jsonl,
)
from .config import (
    CutConfig,
    EncodeConfig,
    EncodeOptions,
    FilterConfig,
    LabelConfig,
    QualityConfig,
    ViaConfig,
    coerce_encode_config,
    coerce_paths,
)
from .runtime import JavaRuntime, LaunchSpec, resolve_launch_spec, translation_cache_target

_MICROS_PER_SECOND = 1_000_000

__all__ = [
    "cut_recordings",
    "encode_recordings",
    "filter_recordings",
    "label_recordings",
    "resolve_clips",
    "translate_recordings",
]


def filter_recordings(
    packets: str | Path,
    output_dir: str | Path,
    *,
    cache_dir: str | Path | None = None,
    workers: int = 2,
    config: QualityConfig | Mapping[str, Any] | str | Path | None = None,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> Path:
    """Runs the Java offline packet quality filter and returns the generated ``clips.jsonl``."""
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    resolved_cfg: QualityConfig | None = None
    if config is not None:
        resolved_cfg = QualityConfig.from_json(config) if isinstance(config, (str, Path)) else QualityConfig.from_mapping(config)
    return runtime.filter_recordings(
        Path(packets),
        Path(output_dir),
        cache_dir=Path(cache_dir) if cache_dir is not None else None,
        workers=workers,
        config=resolved_cfg,
    )


def label_recordings(
    clips_jsonl: str | Path,
    output_dir: str | Path,
    *,
    config: LabelConfig | Mapping[str, Any] | str | Path | None = None,
    via_cache: str | Path | None = None,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> Path:
    """Runs the Java gameplay labeler on a ``clips.jsonl`` manifest and returns ``labels.jsonl.gz``."""
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    resolved_cfg: LabelConfig | None = None
    if config is not None:
        resolved_cfg = LabelConfig.from_json(config) if isinstance(config, (str, Path)) else LabelConfig.from_mapping(config)
    return runtime.label_recordings(
        Path(clips_jsonl),
        Path(output_dir),
        config=resolved_cfg,
        via_cache=Path(via_cache) if via_cache is not None else None,
    )


def cut_recordings(
    clips_jsonl: str | Path,
    *,
    packets_dir: str | Path | None = None,
    labels_path: str | Path | None = None,
    workers: int = 2,
    config: CutConfig | Mapping[str, Any] | str | Path | None = None,
    via_cache: str | Path | None = None,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> dict[str, Any]:
    """Splits recordings in place into standalone TPS-aligned clip ``.mcrec`` files to reclaim disk space.

    Updates ``clips_jsonl`` (and ``labels_path`` if given) atomically in place and returns the
    parsed ``cut-summary.json`` report. Fails fast without modifying any source recording whose
    packets are unknown, corrupt, or unverifiable.
    """
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    resolved_cfg: CutConfig | None = None
    if config is not None:
        resolved_cfg = CutConfig.from_json(config) if isinstance(config, (str, Path)) else CutConfig.from_mapping(config)
    return runtime.cut_recordings(
        Path(clips_jsonl),
        packets_dir=Path(packets_dir) if packets_dir is not None else None,
        labels_path=Path(labels_path) if labels_path is not None else None,
        workers=workers,
        config=resolved_cfg,
        via_cache=Path(via_cache) if via_cache is not None else None,
    )


def translate_recordings(
    inputs: str | Path | Sequence[str | Path],
    output_dir: str | Path,
    *,
    via: ViaConfig | Mapping[str, Any] | None = None,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> list[dict[str, Any]]:
    """Scans ``inputs`` and translates non-native recordings into ``output_dir`` via ViaVersion."""
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    via_cfg = ViaConfig.from_mapping(via) if via is not None else ViaConfig()
    out_root = Path(output_dir).expanduser().resolve()
    out_root.mkdir(parents=True, exist_ok=True)
    via_dir = out_root / "via"

    results: list[dict[str, Any]] = []
    for row in runtime.scan_inputs(coerce_paths(inputs)):
        if "error" in row:
            results.append(row)
            continue
        source = Path(row["path"])
        if not row.get("needsTranslation", False):
            results.append({"source": str(source), "playable": str(source), "translated": False})
            continue
        target = translation_cache_target(out_root, source)
        playable, translated = runtime.translate_recording_cached(source, target, via_dir, via=via_cfg)
        results.append({"source": str(source), "playable": str(playable), "translated": translated})
    return results


def encode_recordings(
    inputs: str | Path | Sequence[str | Path],
    output_dir: str | Path,
    *,
    config: EncodeConfig | Mapping[str, Any] | str | Path | None = None,
    options: EncodeOptions | Mapping[str, Any] | None = None,
    profile: str | Path | None = None,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
    capture_output: bool = False,
) -> Path:
    """Encodes packet recordings into episode folders on disk using Java ``EncodeMain``."""
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    resolved_cfg = coerce_encode_config(config)
    resolved_opts = EncodeOptions.from_mapping(options)
    return runtime.encode_recordings(
        coerce_paths(inputs),
        Path(output_dir),
        config=resolved_cfg,
        options=resolved_opts,
        profile=Path(profile) if profile is not None else None,
        capture_output=capture_output,
    )


def resolve_clips(
    packets: str | Path | Sequence[str | Path],
    *,
    filter_config: FilterConfig | None = None,
    runtime: JavaRuntime,
    work_dir: Path,
) -> list[Clip]:
    """Resolves packet inputs into filtered, optionally labeled ``Clip`` objects."""
    paths = coerce_paths(packets)
    clips: list[Clip] = []
    manifests_to_label: list[Path] = []
    scan_paths: list[Path] = []
    scanned_clip_indices: list[int] = []

    quality_cfg = _effective_quality_config(filter_config)
    label_cfg = _effective_label_config(filter_config)
    wants_labels = (
        filter_config is not None
        and filter_config.labels_path is None
        and (
            filter_config.label
            or filter_config.allowed_labels is not None
            or filter_config.supported_only
        )
    )
    can_filter = hasattr(runtime, "filter_recordings")

    for path in paths:
        resolved = path.expanduser().resolve()
        if resolved.suffix == ".jsonl" and resolved.is_file():
            clips.extend(load_clips_jsonl(resolved))
            manifests_to_label.append(resolved)
        elif (
            filter_config is not None
            and filter_config.quality
            and resolved.is_dir()
            and not (resolved / "session.json").is_file()
        ):
            out_dir = _fresh_filter_dir(filter_config.output_dir, work_dir, resolved.name)
            cache = (
                Path(filter_config.cache_dir).expanduser().resolve()
                if filter_config.cache_dir
                else (work_dir / f"filter-cache-{uuid.uuid4().hex[:8]}")
            )
            manifest = runtime.filter_recordings(
                resolved,
                out_dir,
                cache_dir=cache,
                workers=filter_config.workers,
                config=quality_cfg,
            )
            clips.extend(load_clips_jsonl(manifest))
            manifests_to_label.append(manifest)
        elif wants_labels and can_filter:
            assert filter_config is not None
            # LabelMain requires valid [loaded, playableEnd] intervals from QualityMain;
            # when quality=False (or on single files), run QualityMain with a permissive config.
            prep_cfg = quality_cfg if filter_config.quality else _permissive_quality_config(filter_config)
            staged_input = _stage_for_quality_main(resolved, work_dir)
            out_dir = _fresh_filter_dir(None, work_dir, resolved.stem or resolved.name)
            cache = work_dir / f"label-scan-cache-{uuid.uuid4().hex[:8]}"
            manifest = runtime.filter_recordings(
                staged_input,
                out_dir,
                cache_dir=cache,
                workers=filter_config.workers,
                config=prep_cfg,
            )
            clips.extend(load_clips_jsonl(manifest))
            manifests_to_label.append(manifest)
        else:
            scan_paths.append(resolved)

    if scan_paths:
        for row in runtime.scan_inputs(scan_paths):
            if "error" in row:
                continue
            clip_obj = row.get("clip")
            scanned_clip_indices.append(len(clips))
            clips.append(
                Clip(
                    source=row["path"],
                    name=row["name"],
                    connection=clip_obj["connection"] if clip_obj else row.get("connectionId"),
                    start_micros=int(clip_obj["startMicros"]) if clip_obj else None,
                    end_micros=int(clip_obj["endMicros"]) if clip_obj else None,
                    duration_seconds=row.get("durationSeconds"),
                    protocol_version=row.get("protocolVersion"),
                    minecraft_version=row.get("minecraftVersion"),
                    player_name=row.get("playerName"),
                    needs_translation=bool(row.get("needsTranslation", False)),
                )
            )

    if filter_config is not None:
        labels_by_key: dict[tuple[str, str, int, int], ClipLabels] = {}
        wants_labels = (
            filter_config.label
            or filter_config.allowed_labels is not None
            or filter_config.supported_only
        )
        if filter_config.labels_path is not None:
            labels_by_key.update(load_labels_jsonl_gz(filter_config.labels_path))
        elif wants_labels:
            # Synthesize a temporary clips.jsonl for scanned clips when quality=False (or single files).
            if scanned_clip_indices:
                synth_clips: list[Clip] = []
                for idx in scanned_clip_indices:
                    clip = clips[idx]
                    labelable = _coerce_labelable_clip(clip)
                    clips[idx] = labelable
                    synth_clips.append(labelable)
                if synth_clips:
                    synth_manifest = work_dir / f"synth-clips-{uuid.uuid4().hex[:8]}.jsonl"
                    write_clips_jsonl(synth_clips, synth_manifest)
                    manifests_to_label.append(synth_manifest)
            via_cache = (
                Path(filter_config.via.cache_dir).expanduser().resolve()
                if filter_config.via is not None and filter_config.via.cache_dir is not None
                else None
            )
            for idx, manifest in enumerate(manifests_to_label):
                lbl_dir = work_dir / f"labels-{idx}-{uuid.uuid4().hex[:8]}"
                lbl_path = runtime.label_recordings(
                    manifest,
                    lbl_dir,
                    config=label_cfg,
                    via_cache=via_cache,
                )
                labels_by_key.update(load_labels_jsonl_gz(lbl_path))
        if labels_by_key:
            clips = attach_labels(clips, labels_by_key)

    return apply_clip_filters(clips, filter_config)


def _coerce_labelable_clip(clip: Clip) -> Clip:
    if clip.connection is None:
        raise ValueError(
            f"Cannot label recording {clip.source!r} with quality=False because it lacks a connectionId; "
            "pass quality=True or a clips.jsonl manifest."
        )
    if clip.start_micros is not None and clip.end_micros is not None:
        return clip
    if clip.duration_seconds is None or clip.duration_seconds <= 0:
        raise ValueError(
            f"Cannot label recording {clip.source!r} with quality=False because its duration could not be "
            "determined; pass quality=True or a clips.jsonl manifest."
        )
    end_micros = int(round(clip.duration_seconds * _MICROS_PER_SECOND))
    return replace(clip, start_micros=0, end_micros=end_micros)


def _permissive_quality_config(filter_config: FilterConfig) -> QualityConfig:
    via = filter_config.via
    if via is None and filter_config.quality_config is not None:
        via = filter_config.quality_config.via
    return QualityConfig(
        min_session_seconds=0,
        min_clip_seconds=0,
        strict_metadata=False,
        check_idle=False,
        check_discontinuity=False,
        check_tick_rate=False,
        check_spin=False,
        check_action_flood=False,
        check_periodic_speed=False,
        check_loops=False,
        check_regular_actions=False,
        check_stationary_farming=False,
        via=via if via is not None else ViaConfig(),
    )


def _stage_for_quality_main(resolved: Path, work_dir: Path) -> Path:
    """Returns a path safe to pass as QualityMain --input (stages symlinks for .tar or session dirs)."""
    if resolved.is_dir() and not (resolved / "session.json").is_file():
        return resolved
    if resolved.is_file() and resolved.suffix == ".mcrec":
        return resolved
    stage_dir = work_dir / f"stage-{uuid.uuid4().hex[:8]}"
    stage_dir.mkdir(parents=True, exist_ok=True)
    link = stage_dir / resolved.name
    try:
        link.symlink_to(resolved, target_is_directory=resolved.is_dir())
        return stage_dir
    except OSError:
        return resolved


def _effective_quality_config(filter_config: FilterConfig | None) -> QualityConfig | None:
    if filter_config is None:
        return None
    if filter_config.quality_config is not None:
        if filter_config.via is not None:
            return replace(filter_config.quality_config, via=filter_config.via)
        return filter_config.quality_config
    if filter_config.via is not None:
        return QualityConfig(via=filter_config.via)
    return None


def _effective_label_config(filter_config: FilterConfig | None) -> LabelConfig | None:
    if filter_config is None:
        return None
    if filter_config.label_config is not None:
        if filter_config.via is not None:
            return replace(filter_config.label_config, via=filter_config.via)
        return filter_config.label_config
    if filter_config.via is not None:
        return LabelConfig(via=filter_config.via)
    return None


def _fresh_filter_dir(configured: str | Path | None, work_dir: Path, stem: str) -> Path:
    if configured is not None:
        target = Path(configured).expanduser().resolve()
        if not target.exists():
            return target
        # QualityMain requires a fresh non-existent output folder.
        return target / f"snapshot-{uuid.uuid4().hex[:8]}"
    work_dir.mkdir(parents=True, exist_ok=True)
    return work_dir / f"filtered-{stem}-{uuid.uuid4().hex[:8]}"
