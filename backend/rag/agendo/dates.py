"""中文日期/时间抽取与归一化。

只做"能确定"的部分：绝对日期、绝对时刻、区间；相对日期（次日/下周三）
单独标记为 relative，绝不猜成具体日期——抽取类产品的第一原则是宁缺勿错。
"""
from __future__ import annotations

import re

DATE_RE = re.compile(r"(?:(20\d{2})\s*[-/.年]\s*)?(\d{1,2})\s*[-/.月]\s*(\d{1,2})\s*日?")
DATE_COMPACT = re.compile(r"(?<!\d)(20\d{2})(\d{2})(\d{2})(?!\d)")
TIME_RE = re.compile(r"(?<!\d)(\d{1,2})\s*[:：]\s*(\d{2})(?!\d)")
RANGE_SPLIT = re.compile(r"\s*(?:至|到|~|～|–|—|-|－|−)\s*")
RELATIVE = re.compile(r"(次日|当天|今日|明天|后天|下周[一二三四五六日天]?|本周[一二三四五六日天]?|月底|月初|截止前\s*\d+\s*[天日])")

_CJK_NUM = {"零": 0, "一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}


def _pad(value: str | int) -> str:
    return f"{int(value):02d}"


def normalize_date(text: str) -> str | None:
    """把 2099-09-12 / 2099/9/12 / 2099年9月12日 / 20990912 统一成 ISO 日期。"""
    match = DATE_RE.search(text)
    if match and match.group(1):
        return f"{match.group(1)}-{_pad(match.group(2))}-{_pad(match.group(3))}"
    compact = DATE_COMPACT.search(text)
    if compact:
        return f"{compact.group(1)}-{compact.group(2)}-{compact.group(3)}"
    return None


def normalize_time(text: str) -> str | None:
    match = TIME_RE.search(text)
    if not match:
        return None
    hour, minute = int(match.group(1)), int(match.group(2))
    if not (0 <= hour <= 23 and 0 <= minute <= 59):
        return None
    return f"{_pad(hour)}:{_pad(minute)}"


def split_sentences(text: str) -> list[str]:
    parts = re.split(r"[。；;\n]", text)
    return [p.strip() for p in parts if p.strip()]


def clause_id(text: str) -> int | None:
    match = re.match(r"^\s*(\d{1,3})\s*[.、)．]", text)
    return int(match.group(1)) if match else None


_CLAUSE_NO = re.compile(r"^\s*\d{1,3}\s*[.、)．]\s*")


def facts_in(text: str) -> list[dict]:
    """从一段文字里抽事实：日期 + 时间（区间取两端）。

    先剥掉条款编号（"1. "），否则正则会把编号当成"月.日"。
    返回 [{date, times, raw, relative}]，date 可能为 None（只有时间或只有相对日期）。
    """
    results: list[dict] = []
    for sentence in split_sentences(text):
        sentence = _CLAUSE_NO.sub("", sentence)
        date = normalize_date(sentence)
        times = [normalize_time(part) for part in RANGE_SPLIT.split(sentence)]
        times = [t for t in times if t]
        # 去重但保留顺序
        seen = set()
        times = [t for t in times if not (t in seen or seen.add(t))]
        relative = RELATIVE.search(sentence)
        if date or times or relative:
            results.append(
                {
                    "date": date,
                    "times": times,
                    "relative": relative.group(1) if relative else None,
                    "raw": sentence[:120],
                }
            )
    return results
