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
from .retrieve import scope_rows, search

SYSTEM_PROMPT = """你是 AgenDo 资料库的检索助手。只能依据给定的资料片段回答，禁止补充片段外的知识。
规则：
1. 先用一句话给结论，句末标注来源编号，如 [1]；需要时再用一句话列依据；
2. 每个结论都必须带 [n]，编号只能引用给定的片段；
3. 资料里没有的信息，直接说“资料库中没有找到”，不要推测；
4. 同名文件用用途/版本区分，不要把两份文件的数字混成一条结论；
5. 不要复述问题，不要写“根据资料片段”这类套话，回答不超过 4 句；用户要求对比时可用简短列表逐项列出差异；
6. 如果答案取决于用户未说明的身份、角色、版本或时段，而资料里对不同情况有不同规则，不要替用户假设；只输出“需要澄清：<一个简短问题>”，不要给结论和引用；
7. 用户明确要求对比、比较或说明新旧/不同版本的差异时，必须分别引用相关文件，逐项说明异同，不能只引用一份，也不能在用户已经要求对比时先让用户选择其中一份。"""

REWRITE_PROMPT = """你是检索查询改写器。根据对话历史，把用户最后一句话改写成一条独立、可检索的中文查询。
要求：
1. 补全省略的主语、文件名、年份、版本等实体；
2. 不要回答问题，不要解释，不要引号；
3. 只输出改写后的查询本身，不超过 60 个字；
4. 如果最后一句话本身已经独立完整，原样输出。"""

_CITE_RE = re.compile(r"\[(\d+)\]")
_CLARIFY_RE = re.compile(r"^(?:需要澄清|需要确认|澄清|CLARIFY)\s*[：:]\s*(.+)$", re.I | re.S)
_COMPARE_RE = re.compile(r"对比|比较|区别|差异|不同|新旧|各版本|分别|逐项|两份|多份")
_ABSENCE_RE = re.compile(r"没有找到|未找到|没有相关|未提及|未说明|没有写|未写|未指定|没有指定|未设置|没有设置")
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
    asset_ids: list[int] | None = None,
    upload_id: str | None = None,
) -> dict:
    history = normalize_history(history)
    rewritten = rewrite_query(query, history) if history else query
    result = search(
        account_id,
        rewritten,
        top_k=top_k,
        weights=weights,
        min_score=min_score,
        asset_ids=asset_ids,
        upload_id=upload_id,
    )
    hits = result["hits"]
    base: dict[str, object] = {
        "retrieval": result,
        "rewrittenQuery": rewritten,
        "historyUsed": len(history),
    }
    if result.get("scope"):
        base["scope"] = result["scope"]

    if not hits:
        if upload_id and asset_ids is None:
            empty_text = "这份资料中没有找到与该问题相关的内容。"
        elif asset_ids is not None and not upload_id:
            empty_text = "选定的资料中没有找到与该问题相关的内容。"
        elif upload_id and asset_ids is not None:
            empty_text = "当前选定的资料中没有找到与该问题相关的内容。"
        else:
            empty_text = "资料库里没有找到与该问题相关的内容。"
        return {
            "answer": empty_text,
            "citations": [],
            **base,
            "confidence": "none",
            "generator": "none",
        }

    compare_requested = bool(_COMPARE_RE.search(query) or _COMPARE_RE.search(rewritten))
    if result.get("requiresChoice") and len(hits) >= 2 and not compare_requested:
        options = []
        choices = []
        for hit in hits:
            purpose = (hit.get("purpose") or "").strip()
            file_name = (hit.get("fileName") or "").strip()
            name = hit.get("displayName") or "资料"
            extras = [part for part in (purpose, file_name) if part]
            options.append(f"《{name}》（{'，'.join(extras)}）" if extras else f"《{name}》")
            choices.append({"assetId": hit.get("assetId"), "displayName": name,
                            "purpose": purpose or None, "fileName": file_name or None})
        question = "检测到多份同名或相近的资料，请先确认要查哪一份：" + "；".join(options) + "。"
        return {
            "answer": question,
            **base,
            "citations": [],
            "confidence": "none",
            "generator": "clarify",
            "requiresChoice": True,
            "choices": choices,
            "clarification": question,
        }

    source_hits = hits
    if hits:
        try:
            source_hits = _expand_scope_hits(account_id, hits, asset_ids=asset_ids, upload_id=upload_id) or hits
        except Exception:  # 证据扩展失败不影响基本问答
            source_hits = hits
    citations = []
    for h in source_hits:
        extra: dict[str, object] = {}
        if upload_id and h["assetId"] == 0:
            extra = {"source": "upload", "uploadId": upload_id}
        elif asset_ids is not None:
            extra = {"source": "selected"}
        citations.append(
            {
                "assetId": h["assetId"],
                "displayName": h["displayName"],
                "page": h["page"],
                "chunkId": h["chunkId"],
                "excerpt": h["excerpt"][:200],
                "score": h["score"],
                "fileName": h.get("fileName"),
                **extra,
            }
        )
    base["citations"] = citations

    if config.LLM_BASE_URL:
        try:
            text = _llm_answer(query, source_hits, history)
            question = _clarification_from_text(text)
            if question:
                return {
                    "answer": f"需要澄清：{question}",
                    **base,
                    "citations": [],
                    "confidence": "none",
                    "generator": "clarify",
                    "clarification": question,
                }
            if _valid_citations(text, len(source_hits)) and _support_ratio(text, citations) >= config.LLM_MIN_SUPPORT:
                return {
                    "answer": text,
                    **base,
                    "confidence": "high" if hits[0]["score"] > 0.45 else "medium",
                    "generator": "llm",
                }
        except Exception:  # 生成失败不影响可用性
            pass

    return {
        "answer": _extractive_answer(source_hits, compare=compare_requested),
        **base,
        "confidence": "high" if hits[0]["score"] > 0.45 else "medium",
        "generator": "extractive",
    }


def _expand_scope_hits(
    account_id: str,
    hits: list[dict],
    *,
    asset_ids: list[int] | None,
    upload_id: str | None,
) -> list[dict]:
    """把命中文件的其他条款也带进证据，避免只看一页就下结论。

    资料库、选定文件和暂存上传都用同一逻辑：**先给每个命中文件放它命中的那个块**
    （保证 [1] 与检索首位一致），再按命中顺序轮流补每份文件的其他非标题块，避免
    第一份文件的长正文把第二份文件的证据挤出预算；块数与字符数分别受
    AGENDO_ASK_EVIDENCE_CHUNKS/CHARS 限制。
    """
    rows = scope_rows(account_id, asset_ids=asset_ids, upload_id=upload_id)
    by_asset: dict[int, list[dict]] = {}
    for row in rows:
        by_asset.setdefault(int(row["asset_id"]), []).append(row)

    expanded: list[dict] = []
    seen: set[tuple[int, int]] = set()
    budget = config.ASK_EVIDENCE_CHARS
    limit = max(1, config.ASK_EVIDENCE_CHUNKS)

    def add(row: dict, hit: dict) -> bool:
        nonlocal budget
        if len(expanded) >= limit or budget <= 0:
            return False
        key = (int(row["asset_id"]), int(row["id"]))
        if key in seen:
            return False
        text = str(row.get("text") or "").strip()
        if not text:
            return False
        if len(text) > budget:
            text = text[:budget]
        seen.add(key)
        expanded.append(
            {
                "assetId": hit["assetId"],
                "displayName": hit["displayName"],
                "page": row.get("page_from") or 1,
                "chunkId": row["id"],
                "excerpt": text,
                "score": hit["score"],
                "purpose": hit.get("purpose") or row.get("purpose") or "",
            }
        )
        budget -= len(text)
        return True

    pending: list[tuple[dict, list[dict]]] = []
    # 第一轮：每个命中文件先保留自己的命中块，再多文件对比时不会丢掉后面的文件
    for hit in hits:
        group = by_asset.get(int(hit["assetId"]), [])
        if not group:
            continue
        first = next((row for row in group if row["id"] == hit["chunkId"]), None)
        others = sorted(
            (row for row in group if row["id"] != hit["chunkId"]),
            key=lambda row: (row.get("page_from") or 1, row["id"]),
        )
        body = [row for row in others if row.get("kind") != "heading"]
        headings = [row for row in others if row.get("kind") == "heading"]
        if first is not None:
            add(first, hit)
        pending.append((hit, [*body, *headings]))

    # 第二轮：各文件轮流补一块，避免第一份文件先吃满全部块数/字符预算
    while len(expanded) < limit and budget > 0:
        progressed = False
        for hit, extras in pending:
            if len(expanded) >= limit or budget <= 0:
                break
            if not extras:
                continue
            add(extras.pop(0), hit)
            progressed = True
        if not progressed:
            break
    return expanded


def _hit_label(hit: dict) -> str:
    purpose = (hit.get("purpose") or "").strip()
    file_name = (hit.get("fileName") or "").strip()
    extras = [part for part in (purpose, file_name) if part]
    return f"{hit['displayName']}（{'；'.join(extras)}）" if extras else hit["displayName"]


def _extractive_answer(sources: list[dict], *, compare: bool = False) -> str:
    first = sources[0]
    body = _clip(first["excerpt"], 260)
    text = f"根据《{_hit_label(first)}》第 {first['page']} 页：{body} [1]"
    selected: list[tuple[int, dict]] = []
    seen_assets = {first["assetId"]}
    for position, hit in enumerate(sources[1:], start=2):
        if hit["assetId"] in seen_assets:
            continue
        if compare:
            selected.append((position, hit))
        elif hit["score"] > 0.55 and hit["displayName"] != first["displayName"]:
            selected.append((position, hit))
            break
        seen_assets.add(hit["assetId"])
        if len(selected) >= 2:
            break
    for position, hit in selected:
        text += f"\n另外《{_hit_label(hit)}》也相关：{_clip(hit['excerpt'], 120)} [{position}]"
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


def _clarification_from_text(text: str | None) -> str | None:
    """识别模型输出的“需要澄清：...”标记，返回问题本身。"""
    if not text:
        return None
    match = _CLARIFY_RE.match(text.strip())
    if not match:
        return None
    question = " ".join(match.group(1).split())
    return question or None


def _support_ratio(text: str, citations: list[dict]) -> float:
    """答案句子能被引用原文支持的比例（与 eval_v2 的 citation_support 同口径）。

    “资料里没有找到/未指定/未提及”这类否定性说明不可能由原文正向支持，
    跳过它们，否则模型正确回答“没有写”时会被误判为引用不成立。
    """
    from .embed import analyze

    cited_tokens = set(analyze(" ".join(c.get("excerpt", "") for c in citations)))
    sentences = [s for s in re.split(r"[。；;\n]", text) if len(s.strip()) >= 6]
    evaluated = 0
    supported = 0
    for sentence in sentences:
        if _ABSENCE_RE.search(sentence):
            continue
        tokens = set(analyze(sentence))
        if not tokens:
            continue
        evaluated += 1
        if len(tokens & cited_tokens) / len(tokens) >= 0.5:
            supported += 1
    if evaluated == 0:
        return 1.0
    return supported / evaluated


def _llm_answer(query: str, hits: list[dict], history: list[dict[str, str]]) -> str:
    sources = []
    for index, hit in enumerate(hits, start=1):
        purpose = (hit.get("purpose") or "").strip()
        file_name = (hit.get("fileName") or "").strip()
        extras = [part for part in (purpose, file_name) if part]
        label = f"{hit['displayName']}（{'；'.join(extras)}）" if extras else hit["displayName"]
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
