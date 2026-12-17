"""Opt-in integration test against a real WinPlay headless bench CLI.

Set ``LAB_WINPLAY_ROOT`` to a WinPlay checkout to run. The test uses WinPlay's
bundled fake bench engine (real ``winplay-bench.cjs run`` process, control file,
Control API, SSE, evidence and exit codes) plus a fake phone WebSocket client
against the real Lab loopback bridge server. It needs no Android device.
"""

from __future__ import annotations

import json
import os
import socket
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path
from typing import Any

from tools.lab.bridge_server import LocalBridgeServer
from tools.lab.orchestrator import LabOptions, LabOrchestrator
from tools.lab.redaction import Redactor
from tools.lab.tests.fakes import FakeAdb
from tools.lab.tests.ws_test_client import WsClosed, WsTestClient
from tools.lab.winplay import WinPlayLauncher

PAIR_CODE = "PAIR-CODE-SECRET-42"
SERIAL = "ADB-SERIAL-SECRET-42"
DEVICE_ID = "DEVICE-ID-SECRET-42"


def _free_tcp_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


class FakePhoneClient:
    """Fake Remote Bridge phone client on the wire (hello + cmd handler)."""

    def __init__(self, port: int, pair_code: str) -> None:
        self.port = port
        self.pair_code = pair_code
        self.active = False
        self.audio = False
        self.phase = "IDLE"
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self.client: WsTestClient | None = None
        self.errors: list[str] = []
        self.commands: list[str] = []
        self.start_failure: dict[str, Any] | None = None
        self.thread = threading.Thread(target=self._run, name="fake-phone-bridge", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def stop(self) -> None:
        self._stop.set()
        client = self.client
        if client is not None:
            try:
                client.close()
            except Exception:
                pass
        self.thread.join(timeout=3)

    def _run(self) -> None:
        try:
            client = WsTestClient("127.0.0.1", self.port, timeout=2.0)
            self.client = client
            client.send_json(
                {
                    "t": "hello",
                    "deviceId": DEVICE_ID,
                    "deviceModel": "Fake Phone",
                    "android": "15",
                    "appVersion": "0.1.9-rd-debug",
                    "code": self.pair_code,
                    "lastSeq": 0,
                    "baseSha256": "",
                }
            )
            welcome = client.recv_json(timeout=3.0)
            if not welcome.get("ok"):
                raise RuntimeError(f"hello rejected: {welcome}")
            client.send_json(
                {
                    "t": "log.batch",
                    "lines": [{"seq": 1, "text": f"phone log {self.pair_code} ssid=TestCarWifi"}],
                }
            )
            while not self._stop.is_set():
                try:
                    message = client.recv_json(timeout=0.05)
                except TimeoutError:
                    continue
                except WsClosed:
                    break
                if message.get("t") != "cmd":
                    continue
                command_id = message.get("id")
                name = message.get("name")
                args = message.get("args") if isinstance(message.get("args"), dict) else {}
                self.commands.append(str(name))
                result = self._handle(str(name), args)
                client.send_json(
                    {
                        "t": "cmd.result",
                        "id": command_id,
                        "ok": bool(result.get("ok")),
                        **{key: value for key, value in result.items() if key != "ok"},
                    }
                )
        except Exception as error:  # noqa: BLE001
            if not self._stop.is_set():
                self.errors.append(f"{type(error).__name__}: {error}")
        finally:
            client = self.client
            if client is not None:
                try:
                    client.close()
                except Exception:
                    pass

    def _snapshot(self) -> dict[str, Any]:
        with self._lock:
            active = self.active
            audio = self.audio
            phase = self.phase
        data = {
            "phase": phase,
            "phaseHint": None,
            "active": active,
            "connected": active,
            "sessionRunning": active,
            "sessionStarting": False,
            "disconnecting": False,
            "videoRunning": active,
            "framesSent": 120 if active else 0,
            "audioActive": bool(active and audio),
            "audioEnabled": bool(audio),
            "scalePercent": 100,
            "targetFps": 30,
            "carWifiKnown": False,
            "usbMediaBenchConnected": False,
            "bluetoothHandoffStarted": False,
        }
        return {"ok": True, "detail": "fake snapshot", "data": data}

    def _handle(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        if name == "ensure_foreground":
            return {"ok": True, "detail": "已请求将主界面带到前台", "data": {"requested": True}}
        if name == "start_connection":
            if self.start_failure is not None:
                return dict(self.start_failure)
            audio = bool(args.get("audio", False))
            with self._lock:
                self.active = True
                self.audio = audio
                self.phase = "CONNECTED"
            return {
                "ok": True,
                "detail": "已发起连接（已跳转主界面）",
                "data": {"audio": audio, "videoSource": "carwith", "foregroundRequested": True},
            }
        if name == "stop_connection" or name == "reset_test_session":
            with self._lock:
                self.active = False
                self.audio = False
                self.phase = "IDLE"
            return {"ok": True, "detail": "已断开"}
        if name == "get_session_snapshot":
            return self._snapshot()
        if name == "set_test_config":
            return {"ok": True, "detail": "测试配置已更新", "data": {"changed": [], "current": {}}}
        if name == "get_app_health":
            return {
                "ok": True,
                "detail": "日志序号=5 会话=停止",
                "data": {
                    "bridgeProtocol": 2,
                    "logSeq": 5,
                    "processUptimeMs": 1000,
                    "sessionActive": False,
                    "sessionRunning": False,
                },
            }
        if name == "get_runtime_capabilities":
            return {
                "ok": True,
                "detail": "运行时能力已读取",
                "data": {
                    "bridgeProtocol": 2,
                    "packageName": "com.mcarplay.app.rd",
                    "videoSource": "carwith",
                    "carWithAvailable": True,
                    "overlayAllowed": True,
                    "shizukuState": "NOT_INSTALLED",
                },
            }
        if name == "get_permission_state":
            return {
                "ok": True,
                "detail": "关键权限已就绪",
                "data": {
                    "bluetoothConnect": "granted",
                    "fineLocation": "granted",
                    "recordAudio": "granted",
                    "overlay": True,
                    "notificationListener": True,
                    "shizukuState": "NOT_INSTALLED",
                    "mediaProjection": False,
                },
            }
        return {"ok": False, "code": "UNKNOWN_COMMAND", "detail": f"unknown fake command {name}"}


@unittest.skipUnless(os.environ.get("LAB_WINPLAY_ROOT"), "set LAB_WINPLAY_ROOT to run real WinPlay integration")
class WinPlayIntegrationTest(unittest.TestCase):
    def setUp(self) -> None:
        root_value = os.environ.get("LAB_WINPLAY_ROOT")
        assert root_value is not None
        self.root = Path(root_value).resolve()
        self.script = self.root / "scripts" / "winplay-bench.cjs"
        self.fake_engine = self.root / "tests" / "fixtures" / "fake-bench-engine.cjs"
        if not self.script.is_file() or not self.fake_engine.is_file():
            self.skipTest("LAB_WINPLAY_ROOT does not contain WinPlay bench script/fake engine")
        self.temp = tempfile.TemporaryDirectory(prefix="mcarplay-lab-winplay-e2e-")
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)

    def _template(self) -> Path:
        template = self.directory / "config" / "winplay-run.json"
        template.parent.mkdir(parents=True, exist_ok=True)
        template.write_text(
            json.dumps(
                {
                    "schema": "winplay-bench-run/v1",
                    "runId": "template-run",
                    "profile": "off",
                    "strict": False,
                    "mediaMode": "protocol-only",
                    "transport": {"type": "wireless-hotspot", "enginePort": _free_tcp_port()},
                    "outputDir": str(self.directory / "old-output"),
                    "observer": False,
                    "timeouts": {
                        "preflightMs": 2000,
                        "handshakeMs": 8000,
                        "firstFrameMs": 8000,
                        "runTotalMs": 15000,
                    },
                }
            ),
            encoding="utf-8",
        )
        return template

    def _run_suite(self, kind: str, *, cycles: int = 1, phone_failure: dict[str, Any] | None = None) -> tuple[dict[str, Any], FakePhoneClient, LabOrchestrator, Path]:
        directory = self.directory
        options = LabOptions(
            winplay_root=self.root,
            config_template=self._template(),
            evidence_root=directory / "evidence",
            package="com.mcarplay.app.rd",
            pair_code=PAIR_CODE,
            serial=SERIAL,
            enable_llm=False,
            reconnect_cycles=cycles,
            bridge_command_timeout=5,
            bridge_connect_timeout=5,
            cycle_timeout=20,
            launch_timeout=15,
            complete_timeout=15,
            cleanup_timeout=10,
            snapshot_timeout=5,
        )
        redactor = Redactor()
        redactor.add_secret(PAIR_CODE)
        redactor.add_secret(SERIAL)
        bridge = LocalBridgeServer(pair_code=PAIR_CODE, host="127.0.0.1", port=0, redactor=redactor, command_timeout=5)
        bridge.start()
        self.addCleanup(bridge.stop)
        port = bridge.port
        phone = FakePhoneClient(port, PAIR_CODE)
        phone.start_failure = phone_failure
        phone.start()
        self.addCleanup(phone.stop)
        if not bridge.wait_connected(5):
            self.fail("fake phone did not pair with real bridge server")
        launcher = WinPlayLauncher(
            winplay_root=self.root,
            redactor=redactor,
            node_path=None,
            launch_timeout=15,
            env={"WINPLAY_BENCH_ENGINE_SCRIPT": str(self.fake_engine)},
        )
        orchestrator = LabOrchestrator(
            options=options,
            adb=FakeAdb(serial=SERIAL),
            bridge=bridge,
            run_factory=launcher,
            redactor=redactor,
            analyzer=None,
        )
        if kind == "cold-start":
            report = orchestrator.run_cold_start()
        else:
            report = orchestrator.run_reconnect(cycles=cycles)
        self.assertFalse(phone.errors, phone.errors)
        self.assertEqual([], phone.errors)
        return report, phone, orchestrator, directory

    def test_cold_start_against_real_winplay_cli_and_fake_engine(self) -> None:
        report, phone, _orchestrator, directory = self._run_suite("cold-start")
        self.assertTrue(report["passed"], json.dumps(report.get("failure"), ensure_ascii=False))
        self.assertEqual(0, report["exitCode"])
        self.assertEqual("PASS", report["outcomeCategory"])
        self.assertEqual(1, len(report["cycles"]))
        cycle = report["cycles"][0]
        self.assertTrue(cycle["passed"])
        self.assertEqual(0, cycle["runResult"]["exitCode"])
        self.assertEqual("passed", cycle["runResult"]["state"])
        self.assertEqual("PASS", cycle["runResult"]["outcomeCategory"])
        summary_path = Path(cycle["runResult"]["summaryPath"])
        self.assertTrue(summary_path.is_file(), summary_path)
        run_dir = summary_path.parent
        self.assertEqual(Path(cycle["runDir"]), run_dir)
        for name in ("manifest.json", "trace.ndjson", "summary.json", "runner-trace.ndjson"):
            self.assertTrue((run_dir / name).is_file(), name)
        for expected in ("get_app_health", "get_runtime_capabilities", "get_permission_state", "ensure_foreground", "start_connection", "get_session_snapshot", "stop_connection"):
            self.assertIn(expected, phone.commands)
        suite_dir = directory / "evidence" / report["suite"]["id"]
        self.assertTrue((suite_dir / "lab-report.json").is_file())
        self.assertFalse((suite_dir / "failure-bundle.json").exists())
        evidence = "\n".join(path.read_text(encoding="utf-8") for path in sorted((directory / "evidence").rglob("*")) if path.is_file())
        self.assertNotIn(PAIR_CODE, evidence)
        self.assertNotIn(SERIAL, evidence)
        self.assertNotIn(DEVICE_ID, evidence)

    def test_reconnect_two_cycles_uses_real_winplay_persistent_state(self) -> None:
        report, phone, _orchestrator, directory = self._run_suite("reconnect", cycles=2)
        self.assertTrue(report["passed"], json.dumps(report.get("failure"), ensure_ascii=False))
        self.assertEqual(0, report["exitCode"])
        self.assertEqual(2, len(report["cycles"]))
        self.assertEqual(2, phone.commands.count("start_connection"))
        run_dirs = [Path(cycle["runResult"]["summaryPath"]).parent for cycle in report["cycles"]]
        self.assertEqual(2, len({str(path) for path in run_dirs}))
        for run_dir in run_dirs:
            self.assertTrue((run_dir / "summary.json").is_file(), run_dir)
        manifest = json.loads((run_dirs[0] / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(report["cycles"][0]["runId"], manifest.get("runId"))
        self.assertTrue((directory / "evidence" / report["suite"]["id"] / "lab-report.json").is_file())

    def test_launcher_consumes_real_control_sse_and_summary(self) -> None:
        template = self._template()
        directory = self.directory
        redactor = Redactor()
        launcher = WinPlayLauncher(
            winplay_root=self.root,
            redactor=redactor,
            launch_timeout=15,
            env={"WINPLAY_BENCH_ENGINE_SCRIPT": str(self.fake_engine)},
        )
        run = launcher.start(
            config_path=template,
            run_id="lab-sse-1",
            output_dir=directory / "out",
            control_file=directory / "work" / "sse.control.json",
            work_dir=directory / "work",
        )
        self.addCleanup(run.close)
        status = run.wait_for_state({"streaming"}, timeout=15)
        self.assertEqual("streaming", status.get("state"))
        deadline = time.monotonic() + 3.0
        while not run.events_snapshot() and time.monotonic() < deadline:
            time.sleep(0.05)
        events = run.events_snapshot()
        self.assertTrue(events, "real WinPlay SSE produced no events while streaming")
        self.assertTrue(all({"sequence", "type", "at", "data"} <= set(event) for event in events))
        run.complete("lab integration sse verified")
        result = run.wait_result(timeout=15)
        self.assertEqual(0, result.exit_code)
        self.assertEqual("passed", result.state)
        self.assertEqual("PASS", result.outcome_category)
        self.assertTrue(Path(result.summary_path or "").is_file())
        self.assertTrue((Path(run.info.run_dir or "") / "manifest.json").is_file())

    def test_start_connection_failure_captures_real_winplay_evidence(self) -> None:
        failure = {
            "ok": False,
            "code": "CARWITH_UNAVAILABLE",
            "detail": f"phone error {PAIR_CODE} serial {SERIAL} ssid=TestCarWifi",
        }
        report, phone, _orchestrator, directory = self._run_suite("cold-start", phone_failure=failure)
        self.assertFalse(report["passed"])
        self.assertEqual(1, report["exitCode"])
        self.assertEqual("PRODUCT_FAIL", report["outcomeCategory"])
        self.assertEqual("START_CONNECTION_CARWITH_UNAVAILABLE", report["failure"]["code"])
        self.assertEqual("skipped", report["failure"]["analysisStatus"])
        self.assertIn("start_connection", phone.commands)
        bundle_path = Path(report["failureBundle"])
        analysis_path = Path(report["failureAnalysis"])
        self.assertTrue(bundle_path.is_file())
        self.assertTrue(analysis_path.is_file())
        bundle = json.loads(bundle_path.read_text(encoding="utf-8"))
        self.assertEqual("mcarplay-lab-failure-bundle/v1", bundle["schema"])
        self.assertEqual("START_CONNECTION_CARWITH_UNAVAILABLE", bundle["failure"]["code"])
        self.assertIn("winplay", bundle["diagnostics"])
        winplay_diag = bundle["diagnostics"]["winplay"]
        self.assertIn("status", winplay_diag, json.dumps(winplay_diag, ensure_ascii=False))
        self.assertIsInstance(winplay_diag.get("eventsTail"), list)
        self.assertTrue(bundle["diagnostics"]["bridge"]["logsTail"])
        self.assertTrue(bundle["diagnostics"]["bridge"]["eventsTail"])
        evidence = "\n".join(path.read_text(encoding="utf-8") for path in sorted((directory / "evidence").rglob("*")) if path.is_file())
        for forbidden in (PAIR_CODE, SERIAL, DEVICE_ID, "TestCarWifi"):
            self.assertNotIn(forbidden, evidence)


if __name__ == "__main__":
    unittest.main()
