"""Pure-Python unit tests for locked encoder configs, adapters, profile hardening, locks, and CLI argv."""

from __future__ import annotations

import atexit
import gzip
import json
import sys
import threading
import time
import types
from pathlib import Path
from typing import Any

import numpy as np
import pytest

from opencrafter.replay import (
    Clip,
    ClipLabels,
    DepthStreamConfig,
    EncodeConfig,
    EncodeOptions,
    FilterConfig,
    FloatStreamConfig,
    FrameWindow,
    JavaRuntime,
    LabelConfig,
    LabelSpan,
    LaunchSpec,
    PacketDataset,
    PreprocessConfig,
    QualityConfig,
    RenderDevice,
    RenderedFrame,
    ReplayConfig,
    ReplayWorker,
    RgbCodecConfig,
    ViaConfig,
    collate_numpy,
    prepare_worker_profile,
    resolve_clips,
    resolve_launch_spec,
    to_hf_dataset,
    to_tf_dataset,
    to_torch_dataset,
    torch_collate,
)


# ---------------------------------------------------------------------------
# Locked Java config contracts
# ---------------------------------------------------------------------------


def test_preprocess_and_via_configs():
    via = ViaConfig()
    assert via.to_java_dict() == {
        "enabled": True,
        "maxFailureShare": 0.001,
        "minFailureAllowance": 10,
        "cacheDir": None,
    }
    assert ViaConfig.from_mapping({"enabled": False, "maxFailureShare": 0.05, "minFailureAllowance": 3, "cacheDir": "/tmp/via"}) == ViaConfig(
        enabled=False, max_failure_share=0.05, min_failure_allowance=3, cache_dir="/tmp/via"
    )
    with pytest.raises(ValueError):
        ViaConfig(max_failure_share=1.5)

    prep = PreprocessConfig()
    assert prep.to_java_dict() == {
        "enabled": True,
        "slotPruning": True,
        "rotationMerging": True,
        "offhandAirplace": True,
        "silentSwapExpansion": True,
        "outOfWorldDigs": True,
        "autoCloseInventory": True,
        "snapTeleports": True,
        "maxDigReachBlocks": 10.0,
        "maxActiveDigDistance": 8.0,
        "maxIdleDigTicks": 40,
        "inventoryCloseGraceTicks": 20,
        "rotationLookaheadTicks": 20,
        "teleportSnapDistance": 5.0,
        "minWorldY": -64,
        "maxWorldY": 320,
    }
    assert PreprocessConfig.from_mapping(prep.to_java_dict()) == prep
    with pytest.raises(ValueError):
        PreprocessConfig(min_world_y=320, max_world_y=320)


def test_quality_label_and_encode_configs(tmp_path: Path):
    q = QualityConfig()
    qd = q.to_java_dict()
    assert qd["minSessionSeconds"] == 120
    assert qd["idleCutSeconds"] == 30
    assert qd["minClipSeconds"] == 5
    assert qd["windowSeconds"] == 60
    assert qd["windowStepSeconds"] == 5
    assert qd["routeWindowSeconds"] == 180
    assert qd["quietPathBlocks"] == 0.08
    assert qd["quietTurnDegrees"] == 1.0
    assert qd["strictMetadata"] is True
    assert qd["checkStationaryFarming"] is True
    assert qd["maxPathPerSecond"] == 150.0
    assert qd["maxServerCorrectionsPerSecond"] == 4
    assert qd["minTicksPerWindow"] == 600
    assert qd["maxTicksPerWindow"] == 1800
    assert qd["extremeTurnDegPerSecond"] == 720.0
    assert qd["constantTurnMinDegPerTick"] == 1.0
    assert qd["actionFloodPerSecond"] == 40
    assert qd["periodicSpeedAutocorr"] == 0.85
    assert qd["loopToleranceBlocks"] == 1.0
    assert qd["loopMatchRatio"] == 0.90
    assert qd["via"]["enabled"] is True
    q_file = tmp_path / "quality.json"
    q_file.write_text(q.to_json(), encoding="utf-8")
    assert QualityConfig.from_json(q_file) == q

    lbl = LabelConfig()
    ld = lbl.to_java_dict()
    assert ld == {
        "windowRadiusSeconds": 4,
        "contextRadiusSeconds": 5,
        "enableContextFallback": True,
        "enableClipPriorFallback": True,
        "requireSecondAlignedClips": False,
        "movementStepBlocks": 0.5,
        "travelNetBlocks": 4.0,
        "travelPathBlocks": 12.0,
        "digMaxNetBlocks": 8.0,
        "slightMotionBlocks": 1.0,
        "placementConfirmMicros": 500_000,
        "minWorldY": -64,
        "maxWorldY": 320,
        "via": ViaConfig().to_java_dict(),
    }
    l_file = tmp_path / "label.json"
    l_file.write_text(lbl.to_json(), encoding="utf-8")
    assert LabelConfig.from_json(l_file) == lbl

    enc = EncodeConfig(
        width=640,
        height=360,
        streams=("rgb", "optical_flow", "scene_flow", "depth"),
        rgb=RgbCodecConfig(encoder="libx265", quality=10, extra_args=("-x265-params", "lossless=1")),
    )
    ed = enc.to_java_dict()
    assert ed["opticalFlow"] == {"precision": "f16", "q16Scale": 16.0, "zstdLevel": 3}
    assert ed["sceneFlow"] == {"precision": "f16", "q16Scale": 64.0, "zstdLevel": 3}
    assert ed["depth"] == {"precision": "f16", "zstdLevel": 3}
    assert ed["rgb"]["pixelFormat"] == "yuv444p10le"
    assert ed["rgb"]["extraArgs"] == ["-x265-params", "lossless=1"]
    assert ed["preprocess"]["maxDigReachBlocks"] == 10.0
    assert ed["via"]["maxFailureShare"] == 0.001
    e_file = tmp_path / "encode.json"
    e_file.write_text(enc.to_json(), encoding="utf-8")
    assert EncodeConfig.from_json(e_file) == enc

    with pytest.raises(ValueError):
        FloatStreamConfig(precision="invalid")
    with pytest.raises(ValueError):
        DepthStreamConfig(precision="q16")
    with pytest.raises(ValueError):
        EncodeOptions(display="bad")


# ---------------------------------------------------------------------------
# ClipLabels O(log S) lookup & FilterConfig(quality=False, label=True)
# ---------------------------------------------------------------------------


def test_clip_labels_precomputed_starts_and_bisect():
    labels = ClipLabels(
        dominant="combat",
        supported_micros=2_000_000,
        spans=(
            LabelSpan(0, 1_000_000, "traveling", "movement", True),
            LabelSpan(1_000_000, 2_000_000, "combat", "fight", True),
            LabelSpan(3_000_000, 4_000_000, "building", "placement", True),
        ),
    )
    assert labels._starts == (0, 1_000_000, 3_000_000)
    assert labels.label_at(0).label == "traveling"
    assert labels.label_at(1_500_000).label == "combat"
    assert labels.label_at(2_500_000) is None
    assert labels.label_at(3_999_999).label == "building"
    assert labels.label_at(4_000_000) is None


def test_resolve_clips_quality_false_with_label_true(tmp_path: Path):
    rec = tmp_path / "demo.mcrec"
    rec.write_bytes(b"fake")

    class _FakeRuntime:
        def __init__(self) -> None:
            self.label_calls: list[tuple[Path, Path, Any, Any]] = []

        def scan_inputs(self, inputs: list[Path]) -> list[dict[str, Any]]:
            return [
                {
                    "path": str(rec.resolve()),
                    "name": "demo",
                    "connectionId": "conn-9",
                    "durationSeconds": 10.0,
                    "protocolVersion": 777,
                    "needsTranslation": False,
                }
            ]

        def label_recordings(
            self,
            clips_jsonl: Path,
            output_dir: Path,
            *,
            config: Any = None,
            via_cache: Any = None,
        ) -> Path:
            self.label_calls.append((clips_jsonl, output_dir, config, via_cache))
            output_dir.mkdir(parents=True, exist_ok=True)
            out = output_dir / "labels.jsonl.gz"
            with gzip.open(out, "wt", encoding="utf-8") as h:
                h.write(
                    json.dumps(
                        {
                            "clip": {
                                "source": str(rec.resolve()),
                                "connection": "conn-9",
                                "startMicros": 0,
                                "endMicros": 10_000_000,
                            },
                            "dominant": "combat",
                            "supportedMicros": 5_000_000,
                            "spans": [
                                {
                                    "startMicros": 0,
                                    "endMicros": 5_000_000,
                                    "label": "combat",
                                    "evidence": "fight",
                                    "supported": True,
                                },
                                {
                                    "startMicros": 5_000_000,
                                    "endMicros": 10_000_000,
                                    "label": "traveling",
                                    "evidence": "movement",
                                    "supported": True,
                                },
                            ],
                        }
                    )
                    + "\n"
                )
            return out

    fake_rt = _FakeRuntime()
    clips = resolve_clips(
        rec,
        filter_config=FilterConfig(quality=False, label=True, allowed_labels=("combat",), supported_only=True),
        runtime=fake_rt,  # type: ignore[arg-type]
        work_dir=tmp_path / "work",
    )
    assert len(fake_rt.label_calls) == 1
    assert len(clips) == 1
    assert (clips[0].start_micros, clips[0].end_micros) == (0, 5_000_000)
    assert clips[0].labels is not None and clips[0].labels.dominant == "combat"

    # Clear error when recording lacks connectionId
    class _NoConnRuntime(_FakeRuntime):
        def scan_inputs(self, inputs: list[Path]) -> list[dict[str, Any]]:
            return [{"path": str(rec.resolve()), "name": "demo", "durationSeconds": 10.0}]

    with pytest.raises(ValueError, match="connectionId"):
        resolve_clips(
            rec,
            filter_config=FilterConfig(quality=False, label=True),
            runtime=_NoConnRuntime(),  # type: ignore[arg-type]
            work_dir=tmp_path / "work2",
        )


# ---------------------------------------------------------------------------
# Adapters: bidirectional channels_first, key union, include_meta, DataLoader worker scaling
# ---------------------------------------------------------------------------


def _install_fake_torch(monkeypatch: pytest.MonkeyPatch, *, worker_info: Any = None) -> types.ModuleType:
    class _FakeTensor:
        def __init__(self, arr: np.ndarray):
            self.arr = np.asarray(arr)

        @property
        def shape(self) -> tuple[int, ...]:
            return self.arr.shape

    torch_mod = types.ModuleType("torch")
    torch_mod.is_tensor = lambda x: isinstance(x, _FakeTensor)
    torch_mod.from_numpy = lambda arr: _FakeTensor(arr)
    torch_mod.as_tensor = lambda vals: _FakeTensor(np.asarray(vals))
    torch_mod.stack = lambda vals, dim=0: _FakeTensor(np.stack([v.arr for v in vals], axis=dim))
    torch_mod.distributed = types.SimpleNamespace(is_available=lambda: False, is_initialized=lambda: False)

    utils_mod = types.ModuleType("torch.utils")
    data_mod = types.ModuleType("torch.utils.data")

    class IterableDataset:
        pass

    data_mod.IterableDataset = IterableDataset
    data_mod.get_worker_info = lambda: worker_info
    utils_mod.data = data_mod
    torch_mod.utils = utils_mod

    monkeypatch.setitem(sys.modules, "torch", torch_mod)
    monkeypatch.setitem(sys.modules, "torch.utils", utils_mod)
    monkeypatch.setitem(sys.modules, "torch.utils.data", data_mod)
    return torch_mod


def _install_fake_tf(monkeypatch: pytest.MonkeyPatch) -> types.ModuleType:
    tf_mod = types.ModuleType("tensorflow")
    tf_mod.uint8 = "uint8"
    tf_mod.float32 = "float32"
    tf_mod.bool = "bool"
    tf_mod.string = "string"
    tf_mod.TensorSpec = lambda shape, dtype: {"shape": shape, "dtype": dtype}

    class _FakeTfDataset:
        def __init__(self, gen_fn: Any, output_signature: Any):
            self.gen_fn = gen_fn
            self.output_signature = output_signature

        def __iter__(self):
            return self.gen_fn()

    tf_mod.data = types.SimpleNamespace(
        Dataset=types.SimpleNamespace(from_generator=lambda gen, output_signature: _FakeTfDataset(gen, output_signature))
    )
    monkeypatch.setitem(sys.modules, "tensorflow", tf_mod)
    return tf_mod


def _install_fake_hf(monkeypatch: pytest.MonkeyPatch) -> types.ModuleType:
    ds_mod = types.ModuleType("datasets")

    class _FakeHfDataset:
        def __init__(self, gen_fn: Any):
            self._gen_fn = gen_fn

        @classmethod
        def from_generator(cls, gen_fn: Any):
            return cls(gen_fn)

        def __iter__(self):
            return self._gen_fn()

    ds_mod.IterableDataset = _FakeHfDataset
    monkeypatch.setitem(sys.modules, "datasets", ds_mod)
    return ds_mod


class _StubDataset:
    def __init__(self, *, channels_first: bool, as_dict: bool, window_size: int | None = None):
        self.channels_first = channels_first
        self.as_dict = as_dict
        self.window_size = window_size
        self.include_meta = True
        self.config = ReplayConfig(width=5, height=4, streams=("rgb",))
        self.shard_calls: list[tuple[int, int, int | None, int | None]] = []

    def prepare(self) -> list[Any]:
        return []

    def set_epoch(self, epoch: int) -> None:
        self.epoch = epoch

    def shard(self, index: int, count: int, *, workers: int | None = None, total_workers: int | None = None):
        self.shard_calls.append((index, count, workers, total_workers))
        return self

    def __iter__(self):
        arr = np.zeros((4, 5, 3), dtype=np.uint8)
        if self.window_size is not None:
            w_arr = np.zeros((self.window_size, 4, 5, 3), dtype=np.uint8)
            if self.channels_first:
                w_arr = np.transpose(w_arr, (0, 3, 1, 2))
            item: Any = FrameWindow(
                streams={"rgb": w_arr},
                metas=[{"t": i} for i in range(self.window_size)],
                labels=[{"label": "combat"}, None][: self.window_size],
                episode_id="ep1",
                start_frame=0,
                frame_indices=list(range(self.window_size)),
            )
            yield item.as_dict(channels_first=False, include_meta=True) if self.as_dict else item
            return
        if self.channels_first:
            arr = np.transpose(arr, (2, 0, 1))
        frame = RenderedFrame(0, 10, {"rgb": arr}, {"k": 1}, "ep1", label={"label": "combat"})
        yield frame.as_dict(channels_first=False, include_meta=True) if self.as_dict else frame


@pytest.mark.parametrize("src_cf", [False, True])
@pytest.mark.parametrize("dst_cf", [False, True])
@pytest.mark.parametrize("as_dict", [False, True])
def test_adapters_bidirectional_channels_first_and_meta(
    monkeypatch: pytest.MonkeyPatch,
    src_cf: bool,
    dst_cf: bool,
    as_dict: bool,
):
    _install_fake_torch(monkeypatch)
    _install_fake_tf(monkeypatch)
    _install_fake_hf(monkeypatch)

    expected_shape = (3, 4, 5) if dst_cf else (4, 5, 3)
    ds = _StubDataset(channels_first=src_cf, as_dict=as_dict)

    torch_row = next(iter(to_torch_dataset(ds, channels_first=dst_cf, include_meta=False)))
    assert torch_row["rgb"].shape == expected_shape
    assert "meta" not in torch_row

    tf_ds = to_tf_dataset(ds, channels_first=dst_cf, include_meta=True)
    assert tf_ds.output_signature["rgb"]["shape"] == expected_shape
    assert "episode_id" in tf_ds.output_signature
    assert "meta_json" in tf_ds.output_signature
    assert "labels_json" in tf_ds.output_signature
    tf_row = next(iter(tf_ds))
    assert tf_row["rgb"].shape == expected_shape
    assert tf_row["episode_id"] == b"ep1"
    assert json.loads(tf_row["meta_json"]) == {"k": 1}
    assert json.loads(tf_row["labels_json"]) == {"label": "combat"}

    hf_row = next(iter(to_hf_dataset(ds, channels_first=dst_cf, include_meta=False)))
    assert hf_row["rgb"].shape == expected_shape
    assert "meta" not in hf_row


def test_collate_key_union_and_torch_collate_frame_objects(monkeypatch: pytest.MonkeyPatch):
    _install_fake_torch(monkeypatch)
    f0 = RenderedFrame(0, 0, {"rgb": np.zeros((4, 5, 3), dtype=np.uint8)}, {"i": 0}, "ep1", label=None)
    f1 = RenderedFrame(1, 50, {"rgb": np.ones((4, 5, 3), dtype=np.uint8)}, {"i": 1}, "ep1", label={"label": "combat"})

    np_batch = collate_numpy([f0, f1])
    assert "label" in np_batch
    assert np_batch["label"] == [None, {"label": "combat"}]

    t_batch = torch_collate([f0, f1])
    assert t_batch["rgb"].shape == (2, 4, 5, 3)
    assert t_batch["label"] == [None, {"label": "combat"}]


def test_torch_dataloader_propagates_total_workers_to_pool_sizing(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    _install_fake_torch(monkeypatch, worker_info=types.SimpleNamespace(id=2, num_workers=4))
    profile = tmp_path / "profile"
    profile.mkdir()

    # Verify TorchReplayDataset passes total_workers=4 to shard()
    stub = _StubDataset(channels_first=False, as_dict=False)
    torch_ds = to_torch_dataset(stub, channels_first=True)
    _ = list(torch_ds)
    assert stub.shard_calls == [(2, 4, 1, 4)]

    # Verify PacketDataset.shard propagates total_workers -> ReplayWorker._pool_workers -> heap/LP_NUM_THREADS
    clips = tuple(Clip(source=str(tmp_path / f"c{i}.mcrec"), name=f"c{i}") for i in range(4))
    ds = PacketDataset(tmp_path, profile, config=ReplayConfig(width=8, height=6), _resolved_clips=clips)
    sharded = ds.shard(0, 4, workers=1, total_workers=4)
    assert sharded.total_workers == 4

    w1 = ReplayWorker(profile, ReplayConfig(), pool_workers=1, work_dir=tmp_path / "w1", _runtime=object())  # type: ignore[arg-type]
    w4 = ReplayWorker(profile, ReplayConfig(), pool_workers=4, work_dir=tmp_path / "w4", _runtime=object())  # type: ignore[arg-type]
    try:
        assert w1._effective_jvm_max_heap() == "4g"
        assert w4._effective_jvm_max_heap() == "3g"
        lp1 = w1._effective_render_threads({"kind": "cpu"})
        lp4 = w4._effective_render_threads({"kind": "cpu"})
        assert lp1 is not None and lp4 is not None and lp4 <= lp1
    finally:
        w1.close()
        w4.close()


# ---------------------------------------------------------------------------
# Worker hygiene: atexit unregister, hardened profile, protocol check, locked translation cache
# ---------------------------------------------------------------------------


def test_worker_atexit_unregister_and_native_protocol(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    profile = tmp_path / "profile"
    profile.mkdir()

    registered: list[Any] = []
    unregistered: list[Any] = []
    monkeypatch.setattr(atexit, "register", lambda fn: registered.append(fn) or fn)
    monkeypatch.setattr(atexit, "unregister", lambda fn: unregistered.append(fn))

    class _FakeRt:
        spec = LaunchSpec("java", (), (), "Main", (), "", protocol_version=780)

        def __init__(self) -> None:
            self.translated: list[Path] = []

        def translate_recording(self, source: Path, output: Path, via_dir: Path, *, via: Any = None) -> dict[str, Any]:
            self.translated.append(source)
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(b"translated")
            return {"playable": str(output), "translated": True}

    rt = _FakeRt()
    worker = ReplayWorker(profile, ReplayConfig(), work_dir=tmp_path / "w", _runtime=rt)  # type: ignore[arg-type]
    assert len(registered) == 1

    # Native protocol is 780 (not hardcoded 777): 777 triggers translation, 780 skips it!
    c777 = Clip(source=str(tmp_path / "old.mcrec"), name="old", protocol_version=777, needs_translation=False)
    c780 = Clip(source=str(tmp_path / "new.mcrec"), name="new", protocol_version=780, needs_translation=False)
    playable_new, cleanup_new = worker._ensure_native_recording(c780)
    assert playable_new == Path(c780.source) and cleanup_new is None
    assert rt.translated == []

    playable_old, cleanup_old = worker._ensure_native_recording(c777)
    assert cleanup_old is not None and playable_old == cleanup_old
    assert rt.translated == [Path(c777.source)]

    worker.close()
    assert len(unregistered) == 1
    assert unregistered[0] == registered[0]


def test_hardened_profile_prep(tmp_path: Path):
    profile = tmp_path / "profile"
    profile.mkdir()
    for secret in ("launcher_accounts.json", "launcher_profiles.json", "usercache.json"):
        (profile / secret).write_text("SECRET", encoding="utf-8")
    for heavy in ("assets", "libraries", "versions", "runtime", "natives", ".fabric", "replay_recordings", "schematics", "saves"):
        d = profile / heavy
        d.mkdir()
        (d / "dummy").write_text("x", encoding="utf-8")
    (profile / "mods").mkdir()
    (profile / "config").mkdir()
    (profile / "config" / "mod.json").write_text("{}", encoding="utf-8")
    # Dangling symlink must not crash profile prep
    (profile / "dangling.txt").symlink_to(tmp_path / "does-not-exist")
    (profile / "options.txt").write_text("fullscreen:true\nfov:0.7\n", encoding="utf-8")

    target = tmp_path / "worker-game"
    prepare_worker_profile(profile, target, backend="vulkan", data_version=4671, options_overrides={"renderDistance": "8"})

    assert (target / "mods").is_symlink()
    assert (target / "config" / "mod.json").is_file()
    for skipped in (
        "launcher_accounts.json",
        "launcher_profiles.json",
        "usercache.json",
        "assets",
        "libraries",
        "versions",
        "runtime",
        "natives",
        ".fabric",
        "replay_recordings",
        "schematics",
        "saves",
    ):
        assert not (target / skipped).exists(), f"{skipped} should not be copied"
    opts = (target / "options.txt").read_text(encoding="utf-8")
    assert 'preferredGraphicsBackend:"vulkan"' in opts
    assert "renderDistance:8" in opts


def test_locked_concurrent_translation_cache(tmp_path: Path):
    spec = LaunchSpec("java", (), (), "Main", (), "")
    runtime = JavaRuntime(spec)
    src = tmp_path / "old.mcrec"
    src.write_bytes(b"source-bytes")
    cache_target = tmp_path / "cache" / "abc123.mcrec"
    via_dir = tmp_path / "cache" / "via"

    call_count = 0
    count_lock = threading.Lock()

    def fake_translate(source: Path, output: Path, vdir: Path, *, via: Any = None) -> dict[str, Any]:
        nonlocal call_count
        with count_lock:
            call_count += 1
        time.sleep(0.05)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(b"translated-data")
        return {"playable": str(output), "translated": True}

    runtime.translate_recording = fake_translate  # type: ignore[method-assign]

    results: list[tuple[Path, bool]] = []
    errors: list[BaseException] = []

    def worker() -> None:
        try:
            results.append(runtime.translate_recording_cached(src, cache_target, via_dir))
        except BaseException as exc:  # noqa: BLE001
            errors.append(exc)

    threads = [threading.Thread(target=worker) for _ in range(4)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=5.0)

    assert not errors
    assert call_count == 1
    assert cache_target.read_bytes() == b"translated-data"
    assert all(p == cache_target.resolve() for p, _ in results)
    assert sum(1 for _, did in results if did) == 1


# ---------------------------------------------------------------------------
# JavaRuntime CLI argv construction & LaunchSpec resolution
# ---------------------------------------------------------------------------


def test_java_runtime_cli_contracts_and_launch_spec_resolution(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    # Cached runtime resolution (~/.cache/opencrafter/runtime/26.3/worker-launch.json)
    cache_home = tmp_path / "xdg-cache"
    cached_spec = cache_home / "opencrafter" / "runtime" / "26.3" / "worker-launch.json"
    cached_spec.parent.mkdir(parents=True)
    cached_spec.write_text(
        json.dumps(
            {
                "java": "/usr/bin/java",
                "jvmArgs": ["-Dfoo=1"],
                "classpath": ["/a.jar", "/b.jar"],
                "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
                "args": ["--assetIndex", "26.3"],
                "profileDir": "/tmp/prof",
                "version": "1.2.3",
                "minecraftVersion": "26.3",
                "protocolVersion": 777,
                "dataVersion": 4671,
            }
        ),
        encoding="utf-8",
    )
    monkeypatch.setenv("XDG_CACHE_HOME", str(cache_home))
    monkeypatch.delenv("OPENCRAFTER_LAUNCH_SPEC", raising=False)
    monkeypatch.delenv("OPENCRAFTER_PROJECT_DIR", raising=False)

    loaded = resolve_launch_spec()
    assert loaded.version == "1.2.3"
    assert loaded.minecraft_version == "26.3"
    assert loaded.protocol_version == 777
    assert loaded.data_version == 4671
    assert loaded.source_path == cached_spec.resolve()

    runtime = JavaRuntime(loaded)
    invocations: list[tuple[str, list[str], dict[str, Any]]] = []

    def fake_run_java(main_class: str, args: Any, **kwargs: Any) -> Any:
        arg_list = list(args)
        invocations.append((main_class, arg_list, kwargs))
        # Simulate --json-out for StreamPrepMain
        if "--json-out" in arg_list:
            out_file = Path(arg_list[arg_list.index("--json-out") + 1])
            if arg_list[0] == "resolve-device":
                out_file.write_text(
                    json.dumps({"kind": "cpu", "nativeProtocol": 777, "minecraftVersion": "26.3", "env": {}, "unset": []}),
                    encoding="utf-8",
                )
            elif arg_list[0] == "translate":
                out_file.write_text(json.dumps({"playable": "/tmp/out.mcrec", "translated": True}), encoding="utf-8")
        return types.SimpleNamespace(returncode=0, stdout="", stderr="")

    runtime._run_java = fake_run_java  # type: ignore[method-assign]

    dev = RenderDevice.from_dict(runtime.resolve_device("cpu"))
    assert dev.kind == "cpu" and dev.native_protocol == 777 and dev.minecraft_version == "26.3"

    runtime.translate_recording(
        tmp_path / "in.mcrec",
        tmp_path / "out.mcrec",
        tmp_path / "via",
        via=ViaConfig(enabled=False, max_failure_share=0.02),
    )
    _, t_args, _ = invocations[-1]
    assert "--via-enabled=false" in t_args
    assert "--max-failure-share=0.02" in t_args
    assert "--json-out" in t_args

    runtime.filter_recordings(
        tmp_path / "in_dir",
        tmp_path / "out_dir",
        cache_dir=tmp_path / "cache",
        workers=3,
        config=QualityConfig(min_clip_seconds=8),
    )
    q_main, q_args, _ = invocations[-1]
    assert q_main.endswith(".QualityMain")
    assert "--input" in q_args and "--output" in q_args and "--cache" in q_args and "--workers" in q_args and "--config" in q_args

    runtime.label_recordings(
        tmp_path / "clips.jsonl",
        tmp_path / "labels_out",
        config=LabelConfig(window_radius_seconds=6),
        via_cache=tmp_path / "via_cache",
    )
    l_main, l_args, _ = invocations[-1]
    assert l_main.endswith(".LabelMain")
    assert "--input" in l_args and "--output" in l_args and "--config" in l_args and "--via-cache" in l_args

    runtime.encode_recordings(
        [tmp_path / "a.mcrec", tmp_path / "b.mcrec"],
        tmp_path / "episodes",
        config=EncodeConfig(gpu="cpu", backend="opengl"),
        options=EncodeOptions(workers=4, display="xvfb", retries=2, stall_minutes=15, force=True, reserve_gb=30),
        profile=tmp_path / "prof",
    )
    e_main, e_args, e_kwargs = invocations[-1]
    assert e_main.endswith(".EncodeMain")
    assert e_kwargs["capture_output"] is False
    assert e_args.count("--input") == 2
    assert "--launch" in e_args and str(cached_spec.resolve()) in e_args
    assert "--output" in e_args
    assert any(a.startswith("--config=") for a in e_args)
    assert any(a.startswith("--profile=") for a in e_args)
    assert "--workers=4" in e_args
    assert "--gpu=cpu" in e_args
    assert "--backend=opengl" in e_args
    assert "--display=xvfb" in e_args
    assert "--retries=2" in e_args
    assert "--stall-minutes=15" in e_args
    assert "--force" in e_args
    assert "--reserve-gb=30" in e_args
