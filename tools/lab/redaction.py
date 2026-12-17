"""Redaction for anything that may enter lab evidence or an LLM prompt.

Pairing codes, bearer tokens, device identifiers, Wi-Fi credentials and other
secrets must never reach evidence files. Known secrets are replaced literally;
pattern rules are a second pass for free-form phone logs and diagnostics.
"""

from __future__ import annotations

import re
from typing import Any, Iterable

_PATTERNS: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"-----BEGIN [A-Z ]*-----[\s\S]*?-----END [A-Z ]*-----"), "<key-material>"),
    (
        re.compile(
            r"(?i)\b(password|passwd|passphrase|psk|pin|token|secret|auth_token|apikey|api_key|"
            r"pair_code|paircode|pairing_code|device_id|deviceid|serial)\b(\s*[:=]\s*)(\"[^\"]*\"|'[^']*'|\S+)"
        ),
        r"\1\2<redacted>",
    ),
    (re.compile(r"(?i)\b(b?ssid)\b(\s*[:=]\s*)(\"[^\"]*\"|'[^']*'|\S+)"), r"\1\2<ssid>"),
    (re.compile(r"\b[0-9A-Fa-f]{2}(?:[:-][0-9A-Fa-f]{2}){5}\b"), "<mac>"),
    (re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b"), "<ip>"),
    (re.compile(r"\b(?:[0-9A-Fa-f]{1,4}:){3,7}[0-9A-Fa-f]{1,4}\b"), "<ip6>"),
    (re.compile(r"[\w.+-]+@[\w-]+\.[\w.-]+"), "<email>"),
    (re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)"), "<phone>"),
    (re.compile(r"\b[0-9A-Fa-f]{40,}\b"), "<hex>"),
    (re.compile(r"(?i)\bhttps?://\S+"), "<url>"),
]


class Redactor:
    """Literal-secret replacement followed by conservative pattern redaction."""

    def __init__(self, secrets: Iterable[str] | None = None) -> None:
        self._secrets: list[str] = []
        for secret in secrets or ():
            self.add_secret(secret)

    def add_secret(self, secret: str | None) -> None:
        if not secret or not isinstance(secret, str):
            return
        # Very short values would corrupt unrelated text; real pairing codes and
        # tokens are longer. Callers must still avoid logging short secrets.
        if len(secret) < 4 or secret in self._secrets:
            return
        self._secrets.append(secret)
        self._secrets.sort(key=len, reverse=True)

    def redact_text(self, value: Any) -> str:
        text = str(value)
        for secret in self._secrets:
            if secret in text:
                text = text.replace(secret, "<redacted>")
        for pattern, replacement in _PATTERNS:
            text = pattern.sub(replacement, text)
        return text

    def redact_obj(self, value: Any) -> Any:
        if isinstance(value, str):
            return self.redact_text(value)
        if isinstance(value, dict):
            return {str(key): self.redact_obj(item) for key, item in value.items()}
        if isinstance(value, (list, tuple)):
            return [self.redact_obj(item) for item in value]
        return value
