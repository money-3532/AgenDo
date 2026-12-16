"""端到端冒烟测试：上传 → 入库 → 检索 → 回答 → 删除 → 账号隔离。

    python tools/smoke_test.py --base http://127.0.0.1:8011

全部通过返回 0。它验证的是"链路"，不是"效果"——效果由 run_tuning.py 负责。
"""
from __future__ import annotations

import argparse
import json
import sys
import urllib.error
import urllib.request
from http.cookiejar import CookieJar
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND_DIR))

BOUNDARY = "----agendo-smoke-boundary"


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
        req = urllib.request.Request(self.base + path, method="DELETE", headers={"X-CSRF-Token": self.csrf})
        return self._open(req)

    def login(self, username: str) -> None:
        status, data = self.post("/api/v1/session", {"username": username})
        assert status == 200, f"登录失败 {status} {data}"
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
        assert status == 201, f"上传失败 {status} {data}"
        return data


def check(name: str, ok: bool, detail: str = "") -> bool:
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}{(' — ' + detail) if detail else ''}")
    return ok


def ensure_accounts(names: tuple[str, ...] = ("A", "B")) -> None:
    """冒烟测试自带账号，不依赖 02-tuning 的 seed 脚本。"""
    from agendo import store

    store.init_db()
    for name in names:
        store.ensure_account(name, name)


def seed_b(client: "Client") -> None:
    """B 账号需要一份自己的资料，用来验证跨账号隔离；缺失时自动建档。"""
    client.login("B")
    _, listing = client.get("/api/v1/assets")
    if any(item["displayName"] == "排练室钥匙交接" for item in listing["items"]):
        return
    content = (
        "排练室钥匙交接说明\n\n"
        "1. 排练室钥匙由当日值班人员保管，交接时双方签字。\n"
        "2. 钥匙遗失须当日上报行政组。\n"
    ).encode("utf-8")
    upload = client.upload("排练室钥匙交接.txt", content, "text/plain")
    status, created = client.post(
        "/api/v1/assets",
        {
            "uploadId": upload["id"],
            "displayName": "排练室钥匙交接",
            "purpose": "排练室钥匙交接流程",
            "keywords": ["排练室", "钥匙"],
            "inLibrary": True,
        },
    )
    assert status in (200, 201), f"B 账号建档失败 {status} {created}"


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8011")
    args = parser.parse_args()

    passed = True
    client = Client(args.base)
    ensure_accounts()

    print("1) 账号 A 上传一份新资料")
    client.login("A")
    # 清理上一轮遗留的同名测试文件，保证用例可重复运行
    _, listing = client.get("/api/v1/assets")
    for item in listing["items"]:
        if item["displayName"] == "会议室预订说明":
            client.delete(f"/api/v1/assets/{item['id']}")
    content = "会议室预订说明\n\n1. 三楼 302 会议室需提前一天在行政系统预订。\n2. 超时 15 分钟未签到将自动释放。\n".encode("utf-8")
    upload = client.upload("会议室预订说明.txt", content, "text/plain")
    status, created = client.post(
        "/api/v1/assets",
        {
            "uploadId": upload["id"],
            "displayName": "会议室预订说明",
            "purpose": "会议室预订流程",
            "keywords": ["会议", "预订"],
            "inLibrary": True,
        },
    )
    passed &= check(
        "文件入库",
        status in (200, 201) and created["index"]["status"] in ("READY", "EXISTING"),
        str(created.get("index")),
    )
    asset_id = created["asset"]["id"]

    print("2) 解析与分块")
    status, doc = client.get(f"/api/v1/assets/{asset_id}/document")
    passed &= check("文档可查", status == 200 and doc["chunkCount"] >= 2, f"chunks={doc.get('chunkCount')}")
    status, chunks = client.get(f"/api/v1/assets/{asset_id}/chunks")
    passed &= check("分块带页码", status == 200 and all(c["pageFrom"] for c in chunks["items"]))
    print("     首块：", chunks["items"][0]["text"].replace("\n", " ")[:40])

    print("3) 语义检索（换说法也能命中）")
    status, result = client.post("/api/v1/retrieval/search", {"query": "三楼开会要提前多久订？", "topK": 5})
    hit = result["hits"][0] if result["hits"] else None
    passed &= check("命中新资料", bool(hit) and hit["assetId"] == asset_id, f"score={hit['score'] if hit else 0}")

    print("4) 问答（必须带引用）")
    status, ans = client.post("/api/v1/assistant/ask", {"query": "会议室怎么预订？"})
    passed &= check("有答案", bool(ans["answer"]))
    passed &= check("有引用且指向原文页", bool(ans["citations"]) and ans["citations"][0]["page"] >= 1)
    print("     answer:", ans["answer"].replace("\n", " ")[:80])

    print("5) 删除后立即不可检索")
    status, _ = client.delete(f"/api/v1/assets/{asset_id}")
    passed &= check("删除成功", status == 204)
    status, result = client.post("/api/v1/retrieval/search", {"query": "三楼开会要提前多久订？", "topK": 5})
    passed &= check("不再命中", all(h["assetId"] != asset_id for h in result["hits"]))

    print("6) 账号隔离")
    seed_b(client)
    client.login("B")
    status, result = client.post("/api/v1/retrieval/search", {"query": "排练室钥匙交接", "topK": 5})
    passed &= check("B 能看到自己的资料", bool(result["hits"]))
    client.login("A")
    status, result = client.post("/api/v1/retrieval/search", {"query": "排练室钥匙交接", "topK": 5})
    passed &= check("A 看不到 B 的文件", len(result["hits"]) == 0, f"hits={len(result['hits'])}")

    print("\n结果：", "全部通过" if passed else "存在失败项")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
