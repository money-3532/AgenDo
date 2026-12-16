"""性能与成本基准：p50 / p95 延迟、每次查询的上下文 token、每千次查询成本。

    python tools/bench.py                 # 默认 30 次重复
    python tools/bench.py --repeat 100 --price-in 0.5

只读接口，不会写数据（重建索引用的是 POST /assets/{id}/index，属于显式操作）。

token 估算是**近似值**：中文按 1 token ≈ 1.6 字符折算，用于横向比较与成本量级判断，
不是计费口径。真实费用请在模型服务商的控制台核对。
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
import time
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[1]
CASES = Path(__file__).resolve().parent / "data" / "eval_v2" / "eval_v2_cases.json"
CHARS_PER_TOKEN = 1.6


class Client:
    def __init__(self, base: str):
        self.base = base.rstrip("/")
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))
        self.csrf = ""

    def _open(self, req: urllib.request.Request):
        with self.opener.open(req, timeout=60) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw.decode("utf-8")) if raw else None)

    def post(self, path: str, payload: dict):
        req = urllib.request.Request(
            self.base + path,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json", "X-CSRF-Token": self.csrf},
            method="POST",
        )
        return self._open(req)

    def get(self, path: str):
        return self._open(urllib.request.Request(self.base + path, method="GET"))

    def login(self, username: str) -> None:
        _, data = self.post("/api/v1/session", {"username": username})
        self.csrf = data["csrfToken"]


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round((p / 100) * (len(ordered) - 1)))))
    return ordered[index]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8011")
    parser.add_argument("--repeat", type=int, default=30)
    parser.add_argument("--price-in", type=float, default=0.5, help="输入 token 单价（USD / 1M）")
    parser.add_argument("--price-out", type=float, default=1.5, help="输出 token 单价（USD / 1M）")
    parser.add_argument("--json", dest="json_out", default=None)
    args = parser.parse_args()

    client = Client(args.base)
    try:
        client.login("eval-A")
    except (urllib.error.URLError, ConnectionError):
        print(f"连不上后端 {args.base}，先运行：python run.py --port 8011")
        return 2

    _, health = client.get("/api/v1/healthz")
    _, listing = client.get("/api/v1/assets")
    assets = listing["items"]
    if not assets:
        print("资料库为空，先跑 python tools/eval_v2.py")
        return 2

    spec = json.loads(CASES.read_text(encoding="utf-8")) if CASES.exists() else {"cases": []}
    queries = [c["query"] for c in spec.get("cases", []) if c["type"] in ("retrieval", "page", "generation")]

    report: dict = {"stats": health["stats"], "repeat": args.repeat, "stages": {}}

    # 1) 重建索引（解析 + 切块 + 向量化）
    asset_id = assets[0]["id"]
    timings = []
    for _ in range(3):
        start = time.perf_counter()
        client.post(f"/api/v1/assets/{asset_id}/index", {})
        timings.append((time.perf_counter() - start) * 1000)
    report["stages"]["reindex"] = {"count": len(timings), "p50": statistics.median(timings), "p95": percentile(timings, 95)}

    # 2) 检索
    latencies, in_tokens = [], []
    for _ in range(args.repeat):
        for query in queries:
            start = time.perf_counter()
            _, result = client.post("/api/v1/retrieval/search", {"query": query, "topK": 5})
            latencies.append((time.perf_counter() - start) * 1000)
            chars = len(query) + sum(len(hit["excerpt"]) for hit in result.get("hits", []))
            in_tokens.append(chars / CHARS_PER_TOKEN)
    report["stages"]["search"] = {
        "count": len(latencies),
        "p50": statistics.median(latencies),
        "p95": percentile(latencies, 95),
        "tokens_in": statistics.mean(in_tokens),
    }

    # 3) 问答（含生成）
    latencies, tokens_in, tokens_out = [], [], []
    for _ in range(max(3, args.repeat // 5)):
        for query in queries:
            start = time.perf_counter()
            _, answer = client.post("/api/v1/assistant/ask", {"query": query, "topK": 5})
            latencies.append((time.perf_counter() - start) * 1000)
            tokens_in.append((len(query) + sum(len(c["excerpt"]) for c in answer["citations"])) / CHARS_PER_TOKEN)
            tokens_out.append(len(answer["answer"]) / CHARS_PER_TOKEN)
    report["stages"]["ask"] = {
        "count": len(latencies),
        "p50": statistics.median(latencies),
        "p95": percentile(latencies, 95),
        "tokens_in": statistics.mean(tokens_in),
        "tokens_out": statistics.mean(tokens_out),
    }

    def cost(stage: dict) -> float:
        per_query = (
            stage.get("tokens_in", 0) * args.price_in + stage.get("tokens_out", 0) * args.price_out
        ) / 1_000_000
        return per_query * 1000

    print(f"index: {health['stats']}  embed={health.get('embed')}")
    print(f"{'stage':<10}{'n':<6}{'p50(ms)':<10}{'p95(ms)':<10}{'in_tok':<9}{'out_tok':<9}USD/1k")
    for name in ("reindex", "search", "ask"):
        s = report["stages"][name]
        print(
            f"{name:<10}{s['count']:<6}{s['p50']:<10.1f}{s['p95']:<10.1f}"
            f"{s.get('tokens_in', 0):<9.0f}{s.get('tokens_out', 0):<9.0f}{cost(s):.3f}"
        )

    if args.json_out:
        Path(args.json_out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"\n已写入 {args.json_out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
