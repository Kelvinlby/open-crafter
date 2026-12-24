"""Pure-Python unit tests for Client, transport, typed wrappers, FrameReader, discovery, and CLI."""

from __future__ import annotations

import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any

import msgpack
import numpy as np
import pytest

from opencrafter import (
    BatchError,
    Client,
    ConnectionClosed,
    Endpoint,
    FrameReader,
    Input,
    Inventory,
    RemoteError,
    RingFormatError,
    Sensors,
    Status,
    Vision,
    __version__,
    discover,
)
from opencrafter import inventory as inv_mod
from opencrafter import vision as vis_mod
from opencrafter._transport import (
    MAX_MESSAGE_BYTES,
    Inbox,
    Waiter,
    encode_extra,
    frame_message,
    normalize_calls,
)
from opencrafter.cli import _normalize_argv, main as cli_main
from opencrafter.discovery import resolve
from opencrafter.frames import (
    E_CHANNELS,
    E_DTYPE,
    E_HEIGHT,
    E_NAME,
    E_OFFSET,
    E_SIZE,
    E_WIDTH,
    H_GENERATION,
    H_LATEST,
    H_MAGIC,
    H_MAX_STREAMS,
    H_META_CAPACITY,
    H_SLOT_COUNT,
    H_SLOT_HEADER_SIZE,
    H_SLOT_SIZE,
    H_SLOTS_OFFSET,
    H_VERSION,
    H_WRITER_PID,
    LATEST_SLOT_BITS,
    MAGIC,
    S_CAPTURE_NANOS,
    S_COMMIT,
    S_FRAME_INDEX,
    S_META,
    S_META_SIZE,
    S_SEQ,
    S_STREAM_COUNT,
    S_STREAM_TABLE,
    STREAM_ENTRY_SIZE,
    VERSION,
)


# ---------------------------------------------------------------------------
# Transport unit tests
# ---------------------------------------------------------------------------


def test_transport_helpers():
    assert encode_extra(np.int32(7)) == 7
    assert encode_extra(np.array([1, 2])) == [1, 2]
    assert sorted(encode_extra({"a", "b"})) == ["a", "b"]
    with pytest.raises(TypeError):
        encode_extra(object())

    calls = normalize_calls(["ping", ("echo", {"x": 1}), {"op": "bar", "args": {"y": 2}}, ("bare",)])
    assert calls == [
        {"op": "ping", "args": {}},
        {"op": "echo", "args": {"x": 1}},
        {"op": "bar", "args": {"y": 2}},
        {"op": "bare", "args": {}},
    ]

    w = Waiter()
    assert w.wait(0.01) is False
    w.set({"ok": True, "result": 99})
    assert w.wait(0.1) is True
    assert w.message == {"ok": True, "result": 99}


def test_inbox_fragmented_and_oversized():
    s1, s2 = socket.socketpair()
    try:
        inbox = Inbox(s1)
        m1 = frame_message({"id": 1, "ok": True, "result": "hello"})
        m2 = frame_message({"id": 2, "ok": True, "result": [1, 2, 3]})
        combined = m1 + m2
        # Send 2 bytes at a time to verify partial-read reassembly.
        for i in range(0, len(combined), 2):
            s2.sendall(combined[i : i + 2])
        assert inbox.read() == {"id": 1, "ok": True, "result": "hello"}
        assert inbox.read() == {"id": 2, "ok": True, "result": [1, 2, 3]}

        # Oversized length prefix should raise ConnectionClosed.
        s2.sendall(struct.pack("<I", MAX_MESSAGE_BYTES + 1))
        with pytest.raises(ConnectionClosed):
            inbox.read()
    finally:
        s1.close()
        s2.close()


# ---------------------------------------------------------------------------
# Mock game server for Client tests
# ---------------------------------------------------------------------------


class _MockGameServer:
    def __init__(self, *, tcp: bool = False, expected_token: str | None = None, shm_path: str | None = None):
        self.expected_token = expected_token
        self.shm_path = shm_path
        self.received_ops: list[tuple[str, dict[str, Any]]] = []
        if tcp:
            self._srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self._srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self._srv.bind(("127.0.0.1", 0))
            self._srv.listen(4)
            port = self._srv.getsockname()[1]
            self.endpoint = f"tcp:127.0.0.1:{port}"
        else:
            self._srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            self.endpoint = ""
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def bind_unix(self, path: Path) -> None:
        self._srv.bind(str(path))
        self._srv.listen(4)
        self.endpoint = f"unix:{path}"

    def start(self) -> None:
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()

    def close(self) -> None:
        self._stop.set()
        try:
            self._srv.close()
        except OSError:
            pass
        if self._thread is not None:
            self._thread.join(timeout=2.0)

    def _serve(self) -> None:
        self._srv.settimeout(0.2)
        while not self._stop.is_set():
            try:
                conn, _ = self._srv.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            threading.Thread(target=self._handle, args=(conn,), daemon=True).start()

    def _handle(self, conn: socket.socket) -> None:
        inbox = Inbox(conn)
        try:
            if self.expected_token is not None:
                auth = inbox.read()
                if auth.get("op") != "auth" or auth.get("args", {}).get("token") != self.expected_token:
                    return
            hello: dict[str, Any] = {
                "event": "hello",
                "data": {
                    "protocol": 1,
                    "ops": ["echo", "ops.list", "sensors.list", "sensor.read", "vision.configure", "vision.status"],
                    "shm": self.shm_path,
                },
            }
            conn.sendall(frame_message(hello))
            while True:
                msg = inbox.read()
                op = msg.get("op")
                args = msg.get("args") or {}
                req_id = msg.get("id")
                self.received_ops.append((op, args))
                reply = self._dispatch(conn, op, args)
                if req_id is not None:
                    reply["id"] = req_id
                    conn.sendall(frame_message(reply))
        except (ConnectionClosed, OSError):
            pass
        finally:
            conn.close()

    def _dispatch(self, conn: socket.socket, op: str, args: dict[str, Any]) -> dict[str, Any]:
        if op == "echo":
            return {"ok": True, "result": args}
        if op == "boom":
            return {"ok": False, "error": "kaboom"}
        if op == "ops.list":
            return {"ok": True, "result": ["echo", "ops.list", "sensor.read", "sensors.list"]}
        if op == "sensors.list":
            return {"ok": True, "result": ["inventory", "status", "vision"]}
        if op == "sensor.read":
            all_sensors = {"status": {"health": 20.0}, "inventory": {"selected": 0}}
            names = args.get("names")
            if names is None:
                return {"ok": True, "result": all_sensors}
            return {"ok": True, "result": {n: all_sensors[n] for n in names}}
        if op == "emit.event":
            conn.sendall(frame_message({"event": args["name"], "data": args.get("data")}))
            return {"ok": True, "result": True}
        if op == "emit.frame":
            conn.sendall(frame_message({"event": "frame", "data": {"seq": args["seq"]}}))
            return {"ok": True, "result": True}
        if op == "batch":
            results = [self._dispatch(conn, c["op"], c.get("args") or {}) for c in args["calls"]]
            return {"ok": True, "result": results}
        return {"ok": True, "result": {"op": op, "args": args}}


@pytest.mark.parametrize("background", [True, False])
def test_client_rpc_events_and_typed_wrappers(tmp_path: Path, background: bool):
    sock_path = tmp_path / "game.sock"
    srv = _MockGameServer(tcp=False)
    srv.bind_unix(sock_path)
    srv.start()
    try:
        with Client(srv.endpoint, background=background, timeout=3.0) as client:
            assert isinstance(client.vision, Vision)
            assert isinstance(client.inventory, Inventory)
            assert isinstance(client.input, Input)
            assert isinstance(client.status, Status)
            assert isinstance(client.sensors, Sensors)

            # RPC, RemoteError, BatchError, call_async
            assert client.call("echo", x=np.int32(5)) == {"x": 5}
            with pytest.raises(RemoteError, match="kaboom"):
                client.call("boom")
            assert client.batch(("echo", {"a": 1}), {"op": "echo", "args": {"b": 2}}) == [{"a": 1}, {"b": 2}]
            with pytest.raises(BatchError) as exc_info:
                client.batch("echo", "boom")
            assert len(exc_info.value.results) == 2
            assert client.batch("boom", raise_on_error=False) == [{"ok": False, "error": "kaboom"}]

            fut = client.call_async("echo", k="v")
            if not background:
                client.poll(0.1)
            assert fut.result(timeout=2.0) == {"k": "v"}

            # CoreOpsModule wrappers
            assert client.ops_list() == ["echo", "ops.list", "sensor.read", "sensors.list"]
            assert client.sensors.list() == ["inventory", "status", "vision"]
            assert client.sensors.read("status") == {"health": 20.0}
            assert client.sensors.read(["status", "inventory"]) == {
                "status": {"health": 20.0},
                "inventory": {"selected": 0},
            }
            assert client.sensors.read() == {"status": {"health": 20.0}, "inventory": {"selected": 0}}

            # Typed Vision & backward-compatible module functions
            res_v = client.vision.configure(streams=["rgb", "depth"], rate_mode="fixed_hz", fixed_hz=20)
            assert res_v == {
                "op": "vision.configure",
                "args": {"streams": ["rgb", "depth"], "rate_mode": "fixed_hz", "fixed_hz": 20.0},
            }
            assert client.vision.status()["op"] == "vision.status"
            assert vis_mod.status(client)["op"] == "vision.status"

            # Typed Inventory & backward-compatible module functions
            assert client.inventory.quick_move(36)["args"] == {"slot": 36, "action": "quick_move", "button": 0}
            assert client.inventory.drag([1, 2], button="right")["args"] == {"slots": [1, 2], "button": "right"}
            assert client.inventory.beacon("speed", "regen")["args"] == {"primary": "speed", "secondary": "regen"}
            assert inv_mod.drop_carried(client, one=True)["args"] == {"slot": -999, "action": "pickup", "button": 1}

            # Input & Status
            assert client.input.hotbar(3)["args"] == {"slot": 3}
            assert client.input.rotate(10.0, -5.0, wait=True)["args"] == {"yaw": 10.0, "pitch": -5.0}
            client.input.hold(["forward", "sprint"], lease_ms=250)
            assert client.status.read()["op"] == "status.read"

            # Events & wait_frame
            got: list[Any] = []
            wild: list[str] = []
            cb = lambda data: got.append(data)
            client.on("ping", cb)
            client.on("*", lambda ev, data: wild.append(ev))
            client.call("emit.event", name="ping", data={"n": 42})
            if not background:
                client.poll(0.05)
            else:
                time.sleep(0.05)
            assert got == [{"n": 42}]
            assert "ping" in wild
            client.off("ping", cb)

            client.call("emit.frame", seq=7)
            assert client.wait_frame(6, timeout=1.0) == {"seq": 7}
        assert client.closed
    finally:
        srv.close()


def test_client_tcp_auth_and_missing_token():
    srv = _MockGameServer(tcp=True, expected_token="secret-tok")
    srv.start()
    try:
        with pytest.raises(ConnectionError, match="token"):
            Client(srv.endpoint, token=None, connect_timeout=1.0)
        with pytest.raises(ConnectionClosed, match="rejected token"):
            Client(srv.endpoint, token="wrong-tok", connect_timeout=1.0)
        with Client(srv.endpoint, token="secret-tok", connect_timeout=2.0) as client:
            assert client.call("echo", ok=1) == {"ok": 1}
    finally:
        srv.close()


# ---------------------------------------------------------------------------
# Synthetic FrameRing tests
# ---------------------------------------------------------------------------


def _write_synthetic_ring(
    path: Path,
    *,
    generation: int = 2,
    slot_count: int = 2,
    frames: list[tuple[int, int, int, dict[str, np.ndarray], dict[str, Any]]] | None = None,
) -> None:
    slots_offset = 4096
    slot_header_size = 4096
    meta_capacity = slot_header_size - S_META
    payload_cap = 65536
    slot_size = slot_header_size + payload_cap
    total_size = slots_offset + slot_count * slot_size
    buf = bytearray(total_size)

    struct.pack_into("<I", buf, H_MAGIC, MAGIC)
    struct.pack_into("<I", buf, H_VERSION, VERSION)
    struct.pack_into("<Q", buf, H_GENERATION, generation)
    struct.pack_into("<I", buf, H_SLOT_COUNT, slot_count)
    struct.pack_into("<I", buf, H_MAX_STREAMS, 16)
    struct.pack_into("<Q", buf, H_SLOT_SIZE, slot_size)
    struct.pack_into("<Q", buf, H_SLOTS_OFFSET, slots_offset)
    struct.pack_into("<Q", buf, H_WRITER_PID, os.getpid())
    struct.pack_into("<I", buf, H_SLOT_HEADER_SIZE, slot_header_size)
    struct.pack_into("<I", buf, H_META_CAPACITY, meta_capacity)

    latest_word = 0
    for commit, frame_index, capture_nanos, streams, meta in (frames or []):
        slot = commit % slot_count
        base = slots_offset + slot * slot_size
        struct.pack_into("<Q", buf, base + S_SEQ, commit * 2)  # even = committed
        struct.pack_into("<Q", buf, base + S_FRAME_INDEX, frame_index & 0xFFFFFFFFFFFFFFFF)
        struct.pack_into("<Q", buf, base + S_CAPTURE_NANOS, capture_nanos & 0xFFFFFFFFFFFFFFFF)
        struct.pack_into("<Q", buf, base + S_COMMIT, commit)
        struct.pack_into("<I", buf, base + S_STREAM_COUNT, len(streams))

        meta_bytes = msgpack.packb(meta, use_bin_type=True)
        struct.pack_into("<I", buf, base + S_META_SIZE, len(meta_bytes))
        buf[base + S_META : base + S_META + len(meta_bytes)] = meta_bytes

        data_offset = slot_header_size
        for i, (name, arr) in enumerate(streams.items()):
            entry = base + S_STREAM_TABLE + i * STREAM_ENTRY_SIZE
            name_b = name.encode("utf-8")
            dtype_str = arr.dtype.str[1:]  # e.g. 'u1', 'f4'
            raw = np.ascontiguousarray(arr).tobytes()
            buf[entry + E_NAME : entry + E_NAME + len(name_b)] = name_b
            buf[entry + E_DTYPE : entry + E_DTYPE + len(dtype_str)] = dtype_str.encode("ascii")
            h, w, c = arr.shape
            struct.pack_into("<I", buf, entry + E_CHANNELS, c)
            struct.pack_into("<I", buf, entry + E_WIDTH, w)
            struct.pack_into("<I", buf, entry + E_HEIGHT, h)
            struct.pack_into("<Q", buf, entry + E_OFFSET, data_offset)
            struct.pack_into("<Q", buf, entry + E_SIZE, len(raw))
            buf[base + data_offset : base + data_offset + len(raw)] = raw
            data_offset += len(raw)

        latest_word = (commit << LATEST_SLOT_BITS) | slot

    struct.pack_into("<Q", buf, H_LATEST, latest_word)
    if path.exists() and path.stat().st_size == len(buf):
        with path.open("r+b") as handle:
            handle.write(buf)
    else:
        path.write_bytes(buf)


def test_frame_reader_synthetic_ring_and_helpers(tmp_path: Path):
    bad = tmp_path / "bad.bin"
    bad.write_bytes(b"NOPE" * 1024)
    with pytest.raises(RingFormatError):
        FrameReader(str(bad))

    ring_path = tmp_path / "ring.bin"
    rgb = np.arange(4 * 6 * 4, dtype=np.uint8).reshape(4, 6, 4)
    flow = np.ones((4, 6, 2), dtype=np.float32) * 2.5
    _write_synthetic_ring(ring_path, frames=[(1, 10, 123456, {"rgb": rgb, "optical_flow": flow}, {"tick": 10})])

    with FrameReader(str(ring_path), poll_interval=0.005) as reader:
        assert reader.writer_pid == os.getpid()
        frame = reader.latest(copy=False)
        assert frame is not None
        assert frame.index == 10 and frame.seq == 1 and frame.valid()
        assert np.array_equal(frame["rgb"], rgb)
        assert np.array_equal(frame["optical_flow"], flow)

        d = frame.as_dict(rgb_3ch=True, channels_first=True, include_meta=False)
        assert d["rgb"].shape == (3, 4, 6)
        assert d["optical_flow"].shape == (2, 4, 6)
        assert "meta" not in d
        assert d["frame_index"] == 10 and d["seq"] == 1

        # iter_frames yields newer frames written concurrently
        def writer() -> None:
            time.sleep(0.02)
            _write_synthetic_ring(
                ring_path,
                generation=4,
                frames=[(2, 11, 223456, {"rgb": rgb + 1, "optical_flow": flow}, {"tick": 11})],
            )

        t = threading.Thread(target=writer, daemon=True)
        t.start()
        yielded = list(reader.iter_frames(max_frames=1, timeout=1.0, copy=True))
        t.join(timeout=2.0)
        assert len(yielded) == 1
        assert yielded[0].index == 11 and yielded[0].seq == 2 and yielded[0].copied


# ---------------------------------------------------------------------------
# Discovery & CLI tests
# ---------------------------------------------------------------------------


def test_discovery_live_vs_stale_and_resolve(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    assert str(Endpoint.parse("unix:/tmp/a.sock")) == "unix:/tmp/a.sock"
    assert str(Endpoint.parse("/tmp/a.sock")) == "unix:/tmp/a.sock"
    assert Endpoint.parse("tcp:127.0.0.1:25599") == Endpoint("tcp", host="127.0.0.1", port=25599)
    with pytest.raises(ValueError):
        Endpoint.parse("tcp:invalid")

    disc_dir = tmp_path / "disc"
    disc_dir.mkdir()
    monkeypatch.setenv("OPENCRAFTER_DISCOVERY_DIR", str(disc_dir))
    monkeypatch.delenv("OPENCRAFTER_ENDPOINT", raising=False)
    monkeypatch.delenv("OPENCRAFTER_SOCKET", raising=False)
    monkeypatch.delenv("OPENCRAFTER_TOKEN", raising=False)
    monkeypatch.delenv("OPENCRAFTER_INSTANCE", raising=False)

    # Stale unlocked game
    stale_json = disc_dir / "stale.json"
    stale_lock = disc_dir / "stale.lock"
    stale_lock.write_bytes(b"")
    stale_json.write_text(
        json.dumps(
            {
                "instance": "stale",
                "pid": 111,
                "endpoint": "unix:/tmp/stale.sock",
                "token": None,
                "shm": None,
                "started_ms": 100,
                "game_dir": "/tmp/stale",
                "flatpak": None,
            }
        ),
        encoding="utf-8",
    )

    # Live locked game
    live_json = disc_dir / "live.json"
    live_lock = disc_dir / "live.lock"
    live_lock.write_bytes(b"")
    live_json.write_text(
        json.dumps(
            {
                "instance": "live-1",
                "pid": os.getpid(),
                "endpoint": "tcp:127.0.0.1:25599",
                "token": "tok-123",
                "shm": "/tmp/ring",
                "started_ms": 200,
                "game_dir": "/tmp/my-mc",
                "flatpak": None,
            }
        ),
        encoding="utf-8",
    )
    # Hold a cross-process POSIX lock (fcntl.lockf is per-process)
    locker = subprocess.Popen(
        [
            sys.executable,
            "-c",
            "import fcntl, os, sys; fd = os.open(sys.argv[1], os.O_RDWR); "
            "fcntl.lockf(fd, fcntl.LOCK_EX); sys.stdout.write('ok\\n'); sys.stdout.flush(); sys.stdin.read()",
            str(live_lock),
        ],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        text=True,
    )
    try:
        assert locker.stdout is not None and locker.stdout.readline().strip() == "ok"
        games = discover()
        assert [g.instance for g in games] == ["live-1"]
        ep, tok = resolve()
        assert str(ep) == "tcp:127.0.0.1:25599" and tok == "tok-123"
        ep_game, tok_game = resolve(games[0])
        assert ep_game == ep and tok_game == "tok-123"
        ep_obj, tok_obj = resolve(ep, "override-tok")
        assert ep_obj == ep and tok_obj == "override-tok"
    finally:
        if locker.stdin is not None:
            locker.stdin.close()
        if locker.stdout is not None:
            locker.stdout.close()
        locker.wait(timeout=5.0)


def test_cli_dispatch_and_version(monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]):
    assert isinstance(__version__, str)
    assert _normalize_argv([], default_to_games=True) == ["games"]
    assert _normalize_argv(["--json"], default_to_games=True) == ["games", "--json"]
    assert _normalize_argv(["devices", "--json"], default_to_games=True) == ["devices", "--json"]

    monkeypatch.setattr("opencrafter.cli.discover", lambda: [])
    rc = cli_main(["--json"])
    assert rc == 0
    assert json.loads(capsys.readouterr().out) == []

    captured: dict[str, Any] = {}
    monkeypatch.setattr(
        "opencrafter.replay.encode_recordings",
        lambda inputs, output, **kwargs: captured.update(inputs=inputs, output=output, **kwargs) or Path(output),
    )
    rc = cli_main(["encode", "a.mcrec", "b.mcrec", "--output", "/tmp/out", "--workers", "3", "--gpu", "cpu", "--force"])
    assert rc == 0
    assert captured["inputs"] == ["a.mcrec", "b.mcrec"]
    assert captured["output"] == "/tmp/out"
    assert captured["config"].gpu == "cpu"
    assert captured["options"].workers == 3 and captured["options"].force is True


# ---------------------------------------------------------------------------
# Regression tests for Client sync poll(0.0), auth socket leak, discovery, FrameReader
# ---------------------------------------------------------------------------


def test_sync_client_poll_zero_drains_buffered_and_socket_messages(tmp_path: Path):
    sock_path = tmp_path / "sync-poll.sock"
    srv = _MockGameServer(tcp=False)
    srv.bind_unix(sock_path)
    srv.start()
    try:
        with Client(srv.endpoint, background=False, timeout=3.0) as client:
            events: list[Any] = []
            client.on("ping", lambda data: events.append(data))

            # Queue an event + async reply, wait briefly so bytes reach the kernel buffer,
            # then verify poll(0.0) drains them immediately instead of being a no-op.
            fut = client.call_async("emit.event", name="ping", data={"n": 1})
            deadline = time.monotonic() + 2.0
            while not fut.done() and time.monotonic() < deadline:
                client.poll(0.0)
                if not fut.done():
                    time.sleep(0.005)
            assert fut.done() and fut.result() is True
            assert events == [{"n": 1}]

            # Also verify already-buffered bytes inside Inbox._buffer are drained by poll(0.0).
            extra = frame_message({"event": "ping", "data": {"n": 2}}) + frame_message({"event": "ping", "data": {"n": 3}})
            client._inbox._buffer[: len(extra)] = extra
            client._inbox._start = 0
            client._inbox._end = len(extra)
            client.poll(0.0)
            assert events == [{"n": 1}, {"n": 2}, {"n": 3}]

            # Sending on a closed client raises ConnectionClosed directly and leaves _pending clean.
            client.close()
            with pytest.raises(ConnectionClosed):
                client.call("echo", x=1)
            assert client._pending == {}
    finally:
        srv.close()


def test_client_authenticate_closes_socket_and_error_messages(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    srv = _MockGameServer(tcp=True, expected_token="tok")
    srv.start()
    try:
        # Missing token error references current Connection tab UI
        with pytest.raises(ConnectionError, match="/opencrafter -> Connection tab -> Copy Token"):
            Client(srv.endpoint, token=None, connect_timeout=1.0)
    finally:
        srv.close()

    # If sendall raises OSError inside _authenticate(), the socket must be closed.
    closed_flag = {"closed": False}

    class _FailingSock:
        def sendall(self, data: bytes) -> None:
            raise OSError("broken pipe")

        def close(self) -> None:
            closed_flag["closed"] = True

    c = Client.__new__(Client)
    c._sock = _FailingSock()  # type: ignore[assignment]
    with pytest.raises(OSError, match="broken pipe"):
        c._authenticate("tok")
    assert closed_flag["closed"] is True

    # Discovery not-found message references current Connection tab UI
    empty_dir = tmp_path / "empty-disc"
    empty_dir.mkdir()
    monkeypatch.setenv("OPENCRAFTER_DISCOVERY_DIR", str(empty_dir))
    monkeypatch.delenv("OPENCRAFTER_ENDPOINT", raising=False)
    monkeypatch.delenv("OPENCRAFTER_SOCKET", raising=False)
    monkeypatch.delenv("OPENCRAFTER_INSTANCE", raising=False)
    monkeypatch.setattr("opencrafter.discovery.discovery_dirs", lambda: [str(empty_dir)])
    with pytest.raises(ConnectionError, match="/opencrafter -> Connection tab"):
        resolve()


def test_discovery_ignores_malformed_and_non_dict_json(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    from opencrafter.discovery import _read_game

    for name, content in (
        ("list.json", "[]"),
        ("num.json", "42"),
        ("null_fields.json", json.dumps({"instance": None, "endpoint": "unix:/tmp/x", "started_ms": 1, "game_dir": "/tmp"})),
        ("missing_started.json", json.dumps({"instance": "a", "endpoint": "unix:/tmp/x", "game_dir": "/tmp"})),
        ("bool_started.json", json.dumps({"instance": "a", "endpoint": "unix:/tmp/x", "started_ms": True, "game_dir": "/tmp"})),
        ("bad_pid.json", json.dumps({"instance": "a", "endpoint": "unix:/tmp/x", "started_ms": 1, "game_dir": "/tmp", "pid": "nope"})),
    ):
        p = tmp_path / name
        p.write_text(content, encoding="utf-8")
        assert _read_game(str(p)) is None

    monkeypatch.setattr("opencrafter.discovery.discovery_dirs", lambda: [str(tmp_path)])
    assert discover() == []


def test_frame_reader_closed_writer_pid_and_torn_dtype(tmp_path: Path):
    ring_path = tmp_path / "ring.bin"
    rgb = np.zeros((2, 2, 3), dtype=np.uint8)
    _write_synthetic_ring(ring_path, frames=[(1, 0, 0, {"rgb": rgb}, {})])

    reader = FrameReader(str(ring_path))
    assert reader.writer_pid == os.getpid()

    # Torn/invalid dtype string in stream table must return None (trigger retry), not raise ValueError.
    mapping = reader._map
    assert mapping is not None
    mapping.load_layout()
    base = mapping.slot_base(1)
    # Write an invalid dtype string "zzzz" into stream 0 entry directly on disk and remap.
    raw = bytearray(ring_path.read_bytes())
    entry = base + S_STREAM_TABLE
    raw[entry + E_DTYPE : entry + E_DTYPE + 4] = b"zzzz"
    ring_path.write_bytes(raw)
    reader.close()

    with pytest.raises(ValueError, match="FrameReader is closed"):
        _ = reader.writer_pid

    with FrameReader(str(ring_path)) as reader2:
        assert reader2._map is not None
        reader2._map.load_layout()
        assert reader2._stream_table(reader2._map, base) is None
