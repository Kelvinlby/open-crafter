"""Discovers the encoder worker launch spec and invokes Java encoder/helper CLIs directly."""

from __future__ import annotations

import contextlib
import errno
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import threading
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterator, Sequence

from .clips import base_recording_name
from .config import CutConfig, EncodeConfig, EncodeOptions, LabelConfig, QualityConfig, ViaConfig

_PREP_MAIN = "mod.kelvinlby.opencrafter.encoder.pipeline.StreamPrepMain"
_ENCODE_MAIN = "mod.kelvinlby.opencrafter.encoder.pipeline.EncodeMain"
_QUALITY_MAIN = "mod.kelvinlby.opencrafter.encoder.quality.QualityMain"
_LABEL_MAIN = "mod.kelvinlby.opencrafter.encoder.quality.LabelMain"
_CUT_MAIN = "mod.kelvinlby.opencrafter.encoder.cut.CutMain"
_DEFAULT_RUNTIME_MC_VERSION = "26.3"
_CLASSPATH_ARGFILE_THRESHOLD = 8192


@dataclass(frozen=True)
class LaunchSpec:
    """Contents of ``worker-launch.json`` written by ``./gradlew encoderWorkerLaunch``."""

    java: str
    jvm_args: tuple[str, ...]
    classpath: tuple[str, ...]
    main_class: str
    args: tuple[str, ...]
    profile_dir: str
    version: str | None = None
    minecraft_version: str | None = None
    protocol_version: int | None = None
    data_version: int | None = None
    source_path: Path | None = None

    @property
    def classpath_str(self) -> str:
        return os.pathsep.join(self.classpath)

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "java": self.java,
            "jvmArgs": list(self.jvm_args),
            "classpath": list(self.classpath),
            "mainClass": self.main_class,
            "args": list(self.args),
            "profileDir": self.profile_dir,
        }
        if self.version is not None:
            out["version"] = self.version
        if self.minecraft_version is not None:
            out["minecraftVersion"] = self.minecraft_version
        if self.protocol_version is not None:
            out["protocolVersion"] = int(self.protocol_version)
        if self.data_version is not None:
            out["dataVersion"] = int(self.data_version)
        return out

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), indent=2)

    @classmethod
    def from_file(cls, path: str | Path) -> LaunchSpec:
        resolved = Path(path).expanduser().resolve()
        raw = json.loads(resolved.read_text(encoding="utf-8"))
        return cls(
            java=raw["java"],
            jvm_args=tuple(raw.get("jvmArgs", ())),
            classpath=tuple(raw.get("classpath", ())),
            main_class=raw["mainClass"],
            args=tuple(raw.get("args", ())),
            profile_dir=raw.get("profileDir", ""),
            version=raw.get("version"),
            minecraft_version=raw.get("minecraftVersion"),
            protocol_version=int(raw["protocolVersion"]) if raw.get("protocolVersion") is not None else None,
            data_version=int(raw["dataVersion"]) if raw.get("dataVersion") is not None else None,
            source_path=resolved,
        )


def _cached_runtime_launch_spec() -> Path:
    cache_home = os.environ.get("XDG_CACHE_HOME")
    base = Path(cache_home).expanduser() if cache_home else Path.home() / ".cache"
    return base / "opencrafter" / "runtime" / _DEFAULT_RUNTIME_MC_VERSION / "worker-launch.json"


def _find_project_dir(explicit: str | Path | None = None) -> Path | None:
    candidates: list[Path] = []
    if explicit is not None:
        candidates.append(Path(explicit))
    env_dir = os.environ.get("OPENCRAFTER_PROJECT_DIR")
    if env_dir:
        candidates.append(Path(env_dir))
    # Editable install inside <repo>/python/opencrafter/replay/runtime.py
    here = Path(__file__).resolve()
    if len(here.parents) > 3:
        candidates.append(here.parents[3])
    candidates.extend([Path.cwd(), *Path.cwd().parents])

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
    """Locates (or generates once via Gradle) ``worker-launch.json``.

    Resolution order:
    1. Explicit ``LaunchSpec`` instance
    2. Explicit ``launch_spec`` path or ``OPENCRAFTER_LAUNCH_SPEC``
    3. Explicit ``project_dir`` or ``OPENCRAFTER_PROJECT_DIR``
    4. Cached runtime ``~/.cache/opencrafter/runtime/26.3/worker-launch.json``
    5. Auto-detected dev checkout ``build/encoder/worker-launch.json``
    """
    if isinstance(launch_spec, LaunchSpec):
        return launch_spec

    explicit_spec = launch_spec or os.environ.get("OPENCRAFTER_LAUNCH_SPEC")
    if explicit_spec:
        spec_path = Path(explicit_spec).expanduser().resolve()
        if not spec_path.is_file():
            raise FileNotFoundError(f"worker launch spec not found: {spec_path}")
        return LaunchSpec.from_file(spec_path)

    explicit_repo = project_dir or os.environ.get("OPENCRAFTER_PROJECT_DIR")
    if explicit_repo:
        repo = _find_project_dir(explicit_repo)
        if repo is None:
            raise FileNotFoundError(f"open-crafter repository not found at {explicit_repo}")
        return _load_or_build_repo_spec(repo, auto_build=auto_build)

    cached = _cached_runtime_launch_spec()
    if cached.is_file():
        return LaunchSpec.from_file(cached)

    repo = _find_project_dir(None)
    if repo is None:
        raise RuntimeError(
            "Could not locate open-crafter worker-launch.json. Pass launch_spec=... (or project_dir=...), "
            f"install runtime to {cached}, or set OPENCRAFTER_LAUNCH_SPEC / OPENCRAFTER_PROJECT_DIR "
            "after running `./gradlew encoderWorkerLaunch`."
        )
    return _load_or_build_repo_spec(repo, auto_build=auto_build)


def _load_or_build_repo_spec(repo: Path, *, auto_build: bool) -> LaunchSpec:
    spec_path = repo / "build" / "encoder" / "worker-launch.json"
    if not spec_path.is_file():
        if not auto_build:
            raise FileNotFoundError(
                f"{spec_path} does not exist. Run `./gradlew encoderWorkerLaunch` in {repo} first."
            )
        gradlew = repo / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gradlew), "encoderWorkerLaunch"], cwd=str(repo), check=True)
    return LaunchSpec.from_file(spec_path)


def needs_classpath_argfile(classpath_str: str) -> bool:
    """Returns True when ``-cp`` should be passed via a Java ``@argfile`` to avoid command-line limits."""
    return sys.platform == "win32" or len(classpath_str) > _CLASSPATH_ARGFILE_THRESHOLD


def write_classpath_argfile(classpath_str: str, argfile_path: Path) -> Path:
    """Writes a Java 9+ ``@argfile`` containing ``-cp "<escaped classpath>"``."""
    argfile_path.parent.mkdir(parents=True, exist_ok=True)
    escaped = classpath_str.replace("\\", "\\\\").replace('"', '\\"')
    argfile_path.write_text(f'-cp\n"{escaped}"\n', encoding="utf-8")
    return argfile_path


def translation_cache_target(cache_dir: Path, source: Path) -> Path:
    """Deterministic cache file path matching Java ``RecordingTranslator.cacheTarget``."""
    resolved = source.expanduser().resolve()
    digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:16]
    return cache_dir / f"{base_recording_name(resolved)}-{digest}.mcrec"


def _source_latest_mtime_ns(source: Path) -> int | None:
    try:
        if source.is_dir():
            mtimes = [source.stat().st_mtime_ns]
            for child in source.iterdir():
                try:
                    mtimes.append(child.stat().st_mtime_ns)
                except OSError:
                    pass
            return max(mtimes)
        return source.stat().st_mtime_ns
    except OSError:
        return None


@contextlib.contextmanager
def exclusive_file_lock(lock_path: Path) -> Iterator[None]:
    """Acquires an exclusive advisory lock on ``lock_path`` (``fcntl.flock`` on POSIX, ``msvcrt.locking`` on Windows)."""
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(str(lock_path), os.O_CREAT | os.O_RDWR, 0o600)
    try:
        if sys.platform == "win32":
            import msvcrt

            while True:
                os.lseek(fd, 0, os.SEEK_SET)
                try:
                    msvcrt.locking(fd, msvcrt.LK_LOCK, 1)
                    break
                except OSError as err:
                    if err.errno != errno.EDEADLK:
                        raise
        else:
            import fcntl

            fcntl.flock(fd, fcntl.LOCK_EX)
        try:
            yield
        finally:
            if sys.platform == "win32":
                import msvcrt

                os.lseek(fd, 0, os.SEEK_SET)
                msvcrt.locking(fd, msvcrt.LK_UNLCK, 1)
            else:
                import fcntl

                fcntl.flock(fd, fcntl.LOCK_UN)
    finally:
        os.close(fd)


class JavaRuntime:
    """Runs encoder and helper classes directly on the worker JVM classpath (no Gradle overhead)."""

    def __init__(self, spec: LaunchSpec):
        self.spec = spec
        self._device_cache: dict[str, dict[str, Any]] = {}
        self._device_lock = threading.Lock()

    def _run_java(
        self,
        main_class: str,
        args: Sequence[str],
        *,
        max_heap: str = "2g",
        cwd: Path | None = None,
        capture_output: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        with contextlib.ExitStack() as stack:
            if cwd is not None:
                run_cwd = str(cwd)
                argfile_dir = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="opencrafter-cp-")))
            else:
                # Log4j on the Minecraft classpath writes logs/ into cwd; isolate helper calls in a temp dir.
                run_cwd = stack.enter_context(tempfile.TemporaryDirectory(prefix="opencrafter-java-"))
                argfile_dir = Path(run_cwd)

            cp_str = self.spec.classpath_str
            if needs_classpath_argfile(cp_str):
                argfile = write_classpath_argfile(cp_str, argfile_dir / "cp.argfile")
                cp_args: list[str] = [f"@{argfile}"]
            else:
                cp_args = ["-cp", cp_str]

            cmd = [
                self.spec.java,
                f"-Xmx{max_heap}",
                "--enable-native-access=ALL-UNNAMED",
                *cp_args,
                main_class,
                *args,
            ]
            result = subprocess.run(cmd, cwd=run_cwd, capture_output=capture_output, text=True)
        if result.returncode != 0:
            detail = ((result.stderr or "") or (result.stdout or "")).strip()
            suffix = f": {detail}" if detail else ""
            raise RuntimeError(f"{main_class} failed (exit {result.returncode}){suffix}")
        return result

    def _run_prep_json(self, subcommand: str, *args: str, max_heap: str = "2g") -> Any:
        with tempfile.TemporaryDirectory(prefix="opencrafter-prep-") as tmp_dir:
            tmp_path = Path(tmp_dir)
            json_out = tmp_path / "result.json"
            result = self._run_java(
                _PREP_MAIN,
                [subcommand, *args, "--json-out", str(json_out)],
                max_heap=max_heap,
                cwd=tmp_path,
            )
            if json_out.is_file() and json_out.stat().st_size > 0:
                return json.loads(json_out.read_text(encoding="utf-8"))
        lines = [line for line in result.stdout.splitlines() if line.strip()]
        if not lines:
            raise RuntimeError(f"StreamPrepMain {subcommand} produced no JSON output")
        # Fallback for legacy jars without --json-out: parse the last JSON line from stdout.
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
            str(profile.expanduser().resolve()),
            "--target",
            str(target.expanduser().resolve()),
            "--backend",
            backend,
            max_heap="512m",
        )
        return target

    def scan_inputs(self, inputs: Sequence[Path]) -> list[dict[str, Any]]:
        args: list[str] = []
        for path in inputs:
            args.extend(["--input", str(path.expanduser().resolve())])
        return self._run_prep_json("scan", *args, max_heap="1g")

    def translate_recording(
        self,
        source: Path,
        output: Path,
        via_dir: Path,
        *,
        via: ViaConfig | None = None,
    ) -> dict[str, Any]:
        args = [
            "--input",
            str(source.expanduser().resolve()),
            "--output",
            str(output.expanduser().resolve()),
            "--work",
            str(via_dir.expanduser().resolve()),
        ]
        if via is not None:
            args.append(f"--via-enabled={'true' if via.enabled else 'false'}")
            args.append(f"--max-failure-share={via.max_failure_share}")
            args.append(f"--min-failure-allowance={via.min_failure_allowance}")
        return self._run_prep_json("translate", *args, max_heap="2g")

    def translate_recording_cached(
        self,
        source: Path,
        target: Path,
        via_dir: Path,
        *,
        via: ViaConfig | None = None,
    ) -> tuple[Path, bool]:
        """Race-free translation into a shared cache file using an exclusive lock and atomic replace."""
        source_resolved = source.expanduser().resolve()
        target = target.expanduser().resolve()
        lock_path = target.with_name(f"{target.name}.lock")
        with exclusive_file_lock(lock_path):
            if target.is_file() and target.stat().st_size > 0:
                src_mtime = _source_latest_mtime_ns(source_resolved)
                if src_mtime is None or target.stat().st_mtime_ns > src_mtime:
                    return target, False
            tmp_target = target.with_name(f".{target.name}.{os.getpid()}.{uuid.uuid4().hex[:8]}.tmp")
            try:
                result = self.translate_recording(source, tmp_target, via_dir, via=via)
                if result.get("translated") and tmp_target.is_file():
                    os.replace(tmp_target, target)
                    return target, True
                playable = Path(result["playable"])
                return playable, False
            finally:
                tmp_target.unlink(missing_ok=True)

    def filter_recordings(
        self,
        input_dir: Path,
        output_dir: Path,
        *,
        cache_dir: Path | None = None,
        workers: int = 2,
        config: QualityConfig | None = None,
    ) -> Path:
        input_resolved = input_dir.expanduser().resolve()
        output_resolved = output_dir.expanduser().resolve()
        cache = cache_dir.expanduser().resolve() if cache_dir is not None else Path(str(output_resolved) + ".cache")
        with tempfile.TemporaryDirectory(prefix="opencrafter-quality-") as tmp_dir:
            tmp_path = Path(tmp_dir)
            args = [
                "--input",
                str(input_resolved),
                "--output",
                str(output_resolved),
                "--cache",
                str(cache),
                "--workers",
                str(max(1, workers)),
            ]
            if config is not None:
                cfg_file = tmp_path / "quality.json"
                cfg_file.write_text(config.to_json(), encoding="utf-8")
                args.extend(["--config", str(cfg_file)])
            self._run_java(_QUALITY_MAIN, args, max_heap="4g", cwd=tmp_path)
        return output_dir.expanduser() / "clips.jsonl"

    def label_recordings(
        self,
        clips_jsonl: Path,
        output_dir: Path,
        *,
        config: LabelConfig | None = None,
        via_cache: Path | None = None,
    ) -> Path:
        with tempfile.TemporaryDirectory(prefix="opencrafter-label-") as tmp_dir:
            tmp_path = Path(tmp_dir)
            args = [
                "--input",
                str(clips_jsonl.expanduser().resolve()),
                "--output",
                str(output_dir.expanduser().resolve()),
            ]
            if config is not None:
                cfg_file = tmp_path / "label.json"
                cfg_file.write_text(config.to_json(), encoding="utf-8")
                args.extend(["--config", str(cfg_file)])
            if via_cache is not None:
                args.extend(["--via-cache", str(via_cache.expanduser().resolve())])
            self._run_java(_LABEL_MAIN, args, max_heap="4g", cwd=tmp_path)
        return output_dir.expanduser() / "labels.jsonl.gz"

    def cut_recordings(
        self,
        clips_jsonl: Path,
        *,
        packets_dir: Path | None = None,
        labels_path: Path | None = None,
        workers: int = 2,
        config: CutConfig | None = None,
        via_cache: Path | None = None,
    ) -> dict[str, Any]:
        """Invokes ``CutMain`` to split recordings in place into standalone TPS-aligned clip files."""
        clips_resolved = clips_jsonl.expanduser().resolve()
        with tempfile.TemporaryDirectory(prefix="opencrafter-cut-") as tmp_dir:
            tmp_path = Path(tmp_dir)
            args = [
                "--clips",
                str(clips_resolved),
                "--workers",
                str(max(1, workers)),
            ]
            if packets_dir is not None:
                args.extend(["--packets", str(packets_dir.expanduser().resolve())])
            if labels_path is not None:
                args.extend(["--labels", str(labels_path.expanduser().resolve())])
            if config is not None:
                cfg_file = tmp_path / "cut.json"
                cfg_file.write_text(config.to_json(), encoding="utf-8")
                args.extend(["--config", str(cfg_file)])
            if via_cache is not None:
                args.extend(["--via-cache", str(via_cache.expanduser().resolve())])
            self._run_java(_CUT_MAIN, args, max_heap="4g", cwd=tmp_path)
        summary_file = clips_resolved.parent / "cut-summary.json"
        if summary_file.is_file():
            return json.loads(summary_file.read_text(encoding="utf-8"))
        return {}

    def encode_recordings(
        self,
        inputs: Sequence[Path],
        output_dir: Path,
        *,
        config: EncodeConfig | None = None,
        options: EncodeOptions | None = None,
        profile: Path | None = None,
        capture_output: bool = False,
    ) -> Path:
        """Invokes ``EncodeMain`` to encode packet recordings into episode directories on disk."""
        if not inputs:
            raise ValueError("at least one input path is required")
        opts = options if options is not None else EncodeOptions()
        cfg = config if config is not None else EncodeConfig()
        output_resolved = output_dir.expanduser().resolve()

        with tempfile.TemporaryDirectory(prefix="opencrafter-encode-") as tmp_dir:
            tmp_path = Path(tmp_dir)
            if self.spec.source_path is not None and self.spec.source_path.is_file():
                launch_path = self.spec.source_path
            else:
                launch_path = tmp_path / "worker-launch.json"
                launch_path.write_text(self.spec.to_json(), encoding="utf-8")

            cfg_file = tmp_path / "encode-config.json"
            cfg_file.write_text(cfg.to_json(), encoding="utf-8")

            args: list[str] = ["--launch", str(launch_path)]
            for inp in inputs:
                args.extend(["--input", str(inp.expanduser().resolve())])
            args.extend(["--output", str(output_resolved)])
            args.append(f"--config={cfg_file}")
            if profile is not None:
                args.append(f"--profile={profile.expanduser().resolve()}")
            if opts.workers is not None:
                args.append(f"--workers={opts.workers}")
            args.append(f"--gpu={cfg.gpu}")
            args.append(f"--backend={cfg.backend}")
            args.append(f"--display={opts.display}")
            args.append(f"--retries={opts.retries}")
            args.append(f"--stall-minutes={opts.stall_minutes}")
            if opts.force:
                args.append("--force")
            args.append(f"--reserve-gb={opts.reserve_gb}")
            if opts.resume_command:
                args.append(f"--resume-command={opts.resume_command}")

            self._run_java(_ENCODE_MAIN, args, max_heap="4g", cwd=tmp_path, capture_output=capture_output)
        return output_resolved
