from __future__ import annotations

import json
import threading
import time
import unittest
from typing import Any

from tools.lab.bridge_server import (
    BridgeCommandTimeout,
    BridgeDisconnected,
    BridgeNotConnected,
    LocalBridgeServer,
)
from tools.lab.redaction import Redactor
from tools.lab.tests.ws_test_client import WsTestClient


class BridgeServerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.pair_code = "PAIR-CODE-SECRET-42"
        self.redactor = Redactor()
        self.server = LocalBridgeServer(
            pair_code=self.pair_code,
            host="127.0.0.1",
            port=0,
            redactor=self.redactor,
            command_timeout=1.0,
        )
        self.server.start()
        self.addCleanup(self.server.stop)
        self.clients: list[WsTestClient] = []
        self.addCleanup(self._close_clients)

    def _close_clients(self) -> None:
        for client in self.clients:
            client.close()

    def _client(self) -> WsTestClient:
        client = WsTestClient("127.0.0.1", self.server.port)
        self.clients.append(client)
        return client

    def _pair(self, *, code: str | None = None, device_id: str = "DEVICE-ID-SECRET-42") -> WsTestClient:
        client = self._client()
        client.send_json(
            {
                "t": "hello",
                "deviceId": device_id,
                "deviceModel": "Test Phone",
                "android": "15",
                "appVersion": "0.1.9-rd-debug",
                "code": self.pair_code if code is None else code,
                "lastSeq": 3,
                "baseSha256": "",
            }
        )
        welcome = client.recv_json(timeout=2)
        self.assertEqual("welcome", welcome.get("t"))
        self.assertTrue(welcome.get("ok"))
        self.assertTrue(self.server.wait_connected(2.0))
        return client

    def _command_in_thread(self, name: str, args: dict[str, Any] | None = None, timeout: float = 2.0) -> tuple[threading.Thread, dict[str, Any]]:
        box: dict[str, Any] = {}

        def run() -> None:
            try:
                box["result"] = self.server.command(name, args or {}, timeout=timeout)
            except BaseException as error:  # noqa: BLE001
                box["error"] = error

        thread = threading.Thread(target=run, daemon=True)
        thread.start()
        return thread, box

    def test_server_only_binds_loopback_and_requires_pair_code(self) -> None:
        with self.assertRaises(ValueError):
            LocalBridgeServer(pair_code="secret", host="0.0.0.0")
        with self.assertRaises(ValueError):
            LocalBridgeServer(pair_code="", host="127.0.0.1")
        with self.assertRaises(ValueError):
            LocalBridgeServer(pair_code="abc", host="127.0.0.1")
        with self.assertRaises(ValueError):
            LocalBridgeServer(pair_code="secret", host="127.0.0.1", port=70000)

    def test_command_without_connected_client_raises(self) -> None:
        with self.assertRaises(BridgeNotConnected):
            self.server.command("ping", {})

    def test_pair_rejects_wrong_code_without_logging_it(self) -> None:
        client = self._client()
        client.send_json(
            {
                "t": "hello",
                "deviceId": "DEVICE-ID-SECRET-42",
                "android": "15",
                "appVersion": "0.1.9-rd-debug",
                "code": "WRONG-CODE-SECRET-99",
            }
        )
        welcome = client.recv_json(timeout=2)
        self.assertFalse(welcome.get("ok"))
        self.assertEqual("invalid_pair_code", welcome.get("error"))
        self.assertFalse(self.server.wait_connected(0.2))
        code, _reason = client.wait_close(timeout=2)
        self.assertEqual(1008, code)
        serialized = json.dumps(self.server.events_snapshot(), ensure_ascii=False)
        self.assertNotIn("WRONG-CODE-SECRET-99", serialized)
        self.assertNotIn(self.pair_code, serialized)
        self.assertNotIn("DEVICE-ID-SECRET-42", serialized)

    def test_ping_websocket_frame_gets_pong(self) -> None:
        client = self._client()
        client.send_ping(b"hello-ping")
        _fin, opcode, payload = client.recv_frame(timeout=2)
        self.assertEqual(0xA, opcode)
        self.assertEqual(b"hello-ping", payload)

    def test_pair_and_command_roundtrip_with_structured_data(self) -> None:
        client = self._pair()
        thread, box = self._command_in_thread("get_session_snapshot")
        command = client.recv_json(timeout=2)
        self.assertEqual("cmd", command.get("t"))
        self.assertEqual("get_session_snapshot", command.get("name"))
        self.assertEqual({}, command.get("args"))
        client.send_json(
            {
                "t": "cmd.result",
                "id": command["id"],
                "ok": True,
                "detail": "structured",
                "data": {"connected": True, "framesSent": 12},
            }
        )
        thread.join(2)
        self.assertNotIn("error", box)
        self.assertEqual(
            {"ok": True, "detail": "structured", "data": {"connected": True, "framesSent": 12}},
            box["result"],
        )

    def test_command_result_code_is_forwarded_optional(self) -> None:
        client = self._pair()
        thread, box = self._command_in_thread("start_connection", {"audio": False})
        command = client.recv_json(timeout=2)
        self.assertEqual({"audio": False}, command.get("args"))
        client.send_json(
            {
                "t": "cmd.result",
                "id": command["id"],
                "ok": False,
                "detail": "CarWith missing",
                "code": "CARWITH_UNAVAILABLE",
            }
        )
        thread.join(2)
        self.assertEqual("CARWITH_UNAVAILABLE", box["result"]["code"])
        self.assertNotIn("data", box["result"])

    def test_command_timeout_raises_and_late_reply_is_ignored(self) -> None:
        client = self._pair()
        thread, box = self._command_in_thread("slow_command", timeout=0.15)
        command = client.recv_json(timeout=2)
        thread.join(2)
        self.assertIsInstance(box.get("error"), BridgeCommandTimeout)
        client.send_json({"t": "cmd.result", "id": command["id"], "ok": True, "detail": "late"})
        # A subsequent command still completes normally.
        thread2, box2 = self._command_in_thread("ping")
        command2 = client.recv_json(timeout=2)
        client.send_json({"t": "cmd.result", "id": command2["id"], "ok": True, "detail": "pong"})
        thread2.join(2)
        self.assertEqual("pong", box2["result"]["detail"])

    def test_disconnect_fails_pending_command(self) -> None:
        client = self._pair()
        thread, box = self._command_in_thread("get_state", timeout=2.0)
        client.recv_json(timeout=2)
        client.send_close(1000, "bye")
        client.wait_close(timeout=2)
        thread.join(3)
        self.assertIsInstance(box.get("error"), BridgeDisconnected)
        self.assertFalse(self.server.wait_connected(0.3))

    def test_log_batch_is_redacted_before_storage(self) -> None:
        client = self._pair(device_id="DEVICE-ID-SECRET-42")
        client.send_json(
            {
                "t": "log.batch",
                "lines": [
                    {"seq": 1, "text": f"BRIDGE: code={self.pair_code} deviceId=DEVICE-ID-SECRET-42"},
                    {"seq": 2, "text": "WIFI: ssid=HomeSecretWiFi password=hunter2 mac=AA:BB:CC:DD:EE:FF ip=192.168.1.20"},
                ],
            }
        )
        deadline = time.monotonic() + 2
        while self.server.log_count() < 2 and time.monotonic() < deadline:
            time.sleep(0.01)
        logs = self.server.logs_since(0)
        self.assertEqual(2, len(logs))
        text = json.dumps(logs, ensure_ascii=False)
        for secret in (self.pair_code, "DEVICE-ID-SECRET-42", "HomeSecretWiFi", "hunter2", "AA:BB:CC:DD:EE:FF", "192.168.1.20"):
            self.assertNotIn(secret, text)
        self.assertIn("<redacted>", text)
        self.assertIn("<ssid>", text)
        info = self.server.device_info()
        self.assertEqual("0.1.9-rd-debug", info["appVersion"])
        self.assertNotIn("deviceId", info)
        self.assertNotIn("DEVICE-ID-SECRET-42", json.dumps(info))

    def test_new_valid_pair_replaces_old_connection(self) -> None:
        first = self._pair()
        second = self._pair(device_id="DEVICE-ID-SECRET-43")
        self.assertTrue(self.server.wait_connected(1.0))
        # The old client is closed; the new one receives commands.
        thread, box = self._command_in_thread("ping")
        command = second.recv_json(timeout=2)
        second.send_json({"t": "cmd.result", "id": command["id"], "ok": True, "detail": "pong-second"})
        thread.join(2)
        self.assertEqual("pong-second", box["result"]["detail"])
        first.close()


if __name__ == "__main__":
    unittest.main()
