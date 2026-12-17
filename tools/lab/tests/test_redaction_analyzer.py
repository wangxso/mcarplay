from __future__ import annotations

import json
import os
import unittest
from unittest import mock

from tools.lab.analyzer import LabLlmConfig, analyze_failure, build_messages
from tools.lab.redaction import Redactor


class RedactorTest(unittest.TestCase):
    def test_literal_secrets_are_removed_including_short_secret_guard(self) -> None:
        redactor = Redactor(["PAIR-CODE-9F3A", "xy"])
        self.assertEqual("keep xy text", redactor.redact_text("keep xy text"))
        text = redactor.redact_text("hello PAIR-CODE-9F3A world")
        self.assertEqual("hello <redacted> world", text)
        self.assertEqual("a <redacted> b", redactor.redact_text("a PAIR-CODE-9F3A b"))

    def test_patterns_cover_credentials_network_and_identifiers(self) -> None:
        redactor = Redactor()
        key_header = "-----BEGIN " + "PRIVATE KEY-----"
        key_footer = "-----END " + "PRIVATE KEY-----"
        key_block = key_header + "\nMIIB\n" + key_footer
        text = "\n".join(
            [
                key_block,
                "password=hunter2 token: 'abc def'",
                "ssid=HomeNetwork bssid=AA:BB:CC:DD:EE:FF",
                "mac AA:BB:CC:DD:EE:FF",
                "device_id=abc123 serial: R58M123ABC",
                "ip 192.168.1.23 ipv6 2001:db8:0:0:0:0:0:1",
                "mail user@example.com phone 13812345678",
                "digest " + "a" * 64,
                "open https://example.com/path?q=1",
            ]
        )
        safe = redactor.redact_text(text)
        for forbidden in (
            "MIIB",
            "PRIVATE KEY",
            "hunter2",
            "abc def",
            "HomeNetwork",
            "AA:BB:CC",
            "abc123",
            "R58M123ABC",
            "192.168.1.23",
            "2001:db8",
            "user@example.com",
            "13812345678",
            "a" * 64,
            "example.com",
        ):
            self.assertNotIn(forbidden, safe)
        self.assertIn("<key-material>", safe)
        self.assertIn("<ssid>", safe)
        self.assertIn("<mac>", safe)
        self.assertIn("<ip>", safe)
        self.assertIn("<email>", safe)
        self.assertIn("<phone>", safe)
        self.assertIn("<hex>", safe)
        self.assertIn("<url>", safe)

    def test_redact_obj_recurses_without_touching_scalars(self) -> None:
        redactor = Redactor(["SECRET-TOKEN-123"])
        payload = {
            "detail": "value SECRET-TOKEN-123",
            "nested": {"list": ["ssid=MyCarWifi", 42, None, True]},
            "tuple": ("token=SECRET-TOKEN-123",),
        }
        safe = redactor.redact_obj(payload)
        self.assertEqual("value <redacted>", safe["detail"])
        self.assertEqual("ssid=<ssid>", safe["nested"]["list"][0])
        self.assertEqual([42, None, True], safe["nested"]["list"][1:])
        self.assertEqual(["token=<redacted>"], safe["tuple"])
        self.assertIn("SECRET-TOKEN-123", payload["detail"])


class _FakeResponse:
    def __init__(self, payload: dict) -> None:
        self._body = json.dumps(payload).encode("utf-8")

    def __enter__(self) -> "_FakeResponse":
        return self

    def __exit__(self, *args: object) -> None:
        return None

    def read(self) -> bytes:
        return self._body


class AnalyzerTest(unittest.TestCase):
    def test_config_from_env_requires_all_fields_and_normalizes(self) -> None:
        with mock.patch.dict(os.environ, {}, clear=True):
            self.assertIsNone(LabLlmConfig.from_env())
        with mock.patch.dict(
            os.environ,
            {
                "LAB_LLM_BASE_URL": "http://127.0.0.1:11434/v1/",
                "LAB_LLM_API_KEY": "k",
                "LAB_LLM_MODEL": "local-model",
                "LAB_LLM_TIMEOUT": "12.5",
            },
            clear=True,
        ):
            config = LabLlmConfig.from_env()
        assert config is not None
        self.assertEqual("http://127.0.0.1:11434/v1", config.base_url)
        self.assertEqual("local-model", config.model)
        self.assertEqual(12.5, config.timeout)

    def test_skipped_when_no_config_or_env(self) -> None:
        with mock.patch.dict(os.environ, {}, clear=True):
            result = analyze_failure({"failure": {"code": "X"}})
        self.assertEqual("skipped", result["status"])
        self.assertEqual("mcarplay-lab-failure-analysis/v1", result["schema"])

    def test_completed_request_redacts_bundle_and_response(self) -> None:
        secret = "PAIR-CODE-SECRET-42"
        redactor = Redactor([secret])
        captured: list[object] = []

        def opener(request, timeout=None):
            captured.append((request, timeout))
            return _FakeResponse(
                {"choices": [{"message": {"content": f"hypothesis mentions {secret} and ssid=CarWifi"}}]}
            )

        config = LabLlmConfig("http://127.0.0.1:9999/v1", "API-KEY-123", "local-model", timeout=3.0)
        bundle = {
            "failure": {"detail": f"pair code {secret}"},
            "logs": [{"text": "ssid=CarWifi device_id=XYZ password=hunter2"}],
        }
        result = analyze_failure(bundle, config=config, redactor=redactor, opener=opener)
        self.assertEqual("completed", result["status"])
        self.assertEqual("local-model", result["model"])
        self.assertNotIn(secret, result["analysis"])
        self.assertNotIn("CarWifi", result["analysis"])
        self.assertEqual(1, len(captured))
        request, timeout = captured[0]
        self.assertEqual(3.0, timeout)
        self.assertEqual("http://127.0.0.1:9999/v1/chat/completions", request.full_url)
        self.assertEqual("Bearer API-KEY-123", request.get_header("Authorization"))
        body = json.loads(request.data.decode("utf-8"))
        self.assertEqual("local-model", body["model"])
        user_content = body["messages"][1]["content"]
        self.assertNotIn(secret, user_content)
        self.assertNotIn("CarWifi", user_content)
        self.assertNotIn("hunter2", user_content)
        self.assertNotIn("XYZ", user_content)
        self.assertIn("<redacted>", user_content)
        self.assertIn("测试工程师", body["messages"][0]["content"])

    def test_build_messages_redacts_without_mutating_input(self) -> None:
        redactor = Redactor(["SECRET-ABC-1"])
        bundle = {"detail": "SECRET-ABC-1"}
        messages = build_messages(bundle, redactor)
        self.assertEqual("SECRET-ABC-1", bundle["detail"])
        self.assertNotIn("SECRET-ABC-1", messages[1]["content"])
        self.assertIn("<redacted>", messages[1]["content"])

    def test_error_does_not_hide_failure_and_is_redacted(self) -> None:
        secret = "PAIR-CODE-SECRET-42"
        redactor = Redactor([secret])

        def opener(request, timeout=None):
            raise RuntimeError(f"connection failed for {secret}")

        config = LabLlmConfig("http://127.0.0.1:9999/v1", "k", "m")
        result = analyze_failure({"x": 1}, config=config, redactor=redactor, opener=opener)
        self.assertEqual("error", result["status"])
        self.assertNotIn(secret, result["error"])
        self.assertIn("<redacted>", result["error"])


if __name__ == "__main__":
    unittest.main()
