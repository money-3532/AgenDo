"""Private worker for the Java backend. No HTTP server or SQLite connection."""

import json
import sys
from collections import defaultdict
from pathlib import Path
from typing import Any

from agendo import chunk, config, embed, retrieve


def _evidence(rows: list[dict[str, Any]], hit: dict[str, Any], query_tokens: set[str],
              max_chunks: int, max_chars: int) -> str:
    """返回命中块 + 同文件的其他相关块，供 Agent 回答/对比时看到更多原文。"""
    chosen_id = int(hit["chunkId"])
    chosen = next((row for row in rows if int(row["id"]) == chosen_id), None)
    if chosen is None:
        return str(hit.get("excerpt") or "")[:max_chars]

    def overlap(row: dict[str, Any]) -> int:
        return len(query_tokens & set(embed.analyze(str(row.get("text") or ""))))

    others = sorted(
        (row for row in rows if int(row["id"]) != chosen_id),
        key=lambda row: (
            0 if row.get("kind") != "heading" else 1,
            -overlap(row),
            int(row.get("page_from") or 1),
            int(row["id"]),
        ),
    )
    selected = [chosen, *others]
    parts: list[str] = []
    used_chars = 0
    for index, row in enumerate(selected):
        if index >= max_chunks or used_chars >= max_chars:
            break
        text = str(row.get("text") or "").strip()
        if not text:
            continue
        remaining = max_chars - used_chars
        if index > 0:
            text = f"[第{row.get('page_from') or 1}页] {text}"
        if len(text) > remaining:
            text = text[:remaining]
        parts.append(text)
        used_chars += len(text)
    return "\n\n".join(parts) if parts else str(hit.get("excerpt") or "")[:max_chars]


def search(request: dict[str, Any]) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for document in request["documents"]:
        pages = [
            (number, fragment["text"])
            for number, fragment in enumerate(document["fragments"], start=1)
        ]
        blocks = chunk.chunk_pages(pages)
        for block in blocks:
            rows.append({
                **block,
                "id": len(rows) + 1,
                "asset_id": document["id"],
                "display_name": document["displayName"],
                "file_name": document.get("fileName") or "",
                "purpose": document["purpose"],
                "keywords": document["keywords"],
            })

    if rows:
        vectors = embed.get_embedder().embed([row["text"] for row in rows])
        for row, vector in zip(rows, vectors, strict=True):
            row["vec"] = vector.astype("float32").tobytes()

    result = retrieve.search_rows_expanded(rows, request["query"], top_k=10)
    documents = {document["id"]: document for document in request["documents"]}
    grouped: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for row in rows:
        grouped[str(row["asset_id"])].append(row)

    query_tokens = set(embed.analyze(request["query"]))
    out: list[dict[str, Any]] = []
    for rank, hit in enumerate(result["hits"]):
        asset_rows = grouped.get(str(hit["assetId"]), [])
        if rank < config.AGENT_EVIDENCE_HITS:
            excerpt = _evidence(
                asset_rows, hit, query_tokens,
                max(1, config.AGENT_EVIDENCE_CHUNKS), max(1, config.AGENT_EVIDENCE_CHARS),
            )
        else:
            excerpt = str(hit.get("excerpt") or "")[:600]
        out.append({
            "id": hit["assetId"],
            "location": documents[hit["assetId"]]["fragments"][hit["page"] - 1]["location"],
            "excerpt": excerpt,
        })
    return out


if __name__ == "__main__":
    request = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    Path(sys.argv[2]).write_text(json.dumps(search(request), ensure_ascii=False), encoding="utf-8")
