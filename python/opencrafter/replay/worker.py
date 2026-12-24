"""Persistent headless Minecraft worker that streams rendered frames directly to Python."""

from __future__ import annotations

import atexit
import json
import logging
import os
import shutil
import signal
import socket
import struct
import subprocess
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Iterator, Mapping

import numpy as np

from .clips import Clip
from .config import PreprocessConfig, ReplayConfig, coerce_replay_config
from .models import RenderedFrame
from .pool import effective_jvm_max_heap, effective_jvm_threads, effective_render_threads
from .profile import prepare_worker_profile
from .protocol import (
    MSG_EPISODE_END,
    MSG_EPISODE_START,
    MSG_FRAME,
    MSG_JOB_ERROR,
    MSG_READY,
    StreamConnection,
    StreamProtocolError,
    bind_local_server,
    decode_frame_payload,
)
from .runtime import (
    JavaRuntime,
    LaunchSpec,
    needs_classpath_argfile,
    resolve_launch_spec,
    translation_cache_target,
    write_classpath_argfile,
)

__all__ = [
    "RenderedEpisode",
    "RenderedFrame",
    "ReplayWorker",
    "ReplayWorkerError",
    "prepare_worker_profile",
]

_LOGGER = logging.getLogger(__name__)
_XVFB_TRIGGER = "Failed to create window surface: VK_EXT_headless_surface"
_LOG_TAIL_BYTES = 32 * 1024


class ReplayWorkerError(RuntimeError):
    """Raised when a streaming replay worker or replay job fails."""


class RenderedEpisode:
    """Stream of on-the-fly rendered frames for one recording or clip.

    Mirrors ``opencrafter.episode.Episode`` (``info``, ``fps``, ``rgb_frames()``, ``frames()``)
    while streaming directly from a live worker without writing video files to disk.
    """

    def __init__(
        self,
        worker: ReplayWorker,
        conn: StreamConnection,
        info: dict[str, Any],
        clip: Clip | None,
        *,
        max_frames: int | None = None,
        frame_timeout: float = 300.0,
        cleanup_path: Path | None = None,
        owns_worker: bool = False,
    ):
        self._worker = worker
        self._conn = conn
        self.info = info
        self.clip = clip
        self.episode_id: str = str(info.get("name", clip.name if clip else ""))
        self._max_frames = max_frames
        self._frame_timeout = frame_timeout
        self._cleanup_path = cleanup_path
        self._owns_worker = owns_worker
        self._yielded = 0
        self._finished = False
        self._closed = False
        self.cancelled = False
        self.summary: dict[str, Any] | None = None

    @property
    def fps(self) -> float:
        return float(self.info["config"]["fps"])

    def __iter__(self) -> Iterator[RenderedFrame]:
        return self.iter_frames()

    def iter_frames(self) -> Iterator[RenderedFrame]:
        try:
            while not self._finished:
                if self._max_frames is not None and self._yielded >= self._max_frames:
                    self.cancel()
                    break
                try:
                    msg = self._conn.read_message(timeout=self._frame_timeout)
                except (TimeoutError, OSError, EOFError, StreamProtocolError) as err:
                    self._worker._mark_dead()
                    self._finished = True
                    raise ReplayWorkerError(
                        f"worker stream error during episode {self.episode_id!r}: {err}\n{self._worker.log_tail()}"
                    ) from err
                if msg is None:
                    self._worker._mark_dead()
                    self._finished = True
                    raise ReplayWorkerError(
                        f"worker disconnected mid-episode {self.episode_id!r}\n{self._worker.log_tail()}"
                    )
                msg_type, payload = msg
                if msg_type == MSG_FRAME:
                    try:
                        index, capture_nanos, meta, streams = decode_frame_payload(payload)
                    except (ValueError, struct.error, KeyError, UnicodeDecodeError) as err:
                        self._worker._mark_dead()
                        self._finished = True
                        raise ReplayWorkerError(
                            f"corrupt frame payload during episode {self.episode_id!r}: {err}\n{self._worker.log_tail()}"
                        ) from err
                    label = _lookup_frame_label(self.clip, meta)
                    self._yielded += 1
                    yield RenderedFrame(
                        index=index,
                        capture_nanos=capture_nanos,
                        streams=streams,
                        meta=meta,
                        episode_id=self.episode_id,
                        clip=self.clip,
                        label=label,
                    )
                elif msg_type == MSG_EPISODE_END:
                    self.summary = json.loads(payload.decode("utf-8"))
                    self.cancelled = bool(self.summary.get("cancelled", False))
                    self._finished = True
                    self._worker._await_ready_after_episode()
                elif msg_type == MSG_JOB_ERROR:
                    err = json.loads(payload.decode("utf-8"))
                    self._finished = True
                    if not err.get("fatal", False):
                        self._worker._await_ready_after_episode()
                    else:
                        self._worker._mark_dead()
                    raise ReplayWorkerError(f"replay {self.episode_id!r} failed: {err.get('error', 'unknown error')}")
                else:
                    self._worker._mark_dead()
                    self._finished = True
                    raise ReplayWorkerError(
                        f"unexpected message type {msg_type:#x} during episode {self.episode_id!r}\n{self._worker.log_tail()}"
                    )
        finally:
            self.close()

    def rgb_frames(self) -> Iterator[np.ndarray]:
        """Yields ``(H, W, 3)`` uint8 RGB frames, matching ``Episode.rgb_frames()``."""
        for frame in self.iter_frames():
            yield frame["rgb"]

    def frames(self) -> Iterator[dict[str, Any]]:
        """Yields per-frame metadata dicts, matching ``Episode.frames()``."""
        for frame in self.iter_frames():
            yield frame.meta

    def cancel(self) -> None:
        """Stops rendering this episode early while keeping the worker JVM alive for the next clip."""
        if self._finished:
            return
        self.cancelled = True
        try:
            self._conn.send_cancel_job()
            self._drain_until_end()
        except (TimeoutError, OSError, EOFError, StreamProtocolError):
            self._worker._mark_dead()
            self._finished = True

    def _drain_until_end(self) -> None:
        deadline = time.monotonic() + 60.0
        while not self._finished:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                self._worker._mark_dead()
                self._finished = True
                return
            msg = self._conn.read_message(timeout=remaining)
            if msg is None:
                self._worker._mark_dead()
                self._finished = True
                return
            msg_type, payload = msg
            if msg_type == MSG_FRAME:
                continue
            if msg_type == MSG_EPISODE_END:
                self.summary = json.loads(payload.decode("utf-8"))
                self._finished = True
                self._worker._await_ready_after_episode()
                return
            if msg_type == MSG_JOB_ERROR:
                err = json.loads(payload.decode("utf-8"))
                self._finished = True
                if not err.get("fatal", False):
                    self._worker._await_ready_after_episode()
                else:
                    self._worker._mark_dead()
                return
            if msg_type == MSG_READY:
                self._worker._set_ready(json.loads(payload.decode("utf-8")))
                self._finished = True
                return
            self._worker._mark_dead()
            self._finished = True
            return

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            if not self._finished:
                self.cancel()
        finally:
            self._worker._release_episode()
            if self._cleanup_path is not None:
                try:
                    self._cleanup_path.unlink(missing_ok=True)
                except OSError:
                    pass
            if self._owns_worker:
                self._worker.close()

    def __enter__(self) -> RenderedEpisode:
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()


def _lookup_frame_label(clip: Clip | None, meta: dict[str, Any]) -> dict[str, Any] | None:
    if clip is None or clip.labels is None:
        return None
    replay = meta.get("replay")
    if not isinstance(replay, dict):
        return None
    micros = replay.get("recording_micros")
    if micros is None:
        return None
    span = clip.labels.label_at(int(micros))
    return span.to_dict() if span is not None else None


class ReplayWorker:
    """Manages one persistent headless Minecraft worker for on-the-fly CPU/GPU rendering.

    The worker starts Minecraft once with an isolated copy of ``profile`` and stays alive at the
    title screen between recordings, avoiding repeated JVM and resource startup costs.
    """

    def __init__(
        self,
        profile: str | Path,
        config: ReplayConfig | dict[str, Any] | str | Path | None = None,
        *,
        gpu: str | int | None = None,
        preprocess: PreprocessConfig | dict[str, Any] | None = None,
        launch_spec: str | Path | LaunchSpec | None = None,
        project_dir: str | Path | None = None,
        work_dir: str | Path | None = None,
        translation_cache_dir: str | Path | None = None,
        startup_timeout: float = 180.0,
        frame_timeout: float = 300.0,
        pool_workers: int = 1,
        _runtime: JavaRuntime | None = None,
    ):
        self.profile = Path(profile).expanduser().resolve()
        if not self.profile.is_dir():
            raise FileNotFoundError(f"Minecraft profile directory does not exist: {self.profile}")
        self.config = coerce_replay_config(config, preprocess, gpu=gpu)
        self.runtime = _runtime if _runtime is not None else JavaRuntime(resolve_launch_spec(launch_spec, project_dir))
        self.startup_timeout = startup_timeout
        self.frame_timeout = frame_timeout
        self._pool_workers = max(1, pool_workers)
        cache_dir = translation_cache_dir or self.config.via.cache_dir
        self._translation_cache_dir = Path(cache_dir).expanduser().resolve() if cache_dir else None

        self._owns_work_dir = work_dir is None
        if work_dir is None:
            self._work_dir = Path(tempfile.mkdtemp(prefix="opencrafter-replay-"))
        else:
            self._work_dir = Path(work_dir).expanduser().resolve()
            self._work_dir.mkdir(parents=True, exist_ok=True)

        self._game_dir = self._work_dir / "game"
        self._log_path = self._work_dir / "worker.log"
        self._display = self.config.display
        self._resolved_worker_gpu: str | None = None
        spec = getattr(self.runtime, "spec", None)
        self._native_protocol: int | None = getattr(spec, "protocol_version", None)
        self._process: subprocess.Popen[bytes] | None = None
        self._conn: StreamConnection | None = None
        self._ready_info: dict[str, Any] | None = None
        self._ready = False
        self._busy = False
        self._closed = False
        self._profile_prepared = False
        self._proc_lock = threading.Lock()
        self._translation_cache: dict[Path, tuple[Path, bool]] = {}
        atexit.register(self.close)

    @property
    def ready_info(self) -> dict[str, Any] | None:
        return self._ready_info

    def start(self) -> dict[str, Any]:
        """Starts the persistent worker if not already running and returns its READY metadata."""
        if self._closed:
            raise ReplayWorkerError("ReplayWorker is closed")
        if self._conn is not None and self._ready and self._is_process_alive():
            return self._ready_info or {}

        self._stop_process()
        device = self.runtime.resolve_device(self.config.effective_gpu_request)
        if device.get("nativeProtocol") is not None:
            self._native_protocol = int(device["nativeProtocol"])
        if not self._profile_prepared:
            prepare_worker_profile(
                self.profile,
                self._game_dir,
                self.config.backend,
                data_version=device.get("dataVersion"),
            )
            self._profile_prepared = True

        try:
            return self._launch_with_display_fallback(device)
        except ReplayWorkerError as err:
            # In default CPU-only mode (gpu=None), if an auto-detected iGPU fails to initialize,
            # seamlessly fall back to strict software CPU rendering (llvmpipe / Lavapipe).
            if self.config.gpu is None and device.get("kind") == "integrated":
                _LOGGER.warning(
                    "Auto-selected iGPU (%s) failed; falling back to software CPU rendering: %s",
                    device.get("pci") or device.get("node"),
                    err,
                )
                cpu_device = self.runtime.resolve_device("cpu")
                if cpu_device.get("nativeProtocol") is not None:
                    self._native_protocol = int(cpu_device["nativeProtocol"])
                return self._launch_with_display_fallback(cpu_device)
            raise

    def _launch_with_display_fallback(self, device: dict[str, Any]) -> dict[str, Any]:
        try:
            return self._launch_once(self._display, device)
        except ReplayWorkerError:
            if (
                self._display == "offscreen"
                and _XVFB_TRIGGER in self.log_tail()
                and shutil.which("xvfb-run") is not None
            ):
                self._display = "xvfb"
                return self._launch_once(self._display, device)
            raise

    def replay(
        self,
        recording: str | Path | Clip,
        *,
        config: ReplayConfig | Mapping[str, Any] | None = None,
        preprocess: PreprocessConfig | Mapping[str, Any] | None = None,
        max_frames: int | None = None,
        owns_worker: bool = False,
    ) -> RenderedEpisode:
        """Starts streaming frames for ``recording`` (a ``Clip`` or packet path)."""
        if self._busy:
            raise ReplayWorkerError("ReplayWorker is already streaming an active episode; close it first")
        self.start()
        assert self._conn is not None

        clip = self._coerce_clip(recording)
        effective = _overlay_replay_config(self.config, config, preprocess)
        if effective.width != self.config.width or effective.height != self.config.height:
            raise ValueError(
                f"per-job dimensions {effective.width}x{effective.height} must match worker window "
                f"{self.config.width}x{self.config.height}"
            )
        if clip.has_interval and effective.start_seconds > 0:
            effective = effective.with_overrides(start_seconds=0.0)

        playable, cleanup_path = self._ensure_native_recording(clip)
        job_payload = {
            "name": clip.name,
            "recording": str(playable),
            "source": clip.source,
            "output": "",
            "config": effective.to_java_dict(resolved_gpu=self._resolved_worker_gpu),
            "clip": clip.to_java_clip(),
        }
        self._busy = True
        self._ready = False
        try:
            try:
                self._conn.send_start_job(job_payload)
                msg = self._conn.read_message(timeout=self.frame_timeout)
            except (TimeoutError, OSError, EOFError, StreamProtocolError) as err:
                self._mark_dead()
                raise ReplayWorkerError(
                    f"worker stream error starting {clip.name!r}: {err}\n{self.log_tail()}"
                ) from err
            if msg is None:
                self._mark_dead()
                raise ReplayWorkerError(f"worker exited before episode start for {clip.name!r}\n{self.log_tail()}")
            msg_type, payload = msg
            if msg_type == MSG_EPISODE_START:
                info = json.loads(payload.decode("utf-8"))
                return RenderedEpisode(
                    self,
                    self._conn,
                    info,
                    clip,
                    max_frames=max_frames,
                    frame_timeout=self.frame_timeout,
                    cleanup_path=cleanup_path,
                    owns_worker=owns_worker,
                )
            if msg_type == MSG_JOB_ERROR:
                err = json.loads(payload.decode("utf-8"))
                if not err.get("fatal", False):
                    self._await_ready_after_episode()
                else:
                    self._mark_dead()
                raise ReplayWorkerError(f"replay {clip.name!r} failed: {err.get('error', 'unknown error')}")
            self._mark_dead()
            raise ReplayWorkerError(
                f"expected EPISODE_START for {clip.name!r}, got {msg_type:#x}\n{self.log_tail()}"
            )
        except BaseException:
            self._busy = False
            if cleanup_path is not None:
                cleanup_path.unlink(missing_ok=True)
            if owns_worker:
                self.close()
            raise

    def log_tail(self) -> str:
        if not self._log_path.is_file():
            return ""
        try:
            size = self._log_path.stat().st_size
            with self._log_path.open("rb") as handle:
                if size > _LOG_TAIL_BYTES:
                    handle.seek(size - _LOG_TAIL_BYTES)
                return handle.read().decode("utf-8", errors="replace")
        except OSError:
            return ""

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        atexit.unregister(self.close)
        self._stop_process()
        if self._owns_work_dir:
            shutil.rmtree(self._work_dir, ignore_errors=True)

    def __enter__(self) -> ReplayWorker:
        self.start()
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()

    # ---- internals -------------------------------------------------------------------------------

    def _coerce_clip(self, recording: str | Path | Clip) -> Clip:
        if isinstance(recording, Clip):
            return recording
        path = Path(recording).expanduser().resolve()
        scanned = self.runtime.scan_inputs([path])
        if not scanned:
            raise FileNotFoundError(f"no recording found at {path}")
        row = scanned[0]
        if "error" in row:
            raise ReplayWorkerError(f"could not read recording {path}: {row['error']}")
        clip_obj = row.get("clip")
        return Clip(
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

    def _needs_translation(self, clip: Clip) -> bool:
        if clip.needs_translation:
            return True
        if clip.protocol_version is not None and self._native_protocol is not None:
            return clip.protocol_version != self._native_protocol
        if clip.protocol_version is None and self.config.via.enabled:
            return True
        return False

    def _ensure_native_recording(self, clip: Clip) -> tuple[Path, Path | None]:
        source = Path(clip.source)
        if not self._needs_translation(clip):
            return source, None
        if not self.config.via.enabled:
            raise ReplayWorkerError(
                f"recording {clip.source!r} requires ViaVersion protocol translation "
                "(set via=ViaConfig(enabled=True) to allow translation)"
            )
        resolved = source.expanduser().resolve()
        cached = self._translation_cache.get(resolved)
        if cached is not None:
            cached_path, is_native = cached
            if is_native or (cached_path.is_file() and cached_path.stat().st_size > 0):
                return cached_path, None

        if self._translation_cache_dir is not None:
            self._translation_cache_dir.mkdir(parents=True, exist_ok=True)
            target = translation_cache_target(self._translation_cache_dir, resolved)
            via_dir = self._translation_cache_dir / "via"
            playable, translated = self.runtime.translate_recording_cached(source, target, via_dir, via=self.config.via)
            self._translation_cache[resolved] = (playable, not translated)
            return playable, None

        target = translation_cache_target(self._work_dir / "native", resolved)
        via_dir = self._work_dir / "via"
        result = self.runtime.translate_recording(source, target, via_dir, via=self.config.via)
        playable = Path(result["playable"])
        translated = bool(result.get("translated"))
        if not translated:
            self._translation_cache[resolved] = (playable, True)
            return playable, None
        return playable, target

    def _launch_once(self, display: str, device: dict[str, Any]) -> dict[str, Any]:
        sock_path = self._work_dir / "stream.sock"
        srv, endpoint = bind_local_server(sock_path)
        worker_gpu = str(device.get("workerGpu") or device.get("pci") or device.get("kind") or "cpu")
        self._resolved_worker_gpu = worker_gpu
        config_path = self._work_dir / "stream-config.json"
        config_path.write_text(
            json.dumps(self.config.to_java_dict(resolved_gpu=worker_gpu), indent=2),
            encoding="utf-8",
        )

        command = self._build_command(display, endpoint, config_path)
        env = self._build_env(display, device)

        log_handle = self._log_path.open("ab")
        log_handle.write(
            f"=== starting streaming worker ({display}, requested_gpu={self.config.effective_gpu_request}, resolved_gpu={worker_gpu})\n".encode(
                "utf-8"
            )
        )
        log_handle.flush()
        try:
            self._process = subprocess.Popen(
                command,
                cwd=str(self._game_dir),
                env=env,
                stdout=log_handle,
                stderr=subprocess.STDOUT,
                start_new_session=(os.name != "nt"),
            )
        finally:
            log_handle.close()

        try:
            client_sock = self._accept_worker(srv)
        except BaseException:
            self._stop_process()
            raise
        finally:
            srv.close()

        conn = StreamConnection(client_sock)
        self._conn = conn
        try:
            conn.read_handshake(timeout=30.0)
            msg = conn.read_message(timeout=self.startup_timeout)
            if msg is None:
                raise ReplayWorkerError(f"worker closed before READY\n{self.log_tail()}")
            msg_type, payload = msg
            if msg_type != MSG_READY:
                raise StreamProtocolError(f"expected READY, got {msg_type:#x}")
            ready = json.loads(payload.decode("utf-8"))
            self._set_ready(ready)
            return ready
        except ReplayWorkerError:
            self._stop_process()
            raise
        except (TimeoutError, OSError, EOFError, StreamProtocolError) as err:
            self._stop_process()
            raise ReplayWorkerError(f"worker failed during startup: {err}\n{self.log_tail()}") from err
        except BaseException:
            self._stop_process()
            raise

    def _accept_worker(self, srv: socket.socket) -> socket.socket:
        deadline = time.monotonic() + self.startup_timeout
        srv.settimeout(0.25)
        while True:
            try:
                client_sock, _ = srv.accept()
                return client_sock
            except socket.timeout:
                if self._process is not None and self._process.poll() is not None:
                    raise ReplayWorkerError(
                        f"worker exited during startup (exit {self._process.returncode})\n{self.log_tail()}"
                    )
                if time.monotonic() >= deadline:
                    raise ReplayWorkerError(
                        f"worker did not connect within {self.startup_timeout:.0f}s\n{self.log_tail()}"
                    )

    def _effective_jvm_threads(self) -> int | None:
        return effective_jvm_threads(self.config.jvm_threads)

    def _effective_jvm_max_heap(self) -> str:
        return effective_jvm_max_heap(self.config.jvm_max_heap, self._pool_workers)

    def _effective_render_threads(self, device: dict[str, Any]) -> int | None:
        return effective_render_threads(device, self.config.render_threads, self._pool_workers)

    def _build_command(self, display: str, endpoint: str, config_path: Path) -> list[str]:
        spec = self.runtime.spec
        cmd: list[str] = []
        if display == "xvfb":
            cmd.extend(["xvfb-run", "-a", "-s", f"-screen 0 {self.config.width}x{self.config.height}x24"])
        cmd.append(spec.java)
        cmd.extend(spec.jvm_args)
        jvm_threads = self._effective_jvm_threads()
        if jvm_threads is not None:
            cmd.append(f"-XX:ActiveProcessorCount={jvm_threads}")
        cmd.append(f"-Xmx{self._effective_jvm_max_heap()}")
        cmd.append(f"-Dopencrafter.encoder.stream={endpoint}")
        cmd.append(f"-Dopencrafter.encoder.streamConfig={config_path}")
        cp_str = spec.classpath_str
        if needs_classpath_argfile(cp_str):
            argfile = write_classpath_argfile(cp_str, self._work_dir / "worker-cp.argfile")
            cmd.extend([f"@{argfile}", spec.main_class])
        else:
            cmd.extend(["-cp", cp_str, spec.main_class])
        cmd.extend(spec.args)
        cmd.extend(["--width", str(self.config.width), "--height", str(self.config.height)])
        return cmd

    def _build_env(self, display: str, device: dict[str, Any]) -> dict[str, str]:
        env = dict(os.environ)
        if display == "offscreen":
            env.pop("DISPLAY", None)
            env.pop("WAYLAND_DISPLAY", None)
            env["SDL_VIDEO_DRIVER"] = "offscreen"
        elif display == "xvfb":
            env.pop("WAYLAND_DISPLAY", None)
            env["SDL_VIDEO_DRIVER"] = "x11"
        for key in device.get("unset", ()):
            env.pop(key, None)
        for key, value in device.get("env", {}).items():
            env[key] = str(value)
        render_threads = self._effective_render_threads(device)
        if render_threads is not None:
            env["LP_NUM_THREADS"] = str(render_threads)
        return env

    def _await_ready_after_episode(self) -> None:
        if self._conn is None:
            return
        try:
            msg = self._conn.read_message(timeout=60.0)
            if msg is None:
                self._mark_dead()
                return
            msg_type, payload = msg
            if msg_type == MSG_READY:
                self._set_ready(json.loads(payload.decode("utf-8")))
            else:
                self._mark_dead()
        except (TimeoutError, OSError, EOFError, StreamProtocolError):
            self._mark_dead()

    def _set_ready(self, info: dict[str, Any]) -> None:
        self._ready_info = info
        self._ready = True

    def _release_episode(self) -> None:
        self._busy = False

    def _mark_dead(self) -> None:
        self._ready = False
        self._stop_process()

    def _is_process_alive(self) -> bool:
        return self._process is None or self._process.poll() is None

    def _stop_process(self) -> None:
        with self._proc_lock:
            conn = self._conn
            self._conn = None
            self._ready = False
            proc = self._process
            self._process = None
        if conn is not None:
            try:
                conn.send_shutdown()
            except OSError:
                pass
            conn.close()
        if proc is not None:
            try:
                proc.wait(timeout=5.0)
            except subprocess.TimeoutExpired:
                _kill_process_tree(proc)
                try:
                    proc.wait(timeout=5.0)
                except subprocess.TimeoutExpired:
                    pass


def _overlay_replay_config(
    base: ReplayConfig,
    config: ReplayConfig | Mapping[str, Any] | None,
    preprocess: PreprocessConfig | Mapping[str, Any] | None,
) -> ReplayConfig:
    if config is None:
        resolved = base
    elif isinstance(config, ReplayConfig):
        resolved = config
    elif isinstance(config, Mapping):
        merged = base.to_java_dict()
        merged["gpu"] = base.gpu
        merged["display"] = base.display
        merged["renderThreads"] = base.render_threads
        merged["jvmThreads"] = base.jvm_threads
        merged["jvmMaxHeap"] = base.jvm_max_heap
        for key, value in config.items():
            if key == "preprocess" and isinstance(value, Mapping):
                merged["preprocess"] = {**base.preprocess.to_java_dict(), **value}
            elif key == "via" and isinstance(value, Mapping):
                merged["via"] = {**base.via.to_java_dict(), **value}
            else:
                merged[key] = value
        resolved = ReplayConfig.from_mapping(merged)
    else:
        resolved = coerce_replay_config(config)

    if preprocess is not None:
        if isinstance(preprocess, PreprocessConfig):
            resolved = resolved.with_overrides(preprocess=preprocess)
        else:
            merged_prep = {**resolved.preprocess.to_java_dict(), **preprocess}
            resolved = resolved.with_overrides(preprocess=PreprocessConfig.from_mapping(merged_prep))
    return resolved


def _kill_process_tree(proc: subprocess.Popen[Any]) -> None:
    if os.name != "nt":
        try:
            os.killpg(proc.pid, signal.SIGKILL)
            return
        except OSError:
            pass
    try:
        proc.kill()
    except OSError:
        pass
