"""CLI for the P0 local ADB + Lab sidecar automation."""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path
from typing import Sequence

from .orchestrator import LabOptions, build_lab_orchestrator
from .redaction import Redactor


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python -m tools.lab",
        description="mcarplay Lab sidecar P0: local ADB reverse + Remote Bridge + WinPlay bench",
    )
    subparsers = parser.add_subparsers(dest="command", required=True)
    for name, help_text in (
        ("cold-start", "run one cold connection start against the WinPlay bench"),
        ("reconnect", "run sequential reconnect cycles with shared persistent WinPlay state"),
    ):
        sub = subparsers.add_parser(name, help=help_text)
        sub.add_argument("--winplay-root", required=True, help="WinPlay repository root")
        sub.add_argument("--config", required=True, help="WinPlay winplay-bench run config template")
        sub.add_argument("--evidence-dir", required=True, help="directory for lab report and run evidence")
        sub.add_argument("--package", default="com.mcarplay.app.rd", help="remote debug APK package")
        sub.add_argument("--adb", default=None, help="adb executable path (default LAB_ADB or PATH)")
        sub.add_argument("--serial", default=None, help="adb device serial (optional; redacted from evidence)")
        sub.add_argument("--port", type=int, default=8787, help="loopback bridge port (default 8787)")
        sub.add_argument(
            "--pair-code-env",
            default="LAB_BRIDGE_PAIR_CODE",
            help="environment variable holding the bridge pairing code (default LAB_BRIDGE_PAIR_CODE)",
        )
        sub.add_argument("--audio", action="store_true", help="request audio in start_connection (default video-only)")
        sub.add_argument("--no-llm", action="store_true", help="disable failure-only LLM analysis")
        sub.add_argument("--cycle-timeout", type=float, default=120.0, help="seconds to wait for streaming per cycle")
        sub.add_argument("--bridge-connect-timeout", type=float, default=45.0, help="seconds to wait for APK bridge hello")
        sub.add_argument("--cleanup-timeout", type=float, default=30.0, help="seconds to wait for phone idle after stop")
        sub.add_argument("--launch-timeout", type=float, default=30.0, help="seconds to wait for WinPlay control ready")
        sub.add_argument("--node", default=None, help="node executable path (default PATH)")
        if name == "cold-start":
            sub.add_argument("--restart-app", action="store_true", help="force-stop the APK before cold start")
        else:
            sub.add_argument("--cycles", type=int, default=20, help="sequential reconnect cycles (default 20)")
    return parser


def main(argv: Sequence[str] | None = None, *, stdout=None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    out = stdout or sys.stdout
    pair_code = os.environ.get(args.pair_code_env, "")
    redactor = Redactor()
    redactor.add_secret(pair_code)
    if args.serial:
        redactor.add_secret(args.serial)
    if not pair_code:
        payload = {
            "schema": "mcarplay-lab-cli-error/v1",
            "ok": False,
            "error": f"missing pairing code: set environment variable {args.pair_code_env}",
            "exitCode": 2,
        }
        out.write(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        return 2
    if args.port < 0 or args.port > 65535:
        out.write(json.dumps({"schema": "mcarplay-lab-cli-error/v1", "ok": False, "error": "port must be 0..65535", "exitCode": 2}, ensure_ascii=False, indent=2) + "\n")
        return 2
    options = LabOptions(
        winplay_root=Path(args.winplay_root),
        config_template=Path(args.config),
        evidence_root=Path(args.evidence_dir),
        package=args.package,
        bridge_port=args.port,
        pair_code=pair_code,
        adb_path=args.adb,
        serial=args.serial,
        audio=bool(args.audio),
        reconnect_cycles=int(getattr(args, "cycles", 20)),
        restart_app=bool(getattr(args, "restart_app", False)),
        enable_llm=not args.no_llm,
        node_path=args.node,
        cycle_timeout=float(args.cycle_timeout),
        bridge_connect_timeout=float(args.bridge_connect_timeout),
        cleanup_timeout=float(args.cleanup_timeout),
        launch_timeout=float(args.launch_timeout),
    )
    try:
        orchestrator = build_lab_orchestrator(options)
        if args.command == "cold-start":
            report = orchestrator.run_cold_start()
        else:
            report = orchestrator.run_reconnect()
    except Exception as error:  # noqa: BLE001
        payload = {
            "schema": "mcarplay-lab-cli-error/v1",
            "ok": False,
            "error": redactor.redact_text(str(error))[:500],
            "exitCode": 2,
        }
        out.write(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        return 2
    out.write(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    return int(report.get("exitCode", 1))


if __name__ == "__main__":
    raise SystemExit(main())
