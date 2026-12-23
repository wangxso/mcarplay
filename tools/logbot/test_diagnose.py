import json
import re
import unittest
from pathlib import Path

from logbot.diagnose import diagnose, format_reply, primary_attempt
from logbot.redact import redact
from logbot.rules import CODE_ADVICE, STAGE_LABELS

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
        self.assertTrue(any("bind_failed" not in f.title for f in diagnosis.findings))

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
