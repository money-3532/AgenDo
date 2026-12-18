"""共享的 LLM HTTP 客户端：回答生成、查询改写、检索结果筛选都走这里。

只在配置了 AGENDO_LLM_BASE_URL 时由调用方使用；未配置时各模块保持零依赖路径。
"""
from __future__ import annotations

import json
import logging
import urllib.error
import urllib.request

from . import config

log = logging.getLogger("agendo.llm")


def chat(messages: list[dict[str, str]], *, max_tokens: int, temperature: float,
         timeout: float | None = None, attempts: int = 2) -> str:
    """OpenAI 兼容 /chat/completions；网络类错误默认重试一次，失败抛 RuntimeError。

    timeout/attempts 供可选步骤（如查询扩展）使用，避免一个非关键 LLM 调用
    长时间拖住检索主链路。
    """
    payload = {
        "model": config.LLM_MODEL,
        "temperature": temperature,
        "max_tokens": max_tokens,
        "messages": messages,
    }
    data = json.dumps(payload).encode("utf-8")
    last_error: Exception | None = None
    for _ in range(max(1, attempts)):
        req = urllib.request.Request(
            f"{config.LLM_BASE_URL}/chat/completions",
            data=data,
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {config.LLM_API_KEY or 'none'}",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout or config.LLM_TIMEOUT) as resp:
                body = json.loads(resp.read().decode("utf-8"))
            return body["choices"][0]["message"]["content"].strip()
        except (urllib.error.URLError, TimeoutError, KeyError, json.JSONDecodeError) as exc:
            last_error = exc
            log.warning("LLM call failed: %s", type(exc).__name__)
    raise RuntimeError(f"LLM 服务不可用：{last_error}")
