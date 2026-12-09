"""入库管线：解析 → 切块 → 向量化 → 落库。

同步执行（单文件秒级）。生产环境把 ingest_asset 丢进队列（Celery/RQ）即可，
文档状态机 PARSING → READY / FAILED 已经留好。
"""
from __future__ import annotations

import hashlib
import logging
from pathlib import Path

from . import config, chunk as chunker, embed, parse, store

log = logging.getLogger("agendo.index")


def ingest_asset(account_id: str, asset_id: int) -> dict:
    asset = store.get_asset(account_id, asset_id)
    if not asset:
        raise ValueError(f"asset {asset_id} 不存在")

    document_id = store.start_document(asset_id, asset["revision"], "auto")
    try:
        pages, parser = parse.parse_file(asset["storage_path"], asset["media_type"])
    except parse.ParseError as exc:
        store.finish_document(document_id, pages=[], status="FAILED", error_code=exc.code)
        log.warning("解析失败 asset=%s: %s", asset_id, exc)
        return {"assetId": asset_id, "status": "FAILED", "errorCode": exc.code}

    blocks = chunker.chunk_pages(pages)
    vectors = embed.get_embedder().embed([b["text"] for b in blocks])
    store.finish_document(document_id, pages=pages, status="READY", parser=parser)
    store.insert_chunks(account_id, asset_id, document_id, blocks, vectors)

    return {
        "assetId": asset_id,
        "status": "READY",
        "parser": parser,
        "pages": len(pages),
        "chunks": len(blocks),
    }


def ingest_path(account_id: str, path: str | Path, **asset_fields) -> dict:
    """脚本用：直接给一个本地文件，建档并入库。"""
    path = Path(path)
    data = path.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    stored = config.BLOB_DIR / f"{digest}{path.suffix.lower()}"
    if not stored.exists():
        stored.write_bytes(data)
    asset = store.create_asset(
        account_id,
        file_name=path.name,
        media_type=asset_fields.get("media_type") or parse.SUPPORTED.get(path.suffix.lower(), "application/octet-stream"),
        size_bytes=len(data),
        sha256=digest,
        storage_path=str(stored),
        display_name=asset_fields.get("display_name") or path.stem,
        purpose=asset_fields.get("purpose"),
        keywords=asset_fields.get("keywords") or [],
        in_library=asset_fields.get("in_library", True),
    )
    result = ingest_asset(account_id, asset["id"])
    result["asset"] = store.get_asset(account_id, asset["id"])
    return result


def reindex_account(account_id: str) -> list[dict]:
    results = []
    for asset in store.list_assets(account_id, in_library=None):
        results.append(ingest_asset(account_id, asset["id"]))
    return results
