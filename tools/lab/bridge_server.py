"""Loopback WebSocket bridge server for the mcarplay remote-debug APK (P0).

The phone is an outbound WebSocket client. On a USB-attached device the server
is exposed with ``adb reverse tcp:<port> tcp:<port>`` so the remote APK can
connect to ``ws://127.0.0.1:<port>``. This module uses only the Python standard
library and is intentionally limited to the local lab boundary:

* bind loopback only;
* verify the pairing code with ``hmac.compare_digest`` and never log it;
* exchange ``hello/welcome``, ``cmd/cmd.result`` (including optional ``code`` and
  ``data`` from bridge protocol v2), ``log.batch`` and WebSocket ping/pong;
* redact logs before they enter memory or evidence.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import threading
import time
from collections import deque
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any

from .redaction import Redactor

_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_MAX_HEADER_BYTES = 16 * 1024
_MAX_MESSAGE_BYTES = 16 * 1024 * 1024
_LOOPBACK_HOSTS = {"127.0.0.1", "localhost", "::1"}


class BridgeError(RuntimeError):
    """Base error for the local bridge server."""


class BridgeNotConnected(BridgeError):
    """No paired remote bridge client is currently connected."""


class BridgeDisconnected(BridgeError):
    """The paired client disconnected before replying."""


class BridgeCommandTimeout(BridgeError):
    """The bridge command did not complete before its deadline."""


@dataclass(frozen=True)
class BridgeCommandResult:
    ok: bool
    detail: str = ""
    code: str | None = None
    data: dict[str, Any] | None = None

    def to_dict(self) -> dict[str, Any]:
        result: dict[str, Any] = {"ok": self.ok, "detail": self.detail}
        if self.code is not None:
            result["code"] = self.code
        if self.data is not None:
            result["data"] = self.data
        return result


class _WsProtocolError(Exception):
    def __init__(self, code: int, reason: str) -> None:
        super().__init__(reason)
        self.code = code
        self.reason = reason


class _Connection:
    def __init__(self, server: "LocalBridgeServer", reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self.server = server
        self.reader = reader
        self.writer = writer
        self.paired = False
        self.closed = False
        self._close_sent = False
        self._send_lock = asyncio.Lock()
        self.pending: dict[str, asyncio.Future[dict[str, Any]]] = {}

    async def send_frame(self, opcode: int, payload: bytes = b"") -> None:
        if self.closed:
            raise ConnectionError("bridge connection is closed")
        length = len(payload)
        header = bytearray([0x80 | (opcode & 0x0F)])
        if length < 126:
            header.append(length)
        elif length <= 0xFFFF:
            header.append(126)
            header.extend(length.to_bytes(2, "big"))
        else:
            header.append(127)
            header.extend(length.to_bytes(8, "big"))
        async with self._send_lock:
            if self.closed:
                raise ConnectionError("bridge connection is closed")
            self.writer.write(bytes(header) + payload)
            await self.writer.drain()

    async def send_json(self, value: dict[str, Any]) -> None:
        data = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        await self.send_frame(0x1, data)

    async def send_close(self, code: int = 1000, reason: str = "") -> None:
        if self._close_sent or self.closed:
            return
        self._close_sent = True
        try:
            payload = int(code).to_bytes(2, "big") + reason.encode("utf-8")[:123]
            await self.send_frame(0x8, payload)
        except Exception:
            pass

    def fail_pending(self, error: BridgeError | None = None) -> None:
        pending = list(self.pending.values())
        self.pending.clear()
        for future in pending:
            if not future.done():
                future.set_exception(error or BridgeDisconnected("bridge connection closed"))

    def close_now(self, error: BridgeError | None = None) -> None:
        if not self.closed:
            self.closed = True
            self.fail_pending(error)
        try:
            self.writer.close()
        except Exception:
            pass


class LocalBridgeServer:
    """Synchronous facade over a threaded asyncio WebSocket server."""

    def __init__(
        self,
        *,
        pair_code: str,
        host: str = "127.0.0.1",
        port: int = 8787,
        redactor: Redactor | None = None,
        command_timeout: float = 15.0,
        log_capacity: int = 5000,
        event_capacity: int = 500,
    ) -> None:
        if not isinstance(pair_code, str) or len(pair_code) < 4:
            raise ValueError("pair_code must be a string of at least 4 characters")
        if host not in _LOOPBACK_HOSTS:
            raise ValueError("lab bridge server must bind to a loopback host")
        if not isinstance(port, int) or port < 0 or port > 65535:
            raise ValueError("port must be 0..65535")
        if command_timeout <= 0:
            raise ValueError("command_timeout must be positive")
        self.host = host
        self._configured_port = port
        self._pair_code = pair_code
        self._command_timeout = float(command_timeout)
        self._redactor = redactor or Redactor()
        self._redactor.add_secret(pair_code)
        self._logs: deque[dict[str, Any]] = deque(maxlen=max(1, int(log_capacity)))
        self._events: deque[dict[str, Any]] = deque(maxlen=max(1, int(event_capacity)))
        self._log_lock = threading.Lock()
        self._event_lock = threading.Lock()
        self._lifecycle_lock = threading.Lock()
        self._connected_event = threading.Event()
        self._ready = threading.Event()
        self._loop: asyncio.AbstractEventLoop | None = None
        self._thread: threading.Thread | None = None
        self._server: asyncio.AbstractServer | None = None
        self._start_error: BaseException | None = None
        self._connections: set[_Connection] = set()
        self._active_conn: _Connection | None = None
        self._command_seq = 0
        self._device_info: dict[str, Any] = {}
        self._phone_status = ""
        self._log_file_bytes = 0

    # ---- lifecycle -----------------------------------------------------
    def start(self) -> "LocalBridgeServer":
        with self._lifecycle_lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._ready.clear()
            self._start_error = None
            self._thread = threading.Thread(target=self._run_loop, name="lab-bridge-server", daemon=True)
            self._thread.start()
        if not self._ready.wait(timeout=10):
            raise BridgeError("bridge server did not start in time")
        if self._start_error is not None:
            error = self._start_error
            self._start_error = None
            if isinstance(error, OSError):
                raise BridgeError(f"bridge server bind failed on {self.host}:{self._configured_port}: {error.strerror or error}")
            raise BridgeError(f"bridge server failed to start: {error}")
        self._record("server_started", {"host": self.host, "port": self.port})
        return self

    def stop(self) -> None:
        with self._lifecycle_lock:
            loop = self._loop
            thread = self._thread
            self._loop = None
            self._thread = None
        self._connected_event.clear()
        if loop is None:
            return
        if loop.is_running():
            try:
                future = asyncio.run_coroutine_threadsafe(self._shutdown_async(), loop)
                future.result(timeout=3)
            except Exception:
                pass
            try:
                loop.call_soon_threadsafe(loop.stop)
            except Exception:
                pass
        if thread is not None:
            thread.join(timeout=5)
        self._record("server_stopped", {})

    def __enter__(self) -> "LocalBridgeServer":
        return self.start()

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.stop()

    def _run_loop(self) -> None:
        loop = asyncio.new_event_loop()
        self._loop = loop
        asyncio.set_event_loop(loop)
        try:
            loop.run_until_complete(self._start_async())
            self._ready.set()
            loop.run_forever()
        except BaseException as error:  # noqa: BLE001 - surface bind/start failures to start()
            self._start_error = error
            self._ready.set()
        finally:
            try:
                tasks = [task for task in asyncio.all_tasks(loop) if not task.done()]
                for task in tasks:
                    task.cancel()
                if tasks:
                    loop.run_until_complete(asyncio.gather(*tasks, return_exceptions=True))
            except Exception:
                pass
            try:
                loop.close()
            except Exception:
                pass

    async def _start_async(self) -> None:
        self._server = await asyncio.start_server(self._handle_client, self.host, self._configured_port)
        sockets = self._server.sockets or []
        if not sockets:
            raise BridgeError("bridge server did not obtain a TCP port")
        self._actual_port = int(sockets[0].getsockname()[1])

    async def _shutdown_async(self) -> None:
        self._connected_event.clear()
        for conn in list(self._connections):
            await self._protocol_close(conn, 1001, "server stopping")
        if self._active_conn is not None:
            self._active_conn = None
        if self._server is not None:
            self._server.close()
            try:
                await self._server.wait_closed()
            except Exception:
                pass
            self._server = None

    # ---- sync facade ---------------------------------------------------
    @property
    def port(self) -> int:
        return int(getattr(self, "_actual_port", self._configured_port))

    @property
    def client_connected(self) -> bool:
        return self._connected_event.is_set()

    def wait_connected(self, timeout: float) -> bool:
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            if self._connected_event.is_set():
                return True
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            self._connected_event.wait(timeout=min(0.1, remaining))

    def command(self, name: str, args: dict[str, Any] | None = None, timeout: float | None = None) -> dict[str, Any]:
        if not isinstance(name, str) or not name:
            raise ValueError("command name must be a non-empty string")
        if args is not None and not isinstance(args, dict):
            raise ValueError("command args must be a JSON object")
        effective_timeout = self._command_timeout if timeout is None else float(timeout)
        if effective_timeout <= 0:
            raise ValueError("command timeout must be positive")
        loop = self._loop
        if loop is None or not loop.is_running():
            raise BridgeNotConnected("bridge server is not running")
        try:
            future = asyncio.run_coroutine_threadsafe(self._command_async(name, args or {}, effective_timeout), loop)
        except Exception as error:
            raise BridgeNotConnected("bridge server is not running") from error
        try:
            return future.result(timeout=effective_timeout + 5.0)
        except TimeoutError as error:
            future.cancel()
            raise BridgeCommandTimeout(f"bridge command '{name}' timed out after {effective_timeout:.1f}s") from error

    def logs_since(self, index: int = 0) -> list[dict[str, Any]]:
        with self._log_lock:
            items = list(self._logs)
        if index <= 0:
            return items
        return items[index:]

    def log_count(self) -> int:
        with self._log_lock:
            return len(self._logs)

    def events_snapshot(self) -> list[dict[str, Any]]:
        with self._event_lock:
            return list(self._events)

    def device_info(self) -> dict[str, Any]:
        return dict(self._device_info)

    @property
    def phone_status(self) -> str:
        return self._phone_status

    def _record(self, kind: str, data: dict[str, Any] | None = None) -> None:
        record = self._redactor.redact_obj(
            {
                "at": datetime.now(timezone.utc).isoformat(),
                "kind": kind,
                "data": data or {},
            }
        )
        with self._event_lock:
            self._events.append(record)

    # ---- connection handling ------------------------------------------
    async def _handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        conn = _Connection(self, reader, writer)
        self._connections.add(conn)
        try:
            if not await self._handshake(conn):
                return
            await self._read_loop(conn)
        except _WsProtocolError as error:
            await self._protocol_close(conn, error.code, error.reason)
        except (asyncio.IncompleteReadError, ConnectionError, OSError):
            pass
        except Exception as error:  # noqa: BLE001 - never kill the server loop on one peer
            self._record("connection_error", {"error": type(error).__name__})
        finally:
            if conn in self._connections:
                self._connections.discard(conn)
            if self._active_conn is conn:
                self._active_conn = None
                self._connected_event.clear()
                self._record("disconnected", {})
            conn.close_now()
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def _handshake(self, conn: _Connection) -> bool:
        try:
            request_line = await asyncio.wait_for(conn.reader.readline(), timeout=10)
        except (asyncio.TimeoutError, ConnectionError, OSError):
            return False
        if not request_line:
            return False
        total = len(request_line)
        if total > _MAX_HEADER_BYTES:
            await self._http_response(conn, 431, "headers too large")
            return False
        headers: dict[str, str] = {}
        while True:
            line = await asyncio.wait_for(conn.reader.readline(), timeout=10)
            if not line:
                return False
            total += len(line)
            if total > _MAX_HEADER_BYTES:
                await self._http_response(conn, 431, "headers too large")
                return False
            if line in (b"\r\n", b"\n"):
                break
            text = line.decode("latin1").rstrip("\r\n")
            if ":" in text:
                key, value = text.split(":", 1)
                headers[key.strip().lower()] = value.strip()
        parts = request_line.decode("latin1").split()
        if len(parts) < 2 or parts[0] != "GET":
            await self._http_response(conn, 405, "GET required")
            return False
        key = headers.get("sec-websocket-key", "")
        upgrade = headers.get("upgrade", "").lower()
        if not key or upgrade != "websocket":
            await self._http_response(conn, 426, "WebSocket upgrade required")
            return False
        accept = base64.b64encode(hashlib.sha1((key + _WS_GUID).encode("ascii")).digest()).decode("ascii")
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
        ).encode("ascii")
        conn.writer.write(response)
        await conn.writer.drain()
        return True

    async def _http_response(self, conn: _Connection, status: int, message: str) -> None:
        body = message.encode("utf-8")
        payload = (
            f"HTTP/1.1 {status} {message}\r\n"
            "Content-Type: text/plain; charset=utf-8\r\n"
            f"Content-Length: {len(body)}\r\n"
            "Connection: close\r\n\r\n"
        ).encode("ascii") + body
        try:
            conn.writer.write(payload)
            await conn.writer.drain()
        except Exception:
            pass
        conn.close_now()

    async def _read_loop(self, conn: _Connection) -> None:
        fragments: list[bytes] | None = None
        frag_opcode: int | None = None
        frag_size = 0
        while not conn.closed:
            frame = await self._read_frame(conn)
            if frame is None:
                break
            fin, opcode, payload = frame
            if opcode == 0x8:
                await self._handle_close(conn, payload)
                break
            if opcode == 0x9:
                await conn.send_frame(0xA, payload)
                continue
            if opcode == 0xA:
                continue
            if opcode == 0x1:
                if fragments is not None:
                    raise _WsProtocolError(1002, "unexpected text frame")
                if fin:
                    await self._handle_text(conn, payload)
                else:
                    fragments = [payload]
                    frag_opcode = 0x1
                    frag_size = len(payload)
                    if frag_size > _MAX_MESSAGE_BYTES:
                        raise _WsProtocolError(1009, "message too large")
            elif opcode == 0x0:
                if fragments is None or frag_opcode is None:
                    raise _WsProtocolError(1002, "unexpected continuation frame")
                fragments.append(payload)
                frag_size += len(payload)
                if frag_size > _MAX_MESSAGE_BYTES:
                    raise _WsProtocolError(1009, "message too large")
                if fin:
                    data = b"".join(fragments)
                    fragments = None
                    frag_opcode = None
                    await self._handle_text(conn, data)
            elif opcode == 0x2:
                raise _WsProtocolError(1003, "binary frames unsupported")
            else:
                raise _WsProtocolError(1002, "unsupported opcode")

    async def _read_frame(self, conn: _Connection) -> tuple[bool, int, bytes] | None:
        try:
            head = await conn.reader.readexactly(2)
        except (asyncio.IncompleteReadError, ConnectionError, OSError):
            return None
        first, second = head[0], head[1]
        fin = bool(first & 0x80)
        if first & 0x70:
            raise _WsProtocolError(1002, "reserved bits set")
        opcode = first & 0x0F
        masked = bool(second & 0x80)
        length = second & 0x7F
        try:
            if length == 126:
                length = int.from_bytes(await conn.reader.readexactly(2), "big")
            elif length == 127:
                length = int.from_bytes(await conn.reader.readexactly(8), "big")
        except (asyncio.IncompleteReadError, ConnectionError, OSError):
            return None
        if opcode >= 0x8 and (not fin or length > 125):
            raise _WsProtocolError(1002, "invalid control frame")
        if length > _MAX_MESSAGE_BYTES:
            raise _WsProtocolError(1009, "message too large")
        if not masked:
            raise _WsProtocolError(1002, "client frames must be masked")
        try:
            mask = await conn.reader.readexactly(4)
            data = bytearray(await conn.reader.readexactly(length))
        except (asyncio.IncompleteReadError, ConnectionError, OSError):
            return None
        for index in range(length):
            data[index] ^= mask[index & 3]
        return fin, opcode, bytes(data)

    async def _handle_close(self, conn: _Connection, payload: bytes) -> None:
        code = 1000
        reason = ""
        if len(payload) >= 2:
            code = int.from_bytes(payload[:2], "big")
            reason = payload[2:].decode("utf-8", errors="replace")[:80]
        await conn.send_close(code, reason)
        conn.close_now()

    async def _handle_text(self, conn: _Connection, payload: bytes) -> None:
        try:
            text = payload.decode("utf-8")
        except UnicodeDecodeError as error:
            raise _WsProtocolError(1007, "invalid utf-8") from error
        try:
            message = json.loads(text)
        except json.JSONDecodeError:
            self._record("invalid_json", {"bytes": len(payload)})
            return
        if not isinstance(message, dict):
            self._record("invalid_message", {})
            return
        await self._on_message(conn, message)

    async def _on_message(self, conn: _Connection, message: dict[str, Any]) -> None:
        kind = message.get("t")
        if not conn.paired:
            if kind == "hello":
                await self._handle_hello(conn, message)
            else:
                self._record("hello_required", {})
                await conn.send_json({"t": "welcome", "ok": False, "error": "hello_required"})
                await self._protocol_close(conn, 1008, "hello required")
            return
        if kind == "cmd.result":
            self._handle_cmd_result(conn, message)
        elif kind == "log.batch":
            self._handle_log_batch(message)
        elif kind == "hello":
            await conn.send_json({"t": "welcome", "ok": True, "pairedAt": int(time.time() * 1000)})
        elif kind == "log_file.data":
            self._log_file_bytes += int(message.get("rawSize") or 0) if isinstance(message.get("rawSize"), int) else 0
            self._record("log_file_data", {"rawSize": self._log_file_bytes})
        elif kind == "status":
            state = message.get("state")
            self._phone_status = self._redactor.redact_text(str(state or ""))[:200]
        elif kind in ("pong", "log.sync"):
            return
        # Unknown message types are ignored for forward compatibility.

    async def _handle_hello(self, conn: _Connection, message: dict[str, Any]) -> None:
        code = message.get("code")
        if not isinstance(code, str):
            code = ""
        expected = self._pair_code
        if not hmac.compare_digest(code.encode("utf-8"), expected.encode("utf-8")):
            self._record("pair_rejected", {})
            await conn.send_json({"t": "welcome", "ok": False, "error": "invalid_pair_code"})
            await self._protocol_close(conn, 1008, "invalid pair code")
            return
        device_id = message.get("deviceId")
        if isinstance(device_id, str):
            self._redactor.add_secret(device_id)
        info = {
            "android": str(message.get("android") or "")[:64],
            "appVersion": str(message.get("appVersion") or "")[:64],
            "lastSeq": message.get("lastSeq") if isinstance(message.get("lastSeq"), int) else 0,
        }
        await conn.send_json({"t": "welcome", "ok": True, "pairedAt": int(time.time() * 1000)})
        old = self._active_conn
        if old is not None and old is not conn:
            await self._protocol_close(old, 1000, "replaced")
        conn.paired = True
        self._active_conn = conn
        self._device_info = info
        self._connected_event.set()
        self._record("paired", info)

    def _handle_cmd_result(self, conn: _Connection, message: dict[str, Any]) -> None:
        command_id = message.get("id")
        if not isinstance(command_id, str):
            return
        future = conn.pending.pop(command_id, None)
        if future is None or future.done():
            return
        result: dict[str, Any] = {"ok": bool(message.get("ok"))}
        if "detail" in message:
            result["detail"] = "" if message.get("detail") is None else str(message.get("detail"))
        if "code" in message and message.get("code") is not None:
            result["code"] = str(message.get("code"))
        data = message.get("data")
        if isinstance(data, dict):
            result["data"] = data
        future.set_result(result)

    def _handle_log_batch(self, message: dict[str, Any]) -> None:
        lines = message.get("lines")
        if not isinstance(lines, list):
            return
        safe_lines: list[dict[str, Any]] = []
        for line in lines[:2000]:
            if not isinstance(line, dict):
                continue
            seq = line.get("seq")
            if not isinstance(seq, int):
                try:
                    seq = int(seq)
                except (TypeError, ValueError):
                    seq = 0
            text = line.get("text")
            text = text if isinstance(text, str) else str(text)
            safe_lines.append({"seq": seq, "text": self._redactor.redact_text(text)})
        if not safe_lines:
            return
        with self._log_lock:
            self._logs.extend(safe_lines)

    async def _command_async(self, name: str, args: dict[str, Any], timeout: float) -> dict[str, Any]:
        loop = asyncio.get_running_loop()
        conn = self._active_conn
        if conn is None or conn.closed or not conn.paired or not self._connected_event.is_set():
            raise BridgeNotConnected("no paired bridge client is connected")
        self._command_seq += 1
        command_id = f"lab-{self._command_seq}"
        future: asyncio.Future[dict[str, Any]] = loop.create_future()
        conn.pending[command_id] = future
        started = time.monotonic()
        try:
            try:
                await conn.send_json({"t": "cmd", "id": command_id, "name": name, "args": args})
            except Exception as error:
                raise BridgeDisconnected("failed to send command to bridge client") from error
            try:
                result = await asyncio.wait_for(future, timeout=timeout)
            except asyncio.TimeoutError as error:
                self._record("command_timeout", {"name": name, "id": command_id, "timeoutMs": int(timeout * 1000)})
                raise BridgeCommandTimeout(f"bridge command '{name}' timed out after {timeout:.1f}s") from error
            except BridgeDisconnected:
                self._record("command_disconnected", {"name": name, "id": command_id})
                raise
            self._record(
                "command_result",
                {
                    "name": name,
                    "id": command_id,
                    "ok": bool(result.get("ok")),
                    "code": result.get("code"),
                    "durationMs": int((time.monotonic() - started) * 1000),
                },
            )
            return result
        finally:
            conn.pending.pop(command_id, None)

    async def _protocol_close(self, conn: _Connection, code: int, reason: str) -> None:
        await conn.send_close(code, reason)
        conn.close_now(BridgeDisconnected(f"bridge closed: {reason}"))
