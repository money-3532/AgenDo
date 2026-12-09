"""批量生成"通知类"语料并**在生成时写死金标**（

为什么用生成而不是人工标：抽取任务的金标必须与原文逐字对应，
合成语料可以在生成时同时产出 (原文, 事实) 二元组，标注零误差；
真实资料仍然需要人工/半自动标注，但可以用同一份 schema 灌进来。

规模：8 类模板 × 20 份 = 160 份；日期写法覆盖
  iso      2099-04-12 17:00
  cn       2099 年 4 月 12 日 17:00
  monthday 4 月 12 日 17:00（无年份）
  relative 活动当天 08:30 / 借用当日 18:00 前

    python tools/gen_corpus.py --per-template 20
产出 corpus/（txt + manifest.json + gold.json）
"""
from __future__ import annotations

import argparse
import json
import random
from pathlib import Path

OUT = Path(__file__).resolve().parent / "data" / "corpus"

ROOMS = ["实验楼 102 室", "行政楼 305", "体育馆二层", "图书馆报告厅", "南门服务台"]
GROUPS = ["甲组", "乙组", "第一小组", "第二小组", "环境课全体"]
THINGS = ["学生证", "笔记本", "取样工具", "防护手套", "水杯"]
MATERIALS = ["报名表", "安全承诺书", "实验方案", "预算表"]
EVENTS = ["湿地实习", "摄影展", "开放日", "观测活动", "运动会"]


def fmt_date(rng: random.Random, style: str) -> tuple[str, str | None]:
    month = rng.randint(3, 11)
    day = rng.randint(1, 28)
    if style == "iso":
        return f"2099-{month:02d}-{day:02d}", f"2099-{month:02d}-{day:02d}"
    if style == "cn":
        return f"2099 年 {month} 月 {day} 日", f"2099-{month:02d}-{day:02d}"
    if style == "monthday":
        return f"{month} 月 {day} 日", None
    return f"{month} 月 {day} 日", None


def fact(kind: str, text: str, *, date=None, times=None, relative=None, title=None, reason=None, note=None) -> dict:
    return {
        "text": text,
        "kind": kind,
        "date": date,
        "times": times or [],
        "relative": relative,
        "title": title,
        "reason": reason,
        "note": note,
    }


def t_signup(rng, style):
    event = rng.choice(EVENTS)
    d1, iso1 = fmt_date(rng, style)
    d2, iso2 = fmt_date(rng, style)
    t1 = f"{rng.randint(8, 15):02d}:00"
    t2 = f"{int(t1[:2]) + 2:02d}:30"
    room = rng.choice(ROOMS)
    return f"{event}报名通知", [
        fact("no_action", f"本通知为{event}报名安排，适用于{rng.choice(GROUPS)}。", reason="EXPLANATORY"),
        fact("deadline", f"报名截止为 {d1} {t1}。", date=iso1, times=[t1], title=f"{event}报名截止"),
        fact("event", f"{event}于 {d2} {t1} 至 {t2} 在{room}举行。", date=iso2, times=[t1, t2], title=f"{event}活动"),
        fact("task", f"报名表需填写{rng.choice(MATERIALS)}与紧急联系人。", title="填写报名材料"),
        fact("no_action", "逾期不再受理。", reason="NEGATIVE"),
    ]


def t_meeting(rng, style):
    d, iso = fmt_date(rng, style)
    t1 = f"{rng.randint(9, 15):02d}:00"
    t2 = f"{int(t1[:2]) + 1:02d}:30"
    room = rng.choice(ROOMS)
    return "会议通知", [
        fact("event", f"会议于 {d} {t1} 至 {t2} 在{room}召开。", date=iso, times=[t1, t2], title="会议时间"),
        fact("task", f"参会人员须提前 {rng.randint(1, 3)} 天提交{rng.choice(MATERIALS)}。", title="提交会议材料"),
        fact("no_action", "会议材料模板见附件，不再另行发放。", reason="EXPLANATORY"),
        fact("no_action", "无关人员不得参会。", reason="NEGATIVE"),
    ]


def t_duty(rng, style):
    t = f"{rng.randint(6, 22):02d}:{rng.choice([0, 15, 30, 45]):02d}"
    place = rng.choice(ROOMS)
    return "值班安排", [
        fact("event", f"值班当天 {t} 在{place}签到，由{rng.choice(GROUPS)}负责。", times=[t], relative="当天", title="值班签到"),
        fact("task", "交接时须填写值班记录。", title="填写值班记录"),
        fact("no_action", "值班表仅供内部查阅。", reason="RESTRICTED"),
    ]


def t_training(rng, style):
    d1, iso1 = fmt_date(rng, style)
    d2, iso2 = fmt_date(rng, style)
    t1 = f"{rng.randint(9, 14):02d}:00"
    t2 = f"{int(t1[:2]) + 2:02d}:00"
    return "培训通知", [
        fact("deadline", f"培训报名截止 {d1} {t1}。", date=iso1, times=[t1], title="培训报名截止"),
        fact("event", f"培训于 {d2} {t1} 至 {t2} 在{rng.choice(ROOMS)}进行。", date=iso2, times=[t1, t2], title="培训时间"),
        fact("task", f"参训人员须自带{rng.choice(THINGS)}。", title="携带培训物品"),
        fact("no_action", "未报名者不得入场。", reason="NEGATIVE"),
    ]


def t_reimburse(rng, style):
    d, iso = fmt_date(rng, style)
    return "报销材料提交说明", [
        fact("deadline", f"报销材料提交截止 {d}。", date=iso, times=[], title="报销提交截止"),
        fact("task", "提交时须附发票原件与审批单。", title="准备报销材料"),
        fact("no_action", "逾期提交不予受理。", reason="NEGATIVE"),
        fact("no_action", "本说明不适用于差旅报销。", reason="NEGATIVE"),
    ]


def t_exam(rng, style):
    d, iso = fmt_date(rng, style)
    t1 = f"{rng.randint(9, 15):02d}:00"
    t2 = f"{int(t1[:2]) + 2:02d}:00"
    room = rng.choice(ROOMS)
    return "考试安排", [
        fact("event", f"考试于 {d} {t1} 至 {t2} 在{room}进行。", date=iso, times=[t1, t2], title="考试时间"),
        fact("task", f"考生须携带学生证与{rng.choice(THINGS)}。", title="携带考试证件"),
        fact("no_action", "迟到 30 分钟不得入场。", reason="NEGATIVE"),
        fact("no_action", "考场安排以本通知为准。", reason="EXPLANATORY"),
    ]


def t_equipment(rng, style):
    t = f"{rng.randint(12, 20):02d}:00"
    room = rng.choice(ROOMS)
    return "设备借用指南", [
        fact("task", f"借用{rng.choice(['三脚架', '录音笔', '双筒望远镜'])}须出示借用确认单。", title="借用出示确认单"),
        fact("event", f"借用当日 {t} 前归还至{room}。", times=[t], relative="借用当日", title="设备归还"),
        fact("no_action", "设备不得转借他人。", reason="NEGATIVE"),
        fact("no_action", f"本指南仅适用于{rng.choice(GROUPS)}。", reason="RESTRICTED"),
    ]


def t_notice(rng, style):
    d, iso = fmt_date(rng, style)
    t1 = f"{rng.randint(8, 14):02d}:00"
    t2 = f"{int(t1[:2]) + 6:02d}:00"
    return "场馆开放通知", [
        fact("event", f"{d} {t1} 至 {t2} 场馆{rng.choice(['临时', '延时'])}开放。", date=iso, times=[t1, t2], title="开放时间"),
        fact("no_action", "参观无需登记。", reason="NEGATIVE"),
        fact("no_action", "闭馆时间以现场公告为准。", reason="EXPLANATORY"),
    ]


TEMPLATES = [t_signup, t_meeting, t_duty, t_training, t_reimburse, t_exam, t_equipment, t_notice]
STYLES = ["iso", "cn", "monthday", "relative"]


def render(title: str, clauses: list[dict], page_size: int = 4) -> tuple[str, list[int]]:
    """返回 (带分页符的正文, 每条条款所在页码)。"""
    pages: list[list[str]] = []
    current: list[str] = [title]
    page_of: list[int] = []
    for index, clause in enumerate(clauses, start=1):
        if len([line for line in current if line and line != title]) >= page_size:
            pages.append(current)
            current = [title]
        current.append(f"{index}. {clause['text']}")
        page_of.append(len(pages) + 1)
    pages.append(current)
    return "\f".join("\n\n".join(page) for page in pages) + "\n", page_of


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--per-template", type=int, default=20)
    parser.add_argument("--seed", type=int, default=20261206)
    parser.add_argument("--force", action="store_true")
    args = parser.parse_args()

    if OUT.exists() and any(OUT.iterdir()) and not args.force:
        print(f"{OUT} 已有文件，--force 重新生成")
        return 0
    (OUT / "files").mkdir(parents=True, exist_ok=True)

    rng = random.Random(args.seed)
    manifest = {}
    docs = {}
    doc_no = 0
    for template in TEMPLATES:
        for _ in range(args.per_template):
            doc_no += 1
            doc_id = f"C{doc_no:03d}"
            style = rng.choice(STYLES)
            title, clauses = template(rng, style)
            text, page_of = render(title, clauses)
            (OUT / "files" / f"{doc_id}.txt").write_text(text, encoding="utf-8")

            facts = []
            for index, (clause, page) in enumerate(zip(clauses, page_of), start=1):
                facts.append(
                    {
                        "page": page,
                        "clause": index,
                        "quote": f"{index}. {clause['text']}",
                        "kind": clause["kind"],
                        "date": clause["date"],
                        "times": clause["times"],
                        "relative": clause["relative"],
                        "title": clause["title"],
                        "reason": clause["reason"],
                    }
                )
            docs[doc_id] = {
                "displayName": title,
                "owner": "A",
                "template": template.__name__,
                "dateStyle": style,
                "facts": facts,
            }
            manifest[doc_id] = {
                "id": doc_id,
                "file": f"files/{doc_id}.txt",
                "displayName": title,
                "mediaType": "text/plain",
                "owner": "A",
            }

    (OUT / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    counts = {"deadline": 0, "event": 0, "task": 0, "no_action": 0}
    for doc in docs.values():
        for f in doc["facts"]:
            counts[f["kind"]] += 1
    gold = {"version": 1, "note": "生成时写死金标（零误差）", "counts": counts, "docs": docs}
    (OUT / "gold.json").write_text(json.dumps(gold, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"生成 {len(docs)} 份资料 -> {OUT}")
    print(f"条款统计 {counts}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
