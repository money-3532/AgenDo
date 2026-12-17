"""一次性资料来源：把暂存上传解析成可检索的行，不落库、不写索引。

用于"只分析这一轮附件"（例如调优集的 T-G16）：把 PDF/DOCX/TXT 等按与入库
相同的解析、切块、向量化流程处理，但只在当前请求内使用，不产生 asset。
"""
from __future__ import annotations

from typing import Any

from . import chunk, embed, parse


def rows_from_upload(upload: dict[str, Any], *, display_name: str | None = None) -> list[dict[str, Any]]:
    pages, _parser = parse.parse_file(upload["path"], upload.get("media_type"))
    blocks = chunk.chunk_pages(pages)
    if not blocks:
        return []
    vectors = embed.get_embedder().embed([block["text"] for block in blocks])
    rows: list[dict[str, Any]] = []
    for index, (block, vector) in enumerate(zip(blocks, vectors, strict=True), start=1):
        rows.append(
            {
                **block,
                # 上传行使用负数 chunk id，避免和 asset 的真实 chunk id 冲突
                "id": -index,
                "asset_id": 0,
                "display_name": display_name or upload.get("file_name") or "上传文件",
                "file_name": upload.get("file_name") or "",
                "purpose": "",
                "keywords": [],
                "vec": vector.astype("float32").tobytes(),
            }
        )
    return rows
