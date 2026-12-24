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
        "backups",
        "webcache",
        "webcache2",
        "telemetry",
    }
)

# Read-only asset directories symlinked instead of copied.
PROFILE_LINKED = frozenset({"mods", "shaderpacks", "resourcepacks", "resources"})


def _remove_path(path: Path) -> None:
    if path.is_symlink() or path.is_file():
        path.unlink(missing_ok=True)
    elif path.exists():
        shutil.rmtree(path, ignore_errors=True)


def _ignore_dangling_symlinks(directory: str, names: list[str]) -> list[str]:
    base = Path(directory)
    return [name for name in names if (base / name).is_symlink() and not (base / name).exists()]


def _symlink_or_copy(resolved: Path, dst: Path, *, link_target: str | Path | None = None) -> None:
    target_str = str(resolved if link_target is None else link_target)
    try:
        dst.symlink_to(target_str, target_is_directory=resolved.is_dir())
    except OSError:
        if resolved.is_dir():
            shutil.copytree(resolved, dst, symlinks=True, ignore=_ignore_dangling_symlinks)
        elif resolved.is_file():
            shutil.copy2(resolved, dst)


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
    profile = Path(profile).expanduser()
    target = Path(target).expanduser()
    _remove_path(target)
    tmp = target.with_name(target.name + ".tmp")
    _remove_path(tmp)
    tmp.mkdir(parents=True, exist_ok=True)
    try:
        if profile.is_dir():
            profile_resolved = profile.resolve()
            for entry in profile.iterdir():
                name = entry.name
                if name in PROFILE_SKIPPED:
                    continue
                dst = tmp / name
                if entry.is_symlink():
                    if not entry.exists():
                        continue
                    resolved = entry.resolve()
                    if name in PROFILE_LINKED:
                        _symlink_or_copy(resolved, dst)
                        continue
                    raw_link = os.readlink(entry)
                    raw_path = Path(raw_link)
                    if not raw_path.is_absolute():
                        try:
                            resolved.relative_to(profile_resolved)
                            _symlink_or_copy(resolved, dst, link_target=raw_link)
                        except ValueError:
                            _symlink_or_copy(resolved, dst)
                    else:
                        _symlink_or_copy(resolved, dst, link_target=raw_link)
                    continue
                if name in PROFILE_LINKED:
                    resolved = entry.resolve()
                    if resolved.exists():
                        _symlink_or_copy(resolved, dst)
                    continue
                if entry.is_dir():
                    shutil.copytree(entry, dst, symlinks=True, ignore=_ignore_dangling_symlinks)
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
        _remove_path(tmp)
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
