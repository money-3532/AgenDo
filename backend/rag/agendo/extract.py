"""规则版资料抽取器：从一份资料里找出"与日程相关"的条款。

输出对齐 `Analysis`（kind = CANDIDATES / CLARIFICATION / NO_ACTION）：
每个候选带 title、deadline、source（页码 + 条款 + 原句），缺时刻就进 missing，
不猜、不补——这正是 T-G03 "只给日期没给几点" 要求的拒绝脑补。

它是 RAG 之外的第二条腿：RAG 负责"在哪一份"，这里负责"是哪一条"。
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

from . import dates

# 明确的"要做"的动作词：没有日期时，只有出现这些词才算待办
ACTION_VERBS = (
    "出示", "填写", "登记", "领取", "归还", "提交", "上传", "签到", "报到",
    "报名", "集合", "布展", "撤展", "预约", "发送", "携带", "自带", "准备", "核对", "附",
)
# 与"要做的事 / 时间节点"相关的更宽信号词（有日期时用它兜底）
HINTS = ACTION_VERBS + ("截止", "活动", "开会", "会议", "考试", "培训", "演练", "值班", "开始", "结束")
# 否定/受限/替代/演练/纯说明语气：这些条款通常不产生待办
NEGATIVE = (
    "取消", "不得", "无需", "无须", "不用", "不能", "禁止", "替代",
    "不用于", "不办理", "仅供", "不适用", "演练", "不予", "不再",
    "本通知为", "本说明为", "适用于",
)

_TITLE_STRIP = re.compile(r"^\s*(?:\d{1,3}\s*[.、)．]|[-•·*])\s*")


@dataclass
class Candidate:
    title: str
    page: int
    clause: int | None
    quote: str
    date: str | None
    times: list[str] = field(default_factory=list)
    relative: str | None = None
    missing: list[str] = field(default_factory=list)
    confidence: float = 0.7
    asset_id: int | None = None
    display_name: str | None = None

    def to_dict(self) -> dict[str, Any]:
        deadline: dict[str, Any] | None = None
        if self.date or self.times:
            deadline = {"type": "DATETIME" if self.times else "DATE"}
            if self.date:
                deadline["date"] = self.date
            if self.times:
                deadline["time"] = self.times[0]
                if len(self.times) > 1:
                    deadline["endTime"] = self.times[1]
        return {
            "action": "TODO_CREATE",
            "draft": {
                "title": self.title,
                "deadline": deadline,
                "missing": self.missing,
                "confidence": self.confidence,
            },
            "source": {
                "assetId": self.asset_id,
                "displayName": self.display_name,
                "page": self.page,
                "clause": self.clause,
                "quote": self.quote,
            },
            "relative": self.relative,
        }


def extract_text(
    text: str,
    *,
    asset_id: int | None = None,
    display_name: str | None = None,
    page: int = 1,
) -> list[Candidate]:
    out: list[Candidate] = []
    for block in _blocks(text):
        clause = dates.clause_id(block)
        facts = dates.facts_in(block)
        has_hint = any(h in block for h in HINTS)
        if not facts and not has_hint:
            continue
        if not facts and not any(h in block for h in HINTS):
            continue
        if not facts:
            # 标题/页面元素：短、无句末标点
            lookalike_head = len(block) <= 30 and not block.rstrip().endswith(("。", "；", "！", "？"))
            if lookalike_head or any(word in block for word in NEGATIVE):
                continue
            # 没有日期时必须有明确动作词，否则"值班安排""交接说明"这类会被误判成待办
            if not any(verb in block for verb in ACTION_VERBS):
                continue

        title = _TITLE_STRIP.sub("", block.splitlines()[0]).strip()
        title = re.sub(r"\s+", " ", title)[:40]

        if not facts:
            out.append(
                Candidate(
                    title=title,
                    page=page,
                    clause=clause,
                    quote=block[:120],
                    date=None,
                    missing=["deadline"],
                    confidence=0.55,
                    asset_id=asset_id,
                    display_name=display_name,
                )
            )
            continue

        for fact in facts:
            missing = []
            if not fact["date"]:
                missing.append("date")
            if not fact["times"] and "截止" in block:
                missing.append("time")
            out.append(
                Candidate(
                    title=title,
                    page=page,
                    clause=clause,
                    quote=fact["raw"],
                    date=fact["date"],
                    times=fact["times"],
                    relative=fact["relative"],
                    missing=missing,
                    confidence=0.85 if fact["date"] and fact["times"] else 0.7,
                    asset_id=asset_id,
                    display_name=display_name,
                )
            )
    return out


def extract_pages(
    pages: list[tuple[int, str]],
    *,
    asset_id: int | None = None,
    display_name: str | None = None,
) -> list[Candidate]:
    out: list[Candidate] = []
    for page_no, text in pages:
        out.extend(extract_text(text, asset_id=asset_id, display_name=display_name, page=page_no))
    return _dedupe(out)


def analyze(pages: list[tuple[int, str]], *, asset_id: int | None = None, display_name: str | None = None) -> dict:
    candidates = extract_pages(pages, asset_id=asset_id, display_name=display_name)
    if not candidates:
        return {"kind": "NO_ACTION", "candidates": [], "questions": []}
    questions = []
    missing_time = [c for c in candidates if "time" in c.missing]
    if missing_time:
        questions.append({"id": "q1", "text": "资料只给了日期，没有具体时刻，需要我按 23:59 处理吗？"})
    return {
        "kind": "CANDIDATES",
        "candidates": [c.to_dict() for c in candidates],
        "questions": questions,
    }


def _blocks(text: str) -> list[str]:
    from .chunk import _split_blocks

    return [b for b in _split_blocks(text) if b.strip()]


def _dedupe(items: list[Candidate]) -> list[Candidate]:
    seen = set()
    out = []
    for item in items:
        key = (item.quote.strip(), item.page, item.date, tuple(item.times))
        if key in seen:
            continue
        seen.add(key)
        out.append(item)
    return out
