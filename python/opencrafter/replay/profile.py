"""Hardened pure-Python Minecraft worker profile preparation."""

from __future__ import annotations

import os
import shutil
from pathlib import Path
from typing import Mapping

__all__ = ["PROFILE_LINKED", "PROFILE_SKIPPED", "prepare_worker_profile"]

# Directories and sensitive/heavy files that must never be copied into isolated worker game dirs.
PROFILE_SKIPPED = frozenset(
    {
        # Runtime / user data
        "saves",
        "logs",
        "crash-reports",
        "screenshots",
        "debug",
        "downloads",
        "command_history.txt",
        # Auth / account credentials (never duplicate into temp/worker dirs)
        "launcher_accounts.json",
        "launcher_accounts_microsoft_store.json",
        "launcher_profiles.json",
        "launcher_msa_credentials.bin",
        "launcher_entitlements.json",
        "usercache.json",
        "usernamecache.json",
        "realms_persistence.json",
        "accounts.json",
        "authlib_injector.json",
        # Heavy launcher/runtime directories not needed in worker gameDir
        "assets",
        "libraries",
        "versions",
        "runtime",
        "natives",
        ".fabric",
        ".mixin.out",
        "replay_recordings",
        "schematics",
        "webcache",
        "webcache2",
        "telemetry",
    }
)

# Read-only asset directories symlinked instead of copied.
PROFILE_LINKED = frozenset({"mods", "shaderpacks", "resourcepacks", "resources"})


def prepare_worker_profile(
    profile: Path,
    target: Path,
    backend: str = "profile",
    *,
    data_version: int | None = None,
    options_overrides: Mapping[str, str] | None = None,
) -> Path:
    """Prepares an isolated worker game directory from ``profile`` without spawning a JVM.

    Skips credentials, saves, logs, and heavy runtime directories, symlinks large read-only
    asset directories (``mods``, ``shaderpacks``, ``resourcepacks``, ``resources``), and patches
    ``options.txt`` for headless rendering.
    """
    profile = Path(profile)
    target = Path(target)
    if target.exists() or target.is_symlink():
        shutil.rmtree(target, ignore_errors=True)
    tmp = target.with_name(target.name + ".tmp")
    if tmp.exists() or tmp.is_symlink():
        shutil.rmtree(tmp, ignore_errors=True)
    tmp.mkdir(parents=True, exist_ok=True)
    try:
        if profile.is_dir():
            for entry in profile.iterdir():
                name = entry.name
                if name in PROFILE_SKIPPED:
                    continue
                dst = tmp / name
                if name in PROFILE_LINKED:
                    resolved = entry.resolve()
                    if resolved.exists():
                        dst.symlink_to(resolved)
                    continue
                if entry.is_symlink():
                    link_target = os.readlink(entry)
                    dst.symlink_to(link_target)
                elif entry.is_dir():
                    shutil.copytree(entry, dst, symlinks=True, ignore_dangling_symlinks=True)
                elif entry.is_file():
                    shutil.copy2(entry, dst)
        _patch_options_txt(
            tmp / "options.txt",
            backend,
            data_version=data_version,
            options_overrides=options_overrides,
        )
        tmp.rename(target)
    except BaseException:
        shutil.rmtree(tmp, ignore_errors=True)
        raise
    return target


def _patch_options_txt(
    options_path: Path,
    backend: str,
    *,
    data_version: int | None = None,
    options_overrides: Mapping[str, str] | None = None,
) -> None:
    lines = options_path.read_text(encoding="utf-8").splitlines() if options_path.is_file() else []
    drop_prefixes = ["fullscreen:", "onboardAccessibility:", "overrideWidth:", "overrideHeight:"]
    if backend != "profile":
        drop_prefixes.append("preferredGraphicsBackend:")
    if options_overrides:
        drop_prefixes.extend(f"{key}:" for key in options_overrides)
    drop_tuple = tuple(drop_prefixes)
    lines = [ln for ln in lines if not ln.startswith(drop_tuple)]
    lines.append("fullscreen:false")
    lines.append("onboardAccessibility:false")
    if backend != "profile":
        if data_version is not None and not any(ln.startswith("version:") for ln in lines):
            lines.insert(0, f"version:{data_version}")
        lines.append(f'preferredGraphicsBackend:"{backend}"')
    if options_overrides:
        for key, value in options_overrides.items():
            lines.append(f"{key}:{value}")
    options_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
