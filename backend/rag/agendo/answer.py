"""回答生成。

默认是**抽取式**：直接把命中的原文条款摘出来并附引用，不做自由生成——
这样即使不配 LLM 也不会幻觉，正好用来验证"检索准不准"。
配置 AGENDO_LLM_BASE_URL 后走 OpenAI 兼容 /chat/completions，并在 prompt 里
强制要求逐句标注 [n] 引用；模型失败时自动回退到抽取式。
"""
from __future__ import annotations

import json
import urllib.error
import urllib.request

from . import config
from .retrieve import search

SYSTEM_PROMPT = """你是 AgenDo 资料库的检索助手。只能依据给定的资料片段回答，禁止使用参数知识补充。
规则：
1. 每个结论后面必须标注来源编号，如 [1]；
2. 资料里没有的信息，直接说“资料库中没有找到”，不要推测；
3. 区分“报名截止”和“活动时间”这类易混字段，必要时并列列出；
4. 回答用中文，简洁，不超过 5 句。"""


def ask(
    account_id: str,
    query: str,
    *,
    top_k: int = 5,
    weights: dict[str, float] | None = None,
    min_score: float | None = None,
) -> dict:
    result = search(account_id, query, top_k=top_k, weights=weights, min_score=min_score)
    hits = result["hits"]
    citations = [
        {
            "assetId": h["assetId"],
            "displayName": h["displayName"],
            "page": h["page"],
            "chunkId": h["chunkId"],
            "excerpt": h["excerpt"][:200],
            "score": h["score"],
        }
        for h in hits
    ]

    if not hits:
        return {
            "answer": "资料库里没有找到与该问题相关的内容。",
            "citations": [],
            "confidence": "none",
            "retrieval": result,
        }

    if config.LLM_BASE_URL:
        try:
            text = _llm_answer(query, hits)
            return {
                "answer": text,
                "citations": citations,
                "confidence": "high" if hits[0]["score"] > 0.45 else "medium",
                "retrieval": result,
                "generator": "llm",
            }
        except Exception:  # 生成失败不影响可用性
            pass

    return {
        "answer": _extractive_answer(hits),
        "citations": citations,
        "confidence": "high" if hits[0]["score"] > 0.45 else "medium",
        "retrieval": result,
        "generator": "extractive",
    }


def _extractive_answer(hits: list[dict]) -> str:
    first = hits[0]
    body = _clip(first["excerpt"], 260)
    text = f"根据《{first['displayName']}》第 {first['page']} 页：{body} [1]"
    second = next(
        (h for h in hits[1:] if h["score"] > 0.55 and h["displayName"] != first["displayName"]),
        None,
    )
    if second:
        text += f"\n另外《{second['displayName']}》也相关：{_clip(second['excerpt'], 120)} [2]"
    return text


def _clip(text: str, limit: int) -> str:
    text = " ".join(text.split())
    return text if len(text) <= limit else text[: limit - 1] + "…"


def _llm_answer(query: str, hits: list[dict]) -> str:
    sources = []
    for index, hit in enumerate(hits, start=1):
        sources.append(
            f"[{index}] {hit['displayName']} 第{hit['page']}页\n{_clip(hit['excerpt'], 600)}"
        )
    payload = {
        "model": config.LLM_MODEL,
        "temperature": 0.1,
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {
                "role": "user",
                "content": f"资料片段：\n\n{chr(10).join(sources)}\n\n问题：{query}",
            },
        ],
    }
    req = urllib.request.Request(
        f"{config.LLM_BASE_URL}/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {config.LLM_API_KEY or 'none'}",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            body = json.loads(resp.read().decode("utf-8"))
    except (urllib.error.URLError, TimeoutError) as exc:
        raise RuntimeError(f"LLM 服务不可用：{exc}") from exc
    return body["choices"][0]["message"]["content"].strip()
