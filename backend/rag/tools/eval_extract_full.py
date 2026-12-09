"""全量金标评测：每份资料逐条比对，而不是只比"被问到的那几条"。

指标：
  有日期事实 P/R    deadline + event（含日期或时刻）
  待办召回          task（需要做但可能没有时间）
  误报率           no_action 条款被抽成候选的比例
  时刻准确          命中条款的时刻是否与金标一致
  脑补时刻          金标没有时刻却给出时刻的次数

    python tools/eval_extract_full.py [--verbose]
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

BACKEND = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

from agendo import extract, parse  # noqa: E402

DATA = Path(__file__).resolve().parent / "data" / "extract" / "gold_full.json"


def find_pack(name: str = "rag-tuning-v2") -> Path:
    for parent in [BACKEND, *BACKEND.parents]:
        candidate = parent / name
        if (candidate / "library" / "manifest.json").exists():
            return candidate
    raise SystemExit("找不到 rag-tuning-v2")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    if not DATA.exists():
        print("先运行 python tools/annotate_full_gold.py")
        return 2
    gold = json.loads(DATA.read_text(encoding="utf-8"))["docs"]
    pack = find_pack()
    manifest = {m["id"]: m for m in json.loads((pack / "library" / "manifest.json").read_text(encoding="utf-8"))}

    tp = fp = fn = 0
    task_hit = task_total = 0
    noaction_fp = pred_total = 0
    time_ok = time_total = 0
    invented = 0
    rows = []

    for doc_id, doc in gold.items():
        pages, _ = parse.parse_file(pack / "library" / manifest[doc_id]["path"])
        preds = extract.extract_pages(pages, asset_id=doc_id, display_name=doc["displayName"])
        pred_by_clause = {(p.page, p.clause): p for p in preds}
        pred_total += len(preds)

        for fact in doc["facts"]:
            key = (fact["page"], fact["clause"])
            pred = pred_by_clause.get(key)
            kind = fact["kind"]

            if kind == "no_action":
                if pred:
                    noaction_fp += 1
                    if args.verbose:
                        print(f"  误报 {doc_id} {key} -> {pred.quote[:40]}")
                continue

            if kind == "task":
                task_total += 1
                if pred:
                    task_hit += 1
                elif args.verbose:
                    print(f"  漏待办 {doc_id} {key} {fact['quote'][:40]}")
                continue

            # deadline / event
            gold_times = fact.get("times") or []
            if pred is None:
                fn += 1
                if args.verbose:
                    print(f"  漏事实 {doc_id} {key} {fact['quote'][:40]}")
                continue
            same_date = (pred.date or None) == (fact.get("date") or None)
            same_times = list(pred.times) == list(gold_times)
            if same_date and same_times:
                tp += 1
                time_total += 1
                time_ok += 1
            else:
                fp += 1
                fn += 1
                if args.verbose:
                    print(f"  时间不符 {doc_id} {key} gold={fact.get('date')}/{gold_times} pred={pred.date}/{pred.times}")
            if gold_times == [] and pred.times:
                invented += 1

        # 日期类误报：抽到了金标里根本没有的条款
        gold_keys = {(f["page"], f["clause"]) for f in doc["facts"]}
        for p in preds:
            key = (p.page, p.clause)
            if key in gold_keys:
                continue
            if p.date or p.times:
                fp += 1
                if args.verbose:
                    print(f"  多余日期 {doc_id} {key} {p.date}/{p.times} {p.quote[:30]}")

        rows.append((doc_id, len(doc["facts"]), len(preds), len(pred_by_clause)))

    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0

    print(f"{'doc':<6}{'gold条款':<10}{'预测':<6}{'命中条款':<10}")
    for doc_id, g, p, h in rows:
        print(f"{doc_id:<6}{g:<10}{p:<6}{h:<10}")

    print(f"\n有日期事实 P={precision:.2f} R={recall:.2f} F1={f1:.2f} (TP={tp} FP={fp} FN={fn})")
    print(f"待办召回 {task_hit}/{task_total}")
    print(f"no_action 误报 {noaction_fp} 条 / 预测 {pred_total} 条（{noaction_fp / pred_total:.0%}）")
    print(f"时刻准确 {time_ok}/{time_total}   脑补时刻 {invented} 次")
    return 0 if invented == 0 and recall >= 0.9 else 1


if __name__ == "__main__":
    sys.exit(main())
