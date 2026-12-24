"""Tests for on-the-fly packet replay, filtering, preprocessing, streaming and dataloader adapters."""

from __future__ import annotations

import gzip
import json
import pickle
import socket
import struct
import threading
from pathlib import Path
from typing import Any

import numpy as np

from opencrafter.replay import (
    Clip,
    ClipLabels,
    FilterConfig,
    FrameWindow,
    JavaRuntime,
    LabelSpan,
    PacketDataset,
    PreprocessConfig,
    RenderedFrame,
    ReplayConfig,
    ReplayWorker,
    ReplayWorkerError,
    apply_clip_filters,
    attach_labels,
    collate_numpy,
    iter_batches,
    load_clips_jsonl,
    load_labels_jsonl_gz,
    resolve_launch_spec,
)
from opencrafter.replay.protocol import (
    HANDSHAKE,
    MSG_CANCEL_JOB,
    MSG_EPISODE_END,
    MSG_EPISODE_START,
    MSG_FRAME,
    MSG_JOB_ERROR,
    MSG_READY,
    MSG_SHUTDOWN,
    MSG_START_JOB,
    StreamConnection,
    bind_local_server,
    decode_frame_payload,
)

REPO_ROOT = Path(__file__).resolve().parents[2]


def _encode_frame_payload(
    frame_index: int,
    capture_nanos: int,
    meta: dict[str, Any],
    streams: dict[str, np.ndarray],
) -> bytes:
    meta_bytes = json.dumps(meta).encode("utf-8")
    parts = [struct.pack(">qqI", frame_index, capture_nanos, len(meta_bytes)), meta_bytes, struct.pack(">H", len(streams))]
    for name, array in streams.items():
        name_b = name.encode("utf-8")
        if array.dtype == np.bool_:
            dtype_b = b"?"
            raw = np.ascontiguousarray(array, dtype=np.bool_).tobytes()
        elif array.dtype == np.uint8:
            dtype_b = b"u1"
            raw = np.ascontiguousarray(array, dtype="<u1").tobytes()
        elif array.dtype == np.float32:
            dtype_b = b"f4"
            raw = np.ascontiguousarray(array, dtype="<f4").tobytes()
        else:
            raise AssertionError(f"unsupported test dtype {array.dtype}")
        h, w, c = array.shape
        parts.append(struct.pack(">H", len(name_b)))
        parts.append(name_b)
        parts.append(struct.pack(">B", len(dtype_b)))
        parts.append(dtype_b)
        parts.append(struct.pack(">IIHI", h, w, c, len(raw)))
        parts.append(raw)
    return b"".join(parts)


class _MockWorkerPeer:
    """In-process fake Java streaming worker speaking exact OCST v1 over a real local socket."""

    def __init__(
        self,
        endpoint: str,
        frames_by_name: dict[str, int],
        *,
        fail_names: set[str] | None = None,
        width: int = 8,
        height: int = 6,
    ):
        self.endpoint = endpoint
        self.frames_by_name = frames_by_name
        self.fail_names = fail_names or set()
        self.width = width
        self.height = height
        self.received_jobs: list[dict[str, Any]] = []
        self.cancelled_jobs: list[str] = []
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def join(self, timeout: float = 5.0) -> None:
        self._thread.join(timeout=timeout)

    def _connect(self) -> socket.socket:
        if self.endpoint.startswith("unix:"):
            sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            sock.connect(self.endpoint[len("unix:") :])
            return sock
        host_port = self.endpoint[len("tcp:") :]
        host, port_s = host_port.rsplit(":", 1)
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.connect((host, int(port_s)))
        return sock

    def _run(self) -> None:
        sock = self._connect()
        conn = StreamConnection(sock)
        try:
            sock.sendall(HANDSHAKE)
            conn.write_json(
                MSG_READY,
                {"renderer": "llvmpipe (LLVM 19)", "graphics_backend": "OpenGL", "width": self.width, "height": self.height},
            )
            while True:
                msg = conn.read_message(timeout=10.0)
                if msg is None:
                    return
                msg_type, payload = msg
                if msg_type == MSG_SHUTDOWN:
                    return
                if msg_type == MSG_CANCEL_JOB:
                    continue
                if msg_type != MSG_START_JOB:
                    continue

                job = json.loads(payload.decode("utf-8"))
                self.received_jobs.append(job)
                name = job["name"]
                if name in self.fail_names:
                    conn.write_json(MSG_JOB_ERROR, {"name": name, "error": "simulated corrupt recording", "fatal": False})
                    conn.write_json(
                        MSG_READY,
                        {"renderer": "llvmpipe (LLVM 19)", "graphics_backend": "OpenGL", "width": self.width, "height": self.height},
                    )
                    continue

                cfg = job["config"]
                clip = job.get("clip")
                base_micros = int(clip["startMicros"]) if clip else 0
                conn.write_json(MSG_EPISODE_START, {"format": "open-crafter-stream/1", "name": name, "config": cfg})

                total = self.frames_by_name.get(name, 5)
                cancelled = False
                sent = 0
                sock.setblocking(False)
                try:
                    for idx in range(total):
                        # Non-blocking check for CANCEL_JOB between frames.
                        try:
                            peek = sock.recv(5, socket.MSG_PEEK)
                            if len(peek) == 5:
                                incoming_type, incoming_len = struct.unpack(">BI", peek)
                                if incoming_type in (MSG_CANCEL_JOB, MSG_SHUTDOWN):
                                    sock.setblocking(True)
                                    conn.read_message(timeout=1.0)
                                    cancelled = True
                                    if incoming_type == MSG_CANCEL_JOB:
                                        self.cancelled_jobs.append(name)
                                    break
                        except BlockingIOError:
                            pass

                        sock.setblocking(True)
                        streams: dict[str, np.ndarray] = {}
                        for stream_name in cfg["streams"]:
                            if stream_name == "rgb":
                                rgb = np.full((self.height, self.width, 3), idx % 255, dtype=np.uint8)
                                streams["rgb"] = rgb
                            elif stream_name == "optical_flow":
                                streams["optical_flow"] = np.full((self.height, self.width, 2), float(idx) + 0.25, dtype=np.float32)
                            elif stream_name == "depth":
                                depth = np.full((self.height, self.width, 1), float(idx + 1), dtype=np.float32)
                                depth[0, 0, 0] = np.inf
                                depth[0, 1, 0] = 0.0
                                streams["depth"] = depth
                            elif stream_name == "flow_occluded":
                                occ = np.zeros((self.height, self.width, 1), dtype=np.bool_)
                                occ[0, 0, 0] = True
                                streams["flow_occluded"] = occ

                        meta = {
                            "frame_index": idx,
                            "replay": {
                                "recording_micros": base_micros + idx * 50_000,
                                "keys": {"forward": idx % 2 == 0},
                            },
                        }
                        conn.write_message(MSG_FRAME, _encode_frame_payload(idx, idx * 50_000_000, meta, streams))
                        sent += 1
                        sock.setblocking(False)
                finally:
                    sock.setblocking(True)

                conn.write_json(MSG_EPISODE_END, {"name": name, "frames": sent, "cancelled": cancelled})
                conn.write_json(
                    MSG_READY,
                    {"renderer": "llvmpipe (LLVM 19)", "graphics_backend": "OpenGL", "width": self.width, "height": self.height},
                )
        except (OSError, EOFError):
            pass
        finally:
            conn.close()


class _MockReplayWorker(ReplayWorker):
    """ReplayWorker subclass backed by an in-process OCST mock peer instead of a Minecraft JVM."""

    def __init__(
        self,
        profile: Path,
        config: ReplayConfig,
        frames_by_name: dict[str, int],
        *,
        fail_names: set[str] | None = None,
        work_dir: Path | None = None,
    ):
        self._frames_by_name = frames_by_name
        self._fail_names = fail_names or set()
        self._peer: _MockWorkerPeer | None = None
        super().__init__(profile, config, work_dir=work_dir, _runtime=object())  # type: ignore[arg-type]

    def start(self) -> dict[str, Any]:
        if self._conn is not None and self._ready:
            return self._ready_info or {}
        srv, endpoint = bind_local_server(self._work_dir / "mock.sock")
        self._peer = _MockWorkerPeer(
            endpoint,
            self._frames_by_name,
            fail_names=self._fail_names,
            width=self.config.width,
            height=self.config.height,
        )
        client_sock, _ = srv.accept()
        srv.close()
        self._conn = StreamConnection(client_sock)
        self._conn.read_handshake(timeout=5.0)
        msg = self._conn.read_message(timeout=5.0)
        assert msg is not None and msg[0] == MSG_READY
        ready = json.loads(msg[1].decode("utf-8"))
        self._set_ready(ready)
        return ready

    def _ensure_native_recording(self, clip: Clip) -> tuple[Path, Path | None]:
        return Path(clip.source), None

    def close(self) -> None:
        super().close()
        if self._peer is not None:
            self._peer.join(timeout=2.0)


def test_config_defaults_and_java_roundtrip(tmp_path: Path):
    cfg = ReplayConfig()
    assert cfg.gpu is None
    assert cfg.effective_gpu_request == "cpu-auto"
    assert cfg.display == "offscreen"
    assert cfg.streams == ("rgb",)
    assert cfg.preprocess.enabled is True
    assert cfg.preprocess.rotation_merging is True
    assert ReplayConfig(gpu=0).gpu == "0"
    assert ReplayConfig(gpu="discrete").effective_gpu_request == "discrete"

    java_json = tmp_path / "encoder.json"
    java_json.write_text(
        json.dumps(
            {
                "fps": 10,
                "width": 320,
                "height": 180,
                "gpu": "cpu",
                "backend": "opengl",
                "streams": ["rgb", "optical_flow", "depth", "flow_occluded"],
                "useProfileMainHand": False,
                "preprocess": {
                    "enabled": True,
                    "slotPruning": False,
                    "rotationMerging": True,
                    "snapTeleports": False,
                },
            }
        ),
        encoding="utf-8",
    )
    loaded = ReplayConfig.from_json(java_json)
    assert loaded.fps == 10.0
    assert (loaded.width, loaded.height) == (320, 180)
    assert loaded.backend == "opengl"
    assert loaded.use_profile_main_hand is False
    assert loaded.preprocess.slot_pruning is False
    assert loaded.preprocess.rotation_merging is True
    assert loaded.preprocess.snap_teleports is False

    wire = loaded.to_java_dict()
    assert wire["useProfileMainHand"] is False
    assert wire["preprocess"]["slotPruning"] is False
    assert wire["preprocess"]["snapTeleports"] is False


def test_clip_loading_label_slicing_and_splitting(tmp_path: Path):
    rec = tmp_path / "sample.mcrec"
    rec.write_bytes(b"")
    manifest = tmp_path / "clips.jsonl"
    manifest.write_text(
        json.dumps({"source": "sample.mcrec", "connection": "conn-1", "startMicros": 0, "endMicros": 30_000_000}) + "\n",
        encoding="utf-8",
    )
    clips = load_clips_jsonl(manifest)
    assert len(clips) == 1
    assert clips[0].effective_duration_seconds == 30.0

    labels_file = tmp_path / "labels.jsonl.gz"
    with gzip.open(labels_file, "wt", encoding="utf-8") as handle:
        handle.write(
            json.dumps(
                {
                    "clip": {"source": str(rec.resolve()), "connection": "conn-1", "startMicros": 0, "endMicros": 30_000_000},
                    "dominant": "combat",
                    "supportedMicros": 20_000_000,
                    "spans": [
                        {"startMicros": 0, "endMicros": 10_000_000, "label": "traveling", "evidence": "movement", "supported": True},
                        {"startMicros": 10_000_000, "endMicros": 20_000_000, "label": "combat", "evidence": "fight", "supported": True},
                        {"startMicros": 20_000_000, "endMicros": 30_000_000, "label": "combat", "evidence": "context", "supported": False},
                    ],
                }
            )
            + "\n"
        )

    attached = attach_labels(clips, load_labels_jsonl_gz(labels_file))
    assert attached[0].labels is not None
    assert attached[0].labels.label_at(15_000_000).label == "combat"

    # Keep only supported combat spans and split into 4-second chunks.
    filtered = apply_clip_filters(
        attached,
        FilterConfig(
            quality=False,
            allowed_labels=("combat",),
            supported_only=True,
            min_duration_seconds=2.0,
            max_duration_seconds=4.0,
            split_long_clips=True,
        ),
    )
    assert [(c.start_micros, c.end_micros) for c in filtered] == [
        (10_000_000, 14_000_000),
        (14_000_000, 18_000_000),
        (18_000_000, 20_000_000),
    ]


def test_protocol_frame_decode_roundtrip():
    rgb = np.arange(2 * 3 * 3, dtype=np.uint8).reshape(2, 3, 3)
    depth = np.array([[[0.0], [1.5], [np.inf]], [[3.25], [0.0], [np.inf]]], dtype=np.float32)
    occ = np.array([[[False], [True], [False]], [[True], [True], [False]]], dtype=np.bool_)
    payload = _encode_frame_payload(9, 900, {"replay": {"yaw": 12.5}}, {"rgb": rgb, "depth": depth, "flow_occluded": occ})
    idx, nanos, meta, decoded = decode_frame_payload(payload)
    assert idx == 9 and nanos == 900
    assert meta["replay"]["yaw"] == 12.5
    assert np.array_equal(decoded["rgb"], rgb)
    assert np.array_equal(decoded["depth"], depth)
    assert np.isposinf(decoded["depth"][0, 2, 0])
    assert decoded["flow_occluded"].dtype == np.bool_
    assert np.array_equal(decoded["flow_occluded"], occ)


def test_persistent_worker_reuse_cancellation_and_error_recovery(tmp_path: Path):
    profile = tmp_path / "profile"
    profile.mkdir()
    cfg = ReplayConfig(width=8, height=6, streams=("rgb", "optical_flow", "depth", "flow_occluded"))

    clips = [
        Clip(
            source=str(tmp_path / "a.mcrec"),
            name="clip-a",
            connection="c1",
            start_micros=0,
            end_micros=500_000,
            labels=ClipLabels(
                dominant="combat",
                supported_micros=500_000,
                spans=(LabelSpan(0, 500_000, "combat", "fight", True),),
            ),
        ),
        Clip(source=str(tmp_path / "bad.mcrec"), name="clip-bad"),
        Clip(source=str(tmp_path / "b.mcrec"), name="clip-b"),
    ]
    worker = _MockReplayWorker(profile, cfg, {"clip-a": 10, "clip-b": 4}, fail_names={"clip-bad"}, work_dir=tmp_path / "w")
    with worker:
        # 1. Early stop after 3 frames via max_frames -> sends CANCEL_JOB and stays alive.
        with worker.replay(clips[0], max_frames=3) as ep:
            frames_a = list(ep)
        assert len(frames_a) == 3
        assert frames_a[0]["rgb"].shape == (6, 8, 3)
        assert frames_a[0]["optical_flow"].shape == (6, 8, 2)
        assert np.isposinf(frames_a[0]["depth"][0, 0, 0])
        assert frames_a[0]["flow_occluded"].dtype == np.bool_
        assert frames_a[0].label == {"start_micros": 0, "end_micros": 500_000, "label": "combat", "evidence": "fight", "supported": True}

        # 2. Recoverable job error -> raises ReplayWorkerError but keeps worker alive.
        try:
            worker.replay(clips[1])
            raise AssertionError("expected ReplayWorkerError")
        except ReplayWorkerError as err:
            assert "simulated corrupt recording" in str(err)

        # 3. Third clip runs on the exact same persistent worker.
        with worker.replay(clips[2]) as ep:
            frames_b = list(ep)
        assert len(frames_b) == 4
        assert len(worker._peer.received_jobs) == 3  # type: ignore[union-attr]


def test_packet_dataset_windows_batches_sharding_and_multiworker(tmp_path: Path):
    profile = tmp_path / "profile"
    profile.mkdir()
    clips = tuple(Clip(source=str(tmp_path / f"c{i}.mcrec"), name=f"c{i}") for i in range(4))
    frames_map = {f"c{i}": 5 for i in range(4)}
    cfg = ReplayConfig(width=8, height=6, streams=("rgb", "optical_flow"))

    def factory(wid: int, slot_dir: Path) -> ReplayWorker:
        return _MockReplayWorker(profile, cfg, frames_map, work_dir=slot_dir)

    # Sliding windows (T=3, stride=2) -> 2 windows per 5-frame episode -> 8 total windows across 4 clips.
    ds = PacketDataset(
        tmp_path,
        profile,
        config=cfg,
        window_size=3,
        window_stride=2,
        channels_first=True,
        workers=2,
        prefetch_size=4,
        _resolved_clips=clips,
        _worker_factory=factory,
    )
    windows = list(ds)
    assert len(windows) == 8
    assert all(isinstance(w, FrameWindow) for w in windows)
    assert windows[0]["rgb"].shape == (3, 3, 6, 8)
    assert windows[0]["optical_flow"].shape == (3, 2, 6, 8)

    # Batching (JAX / NumPy loop)
    batches = list(ds.iter_batches(batch_size=3, drop_last=False))
    assert [b["rgb"].shape for b in batches] == [(3, 3, 3, 6, 8), (3, 3, 3, 6, 8), (2, 3, 3, 6, 8)]

    # Sharding splits clips disjointly without overlap.
    s0 = ds.shard(0, 2, workers=1)
    s1 = ds.shard(1, 2, workers=1)
    ids0 = {w.episode_id for w in s0}
    ids1 = {w.episode_id for w in s1}
    assert ids0.isdisjoint(ids1)
    assert ids0 | ids1 == {"c0", "c1", "c2", "c3"}

    # Frame filter breaks window contiguity cleanly.
    filtered_ds = PacketDataset(
        tmp_path,
        profile,
        config=cfg,
        filter=FilterConfig(quality=False, frame_filter=lambda f: f.index != 2),
        window_size=2,
        window_stride=2,
        _resolved_clips=(clips[0],),
        _worker_factory=factory,
    )
    kept_windows = list(filtered_ds)
    # Indices [0, 1] then gap at 2 then [3, 4] -> 2 contiguous windows!
    assert [w.frame_indices for w in kept_windows] == [[0, 1], [3, 4]]

    # Picklability for PyTorch DataLoader spawn workers (without mock factory).
    picklable = PacketDataset(
        tmp_path,
        profile,
        config=cfg,
        window_size=4,
        _resolved_clips=clips,
    )
    restored = pickle.loads(pickle.dumps(picklable))
    assert restored.clips == list(clips)
    assert restored.config == cfg


def test_java_runtime_prep_integration(tmp_path: Path):
    spec = resolve_launch_spec(project_dir=REPO_ROOT, auto_build=False)
    runtime = JavaRuntime(spec)

    device = runtime.resolve_device("cpu")
    assert device["kind"] == "cpu"
    assert device["env"]["LIBGL_ALWAYS_SOFTWARE"] == "true"
    assert device["env"]["GALLIUM_DRIVER"] == "llvmpipe"

    auto_cpu = runtime.resolve_device("cpu-auto")
    assert auto_cpu["kind"] in ("integrated", "cpu")
    devices = runtime.list_devices()
    assert isinstance(devices, list)

    profile = tmp_path / "mc-profile"
    profile.mkdir()
    (profile / "options.txt").write_text("fullscreen:true\nfov:0.75\n", encoding="utf-8")
    (profile / "mods").mkdir()

    target = tmp_path / "prepared-worker"
    runtime.prepare_profile(profile, target, backend="opengl")
    assert (target / "mods").is_symlink()
    opts = (target / "options.txt").read_text(encoding="utf-8")
    assert "fullscreen:false" in opts
    assert 'preferredGraphicsBackend:"opengl"' in opts
    assert "fov:0.75" in opts


def test_collate_numpy_handles_frames_and_dicts():
    f1 = RenderedFrame(0, 0, {"rgb": np.zeros((4, 5, 3), dtype=np.uint8)}, {"k": 1}, "ep1")
    f2 = RenderedFrame(1, 50, {"rgb": np.ones((4, 5, 3), dtype=np.uint8)}, {"k": 2}, "ep1")
    batch = collate_numpy([f1, f2], channels_first=True)
    assert batch["rgb"].shape == (2, 3, 4, 5)
    assert list(batch["frame_index"]) == [0, 1]
    assert batch["meta"] == [{"k": 1}, {"k": 2}]
    assert len(list(iter_batches([f1, f2], batch_size=2))) == 1


def test_pure_python_profile_prep_and_worker_thread_defaults(tmp_path: Path):
    from opencrafter.replay.worker import prepare_worker_profile

    profile = tmp_path / "profile"
    profile.mkdir()
    (profile / "mods").mkdir()
    (profile / "saves").mkdir()
    (profile / "options.txt").write_text("fullscreen:true\nfov:0.7\n", encoding="utf-8")

    target = tmp_path / "worker-game"
    prepare_worker_profile(profile, target, backend="opengl", data_version=4671)
    assert (target / "mods").is_symlink()
    assert not (target / "saves").exists()
    opts = (target / "options.txt").read_text(encoding="utf-8")
    assert "version:4671" in opts
    assert "fullscreen:false" in opts
    assert 'preferredGraphicsBackend:"opengl"' in opts

    worker = ReplayWorker(profile, ReplayConfig(), pool_workers=8, work_dir=tmp_path / "w", _runtime=object())  # type: ignore[arg-type]
    jvm_threads = worker._effective_jvm_threads()
    assert jvm_threads is None or jvm_threads >= 4
    lp = worker._effective_render_threads({"kind": "cpu"})
    assert lp is not None and 2 <= lp <= 8
    assert worker._effective_render_threads({"kind": "integrated"}) is None


def test_replay_partial_config_overlay_and_skip_on_stream_error(tmp_path: Path):
    profile = tmp_path / "profile"
    profile.mkdir()
    cfg = ReplayConfig(width=8, height=6, fps=10.0, streams=("rgb", "optical_flow"))
    clips = (
        Clip(source=str(tmp_path / "a.mcrec"), name="a"),
        Clip(source=str(tmp_path / "b.mcrec"), name="b"),
    )

    # 1. Partial dict overlay in ReplayWorker.replay preserves width/height/fps/streams from self.config
    worker = _MockReplayWorker(profile, cfg, {"a": 2}, work_dir=tmp_path / "w-overlay")
    with worker:
        with worker.replay(clips[0], config={"max_seconds": 1.0}) as ep:
            frames = list(ep)
        assert len(frames) == 2
        assert worker._peer is not None
        sent_cfg = worker._peer.received_jobs[0]["config"]
        assert (sent_cfg["width"], sent_cfg["height"], sent_cfg["fps"]) == (8, 6, 10.0)
        assert sent_cfg["streams"] == ["rgb", "optical_flow"]
        assert sent_cfg["maxSeconds"] == 1.0

    # 2. Protocol error during replay() wraps into ReplayWorkerError so PacketDataset(on_error="skip") recovers
    class _FlakyWorker(_MockReplayWorker):
        def __init__(self, *args: Any, **kwargs: Any):
            super().__init__(*args, **kwargs)
            self._corrupted_once = False

        def start(self) -> dict[str, Any]:
            ready = super().start()
            if not self._corrupted_once:
                self._corrupted_once = True
                assert self._conn is not None
                orig_read = self._conn.read_message

                def corrupt_once(timeout: float | None = None):
                    raise TimeoutError("simulated worker hang")

                self._conn.read_message = corrupt_once  # type: ignore[method-assign]
                self._orig_read = orig_read
            return ready

    ds = PacketDataset(
        tmp_path,
        profile,
        config=cfg,
        workers=1,
        on_error="skip",
        _resolved_clips=clips,
        _worker_factory=lambda wid, d: _FlakyWorker(profile, cfg, {"a": 2, "b": 3}, work_dir=d),
    )
    frames = list(ds)
    assert [f.episode_id for f in frames] == ["b", "b", "b"]
