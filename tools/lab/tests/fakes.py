"""In-memory fakes for orchestrator tests (no device, subprocess or network)."""

from __future__ import annotations

import json
import subprocess
import threading
from pathlib import Path
from types import SimpleNamespace
from typing import Any, Callable

from tools.lab.adb import AdbError
from tools.lab.bridge_server import BridgeCommandTimeout, BridgeNotConnected
from tools.lab.winplay import RunResult, WinPlayControlError, WinPlayWaitTimeout


class FakeAdb:
    def __init__(
        self,
        *,
        serial: str = "ADB-SERIAL-SECRET-42",
        installed: bool = True,
        launch_error: Exception | None = None,
        resolve_error: Exception | None = None,
        reverse_error: Exception | None = None,
        process_alive: bool | list[bool] | Callable[[int], bool] = True,
    ) -> None:
        self.serial = serial
        self.installed = installed
        self.launch_error = launch_error
        self.resolve_error = resolve_error
        self.reverse_error = reverse_error
        self.process_alive = process_alive
        self.calls: list[tuple[Any, ...]] = []
        self.reverse_ports: list[int] = []
        self.running = True
        self.force_stopped: list[str] = []
        self.process_check_count = 0

    def resolve_device(self) -> str:
        self.calls.append(("resolve_device",))
        if self.resolve_error is not None:
            raise self.resolve_error
        return self.serial

    def ensure_reverse(self, port: int) -> None:
        self.calls.append(("ensure_reverse", port))
        if self.reverse_error is not None:
            raise self.reverse_error
        self.reverse_ports.append(port)

    def package_installed(self, package: str) -> bool:
        self.calls.append(("package_installed", package))
        return self.installed

    def ensure_app_running(self, package: str) -> bool:
        self.calls.append(("ensure_app_running", package))
        if self.launch_error is not None:
            raise self.launch_error
        launched = not self.running
        self.running = True
        return launched

    def force_stop(self, package: str) -> None:
        self.calls.append(("force_stop", package))
        self.force_stopped.append(package)
        self.running = False

    def is_process_running(self, package: str) -> bool:
        self.calls.append(("is_process_running", package))
        self.process_check_count += 1
        value = self.process_alive
        if callable(value):
            return bool(value(self.process_check_count))
        if isinstance(value, list):
            index = min(self.process_check_count - 1, len(value) - 1)
            return bool(value[index])
        return bool(value)

    def device_summary(self, package: str) -> dict[str, Any]:
        return {"package": package, "selectedReady": True, "readyDeviceCount": 1}


class FakeBridge:
    def __init__(
        self,
        *,
        pair_code: str = "PAIR-CODE-SECRET-42",
        port: int = 18787,
        connected: bool = True,
        start_error: Exception | None = None,
        start_connection_failure: dict[str, Any] | None = None,
        ensure_foreground_failure: dict[str, Any] | None = None,
        command_failure: dict[str, Callable[[], Any]] | None = None,
        snapshot_override: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        logs: list[dict[str, Any]] | None = None,
        events: list[dict[str, Any]] | None = None,
    ) -> None:
        self.pair_code = pair_code
        self._port = port
        self.connected = connected
        self.start_error = start_error
        self.start_connection_failure = start_connection_failure
        self.ensure_foreground_failure = ensure_foreground_failure
        self.command_failure = command_failure or {}
        self.snapshot_override = snapshot_override
        self.logs = logs or []
        self.events = events or []
        self.started = False
        self.stopped = False
        self.calls: list[tuple[str, dict[str, Any]]] = []
        self._lock = threading.Lock()
        self.phase = "IDLE"
        self.active = False
        self.connected_session = False
        self.disconnecting = False
        self.frames_sent = 0
        self.audio_enabled = False

    @property
    def port(self) -> int:
        return self._port

    @property
    def client_connected(self) -> bool:
        return self.connected

    def start(self) -> "FakeBridge":
        self.started = True
        if self.start_error is not None:
            raise self.start_error
        return self

    def stop(self) -> None:
        self.stopped = True
        self.connected = False

    def wait_connected(self, timeout: float) -> bool:
        return bool(self.connected)

    def device_info(self) -> dict[str, Any]:
        return {"android": "15", "appVersion": "0.1.9-rd-debug", "lastSeq": 5}

    def events_snapshot(self) -> list[dict[str, Any]]:
        return list(self.events)

    def logs_since(self, index: int = 0) -> list[dict[str, Any]]:
        return list(self.logs)[index:]

    def command(self, name: str, args: dict[str, Any] | None = None, timeout: float | None = None) -> dict[str, Any]:
        args = args or {}
        with self._lock:
            self.calls.append((name, dict(args)))
            if name in self.command_failure:
                failure = self.command_failure[name]
                result = failure()
                if isinstance(result, BaseException):
                    raise result
                return result
            if name == "ensure_foreground":
                if self.ensure_foreground_failure is not None:
                    return dict(self.ensure_foreground_failure)
                return {"ok": True, "detail": "已请求将主界面带到前台", "data": {"requested": True}}
            if name == "start_connection":
                if self.start_connection_failure is not None:
                    return dict(self.start_connection_failure)
                self.audio_enabled = bool(args.get("audio", False))
                self.active = True
                self.connected_session = True
                self.phase = "CONNECTED"
                self.frames_sent = 120
                return {
                    "ok": True,
                    "detail": "已发起连接（已跳转主界面）",
                    "data": {"audio": self.audio_enabled, "videoSource": "carwith", "foregroundRequested": True},
                }
            if name == "stop_connection":
                self.active = False
                self.connected_session = False
                self.disconnecting = False
                self.phase = "IDLE"
                self.frames_sent = 0
                return {"ok": True, "detail": "已断开"}
            if name == "get_session_snapshot":
                data = {
                    "phase": self.phase,
                    "phaseHint": None,
                    "active": self.active,
                    "connected": self.connected_session,
                    "sessionRunning": self.active,
                    "sessionStarting": False,
                    "disconnecting": self.disconnecting,
                    "videoRunning": self.connected_session,
                    "framesSent": self.frames_sent,
                    "audioActive": self.audio_enabled and self.connected_session,
                    "audioEnabled": self.audio_enabled,
                    "scalePercent": 100,
                    "targetFps": 30,
                    "carWifiKnown": False,
                    "usbMediaBenchConnected": False,
                    "bluetoothHandoffStarted": False,
                }
                result = {"ok": True, "detail": "wifi=false bt=false ctrl=false 会话=停止", "data": data}
                if self.snapshot_override is not None:
                    result = self.snapshot_override(result)
                return result
            if name == "get_app_health":
                return {
                    "ok": True,
                    "detail": "日志序号=5 会话=停止",
                    "data": {"bridgeProtocol": 2, "logSeq": 5, "processUptimeMs": 1000, "sessionActive": self.active, "sessionRunning": self.active},
                }
            if name == "get_runtime_capabilities":
                return {
                    "ok": True,
                    "detail": "运行时能力已读取",
                    "data": {
                        "bridgeProtocol": 2,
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
            if name == "get_state":
                return {"ok": True, "detail": "wifi=false bt=false ctrl=false 会话=停止"}
        raise BridgeNotConnected(f"unknown fake command {name}")


class FakeProcess:
    def __init__(self) -> None:
        self.returncode: int | None = None
        self.terminated = False

    def poll(self) -> int | None:
        return self.returncode

    def wait(self, timeout: float | None = None) -> int:
        if self.returncode is None:
            raise subprocess.TimeoutExpired("fake-winplay", timeout or 0)
        return self.returncode

    def terminate(self) -> None:
        self.terminated = True
        self.returncode = 1

    def kill(self) -> None:
        self.terminated = True
        self.returncode = 1

    def close(self) -> None:
        return None


class FakeControl:
    def __init__(self, handle: "FakeRunHandle") -> None:
        self._handle = handle
        self.status_calls = 0

    def status(self) -> dict[str, Any]:
        self.status_calls += 1
        if self._handle.status_error is not None:
            raise self._handle.status_error
        state = self._handle.bench_state
        return {"schema": "winplay-bench-status/v1", "runId": self._handle.run_id, "state": state, "metrics": {"video": {"frames": 10}}}

    def complete(self, reason: str = "lab complete") -> None:
        return None


class FakeRunHandle:
    def __init__(
        self,
        run_id: str,
        *,
        output_dir: Path,
        control_info: Any | None = None,
        final_state: str = "streaming",
        exit_code: int = 0,
        wait_error: Exception | None = None,
        result_timeout: bool = False,
        status_error: Exception | None = None,
        events: list[dict[str, Any]] | None = None,
        summary: dict[str, Any] | None = None,
    ) -> None:
        self.run_id = run_id
        self.info = SimpleNamespace(run_dir=str(Path(output_dir) / run_id), control=control_info)
        self.process = FakeProcess()
        self.control = FakeControl(self)
        self.bench_state = final_state
        self.final_state = final_state
        self.exit_code = exit_code
        self.wait_error = wait_error
        self.result_timeout = result_timeout
        self.status_error = status_error
        self.sse_error = None
        self.completed = False
        self.abort_calls: list[str] = []
        self.completed_reasons: list[str] = []
        self.closed = False
        self.events = events or []
        self.summary = summary or {"state": "passed" if exit_code == 0 else "failed", "outcomeCategory": "PASS" if exit_code == 0 else "PRODUCT_FAIL"}
        self.run_dir = Path(self.info.run_dir)
        self.run_dir.mkdir(parents=True, exist_ok=True)
        (self.run_dir / "summary.json").write_text(json.dumps(self.summary), encoding="utf-8")

    def wait_for_state(self, states: set[str] | list[str], timeout: float) -> dict[str, Any]:
        if self.wait_error is not None:
            raise self.wait_error
        if self.final_state == "streaming" and "streaming" in set(states):
            self.bench_state = "streaming"
            return {"schema": "winplay-bench-status/v1", "runId": self.run_id, "state": "streaming", "metrics": {"video": {"frames": 10}}}
        self.bench_state = self.final_state
        return {"schema": "winplay-bench-status/v1", "runId": self.run_id, "state": self.final_state}

    def complete(self, reason: str = "lab complete") -> None:
        self.completed = True
        self.completed_reasons.append(reason)
        self.bench_state = "completing"
        if self.process.returncode is None:
            self.process.returncode = self.exit_code

    def abort(self, reason: str = "lab abort") -> None:
        self.abort_calls.append(reason)
        self.bench_state = "failed"
        if self.process.returncode is None:
            self.process.returncode = 1

    def wait_result(self, timeout: float = 30.0) -> RunResult:
        if self.result_timeout:
            raise WinPlayWaitTimeout("fake winplay exit timeout")
        if self.process.returncode is None:
            self.process.returncode = self.exit_code
        summary_path = self.run_dir / "summary.json"
        return RunResult(
            run_id=self.run_id,
            exit_code=self.exit_code,
            state=self.summary.get("state"),
            outcome_category=self.summary.get("outcomeCategory"),
            summary=self.summary,
            summary_path=str(summary_path),
        )

    def events_snapshot(self, limit: int | None = None) -> list[dict[str, Any]]:
        return self.events[-limit:] if limit is not None else list(self.events)

    def close(self) -> None:
        self.closed = True
        if self.process.poll() is None:
            self.process.terminate()


class FakeRunFactory:
    def __init__(
        self,
        *,
        handle_overrides: dict[str, Any] | None = None,
        start_error: Exception | None = None,
        per_call_overrides: list[dict[str, Any]] | None = None,
    ) -> None:
        self.handle_overrides = handle_overrides or {}
        self.start_error = start_error
        self.per_call_overrides = per_call_overrides or []
        self.calls: list[dict[str, Any]] = []
        self.handles: list[FakeRunHandle] = []
        self.captured_configs: dict[str, dict[str, Any]] = {}

    def start(
        self,
        *,
        config_path: str | Path,
        run_id: str,
        output_dir: str | Path,
        control_file: str | Path,
        work_dir: str | Path,
    ) -> FakeRunHandle:
        config_text = Path(config_path).read_text(encoding="utf-8")
        capture = {
            "configPath": str(config_path),
            "runId": run_id,
            "outputDir": str(output_dir),
            "controlFile": str(control_file),
            "workDir": str(work_dir),
            "configExists": Path(config_path).is_file(),
        }
        self.calls.append(capture)
        try:
            parsed = json.loads(config_text)
            self.captured_configs[run_id] = parsed
        except json.JSONDecodeError:
            pass
        if self.start_error is not None:
            raise self.start_error
        overrides = dict(self.handle_overrides)
        if self.per_call_overrides:
            index = min(len(self.handles), len(self.per_call_overrides) - 1)
            overrides.update(self.per_call_overrides[index])
        handle = FakeRunHandle(run_id, output_dir=Path(output_dir), **overrides)
        self.handles.append(handle)
        return handle
