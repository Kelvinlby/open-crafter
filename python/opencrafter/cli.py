"""Unified command-line interface for ``opencrafter`` (live discovery, encoder, and preview)."""

from __future__ import annotations

import argparse
import dataclasses
import json
from typing import Sequence

from ._version import __version__
from .discovery import discover, discovery_dirs

__all__ = ["build_parser", "main"]

_SUBCOMMANDS = frozenset({"games", "devices", "filter", "label", "cut", "encode", "flowviz"})


def _add_runtime_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--launch-spec", default=None, help="path to worker-launch.json")
    parser.add_argument("--project-dir", default=None, help="path to open-crafter repository")


def build_parser(*, prog: str = "opencrafter") -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog=prog,
        description="Command live Minecraft instances, offline encoder pipelines, and preview rendering.",
    )
    parser.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    sub = parser.add_subparsers(dest="command")

    p_games = sub.add_parser("games", help="list running open-crafter Minecraft games")
    p_games.add_argument("--json", action="store_true", help="print the games as JSON (tokens included)")

    p_devices = sub.add_parser("devices", help="list accessible Linux DRM render devices")
    p_devices.add_argument("--json", action="store_true", help="print devices as JSON")
    _add_runtime_args(p_devices)

    p_filter = sub.add_parser("filter", help="run offline packet quality filtering (QualityMain)")
    p_filter.add_argument("input", help="recording directory to filter")
    p_filter.add_argument("output", help="fresh output directory for clips.jsonl and summary")
    p_filter.add_argument("--cache", default=None, help="cache directory for scanned recordings")
    p_filter.add_argument("--workers", type=int, default=2, help="parallel scan workers (default 2)")
    p_filter.add_argument("--config", default=None, help="path to quality config JSON")
    _add_runtime_args(p_filter)

    p_label = sub.add_parser("label", help="run heuristic gameplay labeling (LabelMain)")
    p_label.add_argument("input", help="path to clips.jsonl manifest")
    p_label.add_argument("output", help="fresh output directory for labels.jsonl.gz")
    p_label.add_argument("--config", default=None, help="path to label config JSON")
    p_label.add_argument("--via-cache", default=None, help="ViaVersion translation cache directory")
    _add_runtime_args(p_label)

    p_cut = sub.add_parser("cut", help="split recordings in place into standalone TPS-aligned clip files (CutMain)")
    p_cut.add_argument("clips", help="path to clips.jsonl manifest (updated atomically in place)")
    p_cut.add_argument("--packets", default=None, help="packets root directory (also prunes zero-clip recordings)")
    p_cut.add_argument("--labels", default=None, help="optional labels.jsonl.gz to remap in place")
    p_cut.add_argument("--workers", type=int, default=2, help="parallel cutting workers (default 2)")
    p_cut.add_argument("--config", default=None, help="path to cut config JSON")
    p_cut.add_argument("--via-cache", default=None, help="ViaVersion translation cache directory")
    _add_runtime_args(p_cut)

    p_encode = sub.add_parser("encode", help="encode recordings into episode folders (EncodeMain)")
    p_encode.add_argument("inputs", nargs="+", help="recording files, directories, or clips.jsonl manifests")
    p_encode.add_argument("-o", "--output", required=True, help="output directory for encoded episodes")
    p_encode.add_argument("--config", default=None, help="path to encode config JSON")
    p_encode.add_argument("--profile", default=None, help="Minecraft profile directory")
    p_encode.add_argument("--workers", type=int, default=None, help="parallel headless workers")
    p_encode.add_argument("--gpu", default=None, help="GPU selector (auto, discrete, integrated, cpu, PCI)")
    p_encode.add_argument("--backend", default=None, help="graphics backend (profile, opengl, vulkan)")
    p_encode.add_argument("--display", default="offscreen", help="display mode (offscreen, xvfb, native)")
    p_encode.add_argument("--retries", type=int, default=1, help="retries per failed recording (default 1)")
    p_encode.add_argument("--stall-minutes", type=int, default=10, help="worker stall timeout in minutes (default 10)")
    p_encode.add_argument("--force", action="store_true", help="re-encode episodes that already exist")
    p_encode.add_argument("--reserve-gb", type=int, default=20, help="minimum free GB to keep on output disk (default 20)")
    _add_runtime_args(p_encode)

    p_flowviz = sub.add_parser("flowviz", help="render side-by-side RGB / optical-flow preview video")
    p_flowviz.add_argument("episode", help="encoded episode directory")
    p_flowviz.add_argument("output", help="output preview video path, e.g. preview.mp4")
    p_flowviz.add_argument("--step", type=int, default=24, help="arrow grid spacing in pixels (default 24)")
    p_flowviz.add_argument("--alpha", type=float, default=0.5, help="arrow overlay opacity (default 0.5)")

    return parser


def _cmd_games(as_json: bool) -> int:
    games = discover()
    if as_json:
        print(json.dumps([dataclasses.asdict(game) for game in games], indent=2))
        return 0
    for game in games:
        print(f"{game.instance}  pid {game.pid}  {game.endpoint}\n    {game.game_dir}")
    if not games:
        print("No running game found. Searched:")
        print("\n".join(f"  {path}" for path in discovery_dirs()))
    return 0 if games else 1


def _cmd_devices(args: argparse.Namespace) -> int:
    from .replay import list_render_devices

    devices = list_render_devices(launch_spec=args.launch_spec, project_dir=args.project_dir)
    if args.json:
        print(json.dumps(devices, indent=2))
        return 0
    if not devices:
        print("No hardware DRM render devices found (software CPU rendering available).")
        return 0
    for dev in devices:
        print(f"{dev.get('kind', '?'):10s}  {dev.get('pci', ''):14s}  {dev.get('vendor', ''):8s}  {dev.get('node', '')}")
    return 0


def _cmd_filter(args: argparse.Namespace) -> int:
    from .replay import filter_recordings

    manifest = filter_recordings(
        args.input,
        args.output,
        cache_dir=args.cache,
        workers=args.workers,
        config=args.config,
        launch_spec=args.launch_spec,
        project_dir=args.project_dir,
    )
    print(manifest)
    return 0


def _cmd_label(args: argparse.Namespace) -> int:
    from .replay import label_recordings

    labels_path = label_recordings(
        args.input,
        args.output,
        config=args.config,
        via_cache=args.via_cache,
        launch_spec=args.launch_spec,
        project_dir=args.project_dir,
    )
    print(labels_path)
    return 0


def _cmd_cut(args: argparse.Namespace) -> int:
    from .replay import cut_recordings

    summary = cut_recordings(
        args.clips,
        packets_dir=args.packets,
        labels_path=args.labels,
        workers=args.workers,
        config=args.config,
        via_cache=args.via_cache,
        launch_spec=args.launch_spec,
        project_dir=args.project_dir,
    )
    print(json.dumps(summary, indent=2))
    return 0


def _cmd_encode(args: argparse.Namespace) -> int:
    from .replay import EncodeOptions, encode_recordings
    from .replay.config import coerce_encode_config

    cfg = coerce_encode_config(args.config)
    overrides = {}
    if args.gpu is not None:
        overrides["gpu"] = args.gpu
    if args.backend is not None:
        overrides["backend"] = args.backend
    if overrides:
        cfg = cfg.with_overrides(**overrides)

    opts = EncodeOptions(
        workers=args.workers,
        display=args.display,
        retries=args.retries,
        stall_minutes=args.stall_minutes,
        force=args.force,
        reserve_gb=args.reserve_gb,
    )
    out_dir = encode_recordings(
        args.inputs,
        args.output,
        config=cfg,
        options=opts,
        profile=args.profile,
        launch_spec=args.launch_spec,
        project_dir=args.project_dir,
    )
    print(out_dir)
    return 0


def _cmd_flowviz(args: argparse.Namespace) -> int:
    from .flowviz import render

    frames = render(args.episode, args.output, step=args.step, alpha=args.alpha)
    print(f"{args.output}: {frames} frames")
    return 0


def _normalize_argv(argv: Sequence[str] | None, *, default_to_games: bool) -> list[str]:
    items = list(argv) if argv is not None else []
    if not default_to_games:
        return items
    if not items:
        return ["games"]
    if items[0] in _SUBCOMMANDS or items[0] in ("-h", "--help", "--version"):
        return items
    if items[0] == "--json":
        return ["games", *items]
    return items


def main(argv: Sequence[str] | None = None, *, prog: str = "opencrafter", default_to_games: bool = True) -> int:
    import sys

    raw_argv = list(sys.argv[1:]) if argv is None else list(argv)
    normalized = _normalize_argv(raw_argv, default_to_games=default_to_games)
    parser = build_parser(prog=prog)
    args = parser.parse_args(normalized)
    if args.command is None or args.command == "games":
        return _cmd_games(getattr(args, "json", False))
    if args.command == "devices":
        return _cmd_devices(args)
    if args.command == "filter":
        return _cmd_filter(args)
    if args.command == "label":
        return _cmd_label(args)
    if args.command == "cut":
        return _cmd_cut(args)
    if args.command == "encode":
        return _cmd_encode(args)
    if args.command == "flowviz":
        return _cmd_flowviz(args)
    parser.print_help()
    return 2
