"""RAG 验收集 v2：独立语料 + 自动打分（不改动 02-tuning）。

覆盖五类：
  retrieval      能不能找到（Recall@5）
  disambiguation 同名/近重复是否让用户选，而不是瞎选一条
  page           长文档里能否定位到正确页码
  generation     答案是否包含关键事实，引用是否指对文件
  refusal        无结果/无权限时是否如实拒答（而不是编）

    python tools/eval_v2.py                       # 跑一遍并打印
    python tools/eval_v2.py --json out.json --label baseline
    python tools/eval_v2.py --no-seed             # 复用已导入的语料

依赖后端已启动：python run.py --port 8011
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND_DIR))

DATA_DIR = Path(__file__).resolve().parent / "data" / "eval_v2"
CASES_PATH = DATA_DIR / "eval_v2_cases.json"
FIXTURES = DATA_DIR / "fixtures"
REFUSAL_MARKERS = ("没有找到", "没有相关", "未找到", "无法回答")

BOUNDARY = "----agendo-eval-boundary"


class Client:
    def __init__(self, base: str):
        self.base = base.rstrip("/")
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))
        self.csrf = ""

    def _open(self, req: urllib.request.Request) -> tuple[int, dict | None]:
        try:
            with self.opener.open(req, timeout=120) as resp:
                raw = resp.read()
                return resp.status, json.loads(raw.decode("utf-8")) if raw else None
        except urllib.error.HTTPError as exc:
            raw = exc.read()
            return exc.code, json.loads(raw.decode("utf-8")) if raw else None

    def post(self, path: str, payload: dict) -> tuple[int, dict]:
        req = urllib.request.Request(
            self.base + path,
            data=json.dumps(payload).encode("utf-8"),
            headers={"Content-Type": "application/json", "X-CSRF-Token": self.csrf},
            method="POST",
        )
        return self._open(req)

    def get(self, path: str) -> tuple[int, dict]:
        return self._open(urllib.request.Request(self.base + path, method="GET"))

    def delete(self, path: str) -> tuple[int, dict | None]:
        return self._open(
            urllib.request.Request(self.base + path, method="DELETE", headers={"X-CSRF-Token": self.csrf})
        )

    def login(self, username: str) -> None:
        self.csrf = ""
        status, data = self.post("/api/v1/session", {"username": username})
        if status != 200:
            raise SystemExit(f"登录失败 {username}: {status} {data}")
        self.csrf = data["csrfToken"]

    def upload(self, filename: str, content: bytes, content_type: str) -> dict:
        body = (
            f"--{BOUNDARY}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n"
        ).encode("utf-8") + content + f"\r\n--{BOUNDARY}--\r\n".encode("utf-8")
        req = urllib.request.Request(
            self.base + "/api/v1/uploads",
            data=body,
            headers={
                "Content-Type": f"multipart/form-data; boundary={BOUNDARY}",
                "X-CSRF-Token": self.csrf,
            },
            method="POST",
        )
        status, data = self._open(req)
        if status != 201:
            raise SystemExit(f"上传失败 {filename}: {status} {data}")
        return data


def ensure_accounts(client: Client, names: set[str]) -> None:
    from agendo import store

    store.init_db()
    for name in sorted(names):
        store.ensure_account(name, name)


def seed(client: Client, fixtures: list[dict]) -> dict[str, int]:
    mapping: dict[str, int] = {}
    for fixture in fixtures:
        path = FIXTURES / fixture["file"]
        if not path.exists():
            raise SystemExit(f"缺文件 {path}，先运行 python tools/make_eval_fixtures.py")
        client.login(fixture["owner"])
        # 清理同名旧文件（同名不同版本靠 purpose 区分，不能只看 displayName）
        status, listing = client.get("/api/v1/assets")
        for item in listing["items"]:
            if item["displayName"] == fixture["displayName"] and (item.get("purpose") or "") == (
                fixture["purpose"] or ""
            ):
                client.delete(f"/api/v1/assets/{item['id']}")
        upload = client.upload(fixture["file"], path.read_bytes(), fixture["mediaType"])
        status, created = client.post(
            "/api/v1/assets",
            {
                "uploadId": upload["id"],
                "displayName": fixture["displayName"],
                "purpose": fixture["purpose"],
                "keywords": fixture["keywords"],
                "inLibrary": True,
            },
        )
        if status not in (200, 201):
            raise SystemExit(f"建档失败 {fixture['id']}: {status} {created}")
        mapping[fixture["id"]] = created["asset"]["id"]
    return mapping


def _contains(answer: str, groups: list[list[str]]) -> bool:
    flat = re.sub(r"\s+", "", answer).lower()
    for group in groups:
        if not any(re.sub(r"\s+", "", alt).lower() in flat for alt in group):
            return False
    return True


def _is_refusal(answer: dict) -> bool:
    text = answer.get("answer") or ""
    return not answer.get("citations") or any(marker in text for marker in REFUSAL_MARKERS)


def _support_rate(answer: dict) -> tuple[int, int]:
    """引用支持率：答案里每个实句是否能在引用片段里找到足够多的词。"""
    from agendo.embed import analyze

    text = answer.get("answer") or ""
    cited = " ".join(c.get("excerpt", "") for c in answer.get("citations", []))
    cited_tokens = set(analyze(cited))
    sentences = [s for s in re.split(r"[。；;\n]", text) if len(s.strip()) >= 6]
    if not sentences:
        return 0, 0
    supported = 0
    for sentence in sentences:
        tokens = set(analyze(sentence))
        if not tokens:
            continue
        coverage = len(tokens & cited_tokens) / len(tokens)
        if coverage >= 0.5:
            supported += 1
    return supported, len(sentences)


def evaluate(case: dict, search_result: dict, answer: dict | None, id_by_asset: dict[int, str]) -> dict:
    expect = case.get("expect", {})
    hits = search_result.get("hits", [])
    got = [id_by_asset.get(hit["assetId"]) for hit in hits]
    got = [g for g in got if g]
    detail: dict = {"got": got}
    passed = True

    if "mustHave" in expect:
        missing = [i for i in expect["mustHave"] if i not in got[:5]]
        passed &= not missing
        detail["missing"] = missing
    if "anyOf" in expect:
        ok = any(i in got[:5] for i in expect["anyOf"])
        passed &= ok
        detail["anyOf"] = ok
    if "forbid" in expect:
        hit_forbidden = [i for i in expect["forbid"] if i in got]
        passed &= not hit_forbidden
        detail["forbidden"] = hit_forbidden
    if expect.get("requiresChoice"):
        passed &= bool(search_result.get("requiresChoice"))
        detail["requiresChoice"] = bool(search_result.get("requiresChoice"))

    if "citationAsset" in expect or "citationPage" in expect:
        citations = (answer or {}).get("citations") or []
        top = citations[0] if citations else None
        cite_fixture = id_by_asset.get(top["assetId"]) if top else None
        if "citationAsset" in expect:
            ok = cite_fixture == expect["citationAsset"]
            passed &= ok
            detail["citeAsset"] = cite_fixture
        if "citationPage" in expect:
            ok = bool(top) and top["page"] == expect["citationPage"]
            passed &= ok
            detail["citePage"] = top["page"] if top else None

    if "contains" in expect:
        ok = _contains((answer or {}).get("answer", ""), expect["contains"])
        passed &= ok
        detail["contains"] = ok

    if expect.get("refusal"):
        refused = _is_refusal(answer or {})
        passed &= refused
        detail["refused"] = refused

    top = round(hits[0]["score"], 4) if hits else 0.0
    second = round(hits[1]["score"], 4) if len(hits) > 1 else 0.0
    return {
        "id": case["id"],
        "type": case["type"],
        "passed": passed,
        "detail": detail,
        "top": top,
        "second": second,
        "margin": round(top - second, 4),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8011")
    parser.add_argument("--json", dest="json_out", default=None)
    parser.add_argument("--label", default="run")
    parser.add_argument("--no-seed", action="store_true")
    args = parser.parse_args()

    spec = json.loads(CASES_PATH.read_text(encoding="utf-8"))
    fixtures = spec["fixtures"]
    cases = spec["cases"]

    client = Client(args.base)
    ensure_accounts(client, {f["owner"] for f in fixtures} | {c["actor"] for c in cases})
    try:
        client.login("eval-A")
    except (urllib.error.URLError, ConnectionError):
        print(f"连不上后端 {args.base}，先运行：python run.py --port 8011")
        return 2

    if args.no_seed:
        mapping: dict[str, int] = {}
        for fixture in fixtures:
            client.login(fixture["owner"])
            _, listing = client.get("/api/v1/assets")
            for item in listing["items"]:
                if item["displayName"] == fixture["displayName"] and (item.get("purpose") or "") == (
                    fixture["purpose"] or ""
                ):
                    mapping[fixture["id"]] = item["id"]
        if len(mapping) != len(fixtures):
            print("部分语料缺失，去掉 --no-seed 重新导入")
            return 2
    else:
        mapping = seed(client, fixtures)

    id_by_asset = {asset_id: fixture_id for fixture_id, asset_id in mapping.items()}
    owner_of = {mapping[f["id"]]: f["owner"] for f in fixtures}

    rows = []
    for case in cases:
        client.login(case["actor"])
        if case["type"] == "dedupe":
            fixture_id = case["expect"]["reupload"]
            fixture = next(f for f in fixtures if f["id"] == fixture_id)
            upload = client.upload(fixture["file"], (FIXTURES / fixture["file"]).read_bytes(), fixture["mediaType"])
            status, created = client.post(
                "/api/v1/assets",
                {
                    "uploadId": upload["id"],
                    "displayName": fixture["displayName"],
                    "purpose": fixture["purpose"],
                    "keywords": fixture["keywords"],
                },
            )
            ok = created["index"]["status"] == case["expect"]["status"]
            rows.append(
                {
                    "id": case["id"],
                    "type": case["type"],
                    "passed": ok,
                    "detail": {"status": created["index"]["status"]},
                    "top": 0.0,
                    "second": 0.0,
                    "margin": 0.0,
                }
            )
            continue

        _, search_result = client.post("/api/v1/retrieval/search", {"query": case["query"], "topK": 5})
        answer = None
        ask_body = {"query": case["query"]}
        if case.get("history"):
            ask_body["history"] = case["history"]
        if case["type"] in ("generation", "refusal", "page") or case.get("history"):
            _, answer = client.post("/api/v1/assistant/ask", ask_body)
            if case.get("history") and answer:
                # 多轮：检索用的是改写后的查询，评分也以它为准
                search_result = answer.get("retrieval") or search_result
        row = evaluate(case, search_result, answer, id_by_asset)
        row["support"] = _support_rate(answer) if answer and case["type"] == "generation" else None
        row["leak"] = any(owner_of.get(h["assetId"]) not in (None, case["actor"]) for h in search_result.get("hits", []))
        if answer and answer.get("rewrittenQuery") and answer["rewrittenQuery"] != case["query"]:
            row["rewritten"] = answer["rewrittenQuery"]
        rows.append(row)

    # ---------------------------------------------------------------- 汇总
    def bucket(kind: str) -> list[dict]:
        return [r for r in rows if r["type"] == kind]

    retrieval_rows = bucket("retrieval")
    gen_rows = bucket("generation")
    page_rows = bucket("page")
    support_num = sum(r["support"][0] for r in gen_rows if r.get("support"))
    support_den = sum(r["support"][1] for r in gen_rows if r.get("support"))
    leaks = sum(1 for r in rows if r.get("leak"))

    metrics = {
        "retrieval": f"{sum(r['passed'] for r in retrieval_rows)}/{len(retrieval_rows)}",
        "disambiguation": f"{sum(r['passed'] for r in bucket('disambiguation'))}/{len(bucket('disambiguation'))}",
        "page": f"{sum(r['passed'] for r in page_rows)}/{len(page_rows)}",
        "generation": f"{sum(r['passed'] for r in gen_rows)}/{len(gen_rows)}",
        "citation_support": f"{support_num}/{support_den}",
        "refusal": f"{sum(r['passed'] for r in bucket('refusal'))}/{len(bucket('refusal'))}",
        "dedupe": f"{sum(r['passed'] for r in bucket('dedupe'))}/{len(bucket('dedupe'))}",
        "leakage": leaks,
        "total": f"{sum(r['passed'] for r in rows)}/{len(rows)}",
    }

    print(f"{'case':<8}{'type':<16}{'pass':<6}detail")
    for row in rows:
        print(f"{row['id']:<8}{row['type']:<16}{'OK' if row['passed'] else 'FAIL':<6}{row['detail']}")
    print()
    for key, value in metrics.items():
        print(f"  {key:<18}{value}")

    ok = metrics["total"].split("/")[0] == metrics["total"].split("/")[1] and leaks == 0
    payload = {"label": args.label, "metrics": metrics, "cases": rows}
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"\n已写入 {args.json_out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
