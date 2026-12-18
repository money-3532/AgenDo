"""混合检索：BM25（词法）+ 向量（语义）+ 元数据（用途/关键词/名称）三段打分。

为什么三段都要：
- BM25 保证"原文里确实出现了这些词"，中文靠 bigram 切分；
- 向量兜住"换了说法"的问法；
- 元数据是 AgenDo 的强信号（purpose 就是给检索用的），也是 02-tuning 里
  R03/R07/R08 这类"按用途找文件"的题能过的关键。

分数是**绝对值**（各自饱和到 0–1 后加权），不是名次归一化，因此可以用统一阈值
做"无结果"判定——这是 R04/R05 两条无结果用例的前提。
"""
from __future__ import annotations

import json
import logging
import math
import re
from collections import Counter
from dataclasses import dataclass, field
from typing import Any

import numpy as np

from . import config, embed, llm, llm_filter, rerank, sources, store

log = logging.getLogger("agendo.retrieve")


@dataclass
class Hit:
    asset_id: int
    display_name: str
    score: float
    page: int
    chunk_id: int
    excerpt: str
    heading_path: str | None = None
    purpose: str | None = None
    file_name: str | None = None
    breakdown: dict[str, float] = field(default_factory=dict)
    matched_kind: str = "text"
    rerank_score: float | None = None

    def to_dict(self) -> dict[str, Any]:
        data = {
            "assetId": self.asset_id,
            "displayName": self.display_name,
            "score": round(self.score, 4),
            "page": self.page,
            "chunkId": self.chunk_id,
            "excerpt": self.excerpt,
            "headingPath": self.heading_path,
            "purpose": self.purpose,
            "fileName": self.file_name,
            "breakdown": {k: round(v, 4) for k, v in self.breakdown.items()},
            "matchedKind": self.matched_kind,
        }
        if self.rerank_score is not None:
            data["rerankScore"] = round(self.rerank_score, 4)
        return data


def _bm25(query_tokens: list[str], docs_tokens: list[list[str]], k1: float = 1.2, b: float = 0.75) -> list[float]:
    n = len(docs_tokens)
    if n == 0:
        return []
    avgdl = sum(len(t) for t in docs_tokens) / n or 1.0
    df: Counter[str] = Counter()
    for tokens in docs_tokens:
        df.update(set(tokens))
    query = set(query_tokens)
    scores: list[float] = []
    for tokens in docs_tokens:
        tf = Counter(tokens)
        total = 0.0
        for token in query:
            freq = tf.get(token, 0)
            if not freq:
                continue
            idf = math.log(1 + (n - df[token] + 0.5) / (df[token] + 0.5))
            total += idf * freq * (k1 + 1) / (freq + k1 * (1 - b + b * len(tokens) / avgdl))
        scores.append(total)
    return scores


def _field_recall(field_tokens: set[str], query_tokens: set[str]) -> float:
    if not field_tokens:
        return 0.0
    return len(field_tokens & query_tokens) / len(field_tokens)


def _char_recall(field: str, query_chars: set[str]) -> float:
    """字符级覆盖：兜住"借用录音笔" vs "我想借录音笔"这种 bigram 对不上的情况。"""
    chars = {ch for ch in field if ch.strip() and ch not in "，。、；：！？（）()【】[]"}
    if not chars:
        return 0.0
    return len(chars & query_chars) / len(chars)


_NAME_NOISE_RE = re.compile(r"[\s\W_]+", re.UNICODE)
_EXT_RE = re.compile(r"\.[A-Za-z0-9]{1,8}$")


def _name_key(value: Any) -> str:
    """文件名匹配口径：去掉空格、标点和扩展名，大小写不敏感。"""
    return _NAME_NOISE_RE.sub("", str(value or "")).lower()


def _file_stem(value: Any) -> str:
    return _EXT_RE.sub("", str(value or ""))


def _metadata_text(row: dict[str, Any]) -> str:
    """所有可被查询命中的元数据：显示名、原始文件名、用途、关键词。"""
    parts = [row.get("display_name"), row.get("file_name"), row.get("purpose"),
             " ".join(str(value) for value in (row.get("keywords") or []))]
    return "\n".join(str(part) for part in parts if part)


def _name_match_bonus(row: dict[str, Any], query: str) -> float:
    """原始文件名（不带扩展名）精确命中时直接给出高置信度。

    文件名里的年份/版本常常不在正文里，不能因为正文没有这些词就判定无结果；
    精确文件名、以及“问题里带完整文件名”都应当排在最前。
    """
    query_key = _name_key(query)
    if not query_key:
        return 0.0
    best = 0.0
    file_name = row.get("file_name")
    if file_name:
        for candidate in (file_name, _file_stem(file_name)):
            key = _name_key(candidate)
            if len(key) < 2:
                continue
            if key == query_key:
                return 1.0
            if len(key) >= 4 and key in query_key:
                best = max(best, 0.92)
            elif len(query_key) >= 4 and query_key in key:
                best = max(best, 0.80)
    display_name = row.get("display_name")
    if display_name and _name_key(display_name) == query_key:
        best = max(best, 0.90)
    return best


def _meta_score(row: dict[str, Any], query_tokens: set[str], query_chars: set[str],
                 query: str = "") -> float:
    purpose = row.get("purpose") or ""
    keywords = set(embed.analyze(" ".join(row.get("keywords") or [])))
    names = " ".join(str(row.get(key) or "") for key in ("display_name", "file_name"))
    name = set(embed.analyze(names))
    name_chars = max(
        (_char_recall(str(row.get(key) or ""), query_chars) for key in ("display_name", "file_name")),
        default=0.0,
    )
    purpose_score = 0.6 * _field_recall(set(embed.analyze(purpose)), query_tokens) + 0.4 * _char_recall(
        purpose, query_chars
    )
    name_score = 0.6 * _field_recall(name, query_tokens) + 0.4 * name_chars
    base = (
        0.55 * purpose_score
        + 0.25 * _field_recall(keywords, query_tokens)
        + 0.20 * name_score
    )
    return max(base, _name_match_bonus(row, query))


def _saturate(value: float) -> float:
    """BM25 原始分是开放区间，饱和到 0–1 才能和向量、元数据加权对比。"""
    return value / (value + 1.0) if value > 0 else 0.0


_TITLE_RE = re.compile(r"《([^》]{2,120})》")


def _missing_title(query: str, rows: list[dict[str, Any]]) -> str | None:
    """问题里用《》点名的资料，在可检索语料里完全不存在 → 直接判无结果。

    典型场景："从资料库查《天文观测临时备用清单》"——这份文件只在暂存/未入库状态，
    但"观测""清单""资料"这些词会让其他文件拿到不低的分数。
    """
    titles = _TITLE_RE.findall(query)
    if not titles:
        return None
    haystack = _name_key("\n".join(_metadata_text(row) + "\n" + row["text"] for row in rows))
    for title in titles:
        if _name_key(title) not in haystack:
            return title
    return None


def _matched_tokens(query_tokens: set[str], rows: list[dict[str, Any]]) -> set[str]:
    vocab: set[str] = set()
    for row in rows:
        vocab.update(embed.analyze(row.get("text") or ""))
        vocab.update(embed.analyze(_metadata_text(row)))
    return query_tokens & vocab


def _normalize_name(name: str) -> str:
    return "".join(str(name).split()).lower()


_YEAR_RE = re.compile(r"(?<!\d)(?:19|20)\d{2}(?!\d)")


def _missing_entity(query: str, rows: list[dict[str, Any]]) -> str | None:
    """问题里带了具体年份、但语料里完全没有这一年 → 直接判无结果。

    这类"实体缺失"靠相似度是压不住的：问"2027 年搬迁计划"，
    "场馆""计划"这些词在资料里都有，向量和 BM25 都会给一个不低的分数。
    """
    years = set(_YEAR_RE.findall(query))
    if not years:
        return None
    corpus = "\n".join(_metadata_text(row) + "\n" + row["text"] for row in rows)
    for year in sorted(years):
        if year not in corpus:
            return year
    return None


def _rerank_pool(query: str, per_asset: dict[int, list[tuple[float, dict[str, float], dict[str, Any], float]]]) -> dict[int, float]:
    """对召回池做重排，返回 {chunk_id: rerankScore}；未启用或失败时返回空字典。"""
    reranker = rerank.get_reranker()
    if reranker is None:
        return {}
    flat = sorted(
        (item for candidates in per_asset.values() for item in candidates),
        key=lambda x: x[0],
        reverse=True,
    )[: config.RERANK_POOL]
    documents = [f"{row['display_name']}\n{row.get('purpose') or ''}\n{row['text']}" for _, _, row, _ in flat]
    try:
        scores = reranker.score(query, documents)
    except Exception:  # 重排不可用不该影响检索
        return {}
    return {flat[i][2]["id"]: float(scores[i]) for i in range(len(flat))}


def scope_rows(
    account_id: str,
    *,
    asset_ids: list[int] | None = None,
    upload_id: str | None = None,
) -> list[dict[str, Any]]:
    """按范围取可检索行：默认资料库；assetIds 只取选中文件；uploadId 取本轮暂存上传。"""
    rows: list[dict[str, Any]] = []
    if upload_id:
        upload = store.get_upload(account_id, upload_id)
        if not upload:
            raise ValueError("暂存文件不存在或已过期")
        rows.extend(sources.rows_from_upload(upload))
    if asset_ids is not None:
        rows.extend(store.load_index(account_id, asset_ids=asset_ids))
    elif not upload_id:
        rows.extend(store.load_index(account_id))
    return rows


def search(
    account_id: str,
    query: str,
    *,
    top_k: int | None = None,
    weights: dict[str, float] | None = None,
    min_score: float | None = None,
    asset_ids: list[int] | None = None,
    upload_id: str | None = None,
) -> dict[str, Any]:
    """检索。

    - 默认：只搜已入库资料（inLibrary=true）；
    - assetIds：只搜选中的已保存文件（允许未入库文件）；
    - uploadId：把本轮暂存上传作为唯一/附加来源，不落库。
    """
    rows = scope_rows(account_id, asset_ids=asset_ids, upload_id=upload_id)

    limit = top_k or config.DEFAULT_TOP_K
    pool = limit
    if config.LLM_FILTER and config.LLM_BASE_URL:
        pool = max(limit, config.LLM_FILTER_POOL)
    result = search_rows_expanded(rows, query, top_k=pool, weights=weights, min_score=min_score)
    if config.LLM_FILTER and config.LLM_BASE_URL and result.get("hits") and not upload_id and asset_ids is None:
        try:
            result = llm_filter.filter_hits(query, result, top_k=limit)
        except Exception:  # 筛选不可用不影响规则检索
            result = dict(result)
            result["hits"] = result["hits"][:limit]
    if upload_id or asset_ids is not None:
        result["scope"] = {
            "mode": "mixed" if upload_id and asset_ids is not None
            else ("upload" if upload_id else "selected"),
            "assetIds": asset_ids,
            "uploadId": upload_id,
        }
    return result


def search_rows(
    rows: list[dict[str, Any]],
    query: str,
    *,
    top_k: int | None = None,
    weights: dict[str, float] | None = None,
    min_score: float | None = None,
) -> dict[str, Any]:
    top_k = top_k or config.DEFAULT_TOP_K
    weights = weights or {}
    w_lex = float(weights.get("lex", config.W_LEX))
    w_vec = float(weights.get("vec", config.W_VEC))
    w_meta = float(weights.get("meta", config.W_META))
    w_cov = float(weights.get("cov", config.W_COV))
    threshold = config.MIN_SCORE if min_score is None else float(min_score)

    if not rows or not query.strip():
        return {
            "query": query,
            "hits": [],
            "requiresChoice": False,
            "reason": "EMPTY_INDEX" if not rows else "EMPTY_QUERY",
            "weights": {"lex": w_lex, "vec": w_vec, "meta": w_meta, "cov": w_cov},
            "minScore": threshold,
        }

    missing = _missing_entity(query, rows)
    if missing:
        return {
            "query": query,
            "hits": [],
            "requiresChoice": False,
            "reason": "ENTITY_NOT_FOUND",
            "missingEntity": missing,
            "weights": {"lex": w_lex, "vec": w_vec, "meta": w_meta, "cov": w_cov},
            "minScore": threshold,
        }

    missing_title = _missing_title(query, rows)
    if missing_title:
        return {
            "query": query,
            "hits": [],
            "requiresChoice": False,
            "reason": "ENTITY_NOT_FOUND",
            "missingEntity": missing_title,
            "weights": {"lex": w_lex, "vec": w_vec, "meta": w_meta, "cov": w_cov},
            "minScore": threshold,
        }

    q_tokens = embed.analyze(query)
    q_set = set(q_tokens)
    if len(q_set) > 1:
        matched = _matched_tokens(q_set, rows)
        # 长问题只蹭到一个泛词（如"观测"）不算命中：
        # 问"海港潮汐观测底稿"，语料里只有"观测"，应判无结果而不是硬凑 5 份值班表。
        if len(matched) < 2:
            return {
                "query": query,
                "hits": [],
                "requiresChoice": False,
                "reason": "INSUFFICIENT_MATCH",
                "matchedTokens": sorted(matched),
                "weights": {"lex": w_lex, "vec": w_vec, "meta": w_meta, "cov": w_cov},
                "minScore": threshold,
            }
    q_chars = set(query)
    doc_tokens = [embed.analyze(r["text"]) for r in rows]
    chunk_token_sets = [set(tokens) for tokens in doc_tokens]
    lex_scores = _bm25(q_tokens, doc_tokens)

    matrix = np.vstack([np.frombuffer(r["vec"], dtype=np.float32) for r in rows])
    q_vec = embed.get_embedder().embed_one(query).astype(np.float32)
    if q_vec.shape[0] == matrix.shape[1]:
        cos = matrix @ q_vec
    else:  # 换过 embedding 模型但没重建索引：向量段降级为 0
        cos = np.zeros(len(rows), dtype=np.float32)

    meta_cache: dict[int, float] = {}
    focus_cache: dict[int, set[str]] = {}
    per_asset: dict[int, list[tuple[float, dict[str, float], dict[str, Any], float]]] = {}
    for i, row in enumerate(rows):
        asset_id = row["asset_id"]
        if asset_id not in meta_cache:
            meta_cache[asset_id] = _meta_score(row, q_set, q_chars, query)
            # 摘录/引用要定位到"回答问题的条款"，而不是标题块：
            # 把问题里重复文件名的那部分词去掉，只看剩余内容词的覆盖；
            # 去掉后剩不下几个词说明问题基本就是文件名，此时退回完整问题词。
            title_tokens = set(embed.analyze(
                " ".join(str(row.get(key) or "") for key in ("display_name", "file_name"))
            ))
            focus = q_set - title_tokens
            focus_cache[asset_id] = focus if len(focus) >= 4 else q_set
        focus = focus_cache[asset_id]
        parts = {
            "lex": w_lex * _saturate(lex_scores[i]),
            "vec": w_vec * max(0.0, float(cos[i])),
            "meta": w_meta * meta_cache[asset_id],
            "cov": w_cov * (len(q_set & chunk_token_sets[i]) / len(q_set) if q_set else 0.0),
        }
        focus_cov = len(focus & chunk_token_sets[i]) / len(focus) if focus else 0.0
        per_asset.setdefault(asset_id, []).append((sum(parts.values()), parts, row, focus_cov))

    hits: list[Hit] = []
    rerank_scores = _rerank_pool(query, per_asset)
    for asset_id, candidates in per_asset.items():
        best_score = max(c[0] for c in candidates)
        if best_score < threshold:
            continue
        best = max(candidates, key=lambda c: c[0])
        # 排名用"最高分块"（标题块也能帮上忙），摘录/引用用"最能覆盖问题内容的条款块"；
        # 覆盖相同时取更长的块（条款信息量大于标题）。
        body_chunks = [c for c in candidates if c[2].get("kind") != "heading"]
        chosen = max(body_chunks, key=lambda c: (c[3], len(c[2]["text"]), c[0])) if body_chunks else best
        hits.append(
            Hit(
                asset_id=asset_id,
                display_name=best[2]["display_name"],
                score=best_score,
                page=chosen[2]["page_from"],
                chunk_id=chosen[2]["id"],
                excerpt=chosen[2]["text"],
                heading_path=chosen[2].get("heading_path"),
                purpose=best[2].get("purpose"),
                file_name=best[2].get("file_name"),
                breakdown=best[1],
                rerank_score=rerank_scores.get(chosen[2]["id"]),
            )
        )
    if rerank_scores:
        hits.sort(key=lambda h: (h.rerank_score if h.rerank_score is not None else 0.0, h.score), reverse=True)
    else:
        hits.sort(key=lambda h: h.score, reverse=True)
    hits = hits[:top_k]

    requires_choice = False
    choice_reason = None
    if len(hits) >= 2:
        top = hits[0]
        if _normalize_name(top.display_name) == _normalize_name(hits[1].display_name):
            gap = top.score - hits[1].score
            if gap <= config.CHOICE_GAP_RATIO * max(top.score, 1e-6):
                requires_choice = True
                choice_reason = "SAME_NAME_AMBIGUOUS"

    log.debug("RAG search query=%r hits=%d requiresChoice=%s", query, len(hits), requires_choice)
    return {
        "query": query,
        "hits": [h.to_dict() for h in hits],
        "requiresChoice": requires_choice,
        "choiceReason": choice_reason,
        "candidateCount": len(per_asset),
        "weights": {"lex": w_lex, "vec": w_vec, "meta": w_meta, "cov": w_cov},
        "minScore": threshold,
    }


_QUERY_EXPANSION_PROMPT = """你是 AgenDo 资料库的检索查询扩展器。给定用户问题，生成 2 条语义相近、但用词不同的中文检索查询，用于补召回。
规则：
1. 提取问题中的核心名词，补充同义词、近义词、常见别称或不同写法；
2. 必须保留问题里的年份、版本、角色、时段、否定词等限定条件，不得增加或删除年份；
3. 不要回答问题，不要解释，不要输出检索结果；
4. 只输出 JSON 字符串数组，例如 ["查询一", "查询二"]。"""


def _query_expansion_enabled() -> bool:
    mode = config.QUERY_EXPANSION
    if not config.LLM_BASE_URL:
        return False
    if mode in ("0", "false", "off", "no"):
        return False
    if mode in ("1", "true", "on", "yes"):
        return True
    # auto: 已配置 LLM，且没有启用真正的向量模型时，用查询扩展兜住同义改写
    return config.EMBED_PROVIDER != "http"


def _parse_query_list(raw: str) -> list[str]:
    """兼容 JSON 数组、同义字段和逐行输出，避免模型格式稍有变化就完全失效。"""
    text = str(raw or "").strip()
    if not text:
        return []
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text, flags=re.S).strip()
    data: Any = None
    match = re.search(r"\[[\s\S]*\]", text)
    if match:
        try:
            data = json.loads(match.group(0))
        except json.JSONDecodeError:
            data = None
    if data is None:
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        if isinstance(parsed, dict):
            parsed = parsed.get("queries") or parsed.get("alternatives") or parsed.get("query")
        data = parsed
    values: list[Any]
    if isinstance(data, list):
        values = data
    elif isinstance(data, str):
        values = [data]
    else:
        values = [
            re.sub(r"^\s*(?:[-*•]|\d+[.)、])\s*", "", line)
            for line in text.splitlines()
        ]
    return [str(value).strip() for value in values if isinstance(value, str) and str(value).strip()]


def _expand_queries(query: str) -> list[str]:
    limit = max(0, min(5, int(config.QUERY_EXPANSION_LIMIT)))
    if limit == 0:
        return []
    messages = [
        {"role": "system", "content": _QUERY_EXPANSION_PROMPT},
        {"role": "user", "content": f"用户问题：{query}"},
    ]
    try:
        raw = llm.chat(messages, max_tokens=180, temperature=0.0,
                       timeout=config.QUERY_EXPANSION_TIMEOUT, attempts=1)
    except Exception as exc:  # 扩展失败不影响规则召回
        log.debug("query expansion unavailable: %s", type(exc).__name__)
        return []
    years = set(_YEAR_RE.findall(query))
    original = re.sub(r"\s+", "", query).lower()
    seen = {original}
    out: list[str] = []
    for value in _parse_query_list(raw):
        candidate = re.sub(r"\s+", " ", value).strip().strip("“”\"'`").strip()
        if len(candidate) < 2 or len(candidate) > 200:
            continue
        normalized = re.sub(r"\s+", "", candidate).lower()
        if normalized in seen:
            continue
        # 年份是硬限定：扩展查询不能把 2026 改成 2027，也不能凭空添加年份
        if set(_YEAR_RE.findall(candidate)) != years:
            continue
        seen.add(normalized)
        out.append(candidate)
        if len(out) >= limit:
            break
    return out


def _strong_name_match(rows: list[dict[str, Any]], result: dict[str, Any], query: str) -> bool:
    hits = result.get("hits") or []
    if not hits:
        return False
    top_id = hits[0].get("assetId")
    for row in rows:
        if row.get("asset_id") == top_id:
            return _name_match_bonus(row, query) >= 0.8
    return False


def _should_expand(rows: list[dict[str, Any]], result: dict[str, Any], query: str) -> bool:
    if not _query_expansion_enabled():
        return False
    if result.get("reason") in ("EMPTY_INDEX", "EMPTY_QUERY", "ENTITY_NOT_FOUND"):
        return False
    if _strong_name_match(rows, result, query):
        return False
    hits = result.get("hits") or []
    if not hits:
        return True
    return float(hits[0].get("score") or 0.0) < config.QUERY_EXPANSION_TRIGGER


def _choice_fields(hits: list[dict[str, Any]]) -> tuple[bool, str | None]:
    if len(hits) < 2:
        return False, None
    top, second = hits[0], hits[1]
    if _normalize_name(top.get("displayName") or "") != _normalize_name(second.get("displayName") or ""):
        return False, None
    gap = float(top.get("score") or 0.0) - float(second.get("score") or 0.0)
    if gap <= config.CHOICE_GAP_RATIO * max(float(top.get("score") or 0.0), 1e-6):
        return True, "SAME_NAME_AMBIGUOUS"
    return False, None


def search_rows_expanded(
    rows: list[dict[str, Any]],
    query: str,
    *,
    top_k: int | None = None,
    weights: dict[str, float] | None = None,
    min_score: float | None = None,
) -> dict[str, Any]:
    """规则检索 + 弱结果时的同义词补召回；强结果不触发额外 LLM 调用。"""
    limit = top_k or config.DEFAULT_TOP_K
    result = search_rows(rows, query, top_k=limit, weights=weights, min_score=min_score)
    if not _should_expand(rows, result, query):
        return result
    alternatives = _expand_queries(query)
    if not alternatives:
        return result

    merged: dict[Any, dict[str, Any]] = {
        hit["assetId"]: hit for hit in (result.get("hits") or [])
    }
    # 扩展查询用于补召回，单个查询可以多取一些候选，最后再按原始 top_k 截断
    for alternative in alternatives:
        other = search_rows(
            rows, alternative, top_k=max(limit, 10), weights=weights, min_score=min_score
        )
        for hit in other.get("hits") or []:
            asset_id = hit["assetId"]
            existing = merged.get(asset_id)
            if existing is None or hit["score"] > existing["score"]:
                merged[asset_id] = hit

    hits = sorted(merged.values(), key=lambda hit: hit["score"], reverse=True)[:limit]
    out = dict(result)
    out["hits"] = hits
    out["expandedQueries"] = alternatives
    if hits:
        for key in ("reason", "matchedTokens", "missingEntity"):
            out.pop(key, None)
    requires_choice, choice_reason = _choice_fields(hits)
    out["requiresChoice"] = requires_choice
    out["choiceReason"] = choice_reason
    out["candidateCount"] = max(int(result.get("candidateCount") or 0), len(merged))
    log.info(
        "RAG query expansion query=%r variants=%d originalHits=%d finalHits=%d",
        query, len(alternatives), len(result.get("hits") or []), len(hits),
    )
    return out
