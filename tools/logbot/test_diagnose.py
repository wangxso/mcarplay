import json
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from logbot.diagnose import diagnose, format_reply, primary_attempt
from logbot.redact import redact
from logbot.rules import CODE_ADVICE, LOG_PATTERNS, STAGE_LABELS

TIMELINE_KT = Path(__file__).resolve().parents[2] / "app/src/main/java/com/mcarplay/app/diagnostics/ConnectionTimeline.kt"


def report(events=(), env=None, log="", exits="[no exit records available; not proof of no previous termination]"):
    env = env or {"app.version": "0.1.0 (100)", "device": "Xiaomi 23127PN0CC", "carwith.version": "2.0 (200)"}
    return (
        "mcarplay support report / 诊断报告 schema=1\nreportId=abcdef1234567890\n"
        "=== ENVIRONMENT / 导出时环境（不等于故障发生时状态） ===\n"
        + "\n".join(f"{k}={v}" for k, v in env.items())
        + "\n=== CONNECTION SUMMARY / 连接摘要 ===\nsummary\n"
        "=== CONNECTION TIMELINE / 最近进程与连接事件 (JSONL schema=1) ===\n"
        + "\n".join(json.dumps(e) for e in events)
        + f"\n=== SYSTEM EXIT HISTORY / 本应用系统退出记录 ===\n{exits}\n=== RUNTIME LOG / 运行日志 ===\n{log}\n"
    )


def titles(diagnosis):
    return [f.title for f in diagnosis.findings]


def lease_findings(diagnosis):
    rules = [pattern for pattern in LOG_PATTERNS if pattern.key.startswith("socket_lease_")]
    return [
        (pattern.key, finding)
        for finding in diagnosis.findings
        for pattern in rules
        if finding.title.startswith(pattern.title)
    ]


class DiagnoseTest(unittest.TestCase):
    def test_failed_code_maps_to_advice_and_stage(self):
        d = diagnose(report([
            {"process": "p", "attempt": "a1", "event": "END", "stage": "PAIRING", "status": "failed", "code": "PAIRING_FAILED"},
        ]))
        self.assertEqual("report", d.kind)
        self.assertTrue(any("PAIRING_FAILED" in t for t in titles(d)))
        self.assertEqual("error", d.sorted_findings()[0].severity)
        self.assertEqual("abcdef12", d.facts["报告"])

    def test_primary_attempt_prefers_last_failure_over_later_user_stop(self):
        attempts = [
            {"attempt": "a1", "status": "failed", "code": "WIFI_JOIN_FAILED"},
            {"attempt": "a2", "status": "stopped", "code": "USER_STOP"},
        ]
        self.assertEqual("a1", primary_attempt(attempts)["attempt"])

    def test_self_test_track_does_not_hide_carplay_attempt(self):
        attempts = [
            {"attempt": "a1", "track": "carplay", "status": "failed", "code": "CARWITH_FAILED"},
            {"attempt": "s1", "track": "self_test", "status": "failed", "code": "CARWITH_BUSY"},
        ]
        self.assertEqual("a1", primary_attempt(attempts)["attempt"])

    def test_source_frames_without_transport_writes(self):
        d = diagnose(report([
            {"process": "p", "attempt": "a1", "event": "MEDIA_SAMPLE", "stage": "STREAMING", "status": "receiving_source",
             "sourceVideoFrames": 120, "videoFrames": 0},
        ]))
        self.assertTrue(any("没有成功发送" in t for t in titles(d)))

    def test_missing_end_is_not_called_a_crash(self):
        d = diagnose(report([{"process": "p", "attempt": "a1", "event": "STAGE", "stage": "WIFI", "status": "waiting"}]))
        finding = next(f for f in d.findings if "没有结束记录" in f.title)
        self.assertIn("不足以认定崩溃", finding.advice)

    def test_environment_permissions_and_missing_carwith(self):
        d = diagnose(report(env={"permission.NEARBY_WIFI_DEVICES": "false", "carwith.version": "unavailable:NameNotFoundException"}))
        self.assertTrue(any("附近 WLAN 设备" in t for t in titles(d)))
        self.assertTrue(any("没有检测到 CarWith" in t for t in titles(d)))

    def test_location_permission_only_matters_on_android_12(self):
        env = {"permission.ACCESS_FINE_LOCATION": "false", "system": "Android 15 SDK=35 build=x"}
        self.assertFalse(any("精确位置" in t for t in titles(diagnose(report(env=env)))))
        env["system"] = "Android 12 SDK=31 build=x"
        self.assertTrue(any("精确位置" in t for t in titles(diagnose(report(env=env)))))

    def test_wifi_permission_advice_distinguishes_required_and_optional_permissions(self):
        title, advice = CODE_ADVICE["WIFI_PERMISSION"]
        self.assertIn("附近 WLAN 设备", title)
        self.assertIn("持久 MAC", advice)
        self.assertIn("精确位置", advice)

    def test_phone_car_default_points_to_wlan_settings_without_claiming_deletion(self):
        line = "[10:00:00.000] NETWORK: 手机流量优先但系统仍用车机热点上网——系统 WLAN 里保存了该热点"
        diagnosis = diagnose(report(log=line))
        finding = next(f for f in diagnosis.findings if "系统默认上网网络仍是车机热点" in f.title)
        self.assertIn("忘记", finding.advice)
        self.assertIn("不会自动删除", finding.advice)
        self.assertIn("系统 WLAN", finding.evidence)

    def test_local_only_failure_stage_is_explained(self):
        log = "[10:00:00.000] WiFi: 应用专属网络失败阶段=authentication"
        d = diagnose(report(log=log))
        finding = next(f for f in d.findings if "应用专属网络" in f.title)
        self.assertIn("authentication", finding.advice)

    def test_carlife_loopback_refusal_is_not_a_receiver_refusal(self):
        log = "[10:00:00.000] CARLIFE: 连接尝试 1 未完成：failed to connect (port 7240): ECONNREFUSED (Connection refused)"
        found = titles(diagnose(report(log=log)))
        self.assertFalse(any("接收端端口" in t for t in found))
        self.assertTrue(any("CarWith 本地端口" in t for t in found))

    def test_bluetooth_timeouts_do_not_report_network_timeout(self):
        line = "[10:00:11.000] BT-DIAG: CONNECT_END outcome=FAILED error=SocketTimeoutException reason=TIMED_OUT"
        found = titles(diagnose(report(log="\n".join([line] * 2))))
        self.assertFalse(any("网络超时" in title for title in found))

    def test_network_timeouts_still_report_hotspot_advice(self):
        line = "[10:00:11.000] AIRPLAY: connect failed: SocketTimeoutException"
        d = diagnose(report(log="\n".join([line] * 2)))
        finding = next(f for f in d.findings if "网络超时" in f.title)
        self.assertIn("2 次", finding.title)
        self.assertIn("热点信号", finding.advice)

    def test_bluetooth_timeouts_do_not_count_toward_network_threshold(self):
        bluetooth = "[10:00:11.000] BT-DIAG: CONNECT_END outcome=FAILED error=SocketTimeoutException reason=TIMED_OUT"
        network = "[10:00:12.000] AIRPLAY: connect failed: SocketTimeoutException"
        log = "\n".join([bluetooth, network, bluetooth])
        self.assertFalse(any("网络超时" in title for title in titles(diagnose(report(log=log)))))

        d = diagnose(report(log=log + "\n" + network))
        finding = next(f for f in d.findings if "网络超时" in f.title)
        self.assertIn("2 次", finding.title)
        self.assertNotIn("BT-DIAG", finding.evidence)

    def test_socket_lease_bind_failure_reports_vpn_advice(self):
        line = "[10:00:01.000] NETWORK: socket lease bind_failed kind=udp reason=eperm vpn=true"
        diagnosis = diagnose(report(log=line))
        finding = next(f for f in diagnosis.findings if "Socket 显式绑定" in f.title)
        self.assertIn("已回退未绑定 Socket", finding.title)
        self.assertIn("VPN", finding.advice)
        self.assertIn("vpn=true", finding.evidence)

    def test_socket_lease_vpn_active_is_recognized_without_claiming_bind_failure(self):
        line = "[10:00:01.000] NETWORK: socket lease active vpn=true"
        diagnosis = diagnose(report(log=line))
        finding = next(f for f in diagnosis.findings if "VPN/分应用代理活跃" in f.title)
        self.assertIn("不代表绑定失败", finding.advice)
        self.assertEqual([("socket_lease_vpn_active", finding)], lease_findings(diagnosis))

    def test_socket_lease_network_mismatch_only_explains_remaining_sockets(self):
        line = "NETWORK: socket lease skipped reason=network_mismatch"
        ended = {"process": "p", "attempt": "a1", "event": "END", "stage": "PAIRING", "status": "stopped", "code": "USER_STOP"}
        for prefix in ("", "[00:00:00.000] ", "[23:59:59.999] "):
            with self.subTest(prefix=prefix):
                for text in (report([ended], log=prefix + line), "SESSION: start\n" + prefix + line):
                    diagnosis = diagnose(text.replace("\n", "\r\n"))
                    [(key, finding)] = lease_findings(diagnosis)
                    self.assertEqual("socket_lease_network_mismatch", key)
                    self.assertEqual("info", finding.severity)
                    self.assertEqual(line, finding.evidence)
                    self.assertIn("曾", finding.title)
                    self.assertIn("所属轮次", finding.advice)
                    self.assertIn("新建的 TCP/UDP", finding.advice)
                    self.assertIn("跳过显式绑定", finding.advice)
                    self.assertIn("已建立的连接不重绑", finding.advice)
                    self.assertIn("无法判断 VPN 状态、绑定失败或会话失败", finding.advice)
                    self.assertNotIn("本轮", format_reply(diagnosis))
                    self.assertFalse(any(item.severity == "error" for item in diagnosis.findings))

    def test_socket_lease_earlier_mismatch_does_not_describe_the_primary_attempt(self):
        first = {"process": "review", "attempt": "attempt1", "stage": "PAIRING"}
        second = {"process": "review", "attempt": "attempt2", "stage": "PRECHECK"}
        events = [
            dict(first, event="BEGIN", stage="PRECHECK", timeMs=1798768800000),
            dict(first, event="STAGE", timeMs=1798768800000),
            dict(first, event="END", status="stopped", code="USER_STOP", timeMs=1798768802000),
            dict(second, event="BEGIN", timeMs=1798768860000),
            dict(second, event="END", status="failed", code="BT_DISABLED", timeMs=1798768861000, elapsedMs=1000),
        ]
        mismatch = "NETWORK: socket lease skipped reason=network_mismatch"
        diagnosis = diagnose(report(events, log="[10:00:01.000] " + mismatch))
        self.assertEqual(["USER_STOP", "BT_DISABLED"], [attempt["code"] for attempt in diagnosis.attempts])
        self.assertEqual("attempt2", primary_attempt(diagnosis.attempts)["attempt"])
        self.assertEqual(diagnose(report(events)).attempts, diagnosis.attempts)
        [(key, finding)] = lease_findings(diagnosis)
        self.assertEqual(("socket_lease_network_mismatch", "info", mismatch), (key, finding.severity, finding.evidence))
        reply = format_reply(diagnosis)
        self.assertIn("重点连接：阶段「连接准备」，状态 failed，代码 BT_DISABLED", reply)
        self.assertLess(reply.index("[BT_DISABLED]"), reply.index(mismatch))
        self.assertEqual(1, reply.count(mismatch))
        self.assertIn("可能来自其他轮次", reply)
        self.assertNotIn("本轮", reply)

    def test_socket_lease_bind_failure_accepts_only_the_emitted_field_sets(self):
        for kind in ("tcp", "udp"):
            for reason in ("eperm", "security", "network_unreachable", "socket", "other"):
                for vpn in ("true", "false"):
                    line = f"NETWORK: socket lease bind_failed kind={kind} reason={reason} vpn={vpn}"
                    with self.subTest(line=line):
                        [(key, finding)] = lease_findings(diagnose(report(log="[10:00:01.000] " + line)))
                        self.assertEqual("socket_lease_bind_failed", key)
                        self.assertEqual("warn", finding.severity)
                        self.assertEqual(line, finding.evidence)

    def test_socket_lease_ignores_normal_missing_or_malformed_signals(self):
        active = "NETWORK: socket lease active vpn=true"
        failed = "NETWORK: socket lease bind_failed kind=tcp reason=socket vpn=false"
        mismatch = "NETWORK: socket lease skipped reason=network_mismatch"
        for line in (
            "", "NETWORK: connected", "NETWORK: socket lease active vpn=false",
            active + "ish", active + ".1", active + " vpn=false", active.replace("true", "TRUE"),
            failed + "0", failed + "_more", failed.replace("tcp", "tcp6"), failed.replace("tcp", "sctp"),
            failed.replace("=socket", "=socket_error"), failed.replace("=socket", "=network_mismatch"),
            failed.replace("false", "unknown"), failed.replace(" vpn=false", ""), failed.replace("kind=tcp ", ""),
            failed.replace("kind=tcp reason=socket", "reason=socket kind=tcp"),
            mismatch + "_later", mismatch + " vpn=true", mismatch.replace("network_mismatch", "eperm"),
            "OTHER: " + mismatch, "X" + active, "[24:00:00.000] " + failed, "[bad] " + active,
            active + " " + mismatch, failed + " " + active, mismatch + " " + failed,
        ):
            with self.subTest(line=line):
                self.assertEqual([], lease_findings(diagnose(report(log=line))))
        self.assertEqual([], lease_findings(diagnose(report(env={"note": mismatch}, exits=failed))))

    def test_socket_lease_requires_complete_runtime_lines_in_reports_and_raw_logs(self):
        signals = {
            "socket_lease_vpn_active": "NETWORK: socket lease active vpn=true",
            "socket_lease_bind_failed": "NETWORK: socket lease bind_failed kind=tcp reason=security vpn=true",
            "socket_lease_network_mismatch": "NETWORK: socket lease skipped reason=network_mismatch",
        }
        timestamp = "[10:00:01.000] "
        for separator in ("\x1c", "\x1d", "\x1e", "\v", "\f", "\x85", "\u2028", "\u2029", "\r", " "):
            malformed = "\n".join(
                fragment
                for signal in signals.values()
                for fragment in (
                    timestamp + "OTHER: note" + separator + signal,
                    "OTHER: note" + separator + timestamp + signal,
                    signal + separator + "OTHER: note",
                    timestamp + signal + separator + signal,
                )
            )
            for text in (report(log=malformed), "SESSION: start\n" + malformed):
                with self.subTest(separator=repr(separator), source=text[:8]):
                    diagnosis = diagnose(text)
                    self.assertEqual([], lease_findings(diagnosis))
                    self.assertNotIn("NETWORK: socket lease", format_reply(diagnosis))

        for newline in ("\n", "\r\n"):
            log = "\n".join([*signals.values(), *(timestamp + line for line in signals.values())])
            for text in (report(log=log, exits=log), "SESSION: start\n" + log):
                with self.subTest(newline=repr(newline), source=text[:8]):
                    diagnosis = diagnose(text.replace("\n", newline))
                    self.assertEqual(signals, {key: item.evidence for key, item in lease_findings(diagnosis)})
                    for key, item in lease_findings(diagnosis):
                        self.assertIn("（2 次）", item.title)
                        self.assertEqual(1, format_reply(diagnosis).count(signals[key]))

    def test_socket_lease_boundaries_preserve_sections_and_other_log_rules(self):
        active = "NETWORK: socket lease active vpn=true"
        log = "CARLIFE: note\x1cConnection refused\n=== OTHER ===\n" + active
        diagnosis = diagnose(report(log=log, exits="note\x1c=== RUNTIME LOG ===\n" + active))
        self.assertEqual([], lease_findings(diagnosis))
        self.assertIn("连接接收端端口被拒绝", format_reply(diagnosis))

    def test_socket_lease_cli_preserves_embedded_carriage_return(self):
        active = "NETWORK: socket lease active vpn=true"
        mismatch = "NETWORK: socket lease skipped reason=network_mismatch"
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "runtime.txt"
            path.write_bytes(f"SESSION: start\r\nOTHER: note\r{active}\r\n{mismatch}\r\n".encode())
            reply = subprocess.check_output(
                [sys.executable, "-B", "-m", "logbot", "diagnose", path],
                cwd=Path(__file__).resolve().parents[1], text=True,
            )
        self.assertNotIn(active, reply)
        self.assertIn(mismatch, reply)

    def test_socket_lease_mixed_observations_aggregate_independently_of_terminal_code(self):
        active = "NETWORK: socket lease active vpn=true"
        failed = "NETWORK: socket lease bind_failed kind=udp reason=eperm vpn=true"
        last = "NETWORK: socket lease bind_failed kind=tcp reason=security vpn=false"
        mismatch = "NETWORK: socket lease skipped reason=network_mismatch"
        lines = [active, failed, mismatch, active + "x", active, last, mismatch, last + "x", mismatch + "x"]
        log = "\n".join(f"[10:00:0{index}.000] {line}" for index, line in enumerate(lines))
        ending = {"process": "p", "attempt": "a1", "event": "END", "stage": "WIFI", "status": "failed", "code": "WIFI_LOST"}
        diagnosis = diagnose(report([ending], log=log))
        self.assertTrue(diagnosis.sorted_findings()[0].title.startswith("[WIFI_LOST]"))
        expected = {
            "socket_lease_vpn_active": active,
            "socket_lease_bind_failed": last,
            "socket_lease_network_mismatch": mismatch,
        }
        for result in (diagnosis, diagnose("SESSION: start\n" + log)):
            findings = lease_findings(result)
            self.assertCountEqual(expected, [key for key, finding in findings])
            reply = format_reply(result)
            self.assertNotIn("本轮", reply)
            for key, finding in findings:
                self.assertIn("（2 次）", finding.title)
                self.assertEqual(expected[key], finding.evidence)
                self.assertEqual(1, reply.count(finding.evidence))

    def test_enonet_with_unknown_binding(self):
        log = "\n".join(["[10:00:01.000] AIRPLAY: connect failed: ENONET"] * 3)
        d = diagnose(report(env={"network.bound": "unknown"}, log=log))
        finding = next(f for f in d.findings if "ENONET" in f.title)
        self.assertIn("network.bound=unknown", finding.advice)
        self.assertNotIn("[10:00", finding.evidence)

    def test_exit_history_and_uncaught_stack(self):
        d = diagnose(report(
            [{"process": "p", "attempt": "a1", "event": "UNCAUGHT_EXCEPTION", "thread": "video", "stack": "java.lang.IllegalStateException: x\n at y"}],
            exits="time=2026-11-01T10:00:00Z reason=3(LOW_MEMORY) status=0",
        ))
        self.assertTrue(any("内存不足" in t for t in titles(d)))
        uncaught = next(f for f in d.findings if "未捕获异常" in f.title)
        self.assertIn("IllegalStateException", uncaught.evidence)

    def test_manual_stop_entry_suspicion_rule_excludes_failed_auto_stop(self):
        manual = (
            "[10:00:00.000] CARLIFE-DIAG event=STOP schema=1 run=abcd1234 running=false failed=false "
            "elapsedMs=20000 state=CONNECTING entry=REQUESTED route=CARWITH_ENTRY background=true "
            "entryDeferred=false entryBlockedSuspected=true code=CARWITH_ENTRY_BLOCKED"
        )
        self.assertTrue(any("手动停止前" in t for t in titles(diagnose(report(log=manual)))))
        auto = manual.replace("failed=false", "failed=true")
        self.assertFalse(any("手动停止前" in t for t in titles(diagnose(report(log=auto)))))

    def test_raw_runtime_log_and_unknown_text(self):
        raw = diagnose("[10:00:00.000] VIDEO: 车机关闭了屏幕数据口（EOF，此前回传 0B，已发 3 帧）\n")
        self.assertEqual("runtime_log", raw.kind)
        self.assertTrue(any("关闭了屏幕数据口" in t for t in titles(raw)))
        self.assertEqual("unknown", diagnose("hello world").kind)

    def test_reply_and_excerpt_are_bounded(self):
        log = "\n".join(f"[10:00:{i % 60:02d}.000] SESSION: line {i} failed" for i in range(5000))
        d = diagnose(report([{"process": "p", "attempt": "a1", "event": "END", "stage": "SETUP", "status": "failed",
                              "code": "SETUP_FAILED", "elapsedMs": 4200}], log=log))
        self.assertLess(len(d.excerpt), 16_000)
        reply = format_reply(d, "补充")
        self.assertIn("耗时 4.2s", reply)
        self.assertIn("AI 补充分析", reply)


class RulesSyncTest(unittest.TestCase):
    def test_every_app_code_and_stage_has_a_rule(self):
        source = TIMELINE_KT.read_text(encoding="utf-8")
        codes = re.search(r"enum class DiagnosticCode\((.*?)\n}", source, re.S).group(1)
        stages = re.search(r"enum class ConnectionStage\((.*?)\n}", source, re.S).group(1)
        self.assertEqual(set(re.findall(r"^    ([A-Z_]+)\(", codes, re.M)), set(CODE_ADVICE))
        self.assertEqual(set(re.findall(r"^    ([A-Z_]+)\(", stages, re.M)), set(STAGE_LABELS))


class RedactTest(unittest.TestCase):
    def test_removes_network_identifiers_and_secrets(self):
        text = redact("mac=AA:BB:CC:DD:EE:FF ip 192.168.1.20 ssid=MyCar password=hunter2 13812345678 https://x.example/a")
        for secret in ("AA:BB", "192.168", "MyCar", "hunter2", "13812345678", "example"):
            self.assertNotIn(secret, text)

    def test_keeps_timestamps_and_keyframe_words(self):
        text = "[22:39:01.123] forceKeyFrame keyframes=3"
        self.assertEqual(text, redact(text))


if __name__ == "__main__":
    unittest.main()
