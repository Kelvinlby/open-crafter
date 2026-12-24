"""OCST v1 binary streaming protocol between Python and persistent Java replay workers."""

from __future__ import annotations

import json
import os
import socket
import struct
from pathlib import Path
from typing import Any

import numpy as np

HANDSHAKE = b"OCST\x01\x00\x00\x00"

# Consumer -> Worker
MSG_START_JOB = 0x01
MSG_CANCEL_JOB = 0x02
MSG_SHUTDOWN = 0x03

# Worker -> Consumer
MSG_READY = 0x10
MSG_EPISODE_START = 0x11
MSG_FRAME = 0x12
MSG_EPISODE_END = 0x13
MSG_JOB_ERROR = 0x14

MAX_MESSAGE_BYTES = 512 * 1024 * 1024  # 512 MiB sanity cap against corrupt length prefixes
_KNOWN_MSG_TYPES = frozenset(
    {
        MSG_START_JOB,
        MSG_CANCEL_JOB,
        MSG_SHUTDOWN,
        MSG_READY,
        MSG_EPISODE_START,
        MSG_FRAME,
        MSG_EPISODE_END,
        MSG_JOB_ERROR,
    }
)


class StreamProtocolError(RuntimeError):
    """Malformed or unexpected OCST stream message."""


def bind_local_server(sock_path: Path | None = None) -> tuple[socket.socket, str]:
    """Binds a local Unix domain socket (POSIX) or loopback TCP server socket."""
    if sock_path is not None and hasattr(socket, "AF_UNIX"):
        sock_path = Path(sock_path)
        sock_path.parent.mkdir(parents=True, exist_ok=True)
        try:
            sock_path.unlink()
        except FileNotFoundError:
            pass
        # Unix domain socket paths are limited (~108 bytes on Linux); fall back to loopback TCP if too long.
        if len(os.fsencode(str(sock_path))) < 96:
            srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            srv.bind(str(sock_path))
            srv.listen(1)
            return srv, f"unix:{sock_path}"
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    port = srv.getsockname()[1]
    return srv, f"tcp:127.0.0.1:{port}"


class StreamConnection:
    """Framed bidirectional OCST v1 connection to one streaming replay worker."""

    def __init__(self, sock: socket.socket):
        self._sock = sock
        self._closed = False

    def read_handshake(self, timeout: float | None = None) -> None:
        self._sock.settimeout(timeout)
        received = self._recv_exact(len(HANDSHAKE))
        if received != HANDSHAKE:
            raise StreamProtocolError(f"invalid OCST handshake: {received!r}")

    def write_message(self, msg_type: int, payload: bytes = b"") -> None:
        header = struct.pack(">BI", msg_type, len(payload))
        self._sock.sendall(header)
        if payload:
            self._sock.sendall(payload)

    def write_json(self, msg_type: int, obj: Any) -> None:
        data = json.dumps(obj, separators=(",", ":")).encode("utf-8")
        self.write_message(msg_type, data)

    def read_message(self, timeout: float | None = None) -> tuple[int, bytes] | None:
        """Returns ``(msg_type, payload)`` or ``None`` on clean EOF."""
        self._sock.settimeout(timeout)
        header = self._recv_exact_or_eof(5)
        if header is None:
            return None
        msg_type, length = struct.unpack(">BI", header)
        if msg_type not in _KNOWN_MSG_TYPES:
            raise StreamProtocolError(f"unknown OCST message type {msg_type:#x}")
        if length > MAX_MESSAGE_BYTES:
            raise StreamProtocolError(
                f"OCST message length {length} exceeds maximum {MAX_MESSAGE_BYTES} bytes"
            )
        payload = self._recv_exact(length) if length > 0 else b""
        return msg_type, payload

    def send_start_job(self, job: dict[str, Any]) -> None:
        self.write_json(MSG_START_JOB, job)

    def send_cancel_job(self) -> None:
        self.write_message(MSG_CANCEL_JOB)

    def send_shutdown(self) -> None:
        self.write_message(MSG_SHUTDOWN)

    def close(self) -> None:
        if not self._closed:
            self._closed = True
            try:
                self._sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                self._sock.close()
            except OSError:
                pass

    def _recv_exact_or_eof(self, size: int) -> bytes | None:
        chunks = bytearray()
        while len(chunks) < size:
            part = self._sock.recv(size - len(chunks))
            if not part:
                if not chunks:
                    return None
                raise EOFError("stream closed mid-message")
            chunks.extend(part)
        return bytes(chunks)

    def _recv_exact(self, size: int) -> bytes:
        buf = bytearray(size)
        view = memoryview(buf)
        received = 0
        while received < size:
            n = self._sock.recv_into(view[received:], size - received)
            if n == 0:
                raise EOFError("stream closed unexpectedly")
            received += n
        return bytes(buf)


def decode_frame_payload(payload: bytes) -> tuple[int, int, dict[str, Any], dict[str, np.ndarray]]:
    """Decodes an ``MSG_FRAME`` payload into ``(frame_index, capture_nanos, meta, streams)``."""
    mv = memoryview(payload)
    offset = 0
    frame_index, capture_nanos, meta_len = struct.unpack_from(">qqI", mv, offset)
    offset += 20
    meta = json.loads(bytes(mv[offset : offset + meta_len]).decode("utf-8")) if meta_len else {}
    offset += meta_len

    (stream_count,) = struct.unpack_from(">H", mv, offset)
    offset += 2
    streams: dict[str, np.ndarray] = {}
    for _ in range(stream_count):
        (name_len,) = struct.unpack_from(">H", mv, offset)
        offset += 2
        name = bytes(mv[offset : offset + name_len]).decode("utf-8")
        offset += name_len

        (dtype_len,) = struct.unpack_from(">B", mv, offset)
        offset += 1
        dtype_code = bytes(mv[offset : offset + dtype_len]).decode("ascii")
        offset += dtype_len

        height, width, channels, byte_len = struct.unpack_from(">IIHI", mv, offset)
        offset += 14
        raw = mv[offset : offset + byte_len]
        offset += byte_len

        dtype = np.dtype(np.bool_) if dtype_code == "?" else np.dtype("<" + dtype_code)
        array = np.frombuffer(raw, dtype=dtype).reshape(height, width, channels).copy()
        streams[name] = array

    return frame_index, capture_nanos, meta, streams
