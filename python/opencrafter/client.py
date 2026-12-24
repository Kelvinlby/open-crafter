"""Control-channel client for open-crafter (see docs/PROTOCOL.md).

One connection to the game: a Unix domain socket, or TCP on loopback (Windows) authenticated
with a token. Where to connect is resolved by ``opencrafter.discovery`` (explicit argument,
then ``OPENCRAFTER_ENDPOINT``, then the discovery files the game writes). Requests are MessagePack maps framed by a
u32 little-endian length. Two reading modes:

* ``background=True`` (default): a daemon thread reads the socket, resolves replies and runs
  event callbacks. ``call()`` blocks on a plain lock, which is the cheapest wake-up CPython
  offers.
* ``background=False``: no thread at all. Whoever waits (``call``, ``wait_frame``,
  ``poll``) reads the socket inline, so a reply wakes the caller with zero thread hops.
  Events are dispatched only while someone is waiting or polling. Intended for a
  single-threaded control loop.
"""

from __future__ import annotations

import functools
import itertools
import logging
import socket
import threading
import time
from concurrent.futures import Future
from typing import TYPE_CHECKING, Any, Callable

from ._transport import (
    _CLOSED,
    MAX_MESSAGE_BYTES,
    PROTOCOL_VERSION,
    BatchError,
    ConnectionClosed,
    Inbox,
    RemoteError,
    Waiter,
    connect_endpoint,
    encode_extra,
    frame_message,
    normalize_calls,
)
from .discovery import Endpoint, Game, resolve

if TYPE_CHECKING:
    from .frames import FrameReader
    from .input import Input
    from .inventory import Inventory
    from .sensors import Sensors
    from .status import Status
    from .vision import Vision

__all__ = [
    "BatchError",
    "Client",
    "ConnectionClosed",
    "MAX_MESSAGE_BYTES",
    "PROTOCOL_VERSION",
    "RemoteError",
    "default_socket_path",
]

# Backward-compatible private aliases for low-level transport helpers.
_connect = connect_endpoint
_encode_extra = encode_extra
_frame = frame_message
_normalize_calls = normalize_calls
_Inbox = Inbox
_Waiter = Waiter

_DEFAULT = object()
_log = logging.getLogger("opencrafter")


def default_socket_path() -> str:
    """Deprecated: the endpoint ``Client()`` would connect to, as a string."""
    return str(resolve()[0])


class Client:
    """Connection to the game. Thread-safe for sending; see the module docstring for reading."""

    def __init__(
        self,
        endpoint: str | Endpoint | Game | None = None,
        *,
        token: str | None = None,
        background: bool = True,
        timeout: float | None = 10.0,
        connect_timeout: float = 5.0,
    ):
        """``endpoint``: ``unix:<path>``, ``tcp:<host>:<port>``, a socket path, ``Endpoint``, or ``Game``; None = discover.

        ``token`` is only used for TCP (default: ``OPENCRAFTER_TOKEN`` or the discovery file).
        """
        target, token = resolve(endpoint, token)
        self.endpoint = str(target)
        self.path = target.path
        self.timeout = timeout
        self.hello: dict[str, Any] = {}
        self._background = background
        self._sock = connect_endpoint(target, connect_timeout)
        if target.kind == "tcp":
            self._authenticate(token)
        self._inbox = Inbox(self._sock)
        self._send_lock = threading.Lock()
        self._read_lock = threading.Lock()
        self._state_lock = threading.Lock()
        self._ids = itertools.count(1)
        self._pending: dict[int, Callable[[dict[str, Any]], None]] = {}
        self._callbacks: dict[str, list[Callable[..., Any]]] = {}
        self._frame_cond = threading.Condition()
        self._frame_seq = 0
        self._last_frame: dict[str, Any] | None = None
        self._hello_ready = threading.Event()
        self._closed = False
        self._frames: FrameReader | None = None
        self._start_reading(connect_timeout)

    # ----------------------------------------------------------------- properties

    @property
    def ops(self) -> list[str]:
        return list(self.hello.get("ops", []))

    @property
    def shm_path(self) -> str | None:
        return self.hello.get("shm")

    @property
    def closed(self) -> bool:
        return self._closed

    # ------------------------------------------------------------------- requests

    def call(self, op: str, /, **args: Any) -> Any:
        """Runs ``op`` and returns its result; raises RemoteError on failure."""
        return self.request(op, args)

    def request(self, op: str, args: dict[str, Any] | None = None, *, timeout: Any = _DEFAULT) -> Any:
        """Like ``call`` with an explicit args dict and per-call timeout (seconds or None)."""
        waiter = Waiter()
        request_id = self._register(waiter.set)
        self._send({"id": request_id, "op": op, "args": args or {}}, request_id)
        self._await(waiter, request_id, op, self.timeout if timeout is _DEFAULT else timeout)
        assert waiter.message is not None
        return self._result(op, waiter.message)

    def call_async(self, op: str, /, **args: Any) -> Future[Any]:
        """Sends ``op`` and returns a Future (resolved by the reader; in sync mode by poll())."""
        future: Future[Any] = Future()
        request_id = self._register(lambda message: self._settle(future, op, message))
        self._send({"id": request_id, "op": op, "args": args}, request_id)
        return future

    def send(self, op: str, /, **args: Any) -> None:
        """Fire-and-forget: no reply, errors are only logged by the game."""
        self._send({"op": op, "args": args})

    def batch(self, *calls: Any, timeout: Any = _DEFAULT, raise_on_error: bool = True) -> list[Any]:
        """Runs calls in order within one game-thread drain; returns their results.

        With ``raise_on_error`` a failing call raises BatchError (holding all envelopes);
        otherwise the raw envelopes ``{"ok", "result" | "error"}`` are returned.
        """
        envelopes = self.request("batch", {"calls": normalize_calls(calls)}, timeout=timeout)
        if not raise_on_error:
            return envelopes
        if not all(envelope.get("ok") for envelope in envelopes):
            raise BatchError(envelopes)
        return [envelope.get("result") for envelope in envelopes]

    def send_batch(self, *calls: Any) -> None:
        """Fire-and-forget batch."""
        self._send({"op": "batch", "args": {"calls": normalize_calls(calls)}})

    def ops_list(self) -> list[str]:
        """Queries the live list of registered ops via ``ops.list`` (``CoreOpsModule``)."""
        return list(self.call("ops.list"))

    # --------------------------------------------------------------------- events

    def on(self, event: str, callback: Callable[..., Any] | None = None):
        """Registers ``callback(data)`` for ``event`` (or ``callback(event, data)`` for ``"*"``).

        Usable as a decorator. Callbacks run on the reader thread (or the waiting thread in
        sync mode): keep them short.
        """
        if callback is None:
            return lambda fn: self.on(event, fn)
        with self._state_lock:
            self._callbacks.setdefault(event, []).append(callback)
        return callback

    def off(self, event: str, callback: Callable[..., Any]) -> None:
        with self._state_lock:
            listeners = self._callbacks.get(event, [])
            if callback in listeners:
                listeners.remove(callback)

    def poll(self, timeout: float = 0.0) -> None:
        """Sync mode: dispatches incoming messages for up to ``timeout`` seconds."""
        if self._background:
            if timeout > 0:
                time.sleep(timeout)
            return
        self._pump_until(lambda: False, timeout)

    def wait_frame(self, after_seq: int, timeout: float | None = None) -> dict[str, Any] | None:
        """Blocks until a ``frame`` event with ``seq > after_seq``; returns its data or None."""
        def arrived() -> bool:
            return self._frame_seq > after_seq or self._closed

        if self._background:
            with self._frame_cond:
                self._frame_cond.wait_for(arrived, timeout)
        else:
            self._pump_until(arrived, timeout)
        return self._last_frame if self._frame_seq > after_seq else None

    def frames(self) -> FrameReader:
        """The shared-memory FrameReader announced in ``hello`` (created once)."""
        if self._frames is None:
            from .frames import FrameReader
            if not self.shm_path:
                raise RuntimeError("the game did not announce a frame ring")
            self._frames = FrameReader(self.shm_path, client=self)
        return self._frames

    # ------------------------------------------------------------- feature wrappers

    @functools.cached_property
    def input(self) -> Input:
        """``input.*`` executors: rotate, keys/holds, hotbar, screen keys, typing."""
        from .input import Input
        return Input(self)

    @functools.cached_property
    def status(self) -> Status:
        """The status sensor (``status.read``)."""
        from .status import Status
        return Status(self)

    @functools.cached_property
    def vision(self) -> Vision:
        """``vision.*`` ops bound to this client, e.g. ``client.vision.configure(streams=[...])``."""
        from .vision import Vision
        return Vision(self)

    @functools.cached_property
    def inventory(self) -> Inventory:
        """``inventory.*`` ops bound to this client, e.g. ``client.inventory.quick_move(36)``."""
        from .inventory import Inventory
        return Inventory(self)

    @functools.cached_property
    def sensors(self) -> Sensors:
        """Generic sensor registry wrapper (``sensors.list``, ``sensor.read``)."""
        from .sensors import Sensors
        return Sensors(self)

    # -------------------------------------------------------------------- closing

    def close(self) -> None:
        self._shutdown(None)
        if self._frames is not None:
            self._frames.close()

    def __enter__(self) -> Client:
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()

    # ------------------------------------------------------------------ internals

    def _authenticate(self, token: str | None) -> None:
        """TCP connections must send the token first; the game answers with ``hello`` or closes."""
        if not token:
            self._sock.close()
            raise ConnectionError(
                "a TCP endpoint needs a token: pass token=... or set OPENCRAFTER_TOKEN "
                "(in game: /opencrafter -> Connection tab -> Copy Token)"
            )
        try:
            self._sock.sendall(frame_message({"op": "auth", "args": {"token": token}}))
        except OSError:
            self._sock.close()
            raise

    def _start_reading(self, connect_timeout: float) -> None:
        if self._background:
            threading.Thread(target=self._read_loop, name="opencrafter-reader", daemon=True).start()
            ready = self._hello_ready.wait(connect_timeout)
        else:
            ready = self._pump_until(self._hello_ready.is_set, connect_timeout)
        if not ready or self._closed:
            self._shutdown(None)
            hint = " (rejected token?)" if self.endpoint.startswith("tcp:") else ""
            raise ConnectionClosed("no hello from the game" + hint)
        if self.hello.get("protocol") != PROTOCOL_VERSION:
            _log.warning("game speaks protocol %s, client %s", self.hello.get("protocol"), PROTOCOL_VERSION)

    def _register(self, resolve_cb: Callable[[dict[str, Any]], None]) -> int:
        with self._state_lock:
            if self._closed:
                raise ConnectionClosed("connection is closed")
            request_id = next(self._ids)
            self._pending[request_id] = resolve_cb
            return request_id

    def _send(self, message: dict[str, Any], request_id: int | None = None) -> None:
        data = frame_message(message)
        try:
            with self._send_lock:
                if self._closed:
                    raise ConnectionClosed("connection is closed")
                self._sock.sendall(data)
        except ConnectionClosed:
            if request_id is not None:
                with self._state_lock:
                    self._pending.pop(request_id, None)
            raise
        except OSError as error:
            if request_id is not None:
                with self._state_lock:
                    self._pending.pop(request_id, None)
            self._shutdown(error)
            raise ConnectionClosed(str(error)) from error

    def _await(self, waiter: Waiter, request_id: int, op: str, timeout: float | None) -> None:
        if self._background:
            done = waiter.wait(timeout)
        else:
            done = self._pump_until(lambda: waiter.message is not None, timeout)
        if not done:
            with self._state_lock:
                self._pending.pop(request_id, None)
            raise TimeoutError(f"{op} timed out after {timeout}s")

    @staticmethod
    def _result(op: str, message: dict[str, Any]) -> Any:
        if message is _CLOSED:
            raise ConnectionClosed(f"{op}: connection closed")
        if not message.get("ok"):
            raise RemoteError(op, str(message.get("error")))
        return message.get("result")

    def _settle(self, future: Future[Any], op: str, message: dict[str, Any]) -> None:
        try:
            future.set_result(self._result(op, message))
        except Exception as error:  # noqa: BLE001 - delivered through the future
            future.set_exception(error)

    def _read_loop(self) -> None:
        try:
            while True:
                self._dispatch(self._inbox.read())
        except Exception as error:  # noqa: BLE001 - any failure ends the connection
            self._shutdown(error)

    def _pump_until(self, predicate: Callable[[], bool], timeout: float | None) -> bool:
        """Sync mode: reads and dispatches inline until ``predicate`` holds or time runs out."""
        if timeout is not None and timeout <= 0:
            while not predicate() and not self._closed:
                if not self._read_lock.acquire(blocking=False):
                    return predicate()
                try:
                    if predicate():
                        return True
                    got = self._read_one(0.0)
                finally:
                    self._read_lock.release()
                if not got:
                    break
            return predicate()
        deadline = None if timeout is None else time.monotonic() + timeout
        while not predicate() and not self._closed:
            remaining = None if deadline is None else deadline - time.monotonic()
            if remaining is not None and remaining <= 0:
                return False
            if not self._read_lock.acquire(timeout=-1 if remaining is None else remaining):
                return predicate()
            try:
                if not predicate():
                    self._read_one(remaining)
            finally:
                self._read_lock.release()
        return predicate()

    def _read_one(self, timeout: float | None) -> bool:
        if self._closed:
            return False
        self._sock.settimeout(timeout)
        try:
            message = self._inbox.read()
        except (socket.timeout, BlockingIOError):
            return False
        except Exception as error:  # noqa: BLE001
            self._shutdown(error)
            return False
        finally:
            if not self._closed:
                self._sock.settimeout(None)
        self._dispatch(message)
        return True

    def _dispatch(self, message: Any) -> None:
        if not isinstance(message, dict):
            return
        event = message.get("event")
        if event is not None:
            self._on_event(event, message.get("data"))
            return
        with self._state_lock:
            resolve_cb = self._pending.pop(message.get("id"), None)
        if resolve_cb is not None:
            resolve_cb(message)

    def _on_event(self, event: str, data: Any) -> None:
        if event == "hello":
            self.hello = data or {}
            self._hello_ready.set()
        elif event == "frame":
            self._record_frame(data)
        with self._state_lock:
            specific = list(self._callbacks.get(event, ()))
            wildcard = list(self._callbacks.get("*", ()))
        for callback in specific:
            self._run_callback(callback, data)
        for callback in wildcard:
            self._run_callback(callback, event, data)

    def _record_frame(self, data: dict[str, Any]) -> None:
        with self._frame_cond:
            self._last_frame = data
            self._frame_seq = max(self._frame_seq, int(data.get("seq", 0)))
            self._frame_cond.notify_all()

    @staticmethod
    def _run_callback(callback: Callable[..., Any], *args: Any) -> None:
        try:
            callback(*args)
        except Exception:  # noqa: BLE001 - a callback must not kill the reader
            _log.exception("event callback %r failed", callback)

    def _shutdown(self, error: BaseException | None) -> None:
        with self._state_lock:
            if self._closed:
                return
            self._closed = True
        if error is not None and not isinstance(error, ConnectionClosed):
            _log.debug("connection lost: %s", error)
        try:
            self._sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self._sock.close()
        self._fail_pending()
        self._hello_ready.set()
        with self._frame_cond:
            self._frame_cond.notify_all()

    def _fail_pending(self) -> None:
        with self._state_lock:
            callbacks = list(self._pending.values())
            self._pending.clear()
        for resolve_cb in callbacks:
            resolve_cb(_CLOSED)
