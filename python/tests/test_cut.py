"""Unit tests for CutConfig, cut_recordings(), JavaRuntime.cut_recordings(), and `opencrafter cut`."""

from __future__ import annotations

import json
from pathlib import Path
from unittest.mock import patch

import pytest

from opencrafter.cli import build_parser, main as cli_main
from opencrafter.replay import CutConfig, JavaRuntime, LaunchSpec, ViaConfig, cut_recordings


def test_cut_config_defaults_serialization_and_validation(tmp_path: Path) -> None:
    cfg = CutConfig()
    assert cfg.preroll_seconds == 2.0
    assert cfg.postroll_seconds == 2.0
    assert cfg.default_tps == 20.0
    assert cfg.verify_output is True
    assert cfg.prune_zero_clip_recordings is True
    assert cfg.via == ViaConfig()

    java_dict = cfg.to_java_dict()
    assert java_dict["prerollSeconds"] == 2.0
    assert java_dict["postrollSeconds"] == 2.0
    assert java_dict["defaultTps"] == 20.0
    assert java_dict["verifyOutput"] is True
    assert java_dict["pruneZeroClipRecordings"] is True
    assert java_dict["via"]["enabled"] is True

    # Round-trip JSON (both camelCase and snake_case)
    cfg_file = tmp_path / "cut.json"
    cfg_file.write_text(cfg.to_json(), encoding="utf-8")
    loaded = CutConfig.from_json(cfg_file)
    assert loaded == cfg

    custom = CutConfig.from_mapping({
        "preroll_seconds": 3.5,
        "postrollSeconds": 1.0,
        "default_tps": 10.0,
        "verify_output": False,
        "prune_zero_clip_recordings": False,
        "via": {"enabled": False},
    })
    assert custom.preroll_seconds == 3.5
    assert custom.postroll_seconds == 1.0
    assert custom.default_tps == 10.0
    assert custom.verify_output is False
    assert custom.prune_zero_clip_recordings is False
    assert custom.via.enabled is False

    with pytest.raises(ValueError, match="preroll_seconds"):
        CutConfig(preroll_seconds=-1.0)
    with pytest.raises(ValueError, match="postroll_seconds"):
        CutConfig(postroll_seconds=500.0)
    with pytest.raises(ValueError, match="default_tps"):
        CutConfig(default_tps=0.0)


def test_java_runtime_cut_recordings_invokes_cut_main(tmp_path: Path) -> None:
    clips = tmp_path / "clips.jsonl"
    clips.write_text("", encoding="utf-8")
    packets = tmp_path / "packets"
    packets.mkdir()
    labels = tmp_path / "labels.jsonl.gz"
    labels.write_bytes(b"")
    summary_path = tmp_path / "cut-summary.json"
    expected_summary = {"recordingsCut": 2, "clipsWritten": 4, "savedPercent": 61.5}

    spec = LaunchSpec(
        java="/usr/bin/java",
        jvm_args=(),
        classpath=("/fake/encoder.jar",),
        main_class="net.fabricmc.loader.impl.launch.knot.KnotClient",
        args=(),
        profile_dir=str(tmp_path),
    )
    runtime = JavaRuntime(spec)
    captured: dict[str, object] = {}

    def fake_run_java(main_class: str, args: list[str], *, max_heap: str = "2g", cwd: Path | None = None, capture_output: bool = True):
        captured["main_class"] = main_class
        captured["args"] = list(args)
        captured["max_heap"] = max_heap
        summary_path.write_text(json.dumps(expected_summary), encoding="utf-8")
        return None

    with patch.object(runtime, "_run_java", side_effect=fake_run_java):
        res = runtime.cut_recordings(
            clips,
            packets_dir=packets,
            labels_path=labels,
            workers=4,
            config=CutConfig(preroll_seconds=1.5, default_tps=20.0),
        )

    assert res == expected_summary
    assert captured["main_class"] == "mod.kelvinlby.opencrafter.encoder.cut.CutMain"
    assert captured["max_heap"] == "4g"
    args = captured["args"]
    assert isinstance(args, list)
    assert "--clips" in args and str(clips.resolve()) in args
    assert "--packets" in args and str(packets.resolve()) in args
    assert "--labels" in args and str(labels.resolve()) in args
    assert "--workers" in args and "4" in args
    assert "--config" in args


def test_cli_cut_subcommand_parses_and_dispatches(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    parser = build_parser()
    parsed = parser.parse_args([
        "cut",
        str(tmp_path / "clips.jsonl"),
        "--packets",
        str(tmp_path / "packets"),
        "--labels",
        str(tmp_path / "labels.jsonl.gz"),
        "--workers",
        "3",
    ])
    assert parsed.command == "cut"
    assert parsed.workers == 3

    expected = {"recordingsCut": 1, "clipsWritten": 2}
    with patch("opencrafter.replay.cut_recordings", return_value=expected) as mock_cut:
        rc = cli_main([
            "cut",
            str(tmp_path / "clips.jsonl"),
            "--packets",
            str(tmp_path / "packets"),
            "--workers",
            "3",
        ])
    assert rc == 0
    mock_cut.assert_called_once()
    out = json.loads(capsys.readouterr().out)
    assert out == expected
