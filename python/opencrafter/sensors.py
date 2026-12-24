"""Typed wrapper for generic sensor and introspection ops (``CoreOpsModule``)."""

from __future__ import annotations

from typing import Any, Iterable

__all__ = ["Sensors"]


class Sensors:
    """Generic access to all registered game sensors (``sensors.list``, ``sensor.read``)."""

    def __init__(self, client: Any) -> None:
        self._client = client

    def list(self) -> list[str]:
        """Returns sorted names of all sensors registered in the running game."""
        return list(self._client.call("sensors.list"))

    def read(self, name: str | Iterable[str] | None = None) -> Any:
        """Reads one sensor, a subset of sensors, or all sensors.

        - ``read("status")`` returns that sensor's reading directly.
        - ``read(["status", "inventory"])`` returns ``{"status": ..., "inventory": ...}``.
        - ``read()`` returns a dict of all registered sensors.
        """
        if name is None:
            return self._client.call("sensor.read")
        if isinstance(name, str):
            result = self._client.call("sensor.read", names=[name])
            return result[name]
        return self._client.call("sensor.read", names=list(name))
