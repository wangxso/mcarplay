from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from typing import Any

from tools.lab.adb import AdbError
from tools.lab.orchestrator import LabOptions, LabOrchestrator, build_lab_orchestrator
from tools.lab.redaction import Redactor
from tools.lab.tests.fakes import FakeAdb, FakeBridge, FakeRunFactory
from tools.lab.winplay import WinPlayControlError

PAIR_CODE = "PAIR-CODE-SECRET-42"
SERIAL = "ADB-SERIAL-SECRET-42"


class OrchestratorTest(unittest.TestCase):
    def _options(self, directory: Path, **overrides: Any) -> LabOptions:
        winplay_root = directory / "winplay"
        winplay_root.mkdir(exist_ok=True)
        template = directory / "config" / "run.json"
        template.parent.mkdir(exist_ok=True)
        template.write_text(
            json.dumps(
                {
                    "schema": "winplay-bench-run/v1",
                    "runId": "template",
                    "profile": "off",
                    "scenario": "scenarios/empty.json",
                    "auth": {"dir": "secrets"},
                    "state": {"mode": "ephemeral"},
                    "outputDir": "out",
                }
            ),
            encoding="utf-8",
        )
        values: dict[str, Any] = {
            "winplay_root": winplay_root,
            "config_template": template,
            "evidence_root": directory / "evidence",
            "package": "com.mcarplay.app.rd",
            "pair_code": PAIR_CODE,
            "serial": SERIAL,
            "enable_llm": False,
            "bridge_command_timeout": 1.0,
            "bridge_connect_timeout": 0.01,
            "cycle_timeout": 5.0,
            "launch_timeout": 1.0,
            "complete_timeout": 1.0,
            "cleanup_timeout": 1.0,
            "snapshot_timeout": 0.5,
        }
        values.update(overrides)
        return LabOptions(**values)

    def _make(
        self,
        *,
        adb: Any | None = None,
        bridge: Any | None = None,
        run_factory: Any | None = None,
        analyzer: Any | None = None,
        **option_overrides: Any,
    ) -> tuple[LabOrchestrator, FakeAdb, FakeBridge, FakeRunFactory, Path]:
        directory = Path(tempfile.mkdtemp(prefix="lab-orch-test-"))
        self.addCleanup(lambda: _rmtree(directory))
        options = self._options(directory, **option_overrides)
        adb = adb or FakeAdb(serial=SERIAL)
        bridge = bridge or FakeBridge(pair_code=PAIR_CODE)
        run_factory = run_factory or FakeRunFactory()
        orchestrator = LabOrchestrator(
            options=options,
            adb=adb,
            bridge=bridge,
            run_factory=run_factory,
            redactor=Redactor(),
            analyzer=analyzer,
        )
        return orchestrator, adb, bridge, run_factory, directory

    def _all_evidence_text(self, directory: Path) -> str:
        chunks: list[str] = []
        for path in sorted((directory / "evidence").rglob("*")):
            if path.is_file():
                chunks.append(path.read_text(encoding="utf-8"))
        return "\n".join(chunks)

    def test_cold_start_success_writes_redacted_report(self) -> None:
        orchestrator, adb, bridge, factory, directory = self._make(restart_app=True)
        report = orchestrator.run_cold_start()

        self.assertEqual("mcarplay-lab-report/v1", report["schema"])
        self.assertTrue(report["passed"])
        self.assertEqual("PASS", report["outcomeCategory"])
        self.assertEqual(0, report["exitCode"])
        self.assertEqual("cold-start", report["suite"]["kind"])
        self.assertEqual(1, len(report["cycles"]))
        cycle = report["cycles"][0]
        self.assertTrue(cycle["passed"])
        self.assertTrue(cycle["benchReady"])
        self.assertTrue(cycle["benchCompleteRequested"])
        self.assertEqual(0, cycle["runResult"]["exitCode"])
        self.assertEqual("passed", cycle["runResult"]["state"])
        start_entries = [entry for entry in cycle["commands"] if entry["name"] == "start_connection"]
        self.assertEqual({"audio": False}, start_entries[0]["args"])
        self.assertTrue(start_entries[0]["ok"])
        self.assertEqual("CONNECTED", cycle["snapshot"]["phase"])

        self.assertTrue(bridge.started)
        self.assertTrue(bridge.stopped)
        self.assertEqual([18787], adb.reverse_ports)
        self.assertEqual(18787, adb.calls[1][1])
        self.assertEqual([("force_stop", "com.mcarplay.app.rd")], [call for call in adb.calls if call[0] == "force_stop"])
        call_names = [call[0] for call in adb.calls]
        self.assertLess(call_names.index("force_stop"), call_names.index("ensure_app_running"))
        self.assertEqual(1, len(factory.calls))
        names = [name for name, _ in bridge.calls]
        self.assertEqual(
            [
                "get_app_health",
                "get_runtime_capabilities",
                "get_permission_state",
                "get_session_snapshot",
                "ensure_foreground",
                "start_connection",
                "get_session_snapshot",
                "stop_connection",
                "get_session_snapshot",
            ],
            names,
        )
        self.assertIn("get_app_health", report["preflight"])
        self.assertIn("get_runtime_capabilities", report["preflight"])
        self.assertIn("get_permission_state", report["preflight"])
        report_path = directory / "evidence" / report["suite"]["id"] / "lab-report.json"
        self.assertTrue(report_path.is_file())
        self.assertEqual(report, json.loads(report_path.read_text(encoding="utf-8")))
        evidence = self._all_evidence_text(directory)
        self.assertNotIn(PAIR_CODE, evidence)
        self.assertNotIn(SERIAL, evidence)
        self.assertFalse((report_path.parent / "failure-bundle.json").exists())

    def test_audio_request_is_forwarded_and_mismatch_fails(self) -> None:
        orchestrator, _adb, bridge, _factory, _directory = self._make(audio=True)
        report = orchestrator.run_cold_start()
        self.assertTrue(report["passed"])
        start_calls = [args for name, args in bridge.calls if name == "start_connection"]
        self.assertEqual([{"audio": True}], start_calls)

        def mismatch(result: dict[str, Any]) -> dict[str, Any]:
            if result["data"]["active"]:
                result["data"]["audioEnabled"] = False
            return result

        bridge2 = FakeBridge(pair_code=PAIR_CODE, snapshot_override=mismatch)
        orchestrator2, _adb2, _bridge2, _factory2, directory2 = self._make(audio=True, bridge=bridge2)
        report2 = orchestrator2.run_cold_start()
        self.assertFalse(report2["passed"])
        self.assertEqual(1, report2["exitCode"])
        self.assertEqual("AUDIO_MODE_MISMATCH", report2["failure"]["code"])
        self.assertEqual("PRODUCT_FAIL", report2["failure"]["category"])
        self.assertTrue((directory2 / "evidence" / report2["suite"]["id"] / "failure-bundle.json").is_file())

    def test_busy_pre_snapshot_is_stopped_before_cycle(self) -> None:
        calls = {"snapshot": 0}

        def busy_first(result: dict[str, Any]) -> dict[str, Any]:
            calls["snapshot"] += 1
            if calls["snapshot"] == 1:
                result["data"].update(
                    {
                        "phase": "CONNECTED",
                        "active": True,
                        "connected": True,
                        "sessionRunning": True,
                        "videoRunning": True,
                        "framesSent": 10,
                    }
                )
            return result

        bridge = FakeBridge(pair_code=PAIR_CODE, snapshot_override=busy_first)
        orchestrator, _adb, bridge, _factory, _directory = self._make(bridge=bridge)
        report = orchestrator.run_cold_start()
        self.assertTrue(report["passed"])
        names = [name for name, _ in bridge.calls]
        self.assertEqual(2, names.count("stop_connection"))
        self.assertLess(names.index("stop_connection"), names.index("ensure_foreground"))

    def test_snapshot_timeout_and_process_start_failure(self) -> None:
        def never_connected(result: dict[str, Any]) -> dict[str, Any]:
            if result["data"]["active"]:
                result["data"]["connected"] = False
                result["data"]["framesSent"] = 0
                result["data"]["videoRunning"] = False
            return result

        bridge = FakeBridge(pair_code=PAIR_CODE, snapshot_override=never_connected)
        orchestrator, _adb, _bridge, _factory, directory = self._make(bridge=bridge, snapshot_timeout=0.05)
        report = orchestrator.run_cold_start()
        self.assertEqual(1, report["exitCode"])
        self.assertEqual("SNAPSHOT_NOT_CONNECTED", report["failure"]["code"])
        self.assertEqual("PRODUCT_FAIL", report["failure"]["category"])
        self.assertTrue((directory / "evidence" / report["suite"]["id"] / "failure-bundle.json").is_file())

        factory = FakeRunFactory(start_error=WinPlayControlError("PREFLIGHT_FAILED", "adapter missing"))
        orchestrator2, _adb2, _bridge2, _factory2, _directory2 = self._make(run_factory=factory)
        report2 = orchestrator2.run_cold_start()
        self.assertEqual(2, report2["exitCode"])
        self.assertEqual("ENV_ERROR", report2["outcomeCategory"])
        self.assertEqual("PREFLIGHT_FAILED", report2["failure"]["code"])

    def test_start_connection_failure_writes_redacted_failure_bundle_and_calls_analyzer(self) -> None:
        secret_detail = f"pair {PAIR_CODE} serial {SERIAL} ssid=HomeNetwork token=abc123"
        captured: list[dict[str, Any]] = []

        def analyzer(bundle: dict[str, Any]) -> dict[str, Any]:
            captured.append(bundle)
            return {
                "schema": "mcarplay-lab-failure-analysis/v1",
                "status": "completed",
                "model": "local-model",
                "analysis": "hypothesis and next deterministic check",
            }

        bridge = FakeBridge(
            pair_code=PAIR_CODE,
            start_connection_failure={"ok": False, "code": "CARWITH_UNAVAILABLE", "detail": secret_detail},
            logs=[{"seq": 1, "text": f"log {PAIR_CODE} ssid=HomeNetwork"}],
            events=[{"at": "2026-12-16T00:00:00Z", "kind": "log", "data": {"detail": f"token={PAIR_CODE}"}}],
        )
        run_factory = FakeRunFactory(
            handle_overrides={
                "events": [{"sequence": 1, "type": "run.state", "data": {"detail": PAIR_CODE}}],
                "summary": {"state": "failed", "outcomeCategory": "PRODUCT_FAIL"},
            }
        )
        orchestrator, _adb, bridge, factory, directory = self._make(
            bridge=bridge,
            run_factory=run_factory,
            analyzer=analyzer,
        )
        report = orchestrator.run_cold_start()

        self.assertFalse(report["passed"])
        self.assertEqual("PRODUCT_FAIL", report["outcomeCategory"])
        self.assertEqual(1, report["exitCode"])
        self.assertEqual("START_CONNECTION_CARWITH_UNAVAILABLE", report["failure"]["code"])
        self.assertEqual(1, report["failure"]["cycle"])
        self.assertEqual("completed", report["failure"]["analysisStatus"])
        self.assertEqual(1, len(captured))
        bundle_text = json.dumps(captured[0], ensure_ascii=False)
        for forbidden in (PAIR_CODE, SERIAL, "HomeNetwork", "abc123"):
            self.assertNotIn(forbidden, bundle_text)
        bundle = captured[0]
        self.assertEqual("mcarplay-lab-failure-bundle/v1", bundle["schema"])
        self.assertEqual("START_CONNECTION_CARWITH_UNAVAILABLE", bundle["failure"]["code"])
        self.assertIn("logsTail", bundle["diagnostics"]["bridge"])
        self.assertTrue(bundle["diagnostics"]["bridge"]["logsTail"])
        self.assertTrue(bundle["diagnostics"]["bridge"]["eventsTail"])
        self.assertTrue(bundle["diagnostics"]["winplay"]["eventsTail"])
        self.assertIn("start_connection", [entry["name"] for entry in bundle["commands"]])
        self.assertEqual(1, len(factory.handles))
        handle = factory.handles[0]
        self.assertEqual(["lab cycle failed"], handle.abort_calls)
        self.assertTrue(handle.closed)

        suite_dir = directory / "evidence" / report["suite"]["id"]
        bundle_path = Path(report["failureBundle"])
        analysis_path = Path(report["failureAnalysis"])
        self.assertEqual(suite_dir / "failure-bundle.json", bundle_path)
        self.assertEqual(suite_dir / "failure-analysis.json", analysis_path)
        self.assertTrue(bundle_path.is_file())
        self.assertTrue(analysis_path.is_file())
        evidence = self._all_evidence_text(directory)
        for forbidden in (PAIR_CODE, SERIAL, "HomeNetwork", "abc123"):
            self.assertNotIn(forbidden, evidence)

    def test_analyzer_exception_does_not_mask_original_failure(self) -> None:
        def exploding_analyzer(bundle: dict[str, Any]) -> dict[str, Any]:
            raise RuntimeError(f"llm failed with {PAIR_CODE}")

        bridge = FakeBridge(
            pair_code=PAIR_CODE,
            start_connection_failure={"ok": False, "code": "BLUETOOTH_PERMISSION_DENIED", "detail": "denied"},
        )
        orchestrator, _adb, _bridge, _factory, directory = self._make(bridge=bridge, analyzer=exploding_analyzer)
        report = orchestrator.run_cold_start()
        self.assertEqual(1, report["exitCode"])
        self.assertEqual("START_CONNECTION_BLUETOOTH_PERMISSION_DENIED", report["failure"]["code"])
        self.assertEqual("error", report["failure"]["analysisStatus"])
        analysis = json.loads(Path(report["failureAnalysis"]).read_text(encoding="utf-8"))
        self.assertEqual("error", analysis["status"])
        self.assertNotIn(PAIR_CODE, analysis["error"])
        self.assertNotIn(PAIR_CODE, self._all_evidence_text(directory))

    def test_environment_errors_exit_two_and_are_redacted(self) -> None:
        cases = [
            (
                "adb unauthorized",
                {"adb": FakeAdb(serial=SERIAL, resolve_error=AdbError(f"device {SERIAL} unauthorized"))},
                "ADB_SETUP_FAILED",
            ),
            (
                "app missing",
                {"adb": FakeAdb(serial=SERIAL, installed=False)},
                "APP_NOT_INSTALLED",
            ),
            (
                "bridge not connected",
                {"bridge": FakeBridge(pair_code=PAIR_CODE, connected=False)},
                "BRIDGE_NOT_CONNECTED",
            ),
            (
                "bridge start error",
                {"bridge": FakeBridge(pair_code=PAIR_CODE, start_error=RuntimeError(f"bind failed {PAIR_CODE}"))},
                "BRIDGE_SERVER_START_FAILED",
            ),
            (
                "app launch error",
                {"adb": FakeAdb(serial=SERIAL, launch_error=AdbError(f"launch {SERIAL} failed"))},
                "APP_LAUNCH_FAILED",
            ),
        ]
        for label, fake_kwargs, expected_code in cases:
            with self.subTest(label):
                orchestrator, _adb, _bridge, _factory, directory = self._make(**fake_kwargs)
                report = orchestrator.run_cold_start()
                self.assertFalse(report["passed"])
                self.assertEqual("ENV_ERROR", report["outcomeCategory"])
                self.assertEqual(2, report["exitCode"])
                self.assertEqual(expected_code, report["failure"]["code"])
                self.assertTrue((directory / "evidence" / report["suite"]["id"] / "failure-bundle.json").is_file())
                evidence = self._all_evidence_text(directory)
                self.assertNotIn(PAIR_CODE, evidence)
                self.assertNotIn(SERIAL, evidence)

    def test_reconnect_runs_twenty_cycles_with_shared_persistent_state(self) -> None:
        analyzer_calls: list[dict[str, Any]] = []

        def analyzer(bundle: dict[str, Any]) -> dict[str, Any]:
            analyzer_calls.append(bundle)
            return {"schema": "mcarplay-lab-failure-analysis/v1", "status": "completed", "analysis": "x"}

        orchestrator, adb, _bridge, factory, directory = self._make(analyzer=analyzer)
        report = orchestrator.run_reconnect()

        self.assertTrue(report["passed"])
        self.assertEqual(0, report["exitCode"])
        self.assertEqual("reconnect", report["suite"]["kind"])
        self.assertEqual(20, len(report["cycles"]))
        self.assertEqual([], analyzer_calls)
        self.assertEqual(20, adb.process_check_count)
        self.assertEqual(20, len(factory.calls))
        suite_prefix = report["suite"]["id"]
        self.assertEqual(
            [f"{suite_prefix}-c{index:02d}" for index in range(1, 21)],
            [cycle["runId"] for cycle in report["cycles"]],
        )
        for cycle in report["cycles"]:
            self.assertTrue(cycle["passed"])
            self.assertTrue(cycle["processAliveBefore"])
        state_dirs = set()
        for call in factory.calls:
            config = factory.captured_configs[call["runId"]]
            self.assertEqual("persistent", config["state"]["mode"])
            state_dir = Path(config["state"]["dir"])
            self.assertTrue(state_dir.is_absolute())
            state_dirs.add(str(state_dir))
            self.assertEqual(Path(call["workDir"]), state_dir.parent)
            self.assertEqual(str(state_dir), config["state"]["dir"])
            output_dir = Path(config["outputDir"])
            self.assertEqual((directory / "evidence" / suite_prefix / "winplay").resolve(), output_dir.resolve())
        self.assertEqual(1, len(state_dirs))
        # Derived configs (which contain absolute private paths) are removed with
        # the suite work directory; only redacted evidence remains.
        evidence = self._all_evidence_text(directory)
        self.assertNotIn(PAIR_CODE, evidence)
        self.assertNotIn(SERIAL, evidence)
        self.assertNotIn(next(iter(state_dirs)), evidence)

    def test_reconnect_fails_fast_when_app_process_dies(self) -> None:
        call_count = {"count": 0}

        def alive(_index: int) -> bool:
            call_count["count"] += 1
            return call_count["count"] < 3

        analyzer_calls: list[dict[str, Any]] = []

        def analyzer(bundle: dict[str, Any]) -> dict[str, Any]:
            analyzer_calls.append(bundle)
            return {"schema": "mcarplay-lab-failure-analysis/v1", "status": "completed", "analysis": "x"}

        adb = FakeAdb(serial=SERIAL, process_alive=alive)
        orchestrator, _adb, _bridge, factory, _directory = self._make(
            adb=adb,
            analyzer=analyzer,
            reconnect_cycles=10,
        )
        report = orchestrator.run_reconnect()

        self.assertFalse(report["passed"])
        self.assertEqual(1, report["exitCode"])
        self.assertEqual("APP_PROCESS_NOT_RUNNING", report["failure"]["code"])
        self.assertEqual(3, report["failure"]["cycle"])
        self.assertEqual(3, len(report["cycles"]))
        self.assertFalse(report["cycles"][-1]["passed"])
        self.assertEqual("APP_PROCESS_NOT_RUNNING", report["cycles"][-1]["failure"]["code"])
        self.assertEqual(2, len(factory.calls))
        self.assertEqual(1, len(analyzer_calls))
        self.assertEqual(3, adb.process_check_count)

    def test_build_lab_orchestrator_wires_disabled_llm_analyzer(self) -> None:
        directory = Path(tempfile.mkdtemp(prefix="lab-orch-test-"))
        self.addCleanup(lambda: _rmtree(directory))
        options = self._options(directory, enable_llm=False)
        bridge = FakeBridge(
            pair_code=PAIR_CODE,
            start_connection_failure={"ok": False, "code": "CARWITH_UNAVAILABLE", "detail": "missing"},
        )
        orchestrator = build_lab_orchestrator(
            options,
            adb=FakeAdb(serial=SERIAL),
            bridge=bridge,
            run_factory=FakeRunFactory(),
        )
        self.assertIsInstance(orchestrator, LabOrchestrator)
        report = orchestrator.run_cold_start()
        self.assertEqual(1, report["exitCode"])
        analysis = json.loads(Path(report["failureAnalysis"]).read_text(encoding="utf-8"))
        self.assertEqual("skipped", analysis["status"])
        self.assertEqual("llm analysis disabled", analysis["reason"])


def _rmtree(path: Path) -> None:
    import shutil

    shutil.rmtree(path, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
