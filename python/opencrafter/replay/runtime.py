"""Discovers the encoder worker launch spec and invokes Java helper entrypoints directly."""

from __future__ import annotations

import json
import os
import subprocess
import tempfile
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Sequence

_PREP_MAIN = "mod.kelvinlby.opencrafter.encoder.pipeline.StreamPrepMain"
_QUALITY_MAIN = "mod.kelvinlby.opencrafter.encoder.quality.QualityMain"
_LABEL_MAIN = "mod.kelvinlby.opencrafter.encoder.quality.LabelMain"


@dataclass(frozen=True)
class LaunchSpec:
    """Contents of ``build/encoder/worker-launch.json`` written by ``./gradlew encoderWorkerLaunch``."""

    java: str
    jvm_args: tuple[str, ...]
    classpath: tuple[str, ...]
    main_class: str
    args: tuple[str, ...]
    profile_dir: str

    @property
    def classpath_str(self) -> str:
        return os.pathsep.join(self.classpath)

    @classmethod
    def from_file(cls, path: str | Path) -> LaunchSpec:
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
        return cls(
            java=raw["java"],
            jvm_args=tuple(raw.get("jvmArgs", ())),
            classpath=tuple(raw.get("classpath", ())),
            main_class=raw["mainClass"],
            args=tuple(raw.get("args", ())),
            profile_dir=raw.get("profileDir", ""),
        )


def _find_project_dir(explicit: str | Path | None = None) -> Path | None:
    candidates: list[Path] = []
    if explicit is not None:
        candidates.append(Path(explicit))
    env_dir = os.environ.get("OPENCRAFTER_PROJECT_DIR")
    if env_dir:
        candidates.append(Path(env_dir))
    # Editable install inside <repo>/python/opencrafter/replay/runtime.py
    here = Path(__file__).resolve()
    candidates.extend([here.parents[3], Path.cwd(), *Path.cwd().parents])

    seen: set[Path] = set()
    for candidate in candidates:
        try:
            resolved = candidate.resolve()
        except OSError:
            continue
        if resolved in seen:
            continue
        seen.add(resolved)
        if (resolved / "build.gradle.kts").is_file() and (resolved / "src" / "encoder").is_dir():
            return resolved
    return None


def resolve_launch_spec(
    launch_spec: str | Path | LaunchSpec | None = None,
    project_dir: str | Path | None = None,
    *,
    auto_build: bool = True,
) -> LaunchSpec:
    """Locates (or generates once via Gradle) ``worker-launch.json``."""
    if isinstance(launch_spec, LaunchSpec):
        return launch_spec

    explicit_spec = launch_spec or os.environ.get("OPENCRAFTER_LAUNCH_SPEC")
    if explicit_spec:
        spec_path = Path(explicit_spec).expanduser().resolve()
        if not spec_path.is_file():
            raise FileNotFoundError(f"worker launch spec not found: {spec_path}")
        return LaunchSpec.from_file(spec_path)

    repo = _find_project_dir(project_dir)
    if repo is None:
        raise RuntimeError(
            "Could not locate open-crafter worker-launch.json. Pass launch_spec=... (or project_dir=...), "
            "or set OPENCRAFTER_LAUNCH_SPEC / OPENCRAFTER_PROJECT_DIR after running `./gradlew encoderWorkerLaunch`."
        )

    spec_path = repo / "build" / "encoder" / "worker-launch.json"
    if not spec_path.is_file():
        if not auto_build:
            raise FileNotFoundError(
                f"{spec_path} does not exist. Run `./gradlew encoderWorkerLaunch` in {repo} first."
            )
        gradlew = repo / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gradlew), "encoderWorkerLaunch"], cwd=str(repo), check=True)
    return LaunchSpec.from_file(spec_path)


class JavaRuntime:
    """Runs encoder helper classes directly on the worker JVM classpath (no Gradle overhead)."""

    def __init__(self, spec: LaunchSpec):
        self.spec = spec
        self._device_cache: dict[str, dict[str, Any]] = {}
        self._device_lock = threading.Lock()

    def _run_java(self, main_class: str, args: Sequence[str], *, max_heap: str = "2g") -> subprocess.CompletedProcess[str]:
        cmd = [
            self.spec.java,
            f"-Xmx{max_heap}",
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            self.spec.classpath_str,
            main_class,
            *args,
        ]
        # Log4j on the Minecraft classpath writes logs/ into cwd; isolate helper calls in a temp dir.
        with tempfile.TemporaryDirectory(prefix="opencrafter-java-") as cwd:
            result = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True)
        if result.returncode != 0:
            detail = (result.stderr or result.stdout).strip()
            raise RuntimeError(f"{main_class} failed (exit {result.returncode}): {detail}")
        return result

    def _run_prep_json(self, subcommand: str, *args: str, max_heap: str = "2g") -> Any:
        result = self._run_java(_PREP_MAIN, [subcommand, *args], max_heap=max_heap)
        lines = [line for line in result.stdout.splitlines() if line.strip()]
        if not lines:
            raise RuntimeError(f"StreamPrepMain {subcommand} produced no JSON output")
        # Log4j may print status lines before the JSON line; parse from the last JSON line.
        for line in reversed(lines):
            stripped = line.strip()
            if stripped.startswith("{") or stripped.startswith("["):
                return json.loads(stripped)
        raise RuntimeError(f"StreamPrepMain {subcommand} output was not JSON: {result.stdout!r}")

    def resolve_device(self, gpu: str) -> dict[str, Any]:
        with self._device_lock:
            cached = self._device_cache.get(gpu)
            if cached is not None:
                return cached
        info = self._run_prep_json("resolve-device", "--gpu", gpu, max_heap="512m")
        with self._device_lock:
            self._device_cache[gpu] = info
        return info

    def list_devices(self) -> list[dict[str, Any]]:
        return self._run_prep_json("list-devices", max_heap="512m")

    def prepare_profile(self, profile: Path, target: Path, backend: str = "profile") -> Path:
        self._run_prep_json(
            "prepare-profile",
            "--profile",
            str(profile.resolve()),
            "--target",
            str(target.resolve()),
            "--backend",
            backend,
            max_heap="512m",
        )
        return target

    def scan_inputs(self, inputs: Sequence[Path]) -> list[dict[str, Any]]:
        args: list[str] = []
        for path in inputs:
            args.extend(["--input", str(path.resolve())])
        return self._run_prep_json("scan", *args, max_heap="1g")

    def translate_recording(self, source: Path, output: Path, via_dir: Path) -> dict[str, Any]:
        return self._run_prep_json(
            "translate",
            "--input",
            str(source.resolve()),
            "--output",
            str(output.resolve()),
            "--work",
            str(via_dir.resolve()),
            max_heap="2g",
        )

    def filter_recordings(
        self,
        input_dir: Path,
        output_dir: Path,
        *,
        cache_dir: Path | None = None,
        workers: int = 2,
    ) -> Path:
        cache = cache_dir if cache_dir is not None else Path(str(output_dir) + ".cache")
        self._run_java(
            _QUALITY_MAIN,
            [str(input_dir.resolve()), str(output_dir.resolve()), str(cache.resolve()), str(max(1, workers))],
            max_heap="4g",
        )
        return output_dir / "clips.jsonl"

    def label_recordings(self, clips_jsonl: Path, output_dir: Path) -> Path:
        self._run_java(
            _LABEL_MAIN,
            [str(clips_jsonl.resolve()), str(output_dir.resolve())],
            max_heap="4g",
        )
        return output_dir / "labels.jsonl.gz"
