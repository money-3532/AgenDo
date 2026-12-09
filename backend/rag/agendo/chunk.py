"""结构感知切块。

原则（对齐《方案》§5）：
- 先按空行/段落切，再按字符预算合并；
- 编号条目（"1." "2."）**即便没有空行分隔**也各自成块，保证引用能指到"第几条"；
- 短标题（无句末标点、≤30 字）作为章节 heading，写入后续块的 heading_path；
- 页脚页码等版面噪声直接丢弃；
- 每块记录 page_from / page_to / heading_path，供引用跳转。
"""
from __future__ import annotations

import re

from . import config

_ITEM_RE = re.compile(r"^\s*(?:\d{1,3}[.、)．]|[-•·*])\s*")
_PAGE_NOISE_RE = re.compile(r"第\s*\d+\s*页\s*$")
_SENTENCE_END = ("。", "！", "？", ".", "；", ";", "：", ":")


def _split_blocks(page_text: str) -> list[str]:
    """按空行 + 编号条目切块。编号行即使紧跟上一行也会另起一块。"""
    blocks: list[str] = []
    current: list[str] = []

    def flush() -> None:
        if current:
            blocks.append("\n".join(current).strip())
            current.clear()

    for raw in page_text.splitlines():
        line = raw.strip()
        if not line:
            flush()
            continue
        if _ITEM_RE.match(line) and current:
            flush()
        current.append(line)
    flush()
    return [b for b in blocks if b]


def _is_noise(block: str) -> bool:
    text = block.strip()
    if not text:
        return True
    if len(text) <= 40 and _PAGE_NOISE_RE.search(text):
        return True
    return False


def _is_item(block: str) -> bool:
    return bool(_ITEM_RE.match(block))


def _is_heading(block: str) -> bool:
    text = block.strip()
    if not text or _is_item(text) or "\n" in text:
        return False
    return len(text) <= 30 and not text.endswith(_SENTENCE_END)


def chunk_pages(
    pages: list[tuple[int, str]],
    *,
    target: int | None = None,
    min_chars: int | None = None,
) -> list[dict]:
    target = target or config.CHUNK_TARGET_CHARS
    min_chars = min_chars or config.CHUNK_MIN_CHARS

    chunks: list[dict] = []
    heading = ""

    for page_no, text in pages:
        blocks = [b for b in _split_blocks(text) if not _is_noise(b)]
        buffer: list[str] = []

        for block in blocks:
            if _is_heading(block):
                _flush(chunks, buffer, page_no, heading, min_chars)
                heading = block.strip()
                chunks.append(_make(block, page_no, heading, "heading"))
                continue
            if _is_item(block):
                _flush(chunks, buffer, page_no, heading, min_chars)
                chunks.append(_make(block, page_no, heading, "clause"))
                continue
            candidate = "\n".join(buffer + [block])
            if buffer and len(candidate) > target:
                _flush(chunks, buffer, page_no, heading, min_chars)
                buffer = [block]
            else:
                buffer = buffer + [block]
        _flush(chunks, buffer, page_no, heading, min_chars)

    # 兜底：整篇都没有块（极短文本）
    if not chunks and pages:
        text = "\n".join(t for _, t in pages).strip()
        if text:
            chunks.append(_make(text, pages[0][0], "", "text"))
    return chunks


def _flush(chunks: list[dict], buffer: list[str], page_no: int, heading: str, min_chars: int) -> None:
    if not buffer:
        return
    text = "\n".join(buffer).strip()
    buffer.clear()
    if len(text) >= min_chars:
        chunks.append(_make(text, page_no, heading, "text"))


def _make(text: str, page_no: int, heading: str, kind: str) -> dict:
    return {
        "text": text,
        "kind": kind,
        "page_from": page_no,
        "page_to": page_no,
        "heading_path": heading or None,
    }
