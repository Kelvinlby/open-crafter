"""Clip discovery, packet quality filtering, gameplay labeling and pre-render span slicing."""

from __future__ import annotations

import bisect
import gzip
import json
import tempfile
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any, Sequence

from .config import FilterConfig, coerce_paths
from .runtime import JavaRuntime, LaunchSpec, resolve_launch_spec

_MICROS_PER_SECOND = 1_000_000


@dataclass(frozen=True)
class LabelSpan:
    """One time-aligned heuristic gameplay label span on the connection clock."""

    start_micros: int
    end_micros: int
    label: str
    evidence: str
    supported: bool

    @property
    def duration_seconds(self) -> float:
        return (self.end_micros - self.start_micros) / _MICROS_PER_SECOND

    def to_dict(self) -> dict[str, Any]:
        return {
            "start_micros": self.start_micros,
            "end_micros": self.end_micros,
            "label": self.label,
            "evidence": self.evidence,
            "supported": self.supported,
        }


@dataclass(frozen=True)
class ClipLabels:
    """All time-aligned label spans covering one clip."""

    dominant: str
    supported_micros: int
    spans: tuple[LabelSpan, ...]

    def label_at(self, recording_micros: int) -> LabelSpan | None:
        if not self.spans:
            return None
        starts = [s.start_micros for s in self.spans]
        idx = bisect.bisect_right(starts, recording_micros) - 1
        if 0 <= idx < len(self.spans):
            span = self.spans[idx]
            if span.start_micros <= recording_micros < span.end_micros:
                return span
        return None


@dataclass(frozen=True)
class Clip:
    """One recording or filtered time interval ready to be rendered on the fly."""

    source: str
    name: str
    connection: str | None = None
    start_micros: int | None = None
    end_micros: int | None = None
    duration_seconds: float | None = None
    protocol_version: int | None = None
    minecraft_version: str | None = None
    player_name: str | None = None
    needs_translation: bool = False
    labels: ClipLabels | None = None

    @property
    def has_interval(self) -> bool:
        return self.start_micros is not None and self.end_micros is not None

    @property
    def effective_duration_seconds(self) -> float | None:
        if self.start_micros is not None and self.end_micros is not None:
            return (self.end_micros - self.start_micros) / _MICROS_PER_SECOND
        return self.duration_seconds

    def to_java_clip(self) -> dict[str, Any] | None:
        if self.start_micros is None or self.end_micros is None or not self.connection:
            return None
        return {
            "source": self.source,
            "connection": self.connection,
            "startMicros": int(self.start_micros),
            "endMicros": int(self.end_micros),
        }

    def sliced(self, start_micros: int, end_micros: int) -> Clip:
        if end_micros <= start_micros:
            raise ValueError(f"invalid clip slice [{start_micros}, {end_micros})")
        base = _base_name(Path(self.source))
        sub_labels = _slice_labels(self.labels, start_micros, end_micros) if self.labels else None
        return replace(
            self,
            name=f"{base}-{start_micros}-{end_micros}",
            start_micros=start_micros,
            end_micros=end_micros,
            duration_seconds=(end_micros - start_micros) / _MICROS_PER_SECOND,
            labels=sub_labels,
        )


def _base_name(path: Path) -> str:
    name = path.name
    for ext in (".tar", ".mcrec.part", ".mcrec", ".part"):
        if name.endswith(ext):
            return name[: -len(ext)]
    return name


def _slice_labels(labels: ClipLabels, start_micros: int, end_micros: int) -> ClipLabels:
    kept: list[LabelSpan] = []
    supported = 0
    by_label: dict[str, int] = {}
    for span in labels.spans:
        lo = max(span.start_micros, start_micros)
        hi = min(span.end_micros, end_micros)
        if hi <= lo:
            continue
        clipped = LabelSpan(lo, hi, span.label, span.evidence, span.supported)
        kept.append(clipped)
        dur = hi - lo
        by_label[span.label] = by_label.get(span.label, 0) + dur
        if span.supported:
            supported += dur
    dominant = labels.dominant
    if by_label:
        # Match Java tie-break order: traveling, building, combat.
        order = ("traveling", "building", "combat")
        dominant = max(order, key=lambda lbl: by_label.get(lbl, -1))
    return ClipLabels(dominant=dominant, supported_micros=supported, spans=tuple(kept))


def load_clips_jsonl(path: str | Path) -> list[Clip]:
    """Loads clips from a ``clips.jsonl`` manifest produced by ``QualityMain``."""
    manifest = Path(path).resolve()
    clips: list[Clip] = []
    with manifest.open("r", encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            row = json.loads(line)
            source = str((manifest.parent / row["source"]).resolve())
            start = int(row["startMicros"])
            end = int(row["endMicros"])
            base = _base_name(Path(source))
            clips.append(
                Clip(
                    source=source,
                    name=f"{base}-{start}-{end}",
                    connection=row["connection"],
                    start_micros=start,
                    end_micros=end,
                    duration_seconds=(end - start) / _MICROS_PER_SECOND,
                )
            )
    return clips


def load_labels_jsonl_gz(path: str | Path) -> dict[tuple[str, str, int, int], ClipLabels]:
    """Loads gameplay label rows produced by ``LabelMain`` keyed by ``(source, connection, start, end)``."""
    label_file = Path(path).resolve()
    opener = gzip.open if label_file.suffix == ".gz" else open
    result: dict[tuple[str, str, int, int], ClipLabels] = {}
    with opener(label_file, "rt", encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            row = json.loads(line)
            clip = row["clip"]
            key = (
                str(Path(clip["source"]).resolve()),
                str(clip["connection"]),
                int(clip["startMicros"]),
                int(clip["endMicros"]),
            )
            spans = tuple(
                LabelSpan(
                    start_micros=int(s["startMicros"]),
                    end_micros=int(s["endMicros"]),
                    label=str(s["label"]).lower(),
                    evidence=str(s["evidence"]),
                    supported=bool(s.get("supported", s["evidence"] in ("fight", "placement", "movement"))),
                )
                for s in row.get("spans", ())
            )
            result[key] = ClipLabels(
                dominant=str(row["dominant"]).lower(),
                supported_micros=int(row.get("supportedMicros", 0)),
                spans=spans,
            )
    return result


def attach_labels(clips: Sequence[Clip], labels_by_key: dict[tuple[str, str, int, int], ClipLabels]) -> list[Clip]:
    out: list[Clip] = []
    for clip in clips:
        if clip.connection is not None and clip.start_micros is not None and clip.end_micros is not None:
            key = (str(Path(clip.source).resolve()), clip.connection, clip.start_micros, clip.end_micros)
            found = labels_by_key.get(key)
            if found is not None:
                clip = replace(clip, labels=found)
        out.append(clip)
    return out


def _slice_by_labels(clip: Clip, allowed_labels: tuple[str, ...] | None, supported_only: bool) -> list[Clip]:
    if clip.labels is None:
        return [clip]
    allowed = set(allowed_labels) if allowed_labels is not None else None
    merged: list[tuple[int, int]] = []
    for span in clip.labels.spans:
        if supported_only and not span.supported:
            continue
        if allowed is not None and span.label not in allowed:
            continue
        if merged and merged[-1][1] == span.start_micros:
            merged[-1] = (merged[-1][0], span.end_micros)
        else:
            merged.append((span.start_micros, span.end_micros))
    return [clip.sliced(start, end) for start, end in merged if end > start]


def apply_clip_filters(clips: Sequence[Clip], filt: FilterConfig | None) -> list[Clip]:
    """Applies label slicing, duration bounds, splitting and custom ``clip_filter`` predicates."""
    if filt is None:
        return list(clips)

    expanded: list[Clip] = []
    filter_spans = filt.allowed_labels is not None or filt.supported_only
    for clip in clips:
        pieces = _slice_by_labels(clip, filt.allowed_labels, filt.supported_only) if filter_spans else [clip]
        for piece in pieces:
            dur = piece.effective_duration_seconds
            if dur is not None and dur < filt.min_duration_seconds:
                continue
            if filt.max_duration_seconds is not None and dur is not None and dur > filt.max_duration_seconds:
                if filt.split_long_clips and piece.has_interval:
                    chunk_us = int(round(filt.max_duration_seconds * _MICROS_PER_SECOND))
                    cur = piece.start_micros
                    assert cur is not None and piece.end_micros is not None
                    while cur < piece.end_micros:
                        nxt = min(piece.end_micros, cur + chunk_us)
                        sub = piece.sliced(cur, nxt)
                        if (sub.effective_duration_seconds or 0.0) >= filt.min_duration_seconds:
                            expanded.append(sub)
                        cur = nxt
                    continue
                continue
            expanded.append(piece)

    if filt.clip_filter is not None:
        expanded = [c for c in expanded if filt.clip_filter(c)]
    return expanded


def filter_recordings(
    packets: str | Path,
    output_dir: str | Path,
    *,
    cache_dir: str | Path | None = None,
    workers: int = 2,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> Path:
    """Runs the Java offline 26.3 packet quality filter and returns the generated ``clips.jsonl``."""
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    return runtime.filter_recordings(
        Path(packets),
        Path(output_dir),
        cache_dir=Path(cache_dir) if cache_dir is not None else None,
        workers=workers,
    )


def label_recordings(
    clips_jsonl: str | Path,
    output_dir: str | Path,
    *,
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
) -> Path:
    """Runs the Java gameplay labeler on a ``clips.jsonl`` manifest and returns ``labels.jsonl.gz``."""
    runtime = JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
    return runtime.label_recordings(Path(clips_jsonl), Path(output_dir))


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
            cache = Path(filter_config.cache_dir).expanduser().resolve() if filter_config.cache_dir else (work_dir / "filter-cache")
            manifest = runtime.filter_recordings(resolved, out_dir, cache_dir=cache, workers=filter_config.workers)
            clips.extend(load_clips_jsonl(manifest))
            manifests_to_label.append(manifest)
        else:
            scan_paths.append(resolved)

    if scan_paths:
        for row in runtime.scan_inputs(scan_paths):
            if "error" in row:
                continue
            clip_obj = row.get("clip")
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
        if filter_config.labels_path is not None:
            labels_by_key.update(load_labels_jsonl_gz(filter_config.labels_path))
        elif filter_config.label or filter_config.allowed_labels is not None or filter_config.supported_only:
            for idx, manifest in enumerate(manifests_to_label):
                lbl_dir = work_dir / f"labels-{idx}-{next(tempfile._get_candidate_names())}"
                lbl_path = runtime.label_recordings(manifest, lbl_dir)
                labels_by_key.update(load_labels_jsonl_gz(lbl_path))
        if labels_by_key:
            clips = attach_labels(clips, labels_by_key)

    return apply_clip_filters(clips, filter_config)


def _fresh_filter_dir(configured: str | Path | None, work_dir: Path, stem: str) -> Path:
    if configured is not None:
        target = Path(configured).expanduser().resolve()
        if not target.exists():
            return target
        # QualityMain requires a fresh non-existent output folder.
        if (target / "clips.jsonl").is_file():
            # Reuse existing snapshot? Only if user pointed directly at clips.jsonl; otherwise create unique child.
            return target / f"snapshot-{next(tempfile._get_candidate_names())}"
        return target / f"snapshot-{next(tempfile._get_candidate_names())}"
    work_dir.mkdir(parents=True, exist_ok=True)
    return work_dir / f"filtered-{stem}-{next(tempfile._get_candidate_names())}"
