"""回答生成。

默认是**抽取式**：直接把命中的原文条款摘出来并附引用，不做自由生成——
这样即使不配 LLM 也不会幻觉，正好用来验证"检索准不准"。
配置 AGENDO_LLM_BASE_URL 后走 OpenAI 兼容 /chat/completions，并在 prompt 里
强制要求逐句标注 [n] 引用；模型失败、返回空文本或引用编号越界时自动回退抽取式。

多轮：请求可带 history（[{role, content}]）。有历史时先把追问改写成独立查询
（LLM 优先，未配置时用规则：年份替换 / 指代词拼接），检索用改写后的查询，
回答仍带完整的对话上下文。响应里的 rewrittenQuery 便于排查"为什么搜到这份文件"。
"""
from __future__ import annotations

import re

from . import config, llm
from .retrieve import search

SYSTEM_PROMPT = """你是 AgenDo 资料库的检索助手。只能依据给定的资料片段回答，禁止补充片段外的知识。
规则：
1. 先用一句话给结论，句末标注来源编号，如 [1]；需要时再用一句话列依据；
2. 每个结论都必须带 [n]，编号只能引用给定的片段；
3. 资料里没有的信息，直接说“资料库中没有找到”，不要推测；
4. 同名文件用用途/版本区分，不要把两份文件的数字混成一条结论；
5. 不要复述问题，不要写“根据资料片段”这类套话，回答不超过 4 句。"""

REWRITE_PROMPT = """你是检索查询改写器。根据对话历史，把用户最后一句话改写成一条独立、可检索的中文查询。
要求：
1. 补全省略的主语、文件名、年份、版本等实体；
2. 不要回答问题，不要解释，不要引号；
3. 只输出改写后的查询本身，不超过 60 个字；
4. 如果最后一句话本身已经独立完整，原样输出。"""

_CITE_RE = re.compile(r"\[(\d+)\]")
_YEAR_RE = re.compile(r"(?<!\d)(?:19|20)\d{2}(?!\d)")
_ANAPHORA_RE = re.compile(r"那|这个|那个|该|它|上面|刚才|前面|同样|呢|还|再")
_ROLE_ALIASES = {"user": "user", "assistant": "assistant"}


def normalize_history(history) -> list[dict[str, str]]:
    """校验并裁剪对话历史：只收 user/assistant 文本，最多 N 条、总字数受限。"""
    if not history:
        return []
    if not isinstance(history, list):
        raise ValueError("history 必须是数组")
    cleaned: list[dict[str, str]] = []
    for item in history:
        if not isinstance(item, dict):
            raise ValueError("history 的每一项必须是对象")
        role = _ROLE_ALIASES.get(str(item.get("role") or "").strip().lower())
        content = item.get("content")
        if role is None or not isinstance(content, str):
            raise ValueError("history 每一项需要 role(user|assistant) 和字符串 content")
        content = content.strip()
        if content:
            cleaned.append({"role": role, "content": content})
    cleaned = cleaned[-config.HISTORY_MAX_MESSAGES :]
    while cleaned and sum(len(m["content"]) for m in cleaned) > config.HISTORY_MAX_CHARS:
        cleaned.pop(0)
    return cleaned


def rewrite_query(query: str, history: list[dict[str, str]]) -> str:
    """把追问改写成独立查询；LLM 不可用或输出不合法时退回规则改写。"""
    if not history:
        return query
    fallback = _rule_rewrite(query, history)
    if not config.LLM_BASE_URL:
        return fallback
    messages = [{"role": "system", "content": REWRITE_PROMPT}]
    messages.extend(history)
    messages.append({"role": "user", "content": f"最后一句话：{query}"})
    try:
        text = llm.chat(messages, max_tokens=80, temperature=0.0)
    except Exception:
        return fallback
    text = text.strip().strip('“”"\'`')
    text = text.splitlines()[0].strip() if text else ""
    if len(text) < 2 or len(text) > 200:
        return fallback
    return text


def _rule_rewrite(query: str, history: list[dict[str, str]]) -> str:
    """零依赖改写：年份/版本替换，指代词或过短追问继承上一轮问题。"""
    last_user = next((m["content"] for m in reversed(history) if m["role"] == "user"), "")
    if not last_user:
        return query
    years = set(_YEAR_RE.findall(query))
    previous_years = set(_YEAR_RE.findall(last_user))
    if years and previous_years and years != previous_years:
        rewritten = last_user
        for year in previous_years - years:
            rewritten = rewritten.replace(year, next(iter(years - previous_years)))
        # 追问里除了年份/版本词之外若还有新内容（如"退票时间"），补在改写结果后面
        tail = _YEAR_RE.sub("", query)
        tail = re.sub(r"[那呢吗啊呀吧版的了吗\s，。？！,.?!]+", "", tail)
        if len(tail) >= 4:
            rewritten = f"{rewritten} {tail}"
        return rewritten.strip()
    if _ANAPHORA_RE.search(query) or len(query) <= 12:
        return f"{last_user} {query}".strip()
    return query


def ask(
    account_id: str,
    query: str,
    *,
    top_k: int = 5,
    weights: dict[str, float] | None = None,
    min_score: float | None = None,
    history: list[dict[str, str]] | None = None,
) -> dict:
    history = normalize_history(history)
    rewritten = rewrite_query(query, history) if history else query
    result = search(account_id, rewritten, top_k=top_k, weights=weights, min_score=min_score)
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
    base = {
        "citations": citations,
        "retrieval": result,
        "rewrittenQuery": rewritten,
        "historyUsed": len(history),
    }

    if not hits:
        return {
            "answer": "资料库里没有找到与该问题相关的内容。",
            **base,
            "confidence": "none",
            "generator": "none",
        }

    if config.LLM_BASE_URL:
        try:
            text = _llm_answer(query, hits, history)
            if _valid_citations(text, len(hits)) and _support_ratio(text, citations) >= config.LLM_MIN_SUPPORT:
                return {
                    "answer": text,
                    **base,
                    "confidence": "high" if hits[0]["score"] > 0.45 else "medium",
                    "generator": "llm",
                }
        except Exception:  # 生成失败不影响可用性
            pass

    return {
        "answer": _extractive_answer(hits),
        **base,
        "confidence": "high" if hits[0]["score"] > 0.45 else "medium",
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


def _valid_citations(text: str, source_count: int) -> bool:
    """至少标了一个 [n]，且所有编号都落在实际引用片段范围内。"""
    if not text or not text.strip():
        return False
    numbers = {int(n) for n in _CITE_RE.findall(text)}
    return bool(numbers) and all(1 <= n <= source_count for n in numbers)


def _support_ratio(text: str, citations: list[dict]) -> float:
    """答案句子能被引用原文支持的比例（与 eval_v2 的 citation_support 同口径）。"""
    from .embed import analyze

    cited_tokens = set(analyze(" ".join(c.get("excerpt", "") for c in citations)))
    sentences = [s for s in re.split(r"[。；;\n]", text) if len(s.strip()) >= 6]
    if not sentences:
        return 1.0
    supported = 0
    for sentence in sentences:
        tokens = set(analyze(sentence))
        if tokens and len(tokens & cited_tokens) / len(tokens) >= 0.5:
            supported += 1
    return supported / len(sentences)


def _llm_answer(query: str, hits: list[dict], history: list[dict[str, str]]) -> str:
    sources = []
    for index, hit in enumerate(hits, start=1):
        purpose = hit.get("purpose") or ""
        label = f"{hit['displayName']}（{purpose}）" if purpose else hit["displayName"]
        sources.append(f"[{index}] {label} 第{hit['page']}页：{_clip(hit['excerpt'], 600)}")
    messages = [{"role": "system", "content": SYSTEM_PROMPT}]
    if history:
        messages.extend(history[-4:])
    messages.append(
        {
            "role": "user",
            "content": f"资料片段：\n\n{chr(10).join(sources)}\n\n问题：{query}",
        }
    )
    return llm.chat(messages, max_tokens=config.LLM_MAX_TOKENS, temperature=config.LLM_TEMPERATURE)
