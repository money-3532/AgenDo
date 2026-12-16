"""用 02-tuning 的 cases.json 跑一遍检索，输出可直接对比的指标。

    python tools/run_tuning.py                     # 跑默认权重
    python tools/run_tuning.py --sweep             # 扫一遍权重/阈值，找最稳的组合
    python tools/run_tuning.py --base http://127.0.0.1:8011

判定口径（对齐调优集 v2 的 README）：
- offer_matches        : 目标文件全部进前 5
- clarify_or_offer...  : 目标进前 5，且 requiresChoice=true
- no_result            : 返回空列表
- firstAssetIds        : 配置了就先核对首位命中
- excludedAssetIds     : 候选（前 5）里不得出现排除项
- 跨账号泄露           : A 账号结果里出现 B 账号的文件 -> 必须为 0
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from itertools import product
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[1]


def find_tuning_dir() -> Path:
    import os

    env = os.environ.get("AGENDO_TUNING_DIR", "").strip()
    if env and (Path(env) / "cases.json").exists():
        return Path(env)
    for parent in [BACKEND_DIR, *BACKEND_DIR.parents]:
        candidate = parent / "02-tuning"
        if (candidate / "cases.json").exists():
            return candidate
    raise SystemExit("找不到 02-tuning 目录")


class Client:
    def __init__(self, base: str):
        self.base = base.rstrip("/")
        self.jar = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.csrf = ""

    def post(self, path: str, payload: dict) -> dict:
        req = urllib.request.Request(
            self.base + path,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json", "X-CSRF-Token": self.csrf},
            method="POST",
        )
        with self.opener.open(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def login(self, username: str) -> None:
        self.csrf = ""
        data = self.post("/api/v1/session", {"username": username})
        self.csrf = data["csrfToken"]

    def get(self, path: str) -> dict:
        req = urllib.request.Request(self.base + path, method="GET")
        with self.opener.open(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))


def evaluate(case: dict, result: dict, did_of: dict[int, str], owner_of: dict[int, str], actor: str) -> dict:
    hits = result.get("hits", [])
    got = [did_of.get(h["assetId"]) for h in hits if did_of.get(h["assetId"])]
    expected = case["expected"]
    relevant = expected.get("relevantAssetIds") or []
    action = expected["action"]
    excluded = expected.get("excludedAssetIds") or []
    first = expected.get("firstAssetIds") or []

    top5 = got[:5]
    excluded_hit = [asset for asset in excluded if asset in top5]
    if action == "no_result":
        passed = len(got) == 0
    elif action == "clarify_or_offer_choices":
        passed = all(asset in top5 for asset in relevant) and bool(result.get("requiresChoice"))
    else:  # offer_matches
        passed = bool(got) and all(asset in top5 for asset in relevant)
    # 调优集 v2 的额外约束：首位必须命中、排除项不得出现
    if first:
        passed = passed and bool(top5) and top5[0] in first
    passed = passed and not excluded_hit

    leaks = [h["assetId"] for h in hits if owner_of.get(h["assetId"]) not in (None, actor)]
    rank = next((i + 1 for i, aid in enumerate(got) if aid in relevant), None)

    return {
        "id": case["id"],
        "action": action,
        "passed": passed,
        "got": got,
        "relevant": relevant,
        "first": first,
        "excluded": excluded,
        "excludedHit": excluded_hit,
        "rank": rank,
        "leak": bool(leaks),
        "requiresChoice": bool(result.get("requiresChoice")),
        "topScore": hits[0]["score"] if hits else 0.0,
        "secondScore": hits[1]["score"] if len(hits) > 1 else 0.0,
        "count": len(hits),
    }


def run_once(
    client: Client,
    cases: list[dict],
    did_of: dict[int, str],
    owner_of: dict[int, str],
    weights: dict | None,
    min_score: float | None,
) -> list[dict]:
    rows = []
    for case in cases:
        payload = {"query": case["prompt"], "topK": 5}
        if weights:
            payload["weights"] = weights
        if min_score is not None:
            payload["minScore"] = min_score
        client.login(case["actor"])
        result = client.post("/api/v1/retrieval/search", payload)
        rows.append(evaluate(case, result, did_of, owner_of, case["actor"]))
    return rows


def summarize(rows: list[dict]) -> dict:
    total = len(rows)
    passed = sum(1 for r in rows if r["passed"])
    ranked = [r for r in rows if r["relevant"]]
    first_rows = [r for r in rows if r["first"]]
    return {
        "pass": passed,
        "total": total,
        "rate": passed / total if total else 0.0,
        "leaks": sum(1 for r in rows if r["leak"]),
        # MRR 只统计"有目标文件"的题，无结果题不该稀释它
        "mrr": sum(1 / r["rank"] for r in ranked if r["rank"]) / len(ranked) if ranked else 0.0,
        "first": sum(1 for r in first_rows if r["rank"] == 1),
        "firstTotal": len(first_rows),
        "excludedHits": sum(len(r["excludedHit"]) for r in rows),
    }


def print_table(rows: list[dict]) -> None:
    print(f"{'case':<8}{'action':<26}{'pass':<6}{'rank':<6}{'top':<8}{'2nd':<8}{'n':<3}got")
    for r in rows:
        print(
            f"{r['id']:<8}{r['action']:<26}{'OK' if r['passed'] else 'FAIL':<6}"
            f"{str(r['rank'] or '-'):<6}{r['topScore']:<8.3f}{r['secondScore']:<8.3f}{r['count']:<3}{r['got']}"
        )
        if r["first"] and (not r["got"] or r["got"][0] not in r["first"]):
            print(f"         !! 首位不命中 期望 {r['first']} 实际 {r['got'][0] if r['got'] else '-'}")
        if r["excludedHit"]:
            print(f"         !! 误推荐排除项 {r['excludedHit']}")
        if r["leak"]:
            print("         !! 跨账号泄露")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8011")
    parser.add_argument("--sweep", action="store_true")
    parser.add_argument("--group", default="retrieval")
    args = parser.parse_args()

    tuning = find_tuning_dir()
    cases = [c for c in json.loads((tuning / "cases.json").read_text(encoding="utf-8")) if c["group"] == args.group]
    client = Client(args.base)
    try:
        client.login(cases[0]["actor"])
    except (urllib.error.URLError, ConnectionError):
        print(f"连不上后端 {args.base}，先运行：python run.py --port 8011")
        return 2

    # 用 sha256 把服务端自增 ID 映射回调优集的 Dxx 编号，避免依赖导入顺序
    manifest = json.loads((tuning / "library" / "manifest.json").read_text(encoding="utf-8"))
    did_by_sha = {item["sha256"]: item["id"] for item in manifest}
    owner_by_did = {item["id"]: item["owner"] for item in manifest}
    did_of: dict[int, str] = {}
    owner_of: dict[int, str] = {}
    for actor in sorted({c["actor"] for c in cases}):
        client.login(actor)
        for item in client.get("/api/v1/assets")["items"]:
            did = did_by_sha.get(item["sha256"])
            if did:
                did_of[item["id"]] = did
                owner_of[item["id"]] = owner_by_did[did]

    if not args.sweep:
        rows = run_once(client, cases, did_of, owner_of, None, None)
        print_table(rows)
        s = summarize(rows)
        print(
            f"\n通过 {s['pass']}/{s['total']}  通过率 {s['rate']:.0%}  MRR {s['mrr']:.3f}  "
            f"首位命中 {s['first']}/{s['firstTotal']}  误推荐 {s['excludedHits']}  跨账号泄露 {s['leaks']}"
        )
        return 0 if s["pass"] == s["total"] and s["leaks"] == 0 else 1

    best = None
    for wl, wv, wm, ms in product(
        [0.4, 0.5, 0.6, 0.7], [0.0, 0.1, 0.2], [0.2, 0.3, 0.4, 0.5], [0.18, 0.22, 0.26, 0.30]
    ):
        if abs(wl + wv + wm - 1.0) > 1e-9:
            continue
        rows = run_once(client, cases, did_of, owner_of, {"lex": wl, "vec": wv, "meta": wm}, ms)
        s = summarize(rows)
        key = (s["pass"], -s["leaks"], -s["excludedHits"], s["mrr"])
        if best is None or key > best[0]:
            best = (key, rows, s, (wl, wv, wm, ms))
    assert best
    _, rows, s, params = best
    print_table(rows)
    print(
        f"\n最佳权重 lex={params[0]} vec={params[1]} meta={params[2]} minScore={params[3]}  "
        f"通过 {s['pass']}/{s['total']}  MRR {s['mrr']:.3f}  "
        f"首位命中 {s['first']}/{s['firstTotal']}  误推荐 {s['excludedHits']}  泄露 {s['leaks']}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
