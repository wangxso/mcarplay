"""Tiny stdlib RFC6455 test client used by bridge server tests."""

from __future__ import annotations

import base64
import json
import os
import socket
import time
from typing import Any


class WsClosed(Exception):
    def __init__(self, code: int | None, reason: str) -> None:
        super().__init__(f"closed code={code} reason={reason}")
        self.code = code
        self.reason = reason


class WsTestClient:
    def __init__(self, host: str, port: int, path: str = "/", timeout: float = 5.0) -> None:
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        request = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}:{port}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        ).encode("ascii")
        self.sock.sendall(request)
        header = b""
        while b"\r\n\r\n" not in header:
            chunk = self.sock.recv(1)
            if not chunk:
                raise ConnectionError("websocket handshake failed: connection closed")
            header += chunk
        first_line = header.split(b"\r\n", 1)[0].decode("ascii")
        if "101" not in first_line:
            raise ConnectionError(f"websocket handshake failed: {first_line}")

    def _send_frame(self, opcode: int, payload: bytes = b"") -> None:
        length = len(payload)
        first = 0x80 | (opcode & 0x0F)
        header = bytearray([first])
        if length < 126:
            header.append(0x80 | length)
        elif length <= 0xFFFF:
            header.append(0x80 | 126)
            header.extend(length.to_bytes(2, "big"))
        else:
            header.append(0x80 | 127)
            header.extend(length.to_bytes(8, "big"))
        mask = os.urandom(4)
        header.extend(mask)
        masked = bytes(byte ^ mask[index & 3] for index, byte in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def send_text(self, text: str) -> None:
        self._send_frame(0x1, text.encode("utf-8"))

    def send_json(self, value: Any) -> None:
        self.send_text(json.dumps(value, ensure_ascii=False, separators=(",", ":")))

    def send_ping(self, payload: bytes = b"ping") -> None:
        self._send_frame(0x9, payload)

    def send_close(self, code: int = 1000, reason: str = "") -> None:
        self._send_frame(0x8, int(code).to_bytes(2, "big") + reason.encode("utf-8"))

    def _read_exact(self, count: int) -> bytes:
        chunks = bytearray()
        while len(chunks) < count:
            chunk = self.sock.recv(count - len(chunks))
            if not chunk:
                raise ConnectionError("socket closed")
            chunks.extend(chunk)
        return bytes(chunks)

    def recv_frame(self, timeout: float | None = None) -> tuple[bool, int, bytes]:
        old_timeout = self.sock.gettimeout()
        if timeout is not None:
            self.sock.settimeout(timeout)
        try:
            head = self._read_exact(2)
            first, second = head[0], head[1]
            fin = bool(first & 0x80)
            opcode = first & 0x0F
            if second & 0x80:
                raise AssertionError("server frames must not be masked")
            length = second & 0x7F
            if length == 126:
                length = int.from_bytes(self._read_exact(2), "big")
            elif length == 127:
                length = int.from_bytes(self._read_exact(8), "big")
            payload = self._read_exact(length)
            return fin, opcode, payload
        finally:
            self.sock.settimeout(old_timeout)

    def recv_json(self, timeout: float = 5.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        while True:
            remaining = max(0.01, deadline - time.monotonic())
            try:
                _fin, opcode, payload = self.recv_frame(timeout=remaining)
            except socket.timeout as error:
                raise TimeoutError("timed out waiting for websocket JSON") from error
            if opcode == 0x9:
                self._send_frame(0xA, payload)
                continue
            if opcode == 0x8:
                code = int.from_bytes(payload[:2], "big") if len(payload) >= 2 else None
                reason = payload[2:].decode("utf-8", errors="replace") if len(payload) > 2 else ""
                raise WsClosed(code, reason)
            if opcode == 0x1:
                return json.loads(payload.decode("utf-8"))
            if opcode == 0xA:
                continue

    def wait_close(self, timeout: float = 2.0) -> tuple[int | None, str]:
        deadline = time.monotonic() + timeout
        while True:
            try:
                _fin, opcode, payload = self.recv_frame(timeout=max(0.01, deadline - time.monotonic()))
            except (ConnectionError, socket.timeout, OSError):
                return None, ""
            if opcode == 0x8:
                code = int.from_bytes(payload[:2], "big") if len(payload) >= 2 else None
                reason = payload[2:].decode("utf-8", errors="replace") if len(payload) > 2 else ""
                return code, reason

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass

    def __enter__(self) -> "WsTestClient":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()
