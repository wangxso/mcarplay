"""P0 lab orchestration: local ADB + bridge sidecar + WinPlay SSE/Control.

The normal path is deterministic: no UI taps, no screenshots, no LLM in the hot
loop. The LLM analyzer is invoked only after a failed suite, with a redacted
evidence bundle.
"""

from __future__ import annotations

import json
import os
import secrets
import shutil
import tempfile
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from .adb import AdbClient, AdbError
from .analyzer import LabLlmConfig, analyze_failure
from .bridge_server import BridgeError, LocalBridgeServer
from .redaction import Redactor
from .winplay import (
    WinPlayControlError,
    WinPlayError,
    WinPlayLauncher,
    WinPlayRun,
    WinPlayWaitTimeout,
    write_derived_config,
)


def _iso_now() -> str:
    return datetime.now(timezone.utc).isoformat()


class LabError(RuntimeError):
    """Structured lab failure, classified as PRODUCT_FAIL or ENV_ERROR."""

    def __init__(self, code: str, detail: str = "", *, category: str = "PRODUCT_FAIL") -> None:
        message = f"{code}: {detail}" if detail else code
        super().__init__(message)
        self.code = code
        self.detail = detail
        self.category = category
        self.cycle: dict[str, Any] | None = None
        self.diagnostics: dict[str, Any] | None = None


@dataclass
class LabOptions:
    winplay_root: Path
    config_template: Path
    evidence_root: Path
    package: str = "com.mcarplay.app.rd"
    bridge_port: int = 8787
    pair_code: str = field(default="", repr=False)
    adb_path: str | None = None
    serial: str | None = field(default=None, repr=False)
    audio: bool = False
    reconnect_cycles: int = 20
    restart_app: bool = False
    enable_llm: bool = True
    llm_config: LabLlmConfig | None = None
    node_path: str | None = None
    bridge_command_timeout: float = 20.0
    bridge_connect_timeout: float = 45.0
    cycle_timeout: float = 120.0
    launch_timeout: float = 30.0
    complete_timeout: float = 30.0
    cleanup_timeout: float = 30.0
    snapshot_timeout: float = 5.0

    def __post_init__(self) -> None:
        self.winplay_root = Path(self.winplay_root).resolve()
        self.config_template = Path(self.config_template).resolve()
        self.evidence_root = Path(self.evidence_root).resolve()


class LabOrchestrator:
    def __init__(
        self,
        *,
        options: LabOptions,
        adb: Any,
        bridge: Any,
        run_factory: Any,
        redactor: Redactor | None = None,
        analyzer: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        clock: Callable[[], float] = time.monotonic,
        sleeper: Callable[[float], None] = time.sleep,
    ) -> None:
        self.options = options
        self.adb = adb
        self.bridge = bridge
        self.run_factory = run_factory
        self.redactor = redactor or Redactor()
        self.redactor.add_secret(options.pair_code)
        if options.serial:
            self.redactor.add_secret(options.serial)
        self._analyzer = analyzer
        self._clock = clock
        self._sleep = sleeper
        self._cycles: list[dict[str, Any]] = []
        self._command_trace: list[dict[str, Any]] = []
        self._preflight: dict[str, Any] = {}
        self._device_summary: dict[str, Any] | None = None
        self._suite_context: dict[str, Path] | None = None
        self._running_handle: Any = None

    # ---- public suites -------------------------------------------------
    def run_cold_start(self) -> dict[str, Any]:
        def body(_context: dict[str, Any]) -> None:
            assert self._suite_context is not None
            run_id = f"{_context['suite_id']}-01"
            control_file = _context["work_dir"] / f"{run_id}.control.json"
            cycle = self._run_cycle(
                cycle_index=1,
                run_id=run_id,
                config_path=self.options.config_template,
                control_file=control_file,
                output_dir=_context["output_dir"],
                work_dir=_context["work_dir"],
            )
            self._cycles.append(cycle)

        return self._run_suite("cold-start", body)

    def run_reconnect(self, cycles: int | None = None) -> dict[str, Any]:
        count = self.options.reconnect_cycles if cycles is None else int(cycles)
        if count < 1:
            raise ValueError("reconnect cycles must be >= 1")

        def body(context: dict[str, Any]) -> None:
            work_dir: Path = context["work_dir"]
            output_dir: Path = context["output_dir"]
            state_dir = work_dir / "winplay-persistent-state"
            derived_config = work_dir / "reconnect.run.json"
            try:
                write_derived_config(
                    self.options.config_template,
                    derived_config,
                    output_dir=output_dir,
                    state={"mode": "persistent", "dir": str(state_dir)},
                    winplay_root=self.options.winplay_root,
                )
            except WinPlayError as error:
                raise LabError("WINPLAY_CONFIG_INVALID", self._safe(error)[:400], category="ENV_ERROR") from error
            for index in range(1, count + 1):
                run_id = f"{context['suite_id']}-c{index:02d}"
                control_file = work_dir / f"{run_id}.control.json"
                cycle = self._run_cycle(
                    cycle_index=index,
                    run_id=run_id,
                    config_path=derived_config,
                    control_file=control_file,
                    output_dir=output_dir,
                    work_dir=work_dir,
                    check_process_alive=True,
                )
                self._cycles.append(cycle)

        return self._run_suite("reconnect", body)

    # ---- suite lifecycle ----------------------------------------------
    def _run_suite(self, kind: str, body: Callable[[dict[str, Any]], None]) -> dict[str, Any]:
        self._cycles = []
        self._command_trace = []
        self._preflight = {}
        self._device_summary = None
        suite_id = f"{kind}-{time.strftime('%Y%m%d-%H%M%S', time.gmtime())}-{secrets.token_hex(2)}"
        suite_dir = self.options.evidence_root / suite_id
        output_dir = suite_dir / "winplay"
        suite_dir.mkdir(parents=True, exist_ok=True)
        output_dir.mkdir(parents=True, exist_ok=True)
        work_dir = Path(tempfile.mkdtemp(prefix=f"mcarplay-lab-{kind}-"))
        context: dict[str, Any] = {
            "suite_id": suite_id,
            "suite_dir": suite_dir,
            "output_dir": output_dir,
            "work_dir": work_dir,
        }
        self._suite_context = context
        started_ms = time.monotonic()
        started_at = _iso_now()
        passed = False
        category = "PASS"
        exit_code = 0
        failure_report: dict[str, Any] | None = None
        failure_bundle_path: str | None = None
        failure_analysis_path: str | None = None
        try:
            if not self.options.config_template.is_file():
                raise LabError(
                    "WINPLAY_CONFIG_MISSING",
                    f"WinPlay run config template not found: {self.options.config_template}",
                    category="ENV_ERROR",
                )
            if not self.options.winplay_root.is_dir():
                raise LabError(
                    "WINPLAY_ROOT_MISSING",
                    f"WinPlay root not found: {self.options.winplay_root}",
                    category="ENV_ERROR",
                )
            self._start_bridge_and_device(kind)
            body(context)
            passed = True
        except Exception as raw_error:  # noqa: BLE001 - converted to deterministic report
            error = self._coerce_lab_error(raw_error)
            category = error.category
            exit_code = 2 if category == "ENV_ERROR" else 1
            cycle = error.cycle
            if cycle is not None and all(existing.get("runId") != cycle.get("runId") for existing in self._cycles):
                self._cycles.append(cycle)
            diagnostics = error.diagnostics if error.diagnostics is not None else self._collect_diagnostics(None)
            bundle = self._build_failure_bundle(kind, suite_id, error, cycle, diagnostics)
            bundle_path, analysis_path, analysis = self._write_failure_artifacts(suite_dir, bundle)
            failure_bundle_path = str(bundle_path)
            failure_analysis_path = str(analysis_path)
            failure_report = {
                "code": error.code,
                "detail": self.redactor.redact_text(error.detail)[:800],
                "category": category,
                "cycle": cycle.get("cycle") if cycle else None,
                "runId": cycle.get("runId") if cycle else None,
                "analysisStatus": analysis.get("status") if isinstance(analysis, dict) else None,
            }
        finally:
            try:
                self._running_handle = None
            except Exception:
                pass
            try:
                self.bridge.stop()
            except Exception:
                pass
            shutil.rmtree(work_dir, ignore_errors=True)
        finished_at = _iso_now()
        report: dict[str, Any] = {
            "schema": "mcarplay-lab-report/v1",
            "suite": {"kind": kind, "id": suite_id},
            "passed": passed,
            "outcomeCategory": category,
            "exitCode": exit_code,
            "startedAt": started_at,
            "finishedAt": finished_at,
            "durationMs": int((time.monotonic() - started_ms) * 1000),
            "options": {
                "package": self.options.package,
                "audio": bool(self.options.audio),
                "reconnectCycles": int(self.options.reconnect_cycles),
                "winplayRoot": str(self.options.winplay_root),
                "configTemplate": str(self.options.config_template),
            },
            "preflight": self._preflight,
            "device": {
                "package": self.options.package,
                "bridge": self._bridge_device_info(),
                "summary": self._device_summary,
            },
            "cycles": self._cycles,
            "failure": failure_report,
            "failureBundle": failure_bundle_path,
            "failureAnalysis": failure_analysis_path,
        }
        safe_report = self.redactor.redact_obj(report)
        self._write_json(suite_dir / "lab-report.json", safe_report)
        return safe_report

    def _start_bridge_and_device(self, kind: str) -> None:
        self._command_trace = []
        try:
            self.bridge.start()
        except Exception as error:
            raise LabError("BRIDGE_SERVER_START_FAILED", self._safe(error)[:300], category="ENV_ERROR") from error
        self._port = int(getattr(self.bridge, "port", self.options.bridge_port) or self.options.bridge_port)
        try:
            serial = self.adb.resolve_device()
            if isinstance(serial, str) and serial:
                self.redactor.add_secret(serial)
            self.adb.ensure_reverse(self._port)
            installed = bool(self.adb.package_installed(self.options.package))
        except AdbError as error:
            raise LabError("ADB_SETUP_FAILED", self._safe(error)[:300], category="ENV_ERROR") from error
        if not installed:
            raise LabError("APP_NOT_INSTALLED", f"{self.options.package} is not installed", category="ENV_ERROR")
        try:
            if kind == "cold-start" and self.options.restart_app:
                self.adb.force_stop(self.options.package)
            self.adb.ensure_app_running(self.options.package)
        except AdbError as error:
            raise LabError("APP_LAUNCH_FAILED", self._safe(error)[:300], category="ENV_ERROR") from error
        if not self.bridge.wait_connected(timeout=self.options.bridge_connect_timeout):
            raise LabError(
                "BRIDGE_NOT_CONNECTED",
                f"remote debug APK did not connect within {self.options.bridge_connect_timeout:.1f}s; "
                f"check preset URL ws://127.0.0.1:{self._port}, pair code and autoConnect",
                category="ENV_ERROR",
            )
        if hasattr(self.adb, "device_summary"):
            try:
                summary = self.adb.device_summary(self.options.package)
                self._device_summary = summary if isinstance(summary, dict) else None
            except Exception:
                self._device_summary = None
        # Structured startup context for evidence and debugging; queries are
        # non-mutating and never trigger a connection.
        for name in ("get_app_health", "get_runtime_capabilities", "get_permission_state"):
            try:
                result = self._command(name, {})
            except Exception as error:
                raise LabError(f"BRIDGE_{name.upper()}_FAILED", self._safe(error)[:300], category="PRODUCT_FAIL") from error
            if not isinstance(result, dict) or result.get("ok") is not True:
                detail = result.get("detail") if isinstance(result, dict) else ""
                raise LabError(f"BRIDGE_{name.upper()}_FAILED", self._safe(detail)[:300], category="PRODUCT_FAIL")
            self._preflight[name] = {
                "ok": True,
                "detail": result.get("detail"),
                "data": result.get("data"),
            }

    # ---- one connection cycle -----------------------------------------
    def _run_cycle(
        self,
        *,
        cycle_index: int,
        run_id: str,
        config_path: Path,
        control_file: Path,
        output_dir: Path,
        work_dir: Path,
        check_process_alive: bool = False,
    ) -> dict[str, Any]:
        started_monotonic = self._clock()
        deadline = started_monotonic + self.options.cycle_timeout
        self._command_trace = []
        cycle: dict[str, Any] = {
            "cycle": cycle_index,
            "runId": run_id,
            "startedAt": _iso_now(),
            "passed": False,
            "commands": self._command_trace,
        }
        handle: WinPlayRun | None = None
        passed = False
        try:
            if check_process_alive:
                try:
                    alive = bool(self.adb.is_process_running(self.options.package))
                except AdbError as error:
                    raise LabError("ADB_PROCESS_CHECK_FAILED", self._safe(error)[:300], category="ENV_ERROR") from error
                cycle["processAliveBefore"] = alive
                if not alive:
                    raise LabError(
                        "APP_PROCESS_NOT_RUNNING",
                        f"app process is not running before reconnect cycle {cycle_index}",
                        category="PRODUCT_FAIL",
                    )
            if not self.bridge.wait_connected(timeout=0.5):
                raise LabError("BRIDGE_NOT_CONNECTED", "bridge client is disconnected before cycle start", category="PRODUCT_FAIL")
            pre_snapshot = self._require_ok("get_session_snapshot", {})
            cycle["preSnapshot"] = pre_snapshot.get("data")
            if _snapshot_busy(pre_snapshot.get("data")):
                self._stop_connection_and_wait(self.options.cleanup_timeout)
                pre_snapshot = self._require_ok("get_session_snapshot", {})
                cycle["preSnapshot"] = pre_snapshot.get("data")
            try:
                handle = self.run_factory.start(
                    config_path=config_path,
                    run_id=run_id,
                    output_dir=output_dir,
                    control_file=control_file,
                    work_dir=work_dir,
                )
            except WinPlayControlError as error:
                raise LabError(
                    error.code or "WINPLAY_PREFLIGHT_FAILED",
                    self._safe(error.detail or str(error))[:500],
                    category="ENV_ERROR",
                ) from error
            except WinPlayError as error:
                raise LabError("WINPLAY_LAUNCH_FAILED", self._safe(str(error))[:500], category="ENV_ERROR") from error
            self._running_handle = handle
            cycle["benchReady"] = True
            cycle["runDir"] = getattr(handle.info, "run_dir", None)
            foreground = self._command("ensure_foreground", {})
            cycle["ensureForeground"] = foreground
            if not isinstance(foreground, dict) or foreground.get("ok") is not True:
                detail = foreground.get("detail") if isinstance(foreground, dict) else "no result"
                code = foreground.get("code") if isinstance(foreground, dict) else None
                raise LabError("ENSURE_FOREGROUND_FAILED", self._safe(code or detail or "")[:300], category="PRODUCT_FAIL")
            start = self._command("start_connection", {"audio": bool(self.options.audio)})
            cycle["startConnection"] = start
            if not isinstance(start, dict) or start.get("ok") is not True:
                detail = start.get("detail") if isinstance(start, dict) else "no result"
                code = start.get("code") if isinstance(start, dict) else None
                raise LabError(
                    f"START_CONNECTION_{str(code or 'FAILED')}",
                    self._safe(detail or "")[:400],
                    category="PRODUCT_FAIL",
                )
            remaining = max(0.1, deadline - self._clock())
            status = handle.wait_for_state({"streaming"}, timeout=remaining)
            cycle["streamingStatus"] = status
            if str(status.get("state") or "") != "streaming":
                raise LabError(
                    f"WINPLAY_STATE_{str(status.get('state') or 'UNKNOWN').upper()}",
                    f"winplay entered state {status.get('state')} before streaming",
                    category="PRODUCT_FAIL",
                )
            snapshot_timeout = min(self.options.snapshot_timeout, max(0.2, deadline - self._clock()))
            snapshot = self._wait_connected_snapshot(snapshot_timeout)
            cycle["snapshot"] = snapshot.get("data")
            try:
                cycle["streamingStatus"] = handle.control.status()
            except Exception as error:  # noqa: BLE001 - keep the state captured before refresh
                cycle["streamingStatusRefreshError"] = self._safe(error)[:200]
            handle.complete("lab cycle verified")
            cycle["benchCompleteRequested"] = True
            try:
                result = handle.wait_result(timeout=self.options.complete_timeout)
            except WinPlayWaitTimeout as error:
                raise LabError("WINPLAY_EXIT_TIMEOUT", self._safe(str(error))[:300], category="PRODUCT_FAIL") from error
            cycle["runResult"] = {
                "exitCode": result.exit_code,
                "state": result.state,
                "outcomeCategory": result.outcome_category,
                "summaryPath": result.summary_path,
            }
            if result.exit_code != 0:
                raise LabError(
                    f"WINPLAY_EXIT_{result.exit_code}",
                    f"winplay state={result.state} outcome={result.outcome_category}",
                    category="PRODUCT_FAIL",
                )
            cleanup = self._stop_connection_and_wait(self.options.cleanup_timeout)
            cycle["cleanupSnapshot"] = cleanup.get("data")
            cycle["passed"] = True
            passed = True
            cycle["finishedAt"] = _iso_now()
            cycle["durationMs"] = int((self._clock() - started_monotonic) * 1000)
            return cycle
        except Exception as raw_error:  # noqa: BLE001
            error = self._coerce_lab_error(raw_error)
            cycle["passed"] = False
            cycle["finishedAt"] = _iso_now()
            cycle["durationMs"] = int((self._clock() - started_monotonic) * 1000)
            cycle["failure"] = {
                "code": error.code,
                "detail": self.redactor.redact_text(error.detail)[:600],
                "category": error.category,
            }
            diagnostics = self._collect_diagnostics(handle)
            error.cycle = cycle
            error.diagnostics = diagnostics
            raise error from raw_error
        finally:
            if handle is not None:
                try:
                    if handle.process.poll() is None:
                        try:
                            handle.abort("lab cycle failed")
                        except Exception:
                            pass
                        try:
                            handle.wait_result(timeout=3.0)
                        except Exception:
                            pass
                finally:
                    try:
                        handle.close()
                    except Exception:
                        pass
                if self._running_handle is handle:
                    self._running_handle = None
            if not passed:
                self._best_effort_stop()
            try:
                control_file.unlink()
            except OSError:
                pass

    def _wait_connected_snapshot(self, timeout: float) -> dict[str, Any]:
        deadline = self._clock() + max(0.0, timeout)
        last_data: dict[str, Any] | None = None
        while True:
            snapshot = self._require_ok("get_session_snapshot", {})
            data = snapshot.get("data") if isinstance(snapshot.get("data"), dict) else {}
            last_data = data
            if data.get("connected") is True and int(data.get("framesSent") or 0) > 0:
                requested_audio = bool(self.options.audio)
                if bool(data.get("audioEnabled")) != requested_audio:
                    raise LabError(
                        "AUDIO_MODE_MISMATCH",
                        f"snapshot audioEnabled={data.get('audioEnabled')} requested={requested_audio}",
                        category="PRODUCT_FAIL",
                    )
                return snapshot
            remaining = deadline - self._clock()
            if remaining <= 0:
                raise LabError(
                    "SNAPSHOT_NOT_CONNECTED",
                    f"phone session snapshot did not report connected within {timeout:.1f}s "
                    f"(phase={last_data.get('phase') if last_data else None}, "
                    f"framesSent={last_data.get('framesSent') if last_data else None})",
                    category="PRODUCT_FAIL",
                )
            self._sleep(min(0.25, remaining))

    def _stop_connection_and_wait(self, timeout: float) -> dict[str, Any]:
        result = self._command("stop_connection", {})
        if not isinstance(result, dict) or result.get("ok") is not True:
            detail = result.get("detail") if isinstance(result, dict) else "no result"
            raise LabError("STOP_CONNECTION_FAILED", self._safe(detail or "")[:300], category="PRODUCT_FAIL")
        deadline = self._clock() + max(0.0, timeout)
        last_data: dict[str, Any] | None = None
        while True:
            snapshot = self._require_ok("get_session_snapshot", {})
            data = snapshot.get("data") if isinstance(snapshot.get("data"), dict) else {}
            last_data = data
            if not _snapshot_busy(data):
                return snapshot
            remaining = deadline - self._clock()
            if remaining <= 0:
                raise LabError(
                    "CLEANUP_TIMEOUT",
                    f"session did not become idle within {timeout:.1f}s "
                    f"(phase={last_data.get('phase') if last_data else None}, "
                    f"active={last_data.get('active') if last_data else None})",
                    category="PRODUCT_FAIL",
                )
            self._sleep(min(0.25, remaining))

    def _best_effort_stop(self) -> None:
        try:
            if not self.bridge.wait_connected(timeout=0.1):
                return
            self.bridge.command("stop_connection", {}, timeout=min(3.0, self.options.bridge_command_timeout))
        except Exception:
            pass

    # ---- bridge command tracing ---------------------------------------
    def _command(self, name: str, args: dict[str, Any] | None = None, timeout: float | None = None) -> dict[str, Any]:
        started = self._clock()
        effective_timeout = self.options.bridge_command_timeout if timeout is None else timeout
        try:
            result = self.bridge.command(name, args or {}, timeout=effective_timeout)
        except Exception as error:
            self._command_trace.append(
                {
                    "at": _iso_now(),
                    "name": name,
                    "args": self.redactor.redact_obj(args or {}),
                    "ok": False,
                    "error": self._safe(error)[:300],
                    "errorType": type(error).__name__,
                    "durationMs": int((self._clock() - started) * 1000),
                }
            )
            raise
        if not isinstance(result, dict):
            raise BridgeError(f"bridge command '{name}' returned a non-object result")
        safe_result = self.redactor.redact_obj(result)
        self._command_trace.append(
            {
                "at": _iso_now(),
                "name": name,
                "args": self.redactor.redact_obj(args or {}),
                "ok": bool(result.get("ok")),
                "code": safe_result.get("code"),
                "detail": safe_result.get("detail"),
                "result": safe_result,
                "durationMs": int((self._clock() - started) * 1000),
            }
        )
        return result

    def _require_ok(self, name: str, args: dict[str, Any] | None = None) -> dict[str, Any]:
        result = self._command(name, args or {})
        if result.get("ok") is not True:
            detail = result.get("detail")
            code = result.get("code")
            raise LabError(
                f"{name.upper()}_FAILED",
                self._safe(f"{code or ''} {detail or ''}").strip()[:400],
                category="PRODUCT_FAIL",
            )
        return result

    def _coerce_lab_error(self, error: BaseException) -> LabError:
        if isinstance(error, LabError):
            return error
        if isinstance(error, WinPlayControlError):
            return LabError(error.code or "WINPLAY_PREFLIGHT_FAILED", self._safe(error.detail or str(error))[:500], category="ENV_ERROR")
        if isinstance(error, WinPlayError):
            return LabError("WINPLAY_FAILED", self._safe(str(error))[:500], category="PRODUCT_FAIL")
        if isinstance(error, BridgeError):
            return LabError("BRIDGE_COMMAND_FAILED", self._safe(str(error))[:400], category="PRODUCT_FAIL")
        if isinstance(error, AdbError):
            return LabError("ADB_ENV_ERROR", self._safe(str(error))[:300], category="ENV_ERROR")
        return LabError("UNEXPECTED_ERROR", self._safe(str(error))[:400], category="PRODUCT_FAIL")

    # ---- diagnostics / failure bundle ---------------------------------
    def _collect_diagnostics(self, handle: WinPlayRun | None) -> dict[str, Any]:
        diagnostics: dict[str, Any] = {
            "capturedAt": _iso_now(),
            "bridge": {
                "connected": self._bridge_is_connected(),
                "device": self._bridge_device_info(),
                "eventsTail": self._bridge_events_tail(100),
                "logsTail": self._bridge_logs_tail(200),
            },
            "phone": {},
            "winplay": {},
        }
        if diagnostics["bridge"]["connected"]:
            for key, command_name in (("snapshot", "get_session_snapshot"), ("appHealth", "get_app_health")):
                try:
                    result = self._command(command_name, {})
                    diagnostics["phone"][key] = result.get("data")
                except Exception as error:  # noqa: BLE001
                    diagnostics["phone"][f"{key}Error"] = self._safe(error)[:200]
        if handle is not None:
            try:
                diagnostics["winplay"]["status"] = handle.control.status()
            except Exception as error:  # noqa: BLE001
                diagnostics["winplay"]["statusError"] = self._safe(error)[:200]
            try:
                diagnostics["winplay"]["eventsTail"] = handle.events_snapshot(limit=200)
            except Exception:
                diagnostics["winplay"]["eventsTail"] = []
            diagnostics["winplay"]["sseError"] = getattr(handle, "sse_error", None)
            run_dir = None
            info = getattr(handle, "info", None)
            if info is not None and getattr(info, "run_dir", None):
                run_dir = Path(info.run_dir)
            summary = self._read_json_safe((run_dir / "summary.json") if run_dir else None)
            if summary is not None:
                diagnostics["winplay"]["summary"] = summary
            if run_dir is not None:
                diagnostics["winplay"]["conformance"] = self._read_json_safe(run_dir / "conformance.json")
                diagnostics["winplay"]["runDir"] = str(run_dir)
        return diagnostics

    def _build_failure_bundle(
        self,
        kind: str,
        suite_id: str,
        error: LabError,
        cycle: dict[str, Any] | None,
        diagnostics: dict[str, Any],
    ) -> dict[str, Any]:
        cycle_copy = {key: value for key, value in (cycle or {}).items() if key != "commands"}
        return {
            "schema": "mcarplay-lab-failure-bundle/v1",
            "createdAt": _iso_now(),
            "suite": {"kind": kind, "id": suite_id},
            "failure": {
                "code": error.code,
                "detail": error.detail,
                "category": error.category,
                "cycle": cycle.get("cycle") if cycle else None,
                "runId": cycle.get("runId") if cycle else None,
            },
            "options": {
                "package": self.options.package,
                "audio": bool(self.options.audio),
                "reconnectCycles": int(self.options.reconnect_cycles),
            },
            "preflight": self._preflight,
            "device": {
                "package": self.options.package,
                "bridge": self._bridge_device_info(),
                "summary": self._device_summary,
            },
            "cycle": cycle_copy or None,
            "commands": (cycle or {}).get("commands", self._command_trace)[-100:],
            "diagnostics": diagnostics,
        }

    def _write_failure_artifacts(
        self,
        suite_dir: Path,
        bundle: dict[str, Any],
    ) -> tuple[Path, Path, dict[str, Any]]:
        safe_bundle = self.redactor.redact_obj(bundle)
        bundle_path = suite_dir / "failure-bundle.json"
        self._write_json(bundle_path, safe_bundle)
        if self._analyzer is None:
            analysis: dict[str, Any] = {
                "schema": "mcarplay-lab-failure-analysis/v1",
                "status": "skipped",
                "reason": "analyzer not configured",
            }
        else:
            try:
                result = self._analyzer(safe_bundle)
                analysis = result if isinstance(result, dict) else {
                    "schema": "mcarplay-lab-failure-analysis/v1",
                    "status": "error",
                    "error": "analyzer returned a non-object result",
                }
            except Exception as error:  # noqa: BLE001 - analyzer must not hide the failure
                analysis = {
                    "schema": "mcarplay-lab-failure-analysis/v1",
                    "status": "error",
                    "error": self._safe(error)[:500],
                }
        analysis_path = suite_dir / "failure-analysis.json"
        self._write_json(analysis_path, analysis)
        return bundle_path, analysis_path, analysis

    # ---- small helpers -------------------------------------------------
    def _safe(self, value: Any) -> str:
        return self.redactor.redact_text(value)

    def _write_json(self, path: Path, data: dict[str, Any]) -> None:
        safe = self.redactor.redact_obj(data)
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_suffix(path.suffix + f".{os.getpid()}.tmp")
        temporary.write_text(json.dumps(safe, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        try:
            os.chmod(temporary, 0o600)
        except OSError:
            pass
        os.replace(temporary, path)

    @staticmethod
    def _read_json_safe(path: Path | None) -> Any:
        if path is None:
            return None
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            return None

    def _bridge_is_connected(self) -> bool:
        try:
            return bool(self.bridge.wait_connected(timeout=0.0))
        except Exception:
            return False

    def _bridge_device_info(self) -> dict[str, Any]:
        getter = getattr(self.bridge, "device_info", None)
        if callable(getter):
            try:
                value = getter()
                return value if isinstance(value, dict) else {}
            except Exception:
                return {}
        return {}

    def _bridge_events_tail(self, limit: int) -> list[dict[str, Any]]:
        getter = getattr(self.bridge, "events_snapshot", None)
        if not callable(getter):
            return []
        try:
            value = getter()
            return list(value)[-limit:] if isinstance(value, list) else []
        except Exception:
            return []

    def _bridge_logs_tail(self, limit: int) -> list[dict[str, Any]]:
        getter = getattr(self.bridge, "logs_since", None)
        if not callable(getter):
            return []
        try:
            value = getter(0)
            return list(value)[-limit:] if isinstance(value, list) else []
        except Exception:
            return []


def _snapshot_busy(data: Any) -> bool:
    if not isinstance(data, dict):
        return False
    return any(
        bool(data.get(key))
        for key in ("active", "sessionRunning", "sessionStarting", "disconnecting")
    )


def build_lab_orchestrator(
    options: LabOptions,
    *,
    redactor: Redactor | None = None,
    adb: Any | None = None,
    bridge: Any | None = None,
    run_factory: Any | None = None,
) -> LabOrchestrator:
    """Production wiring: ADB + LocalBridgeServer + WinPlayLauncher."""
    redactor = redactor or Redactor()
    redactor.add_secret(options.pair_code)
    if options.serial:
        redactor.add_secret(options.serial)
    adb = adb or AdbClient(adb_path=options.adb_path, serial=options.serial)
    bridge = bridge or LocalBridgeServer(
        pair_code=options.pair_code,
        port=options.bridge_port,
        redactor=redactor,
        command_timeout=options.bridge_command_timeout,
    )
    launcher = run_factory or WinPlayLauncher(
        winplay_root=options.winplay_root,
        redactor=redactor,
        node_path=options.node_path,
        launch_timeout=options.launch_timeout,
    )

    def analyzer(bundle: dict[str, Any]) -> dict[str, Any]:
        if not options.enable_llm:
            return {
                "schema": "mcarplay-lab-failure-analysis/v1",
                "status": "skipped",
                "reason": "llm analysis disabled",
            }
        return analyze_failure(bundle, config=options.llm_config, redactor=redactor)

    return LabOrchestrator(
        options=options,
        adb=adb,
        bridge=bridge,
        run_factory=launcher,
        redactor=redactor,
        analyzer=analyzer,
    )
