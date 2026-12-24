"""Vision sensor ops (see docs/ops/vision.md).

Thin wrappers over ``Client.call(op, **args)``. Frames themselves arrive through the
shared-memory ring; these helpers choose what is captured and how often.
"""

from __future__ import annotations

from typing import Any, Iterable, Optional

RGB = "rgb"                      # (H, W, 4) uint8
OPTICAL_FLOW = "optical_flow"    # (H, W, 2) float32, pixels, on the previous frame's grid
SCENE_FLOW = "scene_flow"        # (H, W, 3) float32, blocks in the previous camera's axes (HUD: pixels)
DEPTH = "depth"                  # (H, W, 1) float32, planar view depth in blocks; inf = nothing, 0 = HUD
FLOW_OCCLUDED = "flow_occluded"  # (H, W, 1) uint8, 1 = no valid flow at that pixel
STREAMS = (RGB, OPTICAL_FLOW, SCENE_FLOW, DEPTH, FLOW_OCCLUDED)

TICK = "tick"
FIXED_HZ = "fixed_hz"
MAX_FPS = "max_fps"
RATE_MODES = (TICK, FIXED_HZ, MAX_FPS)

__all__ = [
    "DEPTH",
    "FIXED_HZ",
    "FLOW_OCCLUDED",
    "MAX_FPS",
    "OPTICAL_FLOW",
    "RATE_MODES",
    "RGB",
    "SCENE_FLOW",
    "STREAMS",
    "TICK",
    "Vision",
    "configure",
    "status",
]


def configure(
    client: Any,
    streams: Optional[Iterable[str]] = None,
    rate_mode: Optional[str] = None,
    fixed_hz: Optional[float] = None,
) -> dict[str, Any]:
    """Selects the published streams and/or the push rate; returns ``status()``.

    Omitted arguments keep their current value. The rate is persisted in the mod config,
    the stream selection is not (it resets to ``["rgb"]`` when the game restarts).
    """
    args: dict[str, Any] = {}
    if streams is not None:
        args["streams"] = list(streams)
    if rate_mode is not None:
        args["rate_mode"] = rate_mode
    if fixed_hz is not None:
        args["fixed_hz"] = float(fixed_hz)
    return client.call("vision.configure", **args)


def status(client: Any) -> dict[str, Any]:
    """Current settings and capture counters of the vision sensor."""
    return client.call("vision.status")


class Vision:
    """Typed wrapper for ``vision.*`` ops bound to one ``Client``."""

    def __init__(self, client: Any) -> None:
        self._client = client

    def configure(
        self,
        streams: Optional[Iterable[str]] = None,
        rate_mode: Optional[str] = None,
        fixed_hz: Optional[float] = None,
    ) -> dict[str, Any]:
        """Selects the published streams and/or the push rate; returns ``status()``."""
        return configure(self._client, streams=streams, rate_mode=rate_mode, fixed_hz=fixed_hz)

    def status(self) -> dict[str, Any]:
        """Current settings and capture counters of the vision sensor."""
        return status(self._client)
