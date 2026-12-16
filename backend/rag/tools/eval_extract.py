"""抽取评测：规则版抽取器 vs rag-tuning 金标。

指标（都按"事实"为单位）：
  日期 P/R/F1   预测的 (资料, 日期) 与金标比对
  时刻准确率    日期命中后，时刻是否与金标一致；金标没有时刻时预测也不许有（拒绝脑补）
  动作准确率    CANDIDATES / NO_ACTION 是否与 expected.action 一致
  脑补时刻      金标明确"未设置具体时刻"，预测却给了时刻的次数

    python tools/eval_extract.py
    python tools/eval_extract.py --verbose
"""
from __future__ import annotations

import argparse
import json
import sys
from collections import Counter
from pathlib import Path

BACKEND = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

from agendo import extract  # noqa: E402

DATA = Path(__file__).resolve().parent / "data" / "extract" / "dataset.json"


def keys_of(facts: list[dict]) -> set[tuple]:
    return {(f.get("assetId"), f.get("date"), tuple(sorted(f.get("times") or []))) for f in facts}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    if not DATA.exists():
        print("先运行 python tools/build_extract_dataset.py")
        return 2
    records = json.loads(DATA.read_text(encoding="utf-8"))

    tp = fp = fn = 0
    time_ok = time_total = 0
    invented = 0
    action_ok = 0
    rows = []

    for record in records:
        gold = record["gold"]
        preds = []
        for asset_id, doc in record["documents"].items():
            pages = [(no, text) for no, text in doc["pages"]]
            preds.extend(
                extract.extract_pages(pages, asset_id=asset_id, display_name=doc["displayName"])
            )

        gold_keys = keys_of(gold)
        pred_all = {(p.asset_id, p.date, tuple(sorted(p.times))) for p in preds}
        pred_keys = {k for k in pred_all if k[1]}
        gold_dated = {k for k in gold_keys if k[1]}
        hit = gold_dated & pred_keys
        tp += len(hit)
        fn += len(gold_dated - pred_keys)
        fp += len(pred_keys - gold_dated)
        undated = sum(1 for p in preds if not p.date)

        for fact in gold:
            key = (fact.get("assetId"), fact.get("date"), tuple(sorted(fact.get("times") or [])))
            if key in pred_all:
                time_total += 1
                time_ok += 1

        # 脑补时刻：金标没有时刻、但我们给出了时刻
        for fact in gold:
            if not fact.get("times"):
                for pred in preds:
                    if pred.asset_id == fact.get("assetId") and pred.date == fact.get("date") and pred.times:
                        invented += 1

        expected_action = record.get("expectedAction")
        kind = "CANDIDATES" if preds else "NO_ACTION"
        want = {
            "extract": "CANDIDATES",
            "answer": "CANDIDATES",
            "insufficient_evidence": "CANDIDATES",
            "no_action": "NO_ACTION",
        }.get(expected_action, "CANDIDATES")
        ok = kind == want
        action_ok += 1 if ok else 0

        rows.append((record["id"], len(gold_dated), len(pred_keys), len(hit), undated, kind, want, ok))
        if args.verbose:
            print(f"\n{record['id']} gold={len(gold)} pred={len(preds)} hit={len(hit)} kind={kind} want={want}")
            for pred in preds:
                print(f"   + [{pred.asset_id} p{pred.page}] date={pred.date} times={pred.times} | {pred.quote[:40]}")

    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0

    print(f"{'case':<8}{'gold':<6}{'pred':<6}{'hit':<5}{'undated':<9}{'kind':<12}{'want':<12}ok")
    undated_total = 0
    for case_id, g, p, h, undated, kind, want, ok in rows:
        undated_total += undated
        print(f"{case_id:<8}{g:<6}{p:<6}{h:<5}{undated:<9}{kind:<12}{want:<12}{'OK' if ok else 'FAIL'}")

    print(
        f"\n日期 P={precision:.2f} R={recall:.2f} F1={f1:.2f} "
        f"(TP={tp} FP={fp} FN={fn})"
    )
    print(f"时刻准确 {time_ok}/{time_total}   脑补时刻 {invented} 次   无日期候选 {undated_total} 条")
    print(f"动作准确 {action_ok}/{len(rows)}")
    return 0 if invented == 0 and action_ok == len(rows) else 1


if __name__ == "__main__":
    sys.exit(main())
