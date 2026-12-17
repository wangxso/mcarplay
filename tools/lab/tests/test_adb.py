from __future__ import annotations

import subprocess
import unittest
from typing import Any

from tools.lab.adb import (
    AdbClient,
    AdbDevice,
    AdbError,
    parse_devices,
    parse_resumed_activity,
)


def _completed(command: list[str], returncode: int = 0, stdout: str = "", stderr: str = "") -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(command, returncode, stdout, stderr)


class RecordingRunner:
    def __init__(self, handler: Any = None) -> None:
        self.calls: list[list[str]] = []
        self.handler = handler

    def __call__(self, command: list[str], *, timeout: float) -> subprocess.CompletedProcess[str]:
        self.calls.append(list(command))
        if self.handler is not None:
            return self.handler(list(command), timeout)
        return _completed(list(command))


class AdbTest(unittest.TestCase):
    def test_parse_devices_handles_header_and_states(self) -> None:
        output = """
* daemon not running; starting now at tcp:5037
* daemon started successfully
List of devices attached
192.168.1.5:5555\tdevice product:x model:y
emulator-5554\tunauthorized
ABC123\toffline
XYZ999\tno permissions (user in plugdev group)
"""
        devices = parse_devices(output)
        self.assertEqual(4, len(devices))
        self.assertEqual(["device", "unauthorized", "offline", "no permissions"], [d.state for d in devices])
        self.assertEqual({"state": "device"}, devices[0].public_dict())
        self.assertNotIn("192.168.1.5:5555", repr(devices[0]))
        self.assertEqual("192.168.1.5:5555", devices[0].serial)

    def test_parse_resumed_activity_handles_top_and_legacy_samples(self) -> None:
        top = (
            "ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
            "  topResumedActivity=ActivityRecord{12ab34 u0 com.mcarplay.app.rd/com.mcarplay.app.bridge.BridgeSetupActivity t42}\n"
        )
        self.assertEqual("com.mcarplay.app.rd/com.mcarplay.app.bridge.BridgeSetupActivity", parse_resumed_activity(top))
        legacy = "  mResumedActivity: ActivityRecord{deadbeef u0 com.mcarplay.app/.MainActivity t9}\n"
        self.assertEqual("com.mcarplay.app/.MainActivity", parse_resumed_activity(legacy))
        self.assertIsNone(parse_resumed_activity("no activity here"))

    def test_resolve_device_prefers_unique_ready_device_and_rejects_ambiguous(self) -> None:
        runner = RecordingRunner(lambda cmd, timeout: _completed(cmd, stdout="List of devices attached\nSER-A\tdevice\n"))
        client = AdbClient(adb_path="adb", runner=runner)
        self.assertEqual("SER-A", client.resolve_device())
        self.assertEqual(["adb", "devices"], runner.calls[0])

        unauthorized = RecordingRunner(
            lambda cmd, timeout: _completed(cmd, stdout="List of devices attached\nSER-A\tunauthorized\n")
        )
        client = AdbClient(adb_path="adb", runner=unauthorized)
        with self.assertRaises(AdbError) as caught:
            client.resolve_device()
        self.assertIn("unauthorized", str(caught.exception))
        self.assertNotIn("SER-A", str(caught.exception))

        multiple = RecordingRunner(
            lambda cmd, timeout: _completed(cmd, stdout="List of devices attached\nSER-A\tdevice\nSER-B\tdevice\n")
        )
        client = AdbClient(adb_path="adb", runner=multiple)
        with self.assertRaises(AdbError) as caught:
            client.resolve_device()
        self.assertIn("multiple", str(caught.exception))
        self.assertNotIn("SER-A", str(caught.exception))

    def test_explicit_serial_uses_get_state_fallback_without_leaking_serial(self) -> None:
        def handler(command: list[str], timeout: float) -> subprocess.CompletedProcess[str]:
            if command[-1] == "devices":
                return _completed(command, stdout="List of devices attached\n")
            return _completed(command, stdout="device\n")

        runner = RecordingRunner(handler)
        client = AdbClient(adb_path="adb", serial="SER-SECRET", runner=runner)
        self.assertEqual("SER-SECRET", client.resolve_device())
        self.assertEqual(["adb", "-s", "SER-SECRET", "get-state"], runner.calls[-1])

    def test_ensure_reverse_runs_and_verifies_list(self) -> None:
        def handler(command: list[str], timeout: float) -> subprocess.CompletedProcess[str]:
            if "--list" in command:
                return _completed(command, stdout="tcp:8787 tcp:8787\n")
            return _completed(command, stdout="")

        runner = RecordingRunner(handler)
        client = AdbClient(adb_path="adb", serial="SER-SECRET", runner=runner)
        client.ensure_reverse(8787)
        self.assertEqual(
            [
                ["adb", "-s", "SER-SECRET", "reverse", "tcp:8787", "tcp:8787"],
                ["adb", "-s", "SER-SECRET", "reverse", "--list"],
            ],
            runner.calls,
        )
        with self.assertRaises(AdbError):
            client.ensure_reverse(0)

    def test_ensure_reverse_missing_entry_and_error_are_sanitized(self) -> None:
        runner = RecordingRunner(
            lambda cmd, timeout: _completed(cmd, stdout="") if "--list" in cmd else _completed(cmd, returncode=1, stderr="error: device 'SER-SECRET' not found")
        )
        client = AdbClient(adb_path="adb", serial="SER-SECRET", runner=runner)
        with self.assertRaises(AdbError) as caught:
            client.ensure_reverse(8787)
        self.assertNotIn("SER-SECRET", str(caught.exception))
        self.assertIn("<device>", str(caught.exception))

        missing_list = RecordingRunner(lambda cmd, timeout: _completed(cmd, stdout=""))
        client = AdbClient(adb_path="adb", serial="SER-SECRET", runner=missing_list)
        with self.assertRaises(AdbError):
            client.ensure_reverse(8787)

    def test_package_process_launch_foreground_and_permissions(self) -> None:
        def handler(command: list[str], timeout: float) -> subprocess.CompletedProcess[str]:
            joined = " ".join(command)
            if "pm path" in joined:
                return _completed(command, stdout="package:/data/app/foo/base.apk\n")
            if "pidof" in joined:
                return _completed(command, stdout="12345\n")
            if "resolve-activity" in joined:
                return _completed(command, stdout="priority=0\ncom.mcarplay.app.rd/com.mcarplay.app.bridge.BridgeSetupActivity\n")
            if "dumpsys activity activities" in joined:
                return _completed(
                    command,
                    stdout="  topResumedActivity=ActivityRecord{1 u0 com.mcarplay.app.rd/com.mcarplay.app.bridge.BridgeSetupActivity t1}\n",
                )
            return _completed(command, stdout="")

        runner = RecordingRunner(handler)
        client = AdbClient(adb_path="adb", serial="SER-SECRET", runner=runner)
        self.assertTrue(client.package_installed("com.mcarplay.app.rd"))
        self.assertTrue(client.is_process_running("com.mcarplay.app.rd"))
        component = client.launch_app("com.mcarplay.app.rd")
        self.assertEqual("com.mcarplay.app.rd/com.mcarplay.app.bridge.BridgeSetupActivity", component)
        self.assertTrue(client.is_foreground("com.mcarplay.app.rd"))
        client.grant_permission("com.mcarplay.app.rd", "android.permission.BLUETOOTH_CONNECT")
        client.allow_overlay("com.mcarplay.app.rd")
        self.assertTrue(any("pm grant" in " ".join(call) for call in runner.calls))
        self.assertTrue(any("SYSTEM_ALERT_WINDOW" in " ".join(call) for call in runner.calls))
        with self.assertRaises(ValueError):
            client.package_installed("bad;rm -rf /")
        with self.assertRaises(ValueError):
            client.grant_permission("com.mcarplay.app.rd", "android.permission.X;id")


if __name__ == "__main__":
    unittest.main()
