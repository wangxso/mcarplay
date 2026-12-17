"""Failure-only LLM analysis for lab evidence bundles.

The model is a test engineer: it receives a redacted, bounded failure bundle and
returns hypotheses and the next deterministic check. It never sends commands and
is never part of the hot loop.
"""

from __future__ import annotations

import json
import os
import urllib.request
from dataclasses import dataclass
from typing import Any, Callable

from .redaction import Redactor

SYSTEM_PROMPT = """你是 mcarplay / WinPlay 台架的测试工程师，不是手机操作员。
你会收到一次失败运行的脱敏证据包（JSON）。请只根据证据给出：
1. 最可能的根因假设（按可能性排序，引用证据字段）；
2. 已有证据能排除什么；
3. 下一步最小化的确定性复现/检查步骤（由台架 CLI/Device API 执行，不要建议人工随意点击）。
要求：简体中文纯文本，最多 12 行；证据不足就明确说不足，不要编造设备型号、版本、协议细节；
不要复述整个证据包；不要输出任何密钥、配对码、SSID 或设备标识。"""


@dataclass(frozen=True)
class LabLlmConfig:
    base_url: str
    api_key: str
    model: str
    timeout: float = 60.0

    @staticmethod
    def from_env() -> LabLlmConfig | None:
        api_key = os.environ.get("LAB_LLM_API_KEY", "")
        base_url = os.environ.get("LAB_LLM_BASE_URL", "")
        model = os.environ.get("LAB_LLM_MODEL", "")
        if not (api_key and base_url and model):
            return None
        return LabLlmConfig(
            base_url=base_url.rstrip("/"),
            api_key=api_key,
            model=model,
            timeout=float(os.environ.get("LAB_LLM_TIMEOUT", "60")),
        )


def build_messages(bundle: dict[str, Any], redactor: Redactor | None = None) -> list[dict[str, str]]:
    safe_bundle = redactor.redact_obj(bundle) if redactor else bundle
    content = json.dumps(safe_bundle, ensure_ascii=False, separators=(",", ":"))
    return [
        {"role": "system", "content": SYSTEM_PROMPT},
        {"role": "user", "content": content},
    ]


def ask_llm(
    config: LabLlmConfig,
    bundle: dict[str, Any],
    redactor: Redactor | None = None,
    opener: Callable[..., Any] = urllib.request.urlopen,
) -> str:
    body = json.dumps(
        {
            "model": config.model,
            "messages": build_messages(bundle, redactor),
            "temperature": 0.2,
            "max_tokens": 800,
        }
    ).encode("utf-8")
    request = urllib.request.Request(
        config.base_url + "/chat/completions",
        data=body,
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {config.api_key}"},
        method="POST",
    )
    with opener(request, timeout=config.timeout) as response:
        data = json.loads(response.read().decode("utf-8"))
    return str(data["choices"][0]["message"]["content"] or "").strip()


def analyze_failure(
    bundle: dict[str, Any],
    *,
    config: LabLlmConfig | None = None,
    redactor: Redactor | None = None,
    opener: Callable[..., Any] = urllib.request.urlopen,
) -> dict[str, Any]:
    """Run the optional failure-only analysis and return a JSON-safe record."""
    effective = config if config is not None else LabLlmConfig.from_env()
    if effective is None:
        return {
            "schema": "mcarplay-lab-failure-analysis/v1",
            "status": "skipped",
            "reason": "LAB_LLM_BASE_URL / LAB_LLM_API_KEY / LAB_LLM_MODEL not configured",
        }
    try:
        text = ask_llm(effective, bundle, redactor=redactor, opener=opener)
        safe = redactor.redact_text(text) if redactor else text
        return {
            "schema": "mcarplay-lab-failure-analysis/v1",
            "status": "completed",
            "model": effective.model,
            "analysis": safe,
        }
    except Exception as error:  # noqa: BLE001 - analyzer must never hide the original failure
        safe_error = redactor.redact_text(str(error)) if redactor else str(error)
        return {
            "schema": "mcarplay-lab-failure-analysis/v1",
            "status": "error",
            "error": safe_error[:500],
        }
