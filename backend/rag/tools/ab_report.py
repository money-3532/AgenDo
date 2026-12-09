"""对比两次评测结果（A/B 报告）。

    python tools/eval_v2.py --json data/eval_baseline.json --label baseline
    # 换环境变量重启后
    python tools/eval_v2.py --json data/eval_rerank.json --label rerank
    python tools/ab_report.py data/eval_baseline.json data/eval_rerank.json

典型用法：
  baseline vs 开 rerank
  baseline vs 换 bge-m3（AGENDO_EMBED_PROVIDER=http ...）
  baseline vs 调权重
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

METRIC_KEYS = [
    "retrieval",
    "disambiguation",
    "page",
    "generation",
    "citation_support",
    "refusal",
    "dedupe",
    "leakage",
    "total",
]


def load(path: str) -> dict:
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    if "cases" not in data or "metrics" not in data:
        raise SystemExit(f"{path} 不是 eval_v2.py 的输出")
    return data


def ratio(value: str) -> float:
    try:
        num, den = value.split("/")
        return float(num) / float(den) if float(den) else 0.0
    except (ValueError, ZeroDivisionError):
        return float(value)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("a")
    parser.add_argument("b")
    args = parser.parse_args()

    a, b = load(args.a), load(args.b)
    print(f"{'metric':<18}{a['label']:<12}{b['label']:<12}delta")
    for key in METRIC_KEYS:
        av, bv = a["metrics"][key], b["metrics"][key]
        if key == "leakage":
            delta = int(bv) - int(av)
        else:
            delta = ratio(bv) - ratio(av)
        flag = "" if abs(delta) < 1e-9 else ("  ↑" if delta > 0 else "  ↓")
        print(f"{key:<18}{str(av):<12}{str(bv):<12}{delta:+.3f}{flag}")

    cases_a = {row["id"]: row for row in a["cases"]}
    cases_b = {row["id"]: row for row in b["cases"]}
    changed = []
    for case_id in sorted(set(cases_a) & set(cases_b)):
        ra, rb = cases_a[case_id], cases_b[case_id]
        d_margin = float(rb.get("margin", 0)) - float(ra.get("margin", 0))
        if ra["passed"] != rb["passed"] or abs(d_margin) >= 0.01:
            changed.append((case_id, ra, rb, d_margin))

    if changed:
        print(f"\n{'case':<8}{'pass A→B':<12}{'margin A':<10}{'margin B':<10}delta")
        for case_id, ra, rb, d_margin in changed:
            pa = "OK" if ra["passed"] else "FAIL"
            pb = "OK" if rb["passed"] else "FAIL"
            print(
                f"{case_id:<8}{pa + '→' + pb:<12}{ra.get('margin', 0):<10.3f}"
                f"{rb.get('margin', 0):<10.3f}{d_margin:+.3f}"
            )
    else:
        print("\n两次结果逐题一致（分数差 < 0.01）")

    print("\n结论：", end="")
    ta, tb = ratio(a["metrics"]["total"]), ratio(b["metrics"]["total"])
    if tb > ta:
        print(f"{b['label']} 更好（{a['metrics']['total']} → {b['metrics']['total']}）")
    elif tb < ta:
        print(f"{a['label']} 更好（{a['metrics']['total']} → {b['metrics']['total']}）")
    else:
        print(f"总分相同（{a['metrics']['total']}），看逐题 margin 与延迟/成本再决定")
    return 0


if __name__ == "__main__":
    sys.exit(main())
