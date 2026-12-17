from __future__ import annotations

import io
import json
import os
import unittest
from unittest import mock

from tools.lab import cli

PAIR_CODE = "PAIR-CODE-SECRET-42"


class _FakeOrchestrator:
    def __init__(self, report: dict, error: Exception | None = None) -> None:
        self.report = report
        self.error = error
        self.cold_start_calls = 0
        self.reconnect_calls = 0

    def run_cold_start(self) -> dict:
        self.cold_start_calls += 1
        if self.error is not None:
            raise self.error
        return self.report

    def run_reconnect(self) -> dict:
        self.reconnect_calls += 1
        if self.error is not None:
            raise self.error
        return self.report


class CliTest(unittest.TestCase):
    def _base_args(self, command: str = "cold-start") -> list[str]:
        return [
            command,
            "--winplay-root",
            "C:/winplay",
            "--config",
            "C:/configs/run.json",
            "--evidence-dir",
            "C:/evidence",
        ]

    def test_missing_pair_code_returns_json_error_exit_two(self) -> None:
        with mock.patch.dict(os.environ, {}, clear=True):
            out = io.StringIO()
            code = cli.main(self._base_args(), stdout=out)
        self.assertEqual(2, code)
        payload = json.loads(out.getvalue())
        self.assertEqual("mcarplay-lab-cli-error/v1", payload["schema"])
        self.assertFalse(payload["ok"])
        self.assertEqual(2, payload["exitCode"])
        self.assertIn("LAB_BRIDGE_PAIR_CODE", payload["error"])

    def test_invalid_port_and_custom_pair_code_env(self) -> None:
        with mock.patch.dict(os.environ, {"CUSTOM_CODE": PAIR_CODE}, clear=True):
            out = io.StringIO()
            code = cli.main(
                self._base_args() + ["--pair-code-env", "CUSTOM_CODE", "--port", "70000"],
                stdout=out,
            )
            self.assertEqual(2, code)
            self.assertIn("port", json.loads(out.getvalue())["error"])
        with mock.patch.dict(os.environ, {}, clear=True):
            out_missing = io.StringIO()
            code_missing = cli.main(
                self._base_args() + ["--pair-code-env", "CUSTOM_CODE"],
                stdout=out_missing,
            )
            self.assertEqual(2, code_missing)
            self.assertIn("CUSTOM_CODE", json.loads(out_missing.getvalue())["error"])

    def test_cold_start_cli_builds_options_and_prints_report(self) -> None:
        report = {"schema": "mcarplay-lab-report/v1", "passed": True, "exitCode": 0}
        fake = _FakeOrchestrator(report)
        captured: dict = {}
        with mock.patch.dict(os.environ, {"LAB_BRIDGE_PAIR_CODE": PAIR_CODE}, clear=True):
            with mock.patch.object(cli, "build_lab_orchestrator") as builder:
                def build(options):
                    captured["options"] = options
                    return fake
                builder.side_effect = build
                out = io.StringIO()
                code = cli.main(
                    self._base_args("cold-start")
                    + ["--package", "com.example.rd", "--audio", "--port", "0", "--restart-app", "--cycle-timeout", "42"],
                    stdout=out,
                )
        self.assertEqual(0, code)
        self.assertEqual(report, json.loads(out.getvalue()))
        self.assertEqual(1, fake.cold_start_calls)
        self.assertEqual(0, fake.reconnect_calls)
        options = captured["options"]
        self.assertEqual(PAIR_CODE, options.pair_code)
        self.assertEqual("com.example.rd", options.package)
        self.assertTrue(options.audio)
        self.assertTrue(options.restart_app)
        self.assertEqual(0, options.bridge_port)
        self.assertEqual(42.0, options.cycle_timeout)
        self.assertTrue(options.enable_llm)
        self.assertEqual(20, options.reconnect_cycles)
        self.assertNotIn(PAIR_CODE, repr(options))

    def test_reconnect_cli_options_and_exit_code_propagation(self) -> None:
        report = {"schema": "mcarplay-lab-report/v1", "passed": False, "exitCode": 1}
        fake = _FakeOrchestrator(report)
        captured: dict = {}
        with mock.patch.dict(os.environ, {"LAB_BRIDGE_PAIR_CODE": PAIR_CODE}, clear=True):
            with mock.patch.object(cli, "build_lab_orchestrator") as builder:
                def build(options):
                    captured["options"] = options
                    return fake
                builder.side_effect = build
                out = io.StringIO()
                code = cli.main(
                    self._base_args("reconnect") + ["--cycles", "7", "--no-llm"],
                    stdout=out,
                )
        self.assertEqual(1, code)
        self.assertEqual(report, json.loads(out.getvalue()))
        self.assertEqual(1, fake.reconnect_calls)
        options = captured["options"]
        self.assertEqual(7, options.reconnect_cycles)
        self.assertFalse(options.enable_llm)
        self.assertFalse(options.audio)

    def test_builder_exception_is_redacted_json_error_exit_two(self) -> None:
        with mock.patch.dict(os.environ, {"LAB_BRIDGE_PAIR_CODE": PAIR_CODE}, clear=True):
            with mock.patch.object(cli, "build_lab_orchestrator", side_effect=RuntimeError(f"boom {PAIR_CODE}")):
                out = io.StringIO()
                code = cli.main(self._base_args(), stdout=out)
        self.assertEqual(2, code)
        text = out.getvalue()
        self.assertNotIn(PAIR_CODE, text)
        payload = json.loads(text)
        self.assertEqual(2, payload["exitCode"])
        self.assertIn("<redacted>", payload["error"])

    def test_parser_defaults(self) -> None:
        parser = cli.build_parser()
        args = parser.parse_args(self._base_args())
        self.assertEqual("cold-start", args.command)
        self.assertEqual("com.mcarplay.app.rd", args.package)
        self.assertEqual(8787, args.port)
        self.assertFalse(args.audio)
        self.assertFalse(args.restart_app)
        self.assertEqual("LAB_BRIDGE_PAIR_CODE", args.pair_code_env)
        reconnect = parser.parse_args(self._base_args("reconnect"))
        self.assertEqual(20, reconnect.cycles)


if __name__ == "__main__":
    unittest.main()
