from __future__ import annotations

import json
import os
import subprocess
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

from tools.lab.tests.fakes import FakeProcess
from tools.lab.winplay import (
    BenchControlClient,
    WinPlayControlError,
    WinPlayError,
    WinPlayHttpError,
    WinPlayRun,
    WinPlayWaitTimeout,
    parse_control_document,
    wait_for_control_file,
    write_derived_config,
)


def _control_doc(
    port: int,
    *,
    run_id: str = "run-1",
    control_token: str = "CTRL-SECRET-123",
    read_token: str = "READ-SECRET-456",
    ready: bool = True,
    run_dir: str | None = None,
) -> dict[str, Any]:
    base = f"http://127.0.0.1:{port}"
    return {
        "schema": "winplay-bench-control/v2",
        "ok": True,
        "ready": ready,
        "runId": run_id,
        "pid": 1234,
        "controlToken": control_token,
        "readToken": read_token,
        "controlUrl": f"{base}/v1/control",
        "statusUrl": f"{base}/v1/status",
        "eventsUrl": f"{base}/v1/events",
        "completeUrl": f"{base}/v1/complete",
        "abortUrl": f"{base}/v1/abort",
        "metadataUrl": f"{base}/v1/metadata",
        "runDir": run_dir or str(Path(tempfile.gettempdir()) / "winplay-run-1"),
    }


class _MockHandler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return None

    def _send_json(self, status: int, payload: dict[str, Any]) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _authorized(self, token: str) -> bool:
        return self.headers.get("Authorization") == f"Bearer {token}"

    def do_GET(self) -> None:  # noqa: N802
        if self.path == "/v1/status":
            if not self._authorized(self.server.read_token):  # type: ignore[attr-defined]
                self._send_json(401, {"ok": False, "error": "invalid read token"})
                return
            status_code = self.server.status_http_error  # type: ignore[attr-defined]
            if status_code:
                self._send_json(status_code, {"ok": False, "error": "status unavailable"})
                return
            self._send_json(200, {"ok": True, "status": {"schema": "winplay-bench-status/v1", "runId": self.server.run_id, "state": self.server.status_state}})  # type: ignore[attr-defined]
            return
        if self.path == "/v1/events":
            if not self._authorized(self.server.read_token):  # type: ignore[attr-defined]
                self._send_json(401, {"ok": False, "error": "invalid read token"})
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            events = self.server.sse_events  # type: ignore[attr-defined]
            self.wfile.write(b": heartbeat\n\n")
            for event in events:
                data = json.dumps(event, separators=(",", ":"))
                self.wfile.write(f"event: message\ndata: {data}\n\n".encode("utf-8"))
            self.wfile.flush()
            return
        self._send_json(404, {"ok": False, "error": "not found"})

    def do_POST(self) -> None:  # noqa: N802
        if not self._authorized(self.server.control_token):  # type: ignore[attr-defined]
            self._send_json(401, {"ok": False, "error": "invalid control token"})
            return
        length = int(self.headers.get("Content-Length") or "0")
        raw = self.rfile.read(length) if length else b"{}"
        body = json.loads(raw.decode("utf-8")) if raw else {}
        self.server.requests.append({"path": self.path, "body": body})  # type: ignore[attr-defined]
        if self.path == "/v1/control":
            self._send_json(200, {"ok": True, "result": {"action": body}})
        elif self.path == "/v1/metadata":
            self._send_json(200, {"ok": True, "result": {"metadata": body}})
        elif self.path == "/v1/complete":
            self._send_json(202, {"ok": True, "state": "completing"})
        elif self.path == "/v1/abort":
            self._send_json(202, {"ok": True, "state": "aborting"})
        else:
            self._send_json(404, {"ok": False, "error": "not found"})


class MockBenchServer:
    def __init__(
        self,
        *,
        run_id: str = "run-1",
        control_token: str = "CTRL-SECRET-123",
        read_token: str = "READ-SECRET-456",
        status_state: str = "streaming",
    ) -> None:
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), _MockHandler)
        self.httpd.daemon_threads = True  # type: ignore[attr-defined]
        self.httpd.run_id = run_id  # type: ignore[attr-defined]
        self.httpd.control_token = control_token  # type: ignore[attr-defined]
        self.httpd.read_token = read_token  # type: ignore[attr-defined]
        self.httpd.status_state = status_state  # type: ignore[attr-defined]
        self.httpd.status_http_error = 0  # type: ignore[attr-defined]
        self.httpd.sse_events = [  # type: ignore[attr-defined]
            {"sequence": 1, "type": "run.state", "at": "2026-12-16T00:00:00Z", "data": {"state": "ready"}},
            {"sequence": 2, "type": "run.state", "at": "2026-12-16T00:00:01Z", "data": {"state": "streaming"}},
        ]
        self.httpd.requests = []  # type: ignore[attr-defined]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.port = int(self.httpd.server_address[1])
        self.doc = _control_doc(
            self.port,
            run_id=run_id,
            control_token=control_token,
            read_token=read_token,
        )

    @property
    def requests(self) -> list[dict[str, Any]]:
        return self.httpd.requests  # type: ignore[attr-defined]

    def stop(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=2)


class WinPlayTest(unittest.TestCase):
    def _server(self, **kwargs: Any) -> MockBenchServer:
        server = MockBenchServer(**kwargs)
        self.addCleanup(server.stop)
        return server

    def test_parse_control_document_validates_tokens_identity_and_loopback(self) -> None:
        doc = _control_doc(8766, control_token="CTRL-SECRET-123", read_token="READ-SECRET-456")
        info = parse_control_document(doc, expected_run_id="run-1")
        self.assertTrue(info.ready)
        self.assertNotIn("CTRL-SECRET-123", repr(info))
        self.assertNotIn("READ-SECRET-456", repr(info))

        with self.assertRaises(WinPlayError):
            parse_control_document(doc, expected_run_id="other-run")
        bad_remote = dict(doc)
        bad_remote["statusUrl"] = "http://192.168.1.50:8766/v1/status"
        with self.assertRaises(WinPlayError):
            parse_control_document(bad_remote)
        missing_token = dict(doc)
        missing_token.pop("readToken")
        with self.assertRaises(WinPlayError):
            parse_control_document(missing_token)
        failure = {"schema": "winplay-bench-control/v2", "ok": False, "ready": False, "runId": "run-1", "errorCode": "PREFLIGHT_FAILED", "error": "adapter missing"}
        with self.assertRaises(WinPlayControlError) as caught:
            parse_control_document(failure)
        self.assertEqual("PREFLIGHT_FAILED", caught.exception.code)
        self.assertIn("adapter missing", caught.exception.detail)

    def test_wait_for_control_file_transitions_failure_and_early_exit(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "control.json"
            doc = _control_doc(8766, ready=False)

            def writer() -> None:
                path.write_text(json.dumps(doc), encoding="utf-8")
                time.sleep(0.05)
                ready = dict(doc)
                ready["ready"] = True
                path.write_text(json.dumps(ready), encoding="utf-8")

            thread = threading.Thread(target=writer)
            thread.start()
            info = wait_for_control_file(path, expected_run_id="run-1", timeout=2.0, poll=0.01)
            thread.join(2)
            self.assertTrue(info.ready)

            failure_path = Path(directory) / "failure.json"
            failure_path.write_text(
                json.dumps({"schema": "winplay-bench-control/v2", "ok": False, "ready": False, "runId": "run-1", "errorCode": "PREFLIGHT_FAILED", "error": "missing auth"}),
                encoding="utf-8",
            )
            with self.assertRaises(WinPlayControlError):
                wait_for_control_file(failure_path, expected_run_id="run-1", timeout=0.5, poll=0.01)

            class ExitedProcess:
                def poll(self) -> int:
                    return 2

            with self.assertRaises(WinPlayError) as caught:
                wait_for_control_file(Path(directory) / "missing.json", expected_run_id="run-1", timeout=0.5, process=ExitedProcess(), poll=0.01)
            self.assertIn("exit code 2", str(caught.exception))

    def test_control_client_http_and_sse(self) -> None:
        server = self._server(status_state="streaming")
        info = parse_control_document(server.doc, expected_run_id="run-1")
        client = BenchControlClient(info, timeout=2.0)

        status = client.status()
        self.assertEqual("streaming", status["state"])
        result = client.control({"action": "step", "stepId": "manual-1"})
        self.assertEqual({"action": "step", "stepId": "manual-1"}, result["action"])
        self.assertEqual({"note": "ok"}, client.metadata({"note": "ok"})["metadata"])
        client.complete("lab done")
        client.abort("lab stop")
        paths = [request["path"] for request in server.requests]
        self.assertEqual(["/v1/control", "/v1/metadata", "/v1/complete", "/v1/abort"], paths)

        events = list(client.iter_sse(timeout=2.0))
        self.assertEqual([1, 2], [event["sequence"] for event in events])
        self.assertEqual("streaming", events[-1]["data"]["state"])

        wrong = BenchControlClient(
            parse_control_document(dict(server.doc, readToken="WRONG-TOKEN-XYZ")),
            timeout=2.0,
        )
        with self.assertRaises(WinPlayHttpError) as caught:
            wrong.status()
        self.assertEqual(401, caught.exception.status)
        self.assertNotIn("WRONG-TOKEN-XYZ", str(caught.exception))

    def test_winplay_run_uses_sse_status_reconciliation_and_result(self) -> None:
        server = self._server(status_state="streaming")
        info = parse_control_document(server.doc, expected_run_id="run-1")
        client = BenchControlClient(info, timeout=2.0)
        process = FakeProcess()
        with tempfile.TemporaryDirectory() as directory:
            run = WinPlayRun(
                run_id="run-1",
                process=process,
                control=client,
                info=info,
                output_dir=directory,
            )
            self.addCleanup(run.close)
            status = run.wait_for_state({"streaming"}, timeout=2.0)
            self.assertEqual("streaming", status["state"])
            deadline = time.monotonic() + 1.0
            while not run.events_snapshot() and time.monotonic() < deadline:
                time.sleep(0.01)
            events = run.events_snapshot()
            self.assertGreaterEqual(len(events), 1)
            self.assertEqual("run.state", events[0]["type"])
            run.complete("verified")
            process.returncode = 0
            run_dir = Path(directory) / "run-1"
            run_dir.mkdir(parents=True, exist_ok=True)
            (run_dir / "summary.json").write_text(json.dumps({"state": "passed", "outcomeCategory": "PASS"}), encoding="utf-8")
            result = run.wait_result(timeout=1.0)
            self.assertEqual(0, result.exit_code)
            self.assertEqual("passed", result.state)
            self.assertEqual("PASS", result.outcome_category)
            self.assertTrue(result.passed)
            self.assertTrue(any(req["path"] == "/v1/complete" for req in server.requests))

    def test_winplay_run_timeout_and_process_exit_errors(self) -> None:
        server = self._server(status_state="handshaking")
        info = parse_control_document(server.doc, expected_run_id="run-1")
        client = BenchControlClient(info, timeout=2.0)
        with tempfile.TemporaryDirectory() as directory:
            run = WinPlayRun(run_id="run-1", process=FakeProcess(), control=client, info=info, output_dir=directory, sse_enabled=False)
            self.addCleanup(run.close)
            with self.assertRaises(WinPlayWaitTimeout):
                run.wait_for_state({"streaming"}, timeout=0.1)

            class ExitingControl:
                def status(self) -> dict[str, Any]:
                    raise WinPlayError("status endpoint closed")

                def close_sse(self) -> None:
                    return None

            process = FakeProcess()
            process.returncode = 2
            exiting = WinPlayRun(
                run_id="run-2",
                process=process,
                control=ExitingControl(),  # type: ignore[arg-type]
                info=info,
                output_dir=directory,
                sse_enabled=False,
            )
            self.addCleanup(exiting.close)
            with self.assertRaises(WinPlayError) as caught:
                exiting.wait_for_state({"streaming"}, timeout=0.5)
            self.assertIn("exit code 2", str(caught.exception))

    def test_write_derived_config_absolutizes_paths_and_overrides_state(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            template_dir = root / "template"
            template_dir.mkdir()
            template = template_dir / "run.json"
            original = {
                "schema": "winplay-bench-run/v1",
                "runId": "template-run",
                "profile": "off",
                "scenario": "rel/scenario.json",
                "auth": {"dir": "secrets"},
                "state": {"mode": "ephemeral"},
                "outputDir": "old-out",
                "hooks": {
                    "onRunCompleting": [{"type": "cli", "command": ["echo", "x"], "cwd": "hooks-dir"}],
                },
            }
            template.write_text(json.dumps(original), encoding="utf-8")
            target = root / "out" / "derived.json"
            state = {"mode": "persistent", "dir": str(root / "shared-state")}
            written = write_derived_config(
                template,
                target,
                output_dir=root / "bench-runs",
                state=state,
                winplay_root=root / "winplay",
            )
            self.assertEqual(target, written)
            derived = json.loads(target.read_text(encoding="utf-8"))
            self.assertEqual(str((template_dir / "secrets").resolve()), derived["auth"]["dir"])
            self.assertEqual(str((template_dir / "rel" / "scenario.json").resolve()), derived["scenario"])
            self.assertEqual(str((template_dir / "hooks-dir").resolve()), derived["hooks"]["onRunCompleting"][0]["cwd"])
            self.assertEqual(state, derived["state"])
            self.assertEqual(str((root / "bench-runs").resolve()), derived["outputDir"])
            self.assertEqual(original, json.loads(template.read_text(encoding="utf-8")))


if __name__ == "__main__":
    unittest.main()
