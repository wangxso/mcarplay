"""WinPlay headless bench client for the lab sidecar.

Consumes the existing WinPlay interfaces only:

* spawn ``node scripts/winplay-bench.cjs run --config ... --control-file ...``;
* read the atomically written control file (ok/ready/tokens/URLs) and never log
  tokens;
* consume ``GET /v1/status`` (authoritative reconciliation), ``GET /v1/events``
  (SSE), ``POST /v1/complete`` / ``POST /v1/abort``;
* wait for the Node process and read ``summary.json`` from its evidence dir.
"""

from __future__ import annotations

import json
import os
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterator
from urllib.parse import urlsplit

from .redaction import Redactor

TERMINAL_BENCH_STATES = {"passed", "failed", "timed-out", "env-error"}
_LOOPBACK_HOSTS = {"127.0.0.1", "localhost", "::1"}


class WinPlayError(RuntimeError):
    """Base error talking to WinPlay bench."""


class WinPlayControlError(WinPlayError):
    """WinPlay wrote an explicit failure control file (for example preflight failed)."""

    def __init__(self, code: str, detail: str = "") -> None:
        super().__init__(f"winplay control error {code}: {detail}".strip())
        self.code = code
        self.detail = detail


class WinPlayHttpError(WinPlayError):
    def __init__(self, status: int, detail: str) -> None:
        super().__init__(f"winplay HTTP {status}: {detail}")
        self.status = status
        self.detail = detail


class WinPlayWaitTimeout(WinPlayError):
    """A state/control-file/process wait exceeded its deadline."""


def _validate_loopback_url(url: str, label: str) -> str:
    if not isinstance(url, str) or not url:
        raise WinPlayError(f"{label} is missing")
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or parsed.hostname not in _LOOPBACK_HOSTS:
        raise WinPlayError(f"{label} must be a loopback HTTP URL")
    return url


@dataclass(frozen=True)
class ControlInfo:
    schema: str
    ok: bool
    ready: bool
    streaming: bool
    run_id: str
    pid: int | None
    control_token: str = field(repr=False)
    read_token: str = field(repr=False)
    control_url: str
    status_url: str
    events_url: str
    complete_url: str
    abort_url: str
    metadata_url: str | None = None
    run_dir: str | None = None
    error_code: str | None = None
    error: str | None = None


def parse_control_document(data: dict[str, Any], *, expected_run_id: str | None = None) -> ControlInfo:
    if not isinstance(data, dict):
        raise WinPlayError("control file is not a JSON object")
    run_id = data.get("runId")
    if not isinstance(run_id, str) or not run_id:
        raise WinPlayError("control file is missing runId")
    if expected_run_id is not None and run_id != expected_run_id:
        raise WinPlayError("control file belongs to another run")
    ok = data.get("ok") is True
    if not ok:
        code = str(data.get("errorCode") or "WINPLAY_CONTROL_FAILED")
        detail = str(data.get("error") or "control file reported ok=false")
        raise WinPlayControlError(code, detail)
    ready = data.get("ready") is True
    streaming = data.get("streaming") is True
    control_token = data.get("controlToken")
    read_token = data.get("readToken")
    if not isinstance(control_token, str) or not control_token or not isinstance(read_token, str) or not read_token:
        raise WinPlayError("control file is missing bearer tokens")
    control_url = _validate_loopback_url(str(data.get("controlUrl") or ""), "controlUrl")
    status_url = _validate_loopback_url(str(data.get("statusUrl") or ""), "statusUrl")
    events_url = _validate_loopback_url(str(data.get("eventsUrl") or ""), "eventsUrl")
    complete_url = _validate_loopback_url(str(data.get("completeUrl") or ""), "completeUrl")
    abort_url = _validate_loopback_url(str(data.get("abortUrl") or ""), "abortUrl")
    metadata_url_raw = data.get("metadataUrl")
    metadata_url = (
        _validate_loopback_url(str(metadata_url_raw), "metadataUrl") if isinstance(metadata_url_raw, str) and metadata_url_raw else None
    )
    pid = data.get("pid") if isinstance(data.get("pid"), int) else None
    return ControlInfo(
        schema=str(data.get("schema") or ""),
        ok=True,
        ready=ready,
        streaming=streaming,
        run_id=run_id,
        pid=pid,
        control_token=control_token,
        read_token=read_token,
        control_url=control_url,
        status_url=status_url,
        events_url=events_url,
        complete_url=complete_url,
        abort_url=abort_url,
        metadata_url=metadata_url,
        run_dir=str(data["runDir"]) if isinstance(data.get("runDir"), str) else None,
    )


def wait_for_control_file(
    path: str | Path,
    *,
    expected_run_id: str | None = None,
    timeout: float = 30.0,
    process: Any = None,
    poll: float = 0.1,
    clock: Callable[[], float] = time.monotonic,
    sleeper: Callable[[float], None] = time.sleep,
) -> ControlInfo:
    control_path = Path(path)
    deadline = clock() + timeout
    last_process_code: int | None = None
    while True:
        document: dict[str, Any] | None = None
        if control_path.exists():
            try:
                loaded = json.loads(control_path.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    document = loaded
            except (OSError, json.JSONDecodeError):
                document = None
        if document is not None:
            if document.get("ok") is False:
                raise WinPlayControlError(
                    str(document.get("errorCode") or "WINPLAY_CONTROL_FAILED"),
                    str(document.get("error") or "control file reported ok=false"),
                )
            info = parse_control_document(document, expected_run_id=expected_run_id)
            if info.ready:
                return info
        if process is not None:
            code = process.poll()
            if code is not None:
                last_process_code = code
                # One last read in case the failure control file landed before exit.
                if control_path.exists():
                    try:
                        loaded = json.loads(control_path.read_text(encoding="utf-8"))
                        if isinstance(loaded, dict):
                            if loaded.get("ok") is False:
                                raise WinPlayControlError(
                                    str(loaded.get("errorCode") or "WINPLAY_CONTROL_FAILED"),
                                    str(loaded.get("error") or "control file reported ok=false"),
                                )
                            info = parse_control_document(loaded, expected_run_id=expected_run_id)
                            if info.ready:
                                return info
                    except (OSError, json.JSONDecodeError):
                        pass
                raise WinPlayError(f"winplay bench exited before receiver ready (exit code {last_process_code})")
        remaining = deadline - clock()
        if remaining <= 0:
            raise WinPlayWaitTimeout(f"timed out waiting for winplay control file ready after {timeout:.1f}s")
        sleeper(min(poll, remaining))


class BenchControlClient:
    """Loopback-only HTTP + SSE client using the tokens from the control file."""

    def __init__(
        self,
        info: ControlInfo,
        *,
        redactor: Redactor | None = None,
        timeout: float = 10.0,
        opener: Any = None,
    ) -> None:
        self.info = info
        self.redactor = redactor
        self.timeout = float(timeout)
        self._opener = opener or urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self._sse_lock = threading.Lock()
        self._sse_response: Any = None

    def _safe(self, text: Any) -> str:
        value = str(text)
        return self.redactor.redact_text(value) if self.redactor else value

    def _request(
        self,
        method: str,
        url: str,
        token: str,
        *,
        body: dict[str, Any] | None = None,
        timeout: float | None = None,
    ) -> tuple[int, bytes]:
        _validate_loopback_url(url, "WinPlay endpoint")
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        headers = {"Authorization": f"Bearer {token}", "Accept": "application/json"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with self._opener.open(request, timeout=timeout or self.timeout) as response:
                return int(getattr(response, "status", 200)), response.read()
        except urllib.error.HTTPError as error:
            detail = ""
            try:
                raw = error.read(2048).decode("utf-8", errors="replace")
                parsed = json.loads(raw)
                if isinstance(parsed, dict):
                    detail = str(parsed.get("error") or raw)
                else:
                    detail = raw
            except Exception:
                detail = str(error)
            raise WinPlayHttpError(error.code, self._safe(detail)[:300]) from error
        except urllib.error.URLError as error:
            raise WinPlayError(self._safe(f"WinPlay endpoint unreachable: {error.reason}")[:300]) from error
        except OSError as error:
            raise WinPlayError(self._safe(f"WinPlay endpoint I/O error: {error}")[:300]) from error

    def _json(self, method: str, url: str, token: str, body: dict[str, Any] | None = None) -> dict[str, Any]:
        _status, raw = self._request(method, url, token, body=body)
        try:
            value = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise WinPlayError("WinPlay returned invalid JSON") from error
        if not isinstance(value, dict):
            raise WinPlayError("WinPlay returned a non-object JSON response")
        return value

    def status(self) -> dict[str, Any]:
        payload = self._json("GET", self.info.status_url, self.info.read_token)
        status = payload.get("status")
        if not isinstance(status, dict):
            raise WinPlayError("WinPlay status response is missing status")
        return status

    def control(self, action: dict[str, Any]) -> Any:
        payload = self._json("POST", self.info.control_url, self.info.control_token, body=action)
        if payload.get("ok") is False:
            raise WinPlayError("WinPlay control request failed")
        return payload.get("result")

    def metadata(self, values: dict[str, Any]) -> Any:
        if not self.info.metadata_url:
            raise WinPlayError("WinPlay metadata endpoint is not configured")
        payload = self._json("POST", self.info.metadata_url, self.info.control_token, body=values)
        return payload.get("result")

    def complete(self, reason: str = "lab complete") -> None:
        self._json("POST", self.info.complete_url, self.info.control_token, body={"reason": reason})

    def abort(self, reason: str = "lab abort") -> None:
        self._json("POST", self.info.abort_url, self.info.control_token, body={"reason": reason})

    def close_sse(self) -> None:
        with self._sse_lock:
            response = self._sse_response
            self._sse_response = None
        if response is not None:
            try:
                response.close()
            except Exception:
                pass

    def iter_sse(self, timeout: float = 35.0, *, on_open: Callable[[Any], None] | None = None) -> Iterator[dict[str, Any]]:
        _validate_loopback_url(self.info.events_url, "eventsUrl")
        request = urllib.request.Request(
            self.info.events_url,
            headers={
                "Authorization": f"Bearer {self.info.read_token}",
                "Accept": "text/event-stream",
                "Cache-Control": "no-cache",
            },
            method="GET",
        )
        try:
            response = self._opener.open(request, timeout=timeout)
        except urllib.error.HTTPError as error:
            raise WinPlayHttpError(error.code, "SSE request rejected") from error
        except urllib.error.URLError as error:
            raise WinPlayError(self._safe(f"WinPlay SSE unreachable: {error.reason}")[:300]) from error
        with self._sse_lock:
            self._sse_response = response
        if on_open is not None:
            try:
                on_open(response)
            except Exception:
                pass
        data_lines: list[str] = []
        event_type: str | None = None
        try:
            while True:
                raw = response.readline()
                if not raw:
                    break
                if isinstance(raw, bytes):
                    line = raw.decode("utf-8", errors="replace")
                else:
                    line = str(raw)
                line = line.rstrip("\r\n")
                if line == "":
                    if data_lines:
                        payload = "\n".join(data_lines)
                        data_lines = []
                        event_type = None
                        try:
                            parsed = json.loads(payload)
                        except json.JSONDecodeError:
                            continue
                        if isinstance(parsed, dict):
                            yield parsed
                    continue
                if line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    event_type = line[6:].strip()
                elif line.startswith("data:"):
                    value = line[5:]
                    if value.startswith(" "):
                        value = value[1:]
                    data_lines.append(value)
                elif line.startswith("id:"):
                    continue
            _ = event_type
        finally:
            with self._sse_lock:
                if self._sse_response is response:
                    self._sse_response = None
            try:
                response.close()
            except Exception:
                pass


@dataclass(frozen=True)
class RunResult:
    run_id: str
    exit_code: int
    state: str | None
    outcome_category: str | None
    summary: dict[str, Any] | None
    summary_path: str | None

    @property
    def passed(self) -> bool:
        return self.exit_code == 0


class _ProcessHandle:
    def __init__(self, popen: subprocess.Popen[Any], stdout_file: Any, stderr_file: Any) -> None:
        self._popen = popen
        self._stdout_file = stdout_file
        self._stderr_file = stderr_file

    def poll(self) -> int | None:
        return self._popen.poll()

    def wait(self, timeout: float | None = None) -> int:
        return self._popen.wait(timeout=timeout)

    @property
    def returncode(self) -> int | None:
        return self._popen.returncode

    def terminate_tree(self) -> None:
        if self._popen.poll() is not None:
            return
        if os.name == "nt":
            try:
                subprocess.run(
                    ["taskkill", "/PID", str(self._popen.pid), "/T", "/F"],
                    capture_output=True,
                    text=True,
                    timeout=8,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
            except Exception:
                pass
        else:
            try:
                os.killpg(os.getpgid(self._popen.pid), signal.SIGTERM)
            except Exception:
                try:
                    self._popen.terminate()
                except Exception:
                    pass
            try:
                self._popen.wait(timeout=3)
                return
            except Exception:
                pass
            try:
                os.killpg(os.getpgid(self._popen.pid), signal.SIGKILL)
            except Exception:
                try:
                    self._popen.kill()
                except Exception:
                    pass
        try:
            self._popen.wait(timeout=3)
        except Exception:
            pass

    def close(self) -> None:
        for handle in (self._stdout_file, self._stderr_file):
            try:
                handle.close()
            except Exception:
                pass


class WinPlayRun:
    """One WinPlay bench process + its control/SSE clients."""

    def __init__(
        self,
        *,
        run_id: str,
        process: Any,
        control: BenchControlClient,
        info: ControlInfo,
        output_dir: str | Path,
        redactor: Redactor | None = None,
        sse_enabled: bool = True,
    ) -> None:
        self.run_id = run_id
        self.process = process
        self.control = control
        self.info = info
        self.output_dir = Path(output_dir)
        self.redactor = redactor
        self._events: deque[dict[str, Any]] = deque(maxlen=5000)
        self._event_cond = threading.Condition()
        self._sse_error: str | None = None
        self._closed = False
        self._sse_thread: threading.Thread | None = None
        if sse_enabled:
            self._sse_thread = threading.Thread(target=self._consume_sse, name=f"winplay-sse-{run_id}", daemon=True)
            self._sse_thread.start()

    def _consume_sse(self) -> None:
        try:
            for event in self.control.iter_sse():
                if self._closed:
                    break
                record = {
                    "sequence": event.get("sequence"),
                    "type": event.get("type"),
                    "at": event.get("at"),
                    "data": event.get("data"),
                }
                with self._event_cond:
                    self._events.append(record)
                    self._event_cond.notify_all()
        except Exception as error:  # noqa: BLE001 - status reconciliation remains authoritative
            if not self._closed:
                self._sse_error = (self.redactor.redact_text(str(error)) if self.redactor else str(error))[:300]
        finally:
            with self._event_cond:
                self._event_cond.notify_all()

    @property
    def sse_error(self) -> str | None:
        return self._sse_error

    def events_snapshot(self, limit: int | None = None) -> list[dict[str, Any]]:
        with self._event_cond:
            items = list(self._events)
        if limit is not None and limit >= 0:
            return items[-limit:]
        return items

    def wait_for_state(self, states: set[str] | list[str], timeout: float) -> dict[str, Any]:
        target = set(states)
        deadline = time.monotonic() + max(0.0, timeout)
        last_status: dict[str, Any] | None = None
        last_error: str | None = None
        while True:
            try:
                status = self.control.status()
                last_status = status
                state = str(status.get("state") or "")
                if state in target or state in TERMINAL_BENCH_STATES:
                    return status
            except WinPlayError as error:
                last_error = str(error)
                if self.process is not None:
                    code = self.process.poll()
                    if code is not None:
                        raise WinPlayError(f"winplay bench exited before state {sorted(target)} (exit code {code})") from error
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                current = last_status.get("state") if last_status else "unknown"
                detail = f" (last error: {last_error})" if last_error else ""
                raise WinPlayWaitTimeout(
                    f"timed out waiting for winplay state {sorted(target)} after {timeout:.1f}s (last={current}){detail}"
                )
            with self._event_cond:
                self._event_cond.wait(timeout=min(0.5, remaining))

    def complete(self, reason: str = "lab complete") -> None:
        self.control.complete(reason)

    def abort(self, reason: str = "lab abort") -> None:
        try:
            self.control.abort(reason)
        except Exception:
            pass

    def _read_summary(self) -> tuple[dict[str, Any] | None, str | None]:
        candidates: list[Path] = []
        if self.info.run_dir:
            candidates.append(Path(self.info.run_dir) / "summary.json")
        candidates.append(self.output_dir / self.run_id / "summary.json")
        for candidate in candidates:
            if candidate.is_file():
                try:
                    value = json.loads(candidate.read_text(encoding="utf-8"))
                    if isinstance(value, dict):
                        return value, str(candidate)
                except (OSError, json.JSONDecodeError):
                    pass
        return None, None

    def wait_result(self, timeout: float = 30.0) -> RunResult:
        try:
            exit_code = int(self.process.wait(timeout=timeout))
        except subprocess.TimeoutExpired as error:
            raise WinPlayWaitTimeout(f"winplay bench did not exit within {timeout:.1f}s after completion") from error
        summary, summary_path = self._read_summary()
        state = str(summary.get("state")) if summary and isinstance(summary.get("state"), str) else None
        category = (
            str(summary.get("outcomeCategory")) if summary and isinstance(summary.get("outcomeCategory"), str) else None
        )
        return RunResult(
            run_id=self.run_id,
            exit_code=exit_code,
            state=state,
            outcome_category=category,
            summary=summary,
            summary_path=summary_path,
        )

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        self.control.close_sse()
        if self._sse_thread is not None and self._sse_thread.is_alive():
            self._sse_thread.join(timeout=2)
        if self.process is not None:
            if self.process.poll() is None:
                if hasattr(self.process, "terminate_tree"):
                    self.process.terminate_tree()
                else:
                    try:
                        self.process.terminate()
                    except Exception:
                        pass
                    try:
                        self.process.wait(timeout=3)
                    except Exception:
                        try:
                            self.process.kill()
                        except Exception:
                            pass
            if hasattr(self.process, "close"):
                try:
                    self.process.close()
                except Exception:
                    pass

    def __enter__(self) -> "WinPlayRun":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()


def write_derived_config(
    template_path: str | Path,
    target_path: str | Path,
    *,
    output_dir: str | Path | None = None,
    state: dict[str, Any] | None = None,
    winplay_root: str | Path | None = None,
) -> Path:
    """Copy a run template with paths absolutized (and optional state override)."""
    template = Path(template_path).resolve()
    try:
        raw = json.loads(template.read_text(encoding="utf-8"))
    except OSError as error:
        raise WinPlayError(f"cannot read winplay config template: {error}") from error
    except json.JSONDecodeError as error:
        raise WinPlayError("winplay config template is not valid JSON") from error
    if not isinstance(raw, dict):
        raise WinPlayError("winplay config template must be a JSON object")
    base = template.parent
    root = Path(winplay_root).resolve() if winplay_root else None

    def absolutize(container: Any, key: str) -> None:
        if isinstance(container, dict):
            value = container.get(key)
            if isinstance(value, str) and value and not os.path.isabs(value):
                container[key] = str((base / value).resolve())

    auth = raw.get("auth")
    for key in ("dir", "keyPath", "certPath"):
        absolutize(auth, key)
    raw_state = raw.get("state")
    for key in ("dir", "seedFrom"):
        absolutize(raw_state, key)
    scenario = raw.get("scenario")
    if isinstance(scenario, str) and scenario and not os.path.isabs(scenario):
        candidates = [base / scenario]
        if root is not None:
            candidates.append(root / scenario)
        chosen = next((candidate for candidate in candidates if candidate.exists()), candidates[0])
        raw["scenario"] = str(chosen.resolve())
    hooks = raw.get("hooks")
    if isinstance(hooks, dict):
        for definitions in hooks.values():
            items = definitions if isinstance(definitions, list) else [definitions]
            for definition in items:
                if isinstance(definition, dict) and isinstance(definition.get("cwd"), str):
                    cwd = definition["cwd"]
                    if cwd and not os.path.isabs(cwd):
                        definition["cwd"] = str((base / cwd).resolve())
    if output_dir is not None:
        raw["outputDir"] = str(Path(output_dir).resolve())
    if state is not None:
        raw["state"] = state
    target = Path(target_path)
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(target.suffix + f".{os.getpid()}.tmp")
    temporary.write_text(json.dumps(raw, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    try:
        os.chmod(temporary, 0o600)
    except OSError:
        pass
    os.replace(temporary, target)
    return target


class WinPlayLauncher:
    """Production run factory: spawns ``winplay-bench run`` and tracks its process."""

    def __init__(
        self,
        *,
        winplay_root: str | Path,
        redactor: Redactor,
        node_path: str | None = None,
        launch_timeout: float = 30.0,
        env: dict[str, str] | None = None,
    ) -> None:
        self.winplay_root = Path(winplay_root).resolve()
        self.redactor = redactor
        self.node_path = node_path or shutil.which("node") or "node"
        self.launch_timeout = float(launch_timeout)
        self.env = dict(env) if env is not None else None

    def start(
        self,
        *,
        config_path: str | Path,
        run_id: str,
        output_dir: str | Path,
        control_file: str | Path,
        work_dir: str | Path,
    ) -> WinPlayRun:
        script = self.winplay_root / "scripts" / "winplay-bench.cjs"
        if not script.is_file():
            raise WinPlayError(f"winplay bench script not found under {self.winplay_root}")
        output_path = Path(output_dir).resolve()
        work_path = Path(work_dir).resolve()
        control_path = Path(control_file).resolve()
        output_path.mkdir(parents=True, exist_ok=True)
        work_path.mkdir(parents=True, exist_ok=True)
        control_path.parent.mkdir(parents=True, exist_ok=True)
        try:
            control_path.unlink()
        except FileNotFoundError:
            pass
        except OSError:
            pass
        stdout_path = work_path / f"winplay-{run_id}.stdout.log"
        stderr_path = work_path / f"winplay-{run_id}.stderr.log"
        stdout_file = stdout_path.open("wb")
        stderr_file = stderr_path.open("wb")
        command = [
            self.node_path,
            str(script),
            "run",
            "--config",
            str(Path(config_path).resolve()),
            "--control-file",
            str(control_path),
            "--output-dir",
            str(output_path),
            "--run-id",
            run_id,
        ]
        environment = os.environ.copy()
        if self.env:
            environment.update(self.env)
        popen_kwargs: dict[str, Any] = {}
        if os.name == "nt":
            popen_kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        else:
            popen_kwargs["start_new_session"] = True
        handle: _ProcessHandle | None = None
        try:
            popen = subprocess.Popen(
                command,
                cwd=str(self.winplay_root),
                stdin=subprocess.DEVNULL,
                stdout=stdout_file,
                stderr=stderr_file,
                env=environment,
                **popen_kwargs,
            )
            handle = _ProcessHandle(popen, stdout_file, stderr_file)
            try:
                info = wait_for_control_file(
                    control_path,
                    expected_run_id=run_id,
                    timeout=self.launch_timeout,
                    process=handle,
                )
            except Exception as error:
                # Add a sanitized tail of stderr for startup failures that never
                # produced a readable control file.
                tail = ""
                try:
                    stderr_file.flush()
                    tail = stderr_path.read_text(encoding="utf-8", errors="replace")[-800:]
                except Exception:
                    pass
                if tail.strip() and not isinstance(error, WinPlayControlError):
                    safe_tail = self.redactor.redact_text(tail).replace("\n", " ")[:300]
                    raise WinPlayError(f"{self.redactor.redact_text(str(error))}: {safe_tail}") from error
                raise
        except Exception:
            if handle is not None:
                handle.terminate_tree()
                handle.close()
            else:
                for stream in (stdout_file, stderr_file):
                    try:
                        stream.close()
                    except Exception:
                        pass
            raise
        self.redactor.add_secret(info.control_token)
        self.redactor.add_secret(info.read_token)
        control = BenchControlClient(info, redactor=self.redactor)
        return WinPlayRun(
            run_id=run_id,
            process=handle,
            control=control,
            info=info,
            output_dir=output_path,
            redactor=self.redactor,
        )
