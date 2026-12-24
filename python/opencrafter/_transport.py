"""Low-level socket transport, MessagePack framing and reply synchronization for ``Client``."""

from __future__ import annotations

import socket
import struct
import threading
from typing import Any, Iterable

import msgpack

from .discovery import Endpoint

__all__ = [
    "BatchError",
    "ConnectionClosed",
    "Inbox",
    "MAX_MESSAGE_BYTES",
    "PROTOCOL_VERSION",
    "RemoteError",
    "Waiter",
    "connect_endpoint",
    "encode_extra",
    "frame_message",
    "normalize_calls",
]

PROTOCOL_VERSION = 1
MAX_MESSAGE_BYTES = 64 << 20

_LENGTH = struct.Struct("<I")
_CLOSED = {"ok": False, "error": "connection closed"}


class RemoteError(Exception):
    """The game reported ``ok: false`` for a request."""

    def __init__(self, op: str, message: str):
        super().__init__(f"{op}: {message}")
        self.op = op
        self.message = message


class BatchError(RemoteError):
    """At least one call of a batch failed; ``results`` holds every per-call envelope."""

    def __init__(self, results: list[dict]):
        failures = [f"[{i}] {r.get('error')}" for i, r in enumerate(results) if not r.get("ok")]
        super().__init__("batch", "; ".join(failures))
        self.results = results


class ConnectionClosed(ConnectionError):
    """The socket closed while a request was outstanding (or before it was sent)."""


def connect_endpoint(target: Endpoint, timeout: float) -> socket.socket:
    """Opens a blocking Unix or loopback TCP socket to ``target``."""
    if target.kind == "tcp":
        assert target.host is not None and target.port is not None
        sock = socket.create_connection((target.host, target.port), timeout=timeout)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    else:
        if not hasattr(socket, "AF_UNIX"):
            raise ConnectionError(f"this Python has no Unix sockets; use a tcp: endpoint, not {target}")
        assert target.path is not None
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        try:
            sock.connect(target.path)
        except OSError:
            sock.close()
            raise
    sock.settimeout(None)
    return sock


def encode_extra(value: Any) -> Any:
    """Lets numpy scalars/arrays, tuples and sets be passed as arguments."""
    if hasattr(value, "tolist"):
        return value.tolist()
    if isinstance(value, (set, frozenset)):
        return list(value)
    raise TypeError(f"cannot encode {type(value).__name__}")


def frame_message(message: dict[str, Any]) -> bytes:
    """Packs ``message`` as a little-endian u32 length prefix followed by MessagePack bytes."""
    body = msgpack.packb(message, use_bin_type=True, default=encode_extra)
    return _LENGTH.pack(len(body)) + body


def normalize_calls(calls: Iterable[Any]) -> list[dict[str, Any]]:
    """Accepts ``"op"``, ``("op", {args})`` or ``{"op": ..., "args": ...}`` per call."""
    normalized: list[dict[str, Any]] = []
    for call in calls:
        if isinstance(call, str):
            normalized.append({"op": call, "args": {}})
        elif isinstance(call, dict):
            normalized.append({"op": call["op"], "args": call.get("args") or {}})
        else:
            op, *rest = call
            normalized.append({"op": op, "args": rest[0] if rest else {}})
    return normalized


class Inbox:
    """Splits a byte stream into length-prefixed MessagePack messages; partial reads survive timeouts."""

    def __init__(self, sock: socket.socket):
        self._sock = sock
        self._buffer = bytearray(64 * 1024)
        self._start = 0
        self._end = 0

    def read(self) -> Any:
        self._fill(4)
        (length,) = _LENGTH.unpack_from(self._buffer, self._start)
        if length > MAX_MESSAGE_BYTES:
            raise ConnectionClosed(f"message length {length} out of range")
        self._fill(4 + length)
        begin = self._start + 4
        message = msgpack.unpackb(memoryview(self._buffer)[begin : begin + length], raw=False)
        self._start = begin + length
        if self._start == self._end:
            self._start = self._end = 0
        return message

    def _fill(self, count: int) -> None:
        while self._end - self._start < count:
            self._make_room(count)
            received = self._sock.recv_into(memoryview(self._buffer)[self._end :])
            if received == 0:
                raise ConnectionClosed("socket closed by the game")
            self._end += received

    def _make_room(self, count: int) -> None:
        if len(self._buffer) - self._start >= count:
            return
        pending = self._buffer[self._start : self._end]
        if count > len(self._buffer):
            self._buffer = bytearray(max(count, 2 * len(self._buffer)))
        self._buffer[: len(pending)] = pending
        self._start, self._end = 0, len(pending)


class Waiter:
    """One-shot reply slot backed by a pre-acquired lock (cheaper than Event/Condition)."""

    __slots__ = ("_lock", "message")

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._lock.acquire()
        self.message: dict[str, Any] | None = None

    def set(self, message: dict[str, Any]) -> None:
        self.message = message
        self._lock.release()

    def wait(self, timeout: float | None) -> bool:
        return self._lock.acquire(timeout=-1 if timeout is None else max(timeout, 0.0))
