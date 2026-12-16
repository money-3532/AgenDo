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

import math
import re
from collections import Counter
from dataclasses import dataclass, field
from typing import Any

import numpy as np

from . import config, embed, rerank, store


@dataclass
class Hit:
    asset_id: int
    display_name: str
    score: float
    page: int
    chunk_id: int
    excerpt: str
    heading_path: str | None = None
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


def _meta_score(row: dict[str, Any], query_tokens: set[str], query_chars: set[str]) -> float:
    purpose = row.get("purpose") or ""
    keywords = set(embed.analyze(" ".join(row.get("keywords") or [])))
    name = set(embed.analyze(row.get("display_name") or ""))
    purpose_score = 0.6 * _field_recall(set(embed.analyze(purpose)), query_tokens) + 0.4 * _char_recall(
        purpose, query_chars
    )
    return (
        0.55 * purpose_score
        + 0.25 * _field_recall(keywords, query_tokens)
        + 0.20 * _field_recall(name, query_tokens)
    )


def _saturate(value: float) -> float:
    """BM25 原始分是开放区间，饱和到 0–1 才能和向量、元数据加权对比。"""
    return value / (value + 1.0) if value > 0 else 0.0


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
    corpus = "\n".join(row["text"] for row in rows)
    for year in sorted(years):
        if year not in corpus:
            return year
    return None


def _rerank_pool(query: str, per_asset: dict[int, list[tuple[float, dict[str, float], dict[str, Any]]]]) -> dict[int, float]:
    """对召回池做重排，返回 {chunk_id: rerankScore}；未启用或失败时返回空字典。"""
    reranker = rerank.get_reranker()
    if reranker is None:
        return {}
    flat = sorted(
        (item for candidates in per_asset.values() for item in candidates),
        key=lambda x: x[0],
        reverse=True,
    )[: config.RERANK_POOL]
    documents = [f"{row['display_name']}\n{row.get('purpose') or ''}\n{row['text']}" for _, _, row in flat]
    try:
        scores = reranker.score(query, documents)
    except Exception:  # 重排不可用不该影响检索
        return {}
    return {flat[i][2]["id"]: float(scores[i]) for i in range(len(flat))}


def search(
    account_id: str,
    query: str,
    *,
    top_k: int | None = None,
    weights: dict[str, float] | None = None,
    min_score: float | None = None,
    asset_ids: list[int] | None = None,
) -> dict[str, Any]:
    rows = store.load_index(account_id)
    if asset_ids is not None:
        allowed = set(asset_ids)
        rows = [r for r in rows if r["asset_id"] in allowed]

    return search_rows(rows, query, top_k=top_k, weights=weights, min_score=min_score)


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

    q_tokens = embed.analyze(query)
    q_set = set(q_tokens)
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
    per_asset: dict[int, list[tuple[float, dict[str, float], dict[str, Any]]]] = {}
    for i, row in enumerate(rows):
        asset_id = row["asset_id"]
        if asset_id not in meta_cache:
            meta_cache[asset_id] = _meta_score(row, q_set, q_chars)
        parts = {
            "lex": w_lex * _saturate(lex_scores[i]),
            "vec": w_vec * max(0.0, float(cos[i])),
            "meta": w_meta * meta_cache[asset_id],
            "cov": w_cov * (len(q_set & chunk_token_sets[i]) / len(q_set) if q_set else 0.0),
        }
        per_asset.setdefault(asset_id, []).append((sum(parts.values()), parts, row))

    hits: list[Hit] = []
    rerank_scores = _rerank_pool(query, per_asset)
    for asset_id, candidates in per_asset.items():
        best_score = max(c[0] for c in candidates)
        if best_score < threshold:
            continue
        best = max(candidates, key=lambda c: c[0])
        # 排名用"最高分块"（标题块也能帮上忙），摘录用"最有信息量的块"（避免引用只有标题）
        substantive = [c for c in candidates if len(c[2]["text"]) >= 40]
        chosen = max(substantive, key=lambda c: c[0]) if substantive else best
        hits.append(
            Hit(
                asset_id=asset_id,
                display_name=best[2]["display_name"],
                score=best_score,
                page=chosen[2]["page_from"],
                chunk_id=chosen[2]["id"],
                excerpt=chosen[2]["text"],
                heading_path=chosen[2].get("heading_path"),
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

    return {
        "query": query,
        "hits": [h.to_dict() for h in hits],
        "requiresChoice": requires_choice,
        "choiceReason": choice_reason,
        "candidateCount": len(per_asset),
        "weights": {"lex": w_lex, "vec": w_vec, "meta": w_meta, "cov": w_cov},
        "minScore": threshold,
    }
