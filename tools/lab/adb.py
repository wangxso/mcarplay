"""Minimal ADB Device API for the lab sidecar.

ADB is used for device lifecycle, ``adb reverse``, app launch/force-stop,
package/process/foreground checks and optional permission bootstrap. It never
taps the UI or takes screenshots in the normal P0 path.
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
from dataclasses import dataclass, field
from typing import Callable, Sequence

_PACKAGE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")
_PERMISSION_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_.]+$")


class AdbError(RuntimeError):
    """ADB invocation or device-state error with sanitized messages."""


@dataclass(frozen=True)
class AdbDevice:
    state: str
    serial: str = field(repr=False)

    def public_dict(self) -> dict[str, str]:
        return {"state": self.state}


Runner = Callable[..., subprocess.CompletedProcess[str]]


def parse_devices(output: str) -> list[AdbDevice]:
    devices: list[AdbDevice] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("*") or line.startswith("List of devices"):
            continue
        if line.startswith("adb "):
            continue
        parts = line.split(None, 1)
        if len(parts) < 2:
            continue
        serial, rest = parts[0], parts[1].strip()
        if not rest:
            continue
        # Long-format listings append "product:... model:..." after the state.
        if rest.startswith("no permissions"):
            state = "no permissions"
        else:
            state = rest.split(None, 1)[0]
        devices.append(AdbDevice(state=state, serial=serial))
    return devices


def parse_resumed_activity(output: str) -> str | None:
    for key in ("topResumedActivity=", "mResumedActivity:", "ResumedActivity:"):
        start = 0
        while True:
            index = output.find(key, start)
            if index < 0:
                break
            segment = output[index + len(key) : index + len(key) + 400]
            match = re.search(r"([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)", segment)
            if match:
                return match.group(1)
            start = index + len(key)
    return None


class AdbClient:
    def __init__(
        self,
        *,
        adb_path: str | None = None,
        serial: str | None = None,
        runner: Runner | None = None,
        timeout: float = 15.0,
    ) -> None:
        resolved = adb_path or os.environ.get("LAB_ADB") or shutil.which("adb")
        if not resolved and runner is None:
            raise AdbError("adb executable not found; set LAB_ADB or pass --adb")
        self.adb_path = resolved or adb_path or "adb"
        self._serial = serial
        self._runner: Runner = runner or self._default_runner
        self._timeout = float(timeout)

    @staticmethod
    def _default_runner(
        command: Sequence[str],
        *,
        timeout: float,
    ) -> subprocess.CompletedProcess[str]:
        kwargs: dict[str, object] = {}
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        return subprocess.run(
            list(command),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            **kwargs,  # type: ignore[arg-type]
        )

    def _run(
        self,
        args: Sequence[str],
        *,
        timeout: float | None = None,
        check: bool = False,
        scoped: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        command = [self.adb_path]
        if scoped:
            command.extend(["-s", self._ensure_serial()])
        command.extend(args)
        try:
            completed = self._runner(command, timeout=timeout or self._timeout)
        except FileNotFoundError as error:
            raise AdbError("adb executable not found") from error
        except subprocess.TimeoutExpired as error:
            raise AdbError(f"adb command timed out after {timeout or self._timeout:.1f}s") from error
        if check and completed.returncode != 0:
            detail = self._sanitize(str(completed.stderr or completed.stdout or "")).strip().replace("\n", " ")[:240]
            raise AdbError(detail or f"adb command failed with exit code {completed.returncode}")
        return completed

    def _sanitize(self, text: str) -> str:
        if self._serial:
            text = text.replace(self._serial, "<device>")
        return text

    def _ensure_serial(self) -> str:
        if self._serial:
            return self._serial
        self._serial = self.resolve_device()
        return self._serial

    def devices(self) -> list[AdbDevice]:
        completed = self._run(["devices"], scoped=False, check=True)
        return parse_devices(completed.stdout or "")

    def resolve_device(self, serial: str | None = None) -> str:
        devices = self.devices()
        if serial is not None or self._serial:
            target = serial or self._serial
            if not target:
                raise AdbError("adb serial is empty")
            for device in devices:
                if device.serial == target:
                    if device.state != "device":
                        raise AdbError(f"adb device is not ready (state={device.state})")
                    return target
            # Fall back to get-state for an explicitly supplied serial not listed.
            command = [self.adb_path, "-s", target, "get-state"]
            try:
                completed = self._runner(command, timeout=self._timeout)
            except Exception as error:  # noqa: BLE001
                raise AdbError("adb device is not available") from error
            if completed.returncode != 0 or (completed.stdout or "").strip() != "device":
                raise AdbError("adb device is not ready or unauthorized")
            self._serial = target
            return target
        ready = [device for device in devices if device.state == "device"]
        if len(ready) == 1:
            return ready[0].serial
        if not ready:
            if devices:
                states = ", ".join(sorted({device.state for device in devices}))
                raise AdbError(f"no ready adb device (found states: {states})")
            raise AdbError("no adb device connected")
        raise AdbError(f"multiple ready adb devices ({len(ready)}); pass --serial to select one")

    def ensure_reverse(self, port: int, *, verify: bool = True) -> None:
        if not isinstance(port, int) or port < 1 or port > 65535:
            raise AdbError("reverse port must be 1..65535")
        local = f"tcp:{port}"
        remote = f"tcp:{port}"
        self._run(["reverse", local, remote], check=True)
        if not verify:
            return
        listed = self._run(["reverse", "--list"], check=True).stdout or ""
        if not any(local in line and remote in line for line in listed.splitlines()):
            raise AdbError(f"adb reverse {local} was not listed after setup")

    def remove_reverse(self, port: int) -> None:
        self._run(["reverse", "--remove", f"tcp:{port}"], check=False)

    @staticmethod
    def _validate_package(package: str) -> str:
        if not isinstance(package, str) or not _PACKAGE_RE.match(package):
            raise ValueError("invalid Android package name")
        return package

    def package_installed(self, package: str) -> bool:
        package = self._validate_package(package)
        completed = self._run(["shell", "pm", "path", package], check=False)
        output = (completed.stdout or "").strip()
        return completed.returncode == 0 and output.startswith("package:")

    def app_version(self, package: str) -> str | None:
        package = self._validate_package(package)
        completed = self._run(["shell", "dumpsys", "package", package], check=False)
        match = re.search(r"versionName=([^\s]+)", completed.stdout or "")
        return match.group(1) if match else None

    def is_process_running(self, package: str) -> bool:
        package = self._validate_package(package)
        completed = self._run(["shell", "pidof", package], check=False)
        return completed.returncode == 0 and bool((completed.stdout or "").strip())

    def launch_app(self, package: str) -> str:
        package = self._validate_package(package)
        resolved = self._run(
            ["shell", "cmd", "package", "resolve-activity", "--brief", "-c", "android.intent.category.LAUNCHER", package],
            check=False,
        )
        component: str | None = None
        for line in (resolved.stdout or "").splitlines():
            candidate = line.strip()
            if candidate.startswith(package + "/"):
                component = candidate
        if resolved.returncode != 0 or component is None:
            raise AdbError("could not resolve launcher activity for package")
        self._run(["shell", "am", "start", "-n", component], check=True)
        return component

    def ensure_app_running(self, package: str) -> bool:
        """Launch the app only when its process is absent. Returns True if launched."""
        if self.is_process_running(package):
            return False
        self.launch_app(package)
        return True

    def force_stop(self, package: str) -> None:
        package = self._validate_package(package)
        self._run(["shell", "am", "force-stop", package], check=True)

    def resumed_activity(self) -> str | None:
        completed = self._run(["shell", "dumpsys", "activity", "activities"], check=False)
        return parse_resumed_activity(completed.stdout or "")

    def is_foreground(self, package: str) -> bool:
        package = self._validate_package(package)
        component = self.resumed_activity()
        return bool(component and component.startswith(package + "/"))

    def grant_permission(self, package: str, permission: str) -> None:
        package = self._validate_package(package)
        if not isinstance(permission, str) or not _PERMISSION_RE.match(permission):
            raise ValueError("invalid Android permission name")
        self._run(["shell", "pm", "grant", package, permission], check=True)

    def allow_overlay(self, package: str) -> None:
        package = self._validate_package(package)
        self._run(["shell", "appops", "set", package, "SYSTEM_ALERT_WINDOW", "allow"], check=True)

    def device_summary(self, package: str) -> dict[str, object]:
        """Redacted device summary: no serial numbers or raw identifiers."""
        devices = self.devices()
        ready = [device for device in devices if device.state == "device"]
        selected_state = "not_selected"
        if self._serial:
            selected_state = next((d.state for d in ready if d.serial == self._serial), "not_listed")
        return {
            "readyDeviceCount": len(ready),
            "otherStates": sorted({device.state for device in devices if device.state != "device"}),
            "selectedReady": selected_state == "device",
            "selectedState": selected_state,
            "package": package,
            "packageInstalled": self.package_installed(package) if ready else None,
        }
