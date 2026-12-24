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

    # 1. Standard runtime with filter_recordings: quality=False + label=True runs permissive QualityMain
    #    to obtain real [loaded, playableEnd] intervals instead of synthesizing [0, duration].
    class _FullFakeRuntime:
        def __init__(self) -> None:
            self.filter_calls: list[tuple[Path, Path, Any, int, Any]] = []
            self.label_calls: list[tuple[Path, Path, Any, Any]] = []

        def filter_recordings(
            self,
            input_dir: Path,
            output_dir: Path,
            *,
            cache_dir: Path | None = None,
            workers: int = 2,
            config: Any = None,
        ) -> Path:
            self.filter_calls.append((input_dir, output_dir, cache_dir, workers, config))
            output_dir.mkdir(parents=True, exist_ok=True)
            manifest = output_dir / "clips.jsonl"
            manifest.write_text(
                json.dumps(
                    {
                        "source": str(rec.resolve()),
                        "connection": "conn-9",
                        "startMicros": 1_500_000,
                        "endMicros": 10_000_000,
                    }
                )
                + "\n",
                encoding="utf-8",
            )
            return manifest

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
                                "startMicros": 1_500_000,
                                "endMicros": 10_000_000,
                            },
                            "dominant": "combat",
                            "supportedMicros": 3_500_000,
                            "spans": [
                                {
                                    "startMicros": 1_500_000,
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

    via_override = ViaConfig(enabled=True, max_failure_share=0.05, min_failure_allowance=25)
    full_rt = _FullFakeRuntime()
    clips = resolve_clips(
        rec,
        filter_config=FilterConfig(
            quality=False,
            label=True,
            allowed_labels=("combat",),
            supported_only=True,
            via=via_override,
        ),
        runtime=full_rt,  # type: ignore[arg-type]
        work_dir=tmp_path / "work-full",
    )
    assert len(full_rt.filter_calls) == 1
    q_cfg = full_rt.filter_calls[0][4]
    assert isinstance(q_cfg, QualityConfig)
    assert q_cfg.min_session_seconds == 0
    assert q_cfg.min_clip_seconds == 0
    assert q_cfg.strict_metadata is False
    assert q_cfg.check_idle is False
    assert q_cfg.check_discontinuity is False
    assert q_cfg.check_tick_rate is False
    assert q_cfg.check_spin is False
    assert q_cfg.check_action_flood is False
    assert q_cfg.check_periodic_speed is False
    assert q_cfg.check_loops is False
    assert q_cfg.check_regular_actions is False
    assert q_cfg.check_stationary_farming is False
    assert q_cfg.via == via_override
    assert len(full_rt.label_calls) == 1
    assert len(clips) == 1
    assert (clips[0].start_micros, clips[0].end_micros) == (1_500_000, 5_000_000)
    assert clips[0].labels is not None and clips[0].labels.dominant == "combat"

    # 2. Fallback path when fake runtime lacks filter_recordings
    class _ScanOnlyRuntime:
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
                            ],
                        }
                    )
                    + "\n"
                )
            return out

    scan_rt = _ScanOnlyRuntime()
    fallback_clips = resolve_clips(
        rec,
        filter_config=FilterConfig(quality=False, label=True, allowed_labels=("combat",), supported_only=True),
        runtime=scan_rt,  # type: ignore[arg-type]
        work_dir=tmp_path / "work-fallback",
    )
    assert len(scan_rt.label_calls) == 1
    assert [(c.start_micros, c.end_micros) for c in fallback_clips] == [(0, 5_000_000)]

    # Clear error when fallback recording lacks connectionId
    class _NoConnRuntime(_ScanOnlyRuntime):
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
        via=ViaConfig(enabled=False, max_failure_share=0.02, min_failure_allowance=7),
    )
    _, t_args, _ = invocations[-1]
    assert "--via-enabled=false" in t_args
    assert "--max-failure-share=0.02" in t_args
    assert "--min-failure-allowance=7" in t_args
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


# ---------------------------------------------------------------------------
# Regression tests for verified replay bugs, contract gaps, and edge cases
# ---------------------------------------------------------------------------


def test_unknown_protocol_clip_triggers_translation_check_and_caches(tmp_path: Path):
    from opencrafter.replay import ReplayWorkerError
    from opencrafter.replay.runtime import translation_cache_target

    profile = tmp_path / "profile"
    profile.mkdir()
    native_rec = tmp_path / "native.mcrec"
    native_rec.write_bytes(b"native")
    old_rec = tmp_path / "old_1_21.mcrec"
    old_rec.write_bytes(b"old")

    class _FakeRt:
        spec = LaunchSpec("java", (), (), "Main", (), "", protocol_version=777)

        def __init__(self) -> None:
            self.calls: list[tuple[Path, Path]] = []

        def translate_recording(self, source: Path, output: Path, via_dir: Path, *, via: Any = None) -> dict[str, Any]:
            self.calls.append((source, output))
            if source.name == "native.mcrec":
                return {"playable": str(source), "translated": False}
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(b"translated")
            return {"playable": str(output), "translated": True}

        def translate_recording_cached(
            self, source: Path, target: Path, via_dir: Path, *, via: Any = None
        ) -> tuple[Path, bool]:
            res = self.translate_recording(source, target, via_dir, via=via)
            return Path(res["playable"]), bool(res.get("translated"))

    rt = _FakeRt()
    cache_dir = tmp_path / "via-cache"
    worker = ReplayWorker(
        profile,
        ReplayConfig(via=ViaConfig(enabled=True)),
        work_dir=tmp_path / "w2",
        translation_cache_dir=cache_dir,
        _runtime=rt,  # type: ignore[arg-type]
    )
    try:
        # Clips loaded from clips.jsonl have protocol_version=None: must check translation once per source.
        c_native_1 = Clip(source=str(native_rec), name="n1", protocol_version=None, needs_translation=False)
        c_native_2 = Clip(source=str(native_rec), name="n2", protocol_version=None, needs_translation=False)
        p1, cl1 = worker._ensure_native_recording(c_native_1)
        p2, cl2 = worker._ensure_native_recording(c_native_2)
        assert p1 == native_rec and cl1 is None
        assert p2 == native_rec and cl2 is None
        assert len(rt.calls) == 1  # cached after first header check!

        c_old_1 = Clip(source=str(old_rec), name="o1", protocol_version=None, needs_translation=False)
        c_old_2 = Clip(source=str(old_rec), name="o2", protocol_version=None, needs_translation=False)
        po1, clo1 = worker._ensure_native_recording(c_old_1)
        po2, clo2 = worker._ensure_native_recording(c_old_2)
        expected_target = translation_cache_target(cache_dir, old_rec)
        assert expected_target.name.startswith("old_1_21-") and expected_target.name.endswith(".mcrec")
        assert po1 == expected_target and clo1 is None
        assert po2 == expected_target and clo2 is None
        assert len(rt.calls) == 2  # translated only once!
    finally:
        worker.close()

    # via.enabled=False with clip.needs_translation=True raises ReplayWorkerError
    worker_no_via = ReplayWorker(
        profile,
        ReplayConfig(via=ViaConfig(enabled=False)),
        work_dir=tmp_path / "w3",
        _runtime=rt,  # type: ignore[arg-type]
    )
    try:
        c_need = Clip(source=str(old_rec), name="need", needs_translation=True)
        with pytest.raises(ReplayWorkerError, match="ViaVersion"):
            worker_no_via._ensure_native_recording(c_need)
    finally:
        worker_no_via.close()


def test_translation_cache_mtime_invalidation_and_translate_recordings_via_dir(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    import os
    from opencrafter.replay.pipeline import translate_recordings
    from opencrafter.replay.runtime import translation_cache_target

    spec = LaunchSpec("java", (), (), "Main", (), "")
    runtime = JavaRuntime(spec)
    src = tmp_path / "session.mcrec"
    src.write_bytes(b"v1")
    cache_dir = tmp_path / "cache"
    target = translation_cache_target(cache_dir, src)
    via_dir = tmp_path / "via"
    calls = 0

    def fake_translate(source: Path, output: Path, vdir: Path, *, via: Any = None) -> dict[str, Any]:
        nonlocal calls
        calls += 1
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(f"translated-{calls}".encode())
        return {"playable": str(output), "translated": True}

    runtime.translate_recording = fake_translate  # type: ignore[method-assign]

    p1, did1 = runtime.translate_recording_cached(src, target, via_dir)
    assert did1 is True and calls == 1
    # Make cached file strictly newer than source -> cache hit
    now = time.time()
    os.utime(src, (now - 10, now - 10))
    os.utime(target, (now, now))
    p2, did2 = runtime.translate_recording_cached(src, target, via_dir)
    assert did2 is False and calls == 1 and p2 == target.resolve()

    # Touch source to be newer than cached file -> must re-translate!
    os.utime(src, (now + 20, now + 20))
    p3, did3 = runtime.translate_recording_cached(src, target, via_dir)
    assert did3 is True and calls == 2 and p3.read_bytes() == b"translated-2"

    # translate_recordings must keep via_dir under out_root / "via" even if via.cache_dir is set.
    out_root = tmp_path / "translated-out"
    user_cache = tmp_path / "user-cache"
    seen_via_dirs: list[Path] = []

    class _MockRt:
        def scan_inputs(self, inputs: Any) -> list[dict[str, Any]]:
            return [{"path": str(src), "needsTranslation": True}]

        def translate_recording_cached(
            self, source: Path, target_path: Path, vdir: Path, *, via: Any = None
        ) -> tuple[Path, bool]:
            seen_via_dirs.append(vdir)
            assert target_path == translation_cache_target(out_root, src)
            return target_path, True

    monkeypatch.setattr("opencrafter.replay.pipeline.resolve_launch_spec", lambda *a, **kw: spec)
    monkeypatch.setattr("opencrafter.replay.pipeline.JavaRuntime", lambda s: _MockRt())
    translate_recordings(src, out_root, via=ViaConfig(cache_dir=user_cache))
    assert seen_via_dirs == [out_root.resolve() / "via"]


def test_protocol_validation_drain_timeout_and_error_wrapping(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    import socket
    import struct
    from opencrafter.replay import ReplayWorkerError
    from opencrafter.replay.protocol import MAX_MESSAGE_BYTES, MSG_FRAME, StreamConnection, StreamProtocolError
    from opencrafter.replay.worker import RenderedEpisode

    # 1. Unknown msg_type and oversized length raise StreamProtocolError before allocating
    s1, s2 = socket.socketpair()
    try:
        conn = StreamConnection(s1)
        s2.sendall(struct.pack(">BI", 0xFF, 0))
        with pytest.raises(StreamProtocolError, match="unknown OCST message type"):
            conn.read_message(timeout=1.0)
        s2.sendall(struct.pack(">BI", MSG_FRAME, MAX_MESSAGE_BYTES + 1))
        with pytest.raises(StreamProtocolError, match="exceeds maximum"):
            conn.read_message(timeout=1.0)
    finally:
        s1.close()
        s2.close()

    # 2. _drain_until_end exits cleanly when deadline expires instead of looping infinitely
    class _DeadTrackerWorker:
        def __init__(self) -> None:
            self.dead = False
            self.released = False

        def _mark_dead(self) -> None:
            self.dead = True

        def _release_episode(self) -> None:
            self.released = True

        def log_tail(self) -> str:
            return "tail"

    class _EndlessFramesConn:
        def read_message(self, timeout: float | None = None) -> tuple[int, bytes]:
            return (MSG_FRAME, b"")

        def send_cancel_job(self) -> None:
            pass

    now = [100.0]

    def fake_monotonic() -> float:
        now[0] += 35.0  # exceeds 60s deadline on 2nd check
        return now[0]

    monkeypatch.setattr("opencrafter.replay.worker.time.monotonic", fake_monotonic)
    dw = _DeadTrackerWorker()
    ep = RenderedEpisode(dw, _EndlessFramesConn(), {"name": "ep", "config": {"fps": 20.0}}, None)  # type: ignore[arg-type]
    ep._drain_until_end()
    assert dw.dead is True
    assert ep._finished is True

    # 3. TimeoutError / StreamProtocolError inside iter_frames wraps into ReplayWorkerError
    for exc in (TimeoutError("timed out"), StreamProtocolError("corrupt"), EOFError("eof")):
        dw2 = _DeadTrackerWorker()

        class _BoomConn:
            def __init__(self, err: BaseException):
                self.err = err

            def read_message(self, timeout: float | None = None):
                raise self.err

        ep2 = RenderedEpisode(dw2, _BoomConn(exc), {"name": "ep2", "config": {"fps": 20.0}}, None)  # type: ignore[arg-type]
        with pytest.raises(ReplayWorkerError, match="worker stream error"):
            list(ep2.iter_frames())
        assert dw2.dead is True
        assert ep2._finished is True


def test_config_validation_bounds_and_null_json():
    # PreprocessConfig rotation_lookahead_ticks >= 1
    with pytest.raises(ValueError, match="rotation_lookahead_ticks"):
        PreprocessConfig(rotation_lookahead_ticks=0)

    # QualityConfig allows min_clip_seconds=0 and checks Java bounds
    assert QualityConfig(min_clip_seconds=0).min_clip_seconds == 0
    for kwargs in (
        {"min_clip_seconds": -1},
        {"quiet_path_blocks": -0.1},
        {"quiet_turn_degrees": float("nan")},
        {"max_path_per_second": 0.0},
        {"max_server_corrections_per_second": 0},
        {"extreme_turn_deg_per_second": -1.0},
        {"constant_turn_min_deg_per_tick": 0.0},
        {"action_flood_per_second": 0},
        {"periodic_speed_autocorr": 0.0},
        {"periodic_speed_autocorr": 1.1},
        {"loop_tolerance_blocks": -1.0},
        {"loop_match_ratio": 0.0},
        {"loop_match_ratio": 1.5},
    ):
        with pytest.raises(ValueError):
            QualityConfig(**kwargs)

    # LabelConfig allows min_world_y == max_world_y and rejects negative/NaN thresholds
    assert LabelConfig(min_world_y=10, max_world_y=10).min_world_y == 10
    with pytest.raises(ValueError, match="min_world_y"):
        LabelConfig(min_world_y=11, max_world_y=10)
    for field_name in (
        "movement_step_blocks",
        "travel_net_blocks",
        "travel_path_blocks",
        "dig_max_net_blocks",
        "slight_motion_blocks",
    ):
        with pytest.raises(ValueError):
            LabelConfig(**{field_name: -0.1})
        with pytest.raises(ValueError):
            LabelConfig(**{field_name: float("nan")})

    # Explicit JSON null for extraArgs / streams + non-finite tick_phase
    rgb = RgbCodecConfig.from_mapping({"extraArgs": None, "file": None})
    assert rgb.extra_args == () and rgb.file == "rgb.mkv"
    assert ReplayConfig.from_mapping({"streams": None}).streams == ("rgb",)
    assert EncodeConfig.from_mapping({"streams": None}).streams == ("rgb",)
    with pytest.raises(ValueError, match="tick_phase"):
        ReplayConfig(tick_phase=float("nan"))
    with pytest.raises(ValueError, match="tick_phase"):
        EncodeConfig(tick_phase=float("inf"))


def test_iter_batches_no_double_transpose_and_writable_torch_tensors(monkeypatch: pytest.MonkeyPatch):
    from opencrafter.replay import iter_batches

    # 1. Standalone iter_batches must not double-transpose a channels_first=True dataset
    ds_cf = _StubDataset(channels_first=True, as_dict=False)
    batches_default = list(iter_batches(ds_cf, batch_size=1))
    assert batches_default[0]["rgb"].shape == (1, 3, 4, 5)
    batches_cf = list(iter_batches(ds_cf, batch_size=1, channels_first=True))
    assert batches_cf[0]["rgb"].shape == (1, 3, 4, 5)
    batches_cl = list(iter_batches(ds_cf, batch_size=1, channels_first=False))
    assert batches_cl[0]["rgb"].shape == (1, 4, 5, 3)

    # 2. Read-only NumPy arrays must be copied to writable before torch.from_numpy
    seen_writeable: list[bool] = []
    torch_mod = _install_fake_torch(monkeypatch)
    orig_from_numpy = torch_mod.from_numpy

    def checking_from_numpy(arr: np.ndarray) -> Any:
        seen_writeable.append(bool(arr.flags.writeable))
        return orig_from_numpy(arr)

    torch_mod.from_numpy = checking_from_numpy

    class _ReadOnlyDataset(_StubDataset):
        def __iter__(self):
            ro = np.frombuffer(bytes(4 * 5 * 3), dtype=np.uint8).reshape(4, 5, 3)
            assert not ro.flags.writeable
            yield RenderedFrame(0, 0, {"rgb": ro}, {}, "ep1")

    ro_ds = _ReadOnlyDataset(channels_first=False, as_dict=False)
    _ = list(to_torch_dataset(ro_ds, channels_first=False))
    assert seen_writeable == [True]


def test_slice_by_labels_drops_unlabeled_and_tiny_max_duration():
    from opencrafter.replay import apply_clip_filters

    unlabeled = Clip(source="/tmp/a.mcrec", name="a", connection="c1", start_micros=0, end_micros=10_000_000, labels=None)
    assert apply_clip_filters([unlabeled], FilterConfig(quality=False, allowed_labels=("combat",))) == []
    assert apply_clip_filters([unlabeled], FilterConfig(quality=False, supported_only=True)) == []

    # Tiny max_duration_seconds with split_long_clips must not infinite loop (chunk_us >= 1)
    tiny = Clip(source="/tmp/a.mcrec", name="a", connection="c1", start_micros=0, end_micros=3, duration_seconds=3e-6)
    pieces = apply_clip_filters(
        [tiny],
        FilterConfig(quality=False, max_duration_seconds=1e-9, split_long_clips=True),
    )
    assert [(c.start_micros, c.end_micros) for c in pieces] == [(0, 1), (1, 2), (2, 3)]


def test_worker_partial_dict_overlay_display_fallback_and_argfile(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    from opencrafter.replay import ReplayWorkerError
    from opencrafter.replay.worker import _XVFB_TRIGGER, _overlay_replay_config

    base = ReplayConfig(
        width=640,
        height=360,
        fps=10.0,
        streams=("rgb", "depth"),
        gpu="cpu",
        preprocess=PreprocessConfig(slot_pruning=True, rotation_merging=False),
    )
    overlaid = _overlay_replay_config(base, {"max_seconds": 5.0, "preprocess": {"slot_pruning": False}}, None)
    assert (overlaid.width, overlaid.height) == (640, 360)
    assert overlaid.fps == 10.0
    assert overlaid.streams == ("rgb", "depth")
    assert overlaid.gpu == "cpu"
    assert overlaid.max_seconds == 5.0
    assert overlaid.preprocess.slot_pruning is False
    assert overlaid.preprocess.rotation_merging is False  # preserved from base!

    # Display fallback must not try xvfb when xvfb-run is missing
    profile = tmp_path / "profile"
    profile.mkdir()
    long_cp = tuple(str(tmp_path / f"jar_{i:04d}.jar") for i in range(400))
    spec = LaunchSpec("java", (), long_cp, "Main", (), "")
    worker = ReplayWorker(profile, ReplayConfig(), work_dir=tmp_path / "w", _runtime=JavaRuntime(spec))
    try:
        # Classpath > 8192 chars uses @argfile in both ReplayWorker and JavaRuntime._run_java
        cmd = worker._build_command("offscreen", "unix:/tmp/s", tmp_path / "cfg.json")
        assert "-cp" not in cmd
        argfiles = [a for a in cmd if a.startswith("@")]
        assert len(argfiles) == 1
        assert Path(argfiles[0][1:]).read_text(encoding="utf-8").startswith('-cp\n"')

        seen_java_cmd: list[list[str]] = []

        def fake_subproc_run(run_cmd: list[str], **kwargs: Any) -> Any:
            seen_java_cmd.append(list(run_cmd))
            return types.SimpleNamespace(returncode=0, stdout="", stderr="")

        monkeypatch.setattr("opencrafter.replay.runtime.subprocess.run", fake_subproc_run)
        JavaRuntime(spec)._run_java("SomeMain", ["--flag"])
        assert len(seen_java_cmd) == 1
        assert "-cp" not in seen_java_cmd[0]
        assert any(a.startswith("@") for a in seen_java_cmd[0])

        # Missing xvfb-run does not mask the original ReplayWorkerError
        worker._log_path.write_text(_XVFB_TRIGGER + "\n", encoding="utf-8")
        monkeypatch.setattr("shutil.which", lambda name: None)
        launched_displays: list[str] = []

        def fake_launch_once(disp: str, dev: Any) -> dict[str, Any]:
            launched_displays.append(disp)
            raise ReplayWorkerError("headless vulkan failed")

        worker._launch_once = fake_launch_once  # type: ignore[method-assign]
        with pytest.raises(ReplayWorkerError, match="headless vulkan failed"):
            worker._launch_with_display_fallback({"kind": "cpu"})
        assert launched_displays == ["offscreen"]
    finally:
        worker.close()


def test_profile_prep_backups_dangling_target_file_and_outside_symlink(tmp_path: Path):
    profile = tmp_path / "profile"
    profile.mkdir()
    outside = tmp_path / "outside.txt"
    outside.write_text("external-data", encoding="utf-8")

    (profile / "backups").mkdir()
    (profile / "backups" / "world.zip").write_bytes(b"big")
    (profile / "dangling.txt").symlink_to(tmp_path / "missing-file")
    (profile / "nested").mkdir()
    (profile / "nested" / "broken.txt").symlink_to(tmp_path / "missing-nested")
    (profile / "ext_link.txt").symlink_to(Path("..") / "outside.txt")

    # Target already exists as a regular file -> must be unlinked cleanly
    target = tmp_path / "worker-game"
    target.write_text("stale-file", encoding="utf-8")

    prepare_worker_profile(profile, target)
    assert target.is_dir()
    assert not (target / "backups").exists()
    assert not (target / "dangling.txt").is_symlink() and not (target / "dangling.txt").exists()
    assert not (target / "nested" / "broken.txt").is_symlink()
    assert (target / "ext_link.txt").read_text(encoding="utf-8") == "external-data"


def test_packet_dataset_factory_tempdir_cleanup_and_early_break_unblocks(tmp_path: Path):
    profile = tmp_path / "profile"
    profile.mkdir()
    clips = tuple(Clip(source=str(tmp_path / f"c{i}.mcrec"), name=f"c{i}") for i in range(2))

    # 1. Temp work_dir created for _worker_factory when work_dir=None is cleaned up after iteration
    seen_dirs: list[Path] = []

    class _QuickEp:
        def __enter__(self):
            return self

        def __exit__(self, *exc: Any):
            pass

        def iter_frames(self):
            yield RenderedFrame(0, 0, {"rgb": np.zeros((2, 2, 3), dtype=np.uint8)}, {}, "c0")

    class _QuickWorker:
        def replay(self, clip: Any, **kw: Any):
            return _QuickEp()

        def close(self) -> None:
            pass

    def factory(wid: int, slot_dir: Path) -> Any:
        seen_dirs.append(slot_dir)
        return _QuickWorker()

    ds = PacketDataset(
        tmp_path,
        profile,
        config=ReplayConfig(width=2, height=2),
        workers=1,
        _resolved_clips=(clips[0],),
        _worker_factory=factory,
    )
    assert len(list(ds)) == 1
    assert len(seen_dirs) == 1 and not seen_dirs[0].exists()

    # 2. Early break on multi-worker pool closes active workers immediately to unblock blocking reads
    class _BlockingWorker:
        def __init__(self) -> None:
            self._unblock = threading.Event()

        def replay(self, clip: Any, **kw: Any):
            worker = self

            class _Ep:
                def __enter__(self):
                    return self

                def __exit__(self, *exc: Any):
                    pass

                def iter_frames(self):
                    yield RenderedFrame(0, 0, {"rgb": np.zeros((2, 2, 3), dtype=np.uint8)}, {}, clip.name)
                    # Simulate a long blocking socket read until worker.close() interrupts it
                    worker._unblock.wait(timeout=30.0)

            return _Ep()

        def close(self) -> None:
            self._unblock.set()

    ds_multi = PacketDataset(
        tmp_path,
        profile,
        config=ReplayConfig(width=2, height=2),
        workers=2,
        _resolved_clips=clips,
        _worker_factory=lambda wid, d: _BlockingWorker(),
    )
    t0 = time.monotonic()
    it = iter(ds_multi)
    first = next(it)
    assert first is not None
    it.close()
    elapsed = time.monotonic() - t0
    assert elapsed < 2.0, f"early break took too long ({elapsed:.2f}s)"
