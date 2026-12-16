"""批量语料上的抽取评测（金标由 gen_corpus.py 生成时写死）。

    python tools/gen_corpus.py --per-template 20
    python tools/eval_extract_corpus.py [--dir tools/data/corpus] [--verbose]
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

BACKEND = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND))

from agendo import extract, parse  # noqa: E402

DEFAULT_DIR = Path(__file__).resolve().parent / "data" / "corpus"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir", default=str(DEFAULT_DIR))
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    root = Path(args.dir)
    manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
    gold = json.loads((root / "gold.json").read_text(encoding="utf-8"))["docs"]

    tp = fp = fn = 0
    task_hit = task_total = 0
    noaction_fp = pred_total = 0
    time_ok = time_total = 0
    invented = 0
    by_style: dict[str, list[int]] = {}
    misses: list[str] = []

    for doc_id, doc in gold.items():
        pages, _ = parse.parse_file(root / manifest[doc_id]["file"])
        preds = extract.extract_pages(pages, asset_id=doc_id, display_name=doc["displayName"])
        pred_total += len(preds)
        pred_by_clause: dict[tuple[int, int], list] = {}
        for pred in preds:
            pred_by_clause.setdefault((pred.page, pred.clause), []).append(pred)

        style = doc.get("dateStyle", "?")
        stat = by_style.setdefault(style, [0, 0])

        for fact in doc["facts"]:
            key = (fact["page"], fact["clause"])
            candidates = pred_by_clause.get(key, [])
            kind = fact["kind"]

            if kind == "no_action":
                if candidates:
                    noaction_fp += len(candidates)
                    if args.verbose:
                        print(f"  误报 {doc_id} {key} {candidates[0].quote[:36]}")
                continue

            if kind == "task":
                task_total += 1
                if candidates:
                    task_hit += 1
                else:
                    misses.append(f"{doc_id} 漏待办 {key}")
                continue

            # deadline / event
            stat[1] += 1
            gold_times = fact.get("times") or []
            if not candidates:
                fn += 1
                misses.append(f"{doc_id} 漏事实 {key} {fact['quote'][:36]}")
                continue
            pred = candidates[0]
            if (pred.date or None) == (fact.get("date") or None) and list(pred.times) == list(gold_times):
                tp += 1
                stat[0] += 1
                time_total += 1
                time_ok += 1
            else:
                fp += 1
                fn += 1
                misses.append(
                    f"{doc_id} 时间不符 {key} gold={fact.get('date')}/{gold_times} pred={pred.date}/{pred.times}"
                )
            if gold_times == [] and pred.times:
                invented += 1

        gold_keys = {(f["page"], f["clause"]) for f in doc["facts"]}
        for pred in preds:
            key = (pred.page, pred.clause)
            if key in gold_keys:
                continue
            if pred.date or pred.times:
                fp += 1
                misses.append(f"{doc_id} 多余日期 {key} {pred.date}/{pred.times}")

    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0

    print(f"文档 {len(gold)}  预测 {pred_total} 条")
    print(f"有日期事实 P={precision:.2f} R={recall:.2f} F1={f1:.2f} (TP={tp} FP={fp} FN={fn})")
    print(f"待办召回 {task_hit}/{task_total}")
    print(f"no_action 误报 {noaction_fp}/{pred_total}（{noaction_fp / pred_total:.0%}）")
    print(f"时刻准确 {time_ok}/{time_total}   脑补时刻 {invented} 次")
    print("按日期写法：")
    for style, (hit, total) in sorted(by_style.items()):
        print(f"  {style:<10}{hit}/{total}")
    if args.verbose:
        for line in misses[:40]:
            print("  ", line)
    return 0 if invented == 0 and recall >= 0.9 else 1


if __name__ == "__main__":
    sys.exit(main())
