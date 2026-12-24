"""Pure clip and gameplay-label data structures, manifest I/O and filtering helpers."""

from __future__ import annotations

import bisect
import gzip
import json
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any, Sequence

from .config import FilterConfig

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
    """All time-aligned label spans covering one clip, with O(log S) zero-allocation lookup."""

    dominant: str
    supported_micros: int
    spans: tuple[LabelSpan, ...]
    _starts: tuple[int, ...] = field(init=False, repr=False, compare=False)

    def __post_init__(self) -> None:
        if not isinstance(self.spans, tuple):
            object.__setattr__(self, "spans", tuple(self.spans))
        object.__setattr__(self, "_starts", tuple(s.start_micros for s in self.spans))

    def label_at(self, recording_micros: int) -> LabelSpan | None:
        if not self.spans:
            return None
        idx = bisect.bisect_right(self._starts, recording_micros) - 1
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
        base = base_recording_name(Path(self.source))
        sub_labels = _slice_labels(self.labels, start_micros, end_micros) if self.labels else None
        return replace(
            self,
            name=f"{base}-{start_micros}-{end_micros}",
            start_micros=start_micros,
            end_micros=end_micros,
            duration_seconds=(end_micros - start_micros) / _MICROS_PER_SECOND,
            labels=sub_labels,
        )


def base_recording_name(path: Path) -> str:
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
            base = base_recording_name(Path(source))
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


def write_clips_jsonl(clips: Sequence[Clip], path: str | Path) -> Path:
    """Writes clips with intervals and connection ids to a ``clips.jsonl`` manifest."""
    target = Path(path).resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("w", encoding="utf-8") as handle:
        for clip in clips:
            row = clip.to_java_clip()
            if row is None:
                raise ValueError(
                    f"clip {clip.name!r} ({clip.source}) is missing connection/start_micros/end_micros "
                    "and cannot be written to clips.jsonl"
                )
            handle.write(json.dumps(row, separators=(",", ":")) + "\n")
    return target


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
        if allowed_labels is not None or supported_only:
            return []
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
                    chunk_us = max(1, int(round(filt.max_duration_seconds * _MICROS_PER_SECOND)))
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


def __getattr__(name: str) -> Any:
    """Backward-compatible lazy forwarding for pipeline functions previously defined here."""
    if name in ("filter_recordings", "label_recordings", "resolve_clips"):
        from . import pipeline

        return getattr(pipeline, name)
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
