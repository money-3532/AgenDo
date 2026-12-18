"""LLM 检索结果筛选（默认关闭，AGENDO_LLM_FILTER=1 开启）。

规则检索负责"召回"，这一步负责在候选中剔除版本/时段/角色/用途的干扰项，
例如问"夜班"时去掉"晨场"那份、问"采购"时去掉"借用"那份、问"变更"时去掉"初版"。
无法判断时宁可保留，避免误删唯一相关文件；同名且含糊时保留多份并要求澄清。
模型失败或输出不合法时由 retrieve.search 回退到规则结果。
"""
from __future__ import annotations

import json
import logging
import re

from . import config, llm

log = logging.getLogger("agendo.llm_filter")

FILTER_PROMPT = """你是 AgenDo 资料库的检索结果相关性筛选器。给定用户问题和候选文件，只保留能回答用户问题的文件。
规则：
1. 用户明确限定版本（初版/旧版 vs 变更/延期）、时段（晨场/夜场、春季/秋季）、角色（访客 vs 工作人员/志愿者）、用途（借用/归还 vs 采购）时，只保留符合限定的文件，剔除相反、旧版或不相关的干扰项；
2. 若候选中有多份标题完全相同的文件，而用户没有给出能区分它们的版本、时段、角色或条件，必须把这些同名文件全部保留，并把 requiresChoice 设为 true，不能替用户挑一份；若用户没有说明身份、角色、版本或时段，候选里又有分别适用于不同角色/版本的资料，也应全部保留，供后续澄清或综合回答；其余确实相关的候选保留；
3. 候选只给了标题、文件名、用途、关键词和摘录；若无法确认某份不相关，宁可保留；
4. 如果所有候选都与问题无关，keep 为空数组；
5. 只输出一个 JSON 对象，格式：{"keep":[1,2],"requiresChoice":false}。keep 使用候选编号（从 1 开始）；requiresChoice 表示需要用户在多份同名/同主题文件中先澄清。"""


def _parse(raw: str) -> dict:
    text = raw.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text, flags=re.S)
    match = re.search(r"\{.*\}", text, flags=re.S)
    if not match:
        raise ValueError("LLM 筛选结果不是 JSON")
    data = json.loads(match.group(0))
    if not isinstance(data, dict) or not isinstance(data.get("keep"), list):
        raise ValueError("LLM 筛选结果缺少 keep 数组")
    return data


def _needs_choice(hits: list[dict]) -> bool:
    if len(hits) < 2:
        return False
    top, second = hits[0], hits[1]
    normalize = lambda value: "".join(str(value).split()).lower()
    if normalize(top["displayName"]) != normalize(second["displayName"]):
        return False
    return (top["score"] - second["score"]) <= config.CHOICE_GAP_RATIO * max(top["score"], 1e-6)


def filter_hits(query: str, result: dict, *, top_k: int) -> dict:
    """按 LLM 的选择裁剪 result["hits"]；输出不合法时抛异常，由调用方回退。"""
    hits = list(result.get("hits") or [])
    pool = hits[: config.LLM_FILTER_POOL]
    if len(pool) <= 1:
        out = dict(result)
        out["hits"] = pool[:top_k]
        return out

    lines = []
    for index, hit in enumerate(pool, start=1):
        purpose = hit.get("purpose") or ""
        file_name = hit.get("fileName") or ""
        excerpt = " ".join(str(hit.get("excerpt") or "").split())[:160]
        lines.append(
            f"{index}. 《{hit['displayName']}》｜文件名：{file_name}｜用途：{purpose}｜摘录：{excerpt}"
        )
    messages = [
        {"role": "system", "content": FILTER_PROMPT},
        {"role": "user", "content": f"用户问题：{query}\n\n候选文件：\n" + "\n".join(lines)},
    ]
    raw = llm.chat(messages, max_tokens=300, temperature=0.0)
    data = _parse(raw)

    picked: list[dict] = []
    for value in data["keep"]:
        try:
            index = int(value)
        except (TypeError, ValueError):
            continue
        if 1 <= index <= len(pool) and pool[index - 1] not in picked:
            picked.append(pool[index - 1])
    # 保留原召回顺序，不采用模型给出的顺序
    order = {id(hit): position for position, hit in enumerate(pool)}
    picked.sort(key=lambda hit: order[id(hit)])

    out = dict(result)
    out["hits"] = picked[:top_k]
    out["requiresChoice"] = (
        (bool(data.get("requiresChoice")) and len(out["hits"]) >= 2) or _needs_choice(out["hits"])
    )
    out["choiceReason"] = "SAME_NAME_AMBIGUOUS" if out["requiresChoice"] else None
    out["llmFiltered"] = True
    if not out["hits"]:
        out["reason"] = "NO_RELEVANT_MATCH"
    log.info("LLM filter kept %d/%d", len(out["hits"]), len(pool))
    return out
