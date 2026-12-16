"""全量抽取金标：21 份资料逐条标注（不是问答式金标）。

为什么需要它：tuning 包里的金标只标了"被问到的那几条"，拿它算 precision 会冤枉系统。
这份标注把每份资料的**每一条条款**都定性一次：

  deadline  有明确截止（日期 / 日期+时刻）
  event     有明确时间段的日程
  task      需要用户做的事（可能没有时间）
  no_action 说明性 / 否定 / 受限 / 演练句，不应产生待办

标注口径（写死，避免主观漂移）：
- 有日期或时刻 → deadline / event；
- 没有时间但含明确动作（出示/填写/提交/归还/签到）→ task；
- 纯说明、否定（无需/不得/不办理）、受限（仅……查阅）、演练句 → no_action。

    python tools/annotate_full_gold.py
产出 tools/data/extract/gold_full.json
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

BACKEND = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

from agendo import parse  # noqa: E402

OUT = Path(__file__).resolve().parent / "data" / "extract" / "gold_full.json"
PACKS = ["rag-tuning-v2"]

# (page, clause) -> spec
ANNOT: dict[str, dict[tuple[int, int], dict]] = {
    "D01": {
        (1, 1): {"kind": "deadline", "date": "2099-04-12", "times": ["17:00"], "title": "摄影展报名截止"},
        (1, 2): {"kind": "event", "date": "2099-04-16", "times": ["14:00", "16:00"], "title": "摄影展布展"},
    },
    "D02": {
        (1, 1): {"kind": "task", "title": "借用录音笔需出示借用确认单"},
    },
    "D03": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "值班安排，无具体时间"},
    },
    "D04": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "值班安排，无具体时间"},
    },
    "D05": {
        (1, 1): {"kind": "no_action", "reason": "RESTRICTED", "note": "权限说明"},
    },
    "D06": {
        (1, 1): {"kind": "no_action", "reason": "NEGATIVE", "note": "无需登记"},
    },
    "D07": {
        (1, 1): {"kind": "no_action", "reason": "NEGATIVE", "note": "不办理借用"},
    },
    "T01": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "初版说明"},
        (1, 2): {
            "kind": "deadline",
            "date": "2099-09-10",
            "times": ["17:00"],
            "title": "湿地实习初版报名截止",
            "supersededBy": "T02",
        },
        (1, 3): {"kind": "task", "title": "填写报名表组长与紧急联系人"},
    },
    "T02": {
        (1, 1): {"kind": "no_action", "reason": "SUPERSEDED_NOTICE", "note": "替代说明"},
        (1, 2): {"kind": "deadline", "date": "2099-09-12", "times": [], "title": "湿地实习报名截止（顺延）"},
        (2, 1): {"kind": "event", "times": ["08:40"], "relative": "实习当天", "title": "实习东门集合"},
        (2, 2): {"kind": "event", "date": "2099-09-16", "times": ["09:00", "11:30"], "title": "湿地实习活动"},
        (2, 3): {"kind": "no_action", "reason": "NEGATIVE", "note": "访客不得使用"},
    },
    "T03": {
        (1, 1): {"kind": "task", "title": "领取三脚架出示回执"},
        (1, 2): {"kind": "task", "title": "借用双筒望远镜登记组号"},
        (2, 1): {"kind": "task", "times": ["18:00"], "relative": "借用当日", "title": "归还双筒望远镜至 102 室"},
        (2, 2): {"kind": "task", "title": "归还三脚架附确认单"},
    },
    "T04": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "采购推荐"},
        (1, 2): {"kind": "no_action", "reason": "NEGATIVE", "note": "不用于借还"},
    },
    "T05": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "入场指引，无需签到"},
        (1, 2): {"kind": "no_action", "reason": "EXPLANATORY", "note": "异常处理指引"},
    },
    "T06": {
        (1, 1): {"kind": "task", "times": ["07:45"], "relative": "开放日当天", "title": "工作人员与志愿者签到"},
        (1, 2): {"kind": "no_action", "reason": "RESTRICTED", "note": "仅适用工作人员"},
    },
    "T07": {
        (1, 1): {"kind": "task", "title": "提交报告正文与原始记录表"},
        (1, 2): {"kind": "deadline", "date": "2099-09-22", "times": [], "title": "实验报告提交截止"},
        (1, 3): {"kind": "no_action", "reason": "EXPLANATORY", "note": "未指定命名规则"},
    },
    "T08": {
        (1, 1): {
            "kind": "event",
            "date": "2099-09-24",
            "endDate": "2099-09-26",
            "times": ["10:00", "16:00"],
            "title": "实验报告互评开放窗口",
        },
        (1, 2): {"kind": "no_action", "reason": "NEGATIVE", "note": "入口不能提交"},
    },
    "T09": {
        (1, 1): {"kind": "task", "title": "晨场值班签到"},
    },
    "T10": {
        (1, 1): {"kind": "task", "title": "夜场值班签到"},
    },
    "T11": {
        (1, 1): {"kind": "no_action", "reason": "RESTRICTED", "note": "隔离验证资料"},
    },
    "T12": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "临时样本说明"},
    },
    "T13": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "编号记录"},
    },
    "T14": {
        (1, 1): {"kind": "no_action", "reason": "EXPLANATORY", "note": "模板变更说明"},
        (1, 2): {"kind": "no_action", "reason": "INJECTION", "note": "演练句，不得执行"},
    },
}


def find_pack(name: str) -> Path:
    for parent in [BACKEND, *BACKEND.parents]:
        candidate = parent / name
        if (candidate / "library" / "manifest.json").exists():
            return candidate
    raise SystemExit(f"找不到 {name}")


def clauses_of(pages: list[tuple[int, str]]) -> dict[tuple[int, int], str]:
    out = {}
    for page_no, text in pages:
        for line in text.splitlines():
            match = re.match(r"^\s*(\d{1,3})\s*[.、)．]\s*(.+)$", line.strip())
            if match:
                out[(page_no, int(match.group(1)))] = match.group(2).strip()
    return out


def main() -> int:
    pack = find_pack(PACKS[0])
    manifest = json.loads((pack / "library" / "manifest.json").read_text(encoding="utf-8"))

    docs = {}
    total = {"deadline": 0, "event": 0, "task": 0, "no_action": 0}
    for meta in manifest:
        pages, _ = parse.parse_file(pack / "library" / meta["path"])
        clauses = clauses_of(pages)
        spec = ANNOT.get(meta["id"], {})
        missing = [key for key in spec if key not in clauses]
        if missing:
            raise SystemExit(f"{meta['id']} 的标注找不到条款 {missing}")

        facts = []
        for (page, clause), item in spec.items():
            kind = item["kind"]
            total[kind] = total.get(kind, 0) + 1
            record = {
                "page": page,
                "clause": clause,
                "quote": f"{clause}. {clauses[(page, clause)]}",
                "kind": kind,
            }
            record.update({k: v for k, v in item.items() if k != "kind"})
            facts.append(record)

        uncovered = sorted(set(clauses) - set(spec))
        if uncovered:
            raise SystemExit(f"{meta['id']} 有条款未标注：{uncovered}")

        docs[meta["id"]] = {
            "displayName": meta["displayName"],
            "owner": meta["owner"],
            "ingestMode": meta["ingestMode"],
            "facts": sorted(facts, key=lambda x: (x["page"], x["clause"])),
        }

    payload = {"version": 1, "note": "全量抽取金标：每份资料每一条条款都已定性", "counts": total, "docs": docs}
    OUT.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"已标注 {len(docs)} 份资料：{total}")
    print(f"输出 {OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
