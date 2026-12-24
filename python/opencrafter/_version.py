"""Package version resolution."""

from __future__ import annotations

from importlib import metadata

try:
    __version__ = metadata.version("opencrafter")
except metadata.PackageNotFoundError:  # pragma: no cover - editable / uninstalled tree
    __version__ = "0.0.0"

__all__ = ["__version__"]
