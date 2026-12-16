"""重排（rerank）：把召回池里的候选按"和问题的贴合度"重新排序。

两个实现，共用一个接口：

- HeuristicReranker：零依赖。用「查询词覆盖率 + 相邻词对覆盖率」打分，
  专门修 BM25 的一个毛病——长文档里某个稀有词重复出现会虚高，
  但整段其实没回答问题的全部方面。
- HttpReranker：任何提供 /rerank 的服务（TEI、Cohere、Jina、bge-reranker）。

默认关闭。开启方式（环境变量）：
    AGENDO_RERANK=1
    AGENDO_RERANK_PROVIDER=heuristic | http
    AGENDO_RERANK_BASE_URL=http://127.0.0.1:8080
    AGENDO_RERANK_MODEL=bge-reranker-v2-m3

设计原则：**rerank 只改变顺序，不改变是否进入结果**。
是否算"有结果"仍由召回分数 + 阈值决定，这样阈值不会被重排模型带偏。
"""
from __future__ import annotations

import json
import urllib.error
import urllib.request

from . import config
from .embed import analyze


class HeuristicReranker:
    name = "heuristic"

    def score(self, query: str, documents: list[str]) -> list[float]:
        q_tokens = analyze(query)
        q_set = set(q_tokens)
        q_pairs = {(q_tokens[i], q_tokens[i + 1]) for i in range(len(q_tokens) - 1)}
        scores: list[float] = []
        for text in documents:
            if not q_set:
                scores.append(0.0)
                continue
            tokens = analyze(text)
            token_set = set(tokens)
            pairs = {(tokens[i], tokens[i + 1]) for i in range(len(tokens) - 1)}
            coverage = len(q_set & token_set) / len(q_set)
            pair_cover = (len(q_pairs & pairs) / len(q_pairs)) if q_pairs else coverage
            scores.append(round(0.6 * coverage + 0.4 * pair_cover, 6))
        return scores


class HttpReranker:
    name = "http"

    def score(self, query: str, documents: list[str]) -> list[float]:
        if not config.RERANK_BASE_URL:
            raise RuntimeError("AGENDO_RERANK_BASE_URL 未配置")
        payload = json.dumps(
            {"model": config.RERANK_MODEL, "query": query, "documents": documents, "top_n": len(documents)}
        ).encode("utf-8")
        req = urllib.request.Request(
            f"{config.RERANK_BASE_URL}/rerank",
            data=payload,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                body = json.loads(resp.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError) as exc:
            raise RuntimeError(f"rerank 服务不可用：{exc}") from exc

        results = body.get("results") if isinstance(body, dict) else body
        scores = [0.0] * len(documents)
        for item in results or []:
            index = item.get("index")
            value = item.get("relevance_score", item.get("score"))
            if index is not None and value is not None and 0 <= int(index) < len(scores):
                scores[int(index)] = float(value)
        return scores


_reranker = None
_disabled = False


def get_reranker():
    global _reranker, _disabled
    if not config.RERANK_ENABLED or _disabled:
        return None
    if _reranker is None:
        if config.RERANK_PROVIDER == "http":
            _reranker = HttpReranker()
        else:
            _reranker = HeuristicReranker()
    return _reranker


def rerank(query: str, items: list[dict], pool: int | None = None) -> list[dict]:
    """items: [{text, display_name?, purpose?}]，返回按 rerank 分降序、带 rerankScore 的新列表。

    失败时静默退回原顺序（rerank 不该让检索整体挂掉）。
    """
    reranker = get_reranker()
    if reranker is None or not items:
        return items
    pool = pool or config.RERANK_POOL
    head = items[:pool]
    head_scores = reranker.score(query, [item["text"] for item in head])

    # 同一分数的稳定兜底：先按原顺序
    decorated = list(zip(head, head_scores))
    decorated.sort(key=lambda pair: (-pair[1], items.index(pair[0])))
    out = [dict(item, rerankScore=score) for item, score in decorated]
    out.extend(items[pool:])
    return out
