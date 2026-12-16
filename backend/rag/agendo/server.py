"""HTTP 接口层：**只用标准库**（http.server），零安装即可跑通。

为什么不用 FastAPI：这个仓库的后端目录目前是空的，第一步的目标是"跑起来就能验证检索"，
而不是引入框架和依赖。路由、会话、CSRF、multipart 都手写了最小实现，
接口形状仍然对齐《AgenDO 后端接口文档》v1，后面换成 FastAPI/Spring 时前端不用改。

  POST   /api/v1/session                    登录（设置会话 Cookie，返回 CSRF）
  GET    /api/v1/session                    当前用户
  POST   /api/v1/uploads                    暂存上传（multipart，单文件 ≤10MiB）
  POST   /api/v1/assets                     落盘为持久文件并自动解析入库
  GET    /api/v1/assets?q=&inLibrary=       文件列表
  GET    /api/v1/assets/{id}                文件详情
  PATCH  /api/v1/assets/{id}                改 displayName / purpose / keywords / inLibrary
  DELETE /api/v1/assets/{id}                软删（立即移出索引）
  POST   /api/v1/assets/{id}/index          重建索引
  GET    /api/v1/assets/{id}/document       解析状态、页数、分块数
  GET    /api/v1/assets/{id}/chunks         分块正文（前端溯源）
  GET    /api/v1/library                    资料库
  POST   /api/v1/retrieval/search           纯检索（不生成）
  POST   /api/v1/assistant/ask              检索 + 回答（带引用）
  GET    /api/v1/healthz                    健康检查
"""
from __future__ import annotations

import json
import logging
import re
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Callable

from . import answer as answer_mod
from . import config, index, parse, retrieve, store

log = logging.getLogger("agendo.server")
COOKIE = "agendo_sid"
MAX_BODY = config.MAX_UPLOAD_BYTES + 1024 * 1024


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


class Request:
    def __init__(self, method: str, path: str, query: dict[str, list[str]], headers: dict[str, str], body: bytes):
        self.method = method
        self.path = path
        self.query = query
        self.headers = headers
        self.body = body
        self._session: dict | None = None

    @property
    def session(self) -> dict | None:
        if self._session is None:
            token = _cookie_value(self.headers.get("cookie", ""), COOKIE)
            self._session = store.resolve_session(token)
        return self._session

    def account(self) -> dict:
        session = self.session
        if not session:
            raise ApiError(401, "AUTH_REQUIRED", "未登录或会话已过期")
        return session

    def json(self) -> dict:
        if not self.body:
            return {}
        try:
            data = json.loads(self.body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ApiError(400, "INVALID_REQUEST", f"请求体不是合法 JSON：{exc}") from exc
        if not isinstance(data, dict):
            raise ApiError(400, "INVALID_REQUEST", "请求体必须是 JSON 对象")
        return data

    def csrf(self) -> str:
        return self.headers.get("x-csrf-token", "")

    def check_csrf(self) -> None:
        session = self.account()
        token = self.csrf()
        if not token:
            raise ApiError(403, "CSRF_INVALID", "写请求需要 X-CSRF-Token")
        if token != session["csrf"]:
            raise ApiError(403, "CSRF_INVALID", "X-CSRF-Token 不匹配")

    def q(self, name: str, default: str | None = None) -> str | None:
        values = self.query.get(name)
        return values[0] if values else default


def _cookie_value(header: str, name: str) -> str | None:
    for part in header.split(";"):
        key, _, value = part.strip().partition("=")
        if key == name:
            return value
    return None


# ---------------------------------------------------------------- DTO（对齐接口文档的 camelCase）

def asset_dto(row: dict) -> dict:
    return {
        "id": row["id"],
        "revision": row["revision"],
        "fileName": row["file_name"],
        "mediaType": row["media_type"],
        "sizeBytes": row["size_bytes"],
        "displayName": row["display_name"],
        "purpose": row["purpose"],
        "keywords": row.get("keywords") or [],
        "inLibrary": bool(row["in_library"]),
        "sha256": row["sha256"],
        "uploadedAt": row["uploaded_at"],
    }


def document_dto(row: dict) -> dict:
    return {
        "assetId": row["asset_id"],
        "revision": row["revision"],
        "status": row["status"],
        "parser": row["parser"],
        "pageCount": row["page_count"],
        "charCount": row["char_count"],
        "errorCode": row["error_code"],
        "parsedAt": row["parsed_at"],
    }


def chunk_dto(row: dict) -> dict:
    return {
        "id": row["id"],
        "assetId": row["asset_id"],
        "ordinal": row["ordinal"],
        "kind": row["kind"],
        "pageFrom": row["page_from"],
        "pageTo": row["page_to"],
        "headingPath": row["heading_path"],
        "text": row["text"],
        "charCount": row["char_count"],
    }


# ---------------------------------------------------------------- handlers

def post_session(req: Request) -> tuple[int, Any, dict]:
    body = req.json()
    username = str(body.get("username") or "").strip()
    if not username:
        raise ApiError(400, "INVALID_REQUEST", "username 必填")
    account = store.get_account_by_username(username)
    if not account:
        raise ApiError(404, "RESOURCE_NOT_FOUND", "账号不存在")
    session = store.create_session(account["id"])
    payload = {
        "user": {"id": account["id"], "username": account["username"]},
        "csrfToken": session["csrf"],
    }
    cookie = f"{COOKIE}={session['token']}; Path=/; HttpOnly; SameSite=Lax; Max-Age=604800"
    return 200, payload, {"Set-Cookie": cookie}


def get_session(req: Request) -> tuple[int, Any, dict]:
    session = req.account()
    return 200, {
        "user": {"id": session["account_id"], "username": session["username"]},
        "csrfToken": session["csrf"],
    }, {}


def post_uploads(req: Request) -> tuple[int, Any, dict]:
    req.check_csrf()
    account = req.account()
    fields = _parse_multipart(req)
    upload = fields.get("file")
    if not upload or not upload.get("data"):
        raise ApiError(400, "INVALID_REQUEST", "缺少文件字段 file")
    file_name = upload.get("filename") or "upload.bin"
    suffix = "." + file_name.rsplit(".", 1)[-1].lower() if "." in file_name else ""
    if suffix not in parse.SUPPORTED:
        raise ApiError(415, "UNSUPPORTED_FILE_TYPE", f"不支持的格式：{suffix or '未知'}")
    data = upload["data"]
    if len(data) > config.MAX_UPLOAD_BYTES:
        raise ApiError(413, "INPUT_TOO_LARGE", "文件超过 10 MiB")
    result = store.save_upload(
        account["account_id"], file_name, upload.get("content_type") or parse.SUPPORTED[suffix], data
    )
    return 201, result, {}


def post_assets(req: Request) -> tuple[int, Any, dict]:
    req.check_csrf()
    account = req.account()
    body = req.json()
    upload_id = str(body.get("uploadId") or "")
    upload_row = store.pop_upload(account["account_id"], upload_id)
    if not upload_row:
        raise ApiError(409, "UPLOAD_EXPIRED", "暂存文件不存在或已过期")
    existing = store.find_asset_by_hash(account["account_id"], upload_row["sha256"])
    if existing:  # 内容相同直接复用，避免同一份资料重复入库
        return 200, {"asset": asset_dto(existing), "index": {"status": "EXISTING", "assetId": existing["id"]}}, {}
    keywords = body.get("keywords") or []
    if not isinstance(keywords, list):
        raise ApiError(400, "INVALID_REQUEST", "keywords 必须是数组")
    asset = store.create_asset(
        account["account_id"],
        file_name=upload_row["file_name"],
        media_type=upload_row["media_type"],
        size_bytes=upload_row["size_bytes"],
        sha256=upload_row["sha256"],
        storage_path=upload_row["path"],
        display_name=body.get("displayName"),
        purpose=body.get("purpose"),
        keywords=keywords,
        in_library=bool(body.get("inLibrary", True)),
    )
    result = index.ingest_asset(account["account_id"], asset["id"])
    return 201, {"asset": asset_dto(store.get_asset(account["account_id"], asset["id"])), "index": result}, {}


def get_assets(req: Request) -> tuple[int, Any, dict]:
    account = req.account()
    in_library = req.q("inLibrary")
    items = store.list_assets(
        account["account_id"],
        in_library=None if in_library is None else in_library.lower() in ("1", "true"),
        q=req.q("q"),
    )
    return 200, {"items": [asset_dto(i) for i in items], "nextCursor": None}, {}


def get_library(req: Request) -> tuple[int, Any, dict]:
    account = req.account()
    items = store.list_assets(account["account_id"], in_library=True, q=req.q("q"))
    return 200, {"items": [asset_dto(i) for i in items], "nextCursor": None}, {}


def get_asset(req: Request, asset_id: int) -> tuple[int, Any, dict]:
    account = req.account()
    asset = store.get_asset(account["account_id"], asset_id)
    if not asset:
        raise ApiError(404, "RESOURCE_NOT_FOUND", "文件不存在")
    return 200, asset_dto(asset), {}


def patch_asset(req: Request, asset_id: int) -> tuple[int, Any, dict]:
    req.check_csrf()
    account = req.account()
    body = req.json()
    patch = {k: v for k, v in body.items() if k in ("displayName", "purpose", "keywords", "inLibrary")}
    rebuild = any(key in patch for key in ("displayName", "purpose", "keywords"))
    asset = store.update_asset(account["account_id"], asset_id, patch)
    if not asset:
        raise ApiError(404, "RESOURCE_NOT_FOUND", "文件不存在")
    if rebuild:  # 元数据参与检索打分，改了要重建
        index.ingest_asset(account["account_id"], asset_id)
    return 200, asset_dto(store.get_asset(account["account_id"], asset_id)), {}


def delete_asset(req: Request, asset_id: int) -> tuple[int, Any, dict]:
    req.check_csrf()
    account = req.account()
    if not store.soft_delete_asset(account["account_id"], asset_id):
        raise ApiError(404, "RESOURCE_NOT_FOUND", "文件不存在")
    store.purge_index(asset_id)  # 软删立即移出索引，避免回收箱内容被搜到
    return 204, None, {}


def post_reindex(req: Request, asset_id: int) -> tuple[int, Any, dict]:
    req.check_csrf()
    account = req.account()
    if not store.get_asset(account["account_id"], asset_id):
        raise ApiError(404, "RESOURCE_NOT_FOUND", "文件不存在")
    return 200, index.ingest_asset(account["account_id"], asset_id), {}


def get_document(req: Request, asset_id: int) -> tuple[int, Any, dict]:
    account = req.account()
    if not store.get_asset(account["account_id"], asset_id):
        raise ApiError(404, "RESOURCE_NOT_FOUND", "文件不存在")
    document = store.get_document(asset_id)
    if not document:
        raise ApiError(404, "RESOURCE_NOT_FOUND", "尚未解析")
    chunks = store.list_chunks(account["account_id"], asset_id)
    return 200, {"document": document_dto(document), "chunkCount": len(chunks)}, {}


def get_chunks(req: Request, asset_id: int) -> tuple[int, Any, dict]:
    account = req.account()
    if not store.get_asset(account["account_id"], asset_id):
        raise ApiError(404, "RESOURCE_NOT_FOUND", "文件不存在")
    return 200, {"items": [chunk_dto(c) for c in store.list_chunks(account["account_id"], asset_id)]}, {}


def _asset_ids(body: dict[str, Any]) -> list[int] | None:
    value = body.get("assetIds")
    if value is None:
        return None
    if not isinstance(value, list) or not all(isinstance(item, int) and not isinstance(item, bool) for item in value):
        raise ApiError(400, "INVALID_REQUEST", "assetIds 必须是整数数组")
    return list(value)


def _upload_id(body: dict[str, Any]) -> str | None:
    value = body.get("uploadId")
    if value is None:
        return None
    if not isinstance(value, str) or not value.strip():
        raise ApiError(400, "INVALID_REQUEST", "uploadId 必须是字符串")
    return value.strip()


def post_search(req: Request) -> tuple[int, Any, dict]:
    account = req.account()
    body = req.json()
    query = str(body.get("query") or "").strip()
    if not query:
        raise ApiError(400, "INVALID_REQUEST", "query 必填")
    try:
        result = retrieve.search(
            account["account_id"],
            query,
            top_k=int(body["topK"]) if body.get("topK") else None,
            weights=body.get("weights"),
            min_score=float(body["minScore"]) if body.get("minScore") is not None else None,
            asset_ids=_asset_ids(body),
            upload_id=_upload_id(body),
        )
    except parse.ParseError as exc:
        raise ApiError(422, exc.code, str(exc)) from exc
    except ValueError as exc:
        raise ApiError(400, "INVALID_REQUEST", str(exc)) from exc
    return 200, result, {}


def post_ask(req: Request) -> tuple[int, Any, dict]:
    account = req.account()
    body = req.json()
    query = str(body.get("query") or "").strip()
    if not query:
        raise ApiError(400, "INVALID_REQUEST", "query 必填")
    try:
        result = answer_mod.ask(
            account["account_id"],
            query,
            top_k=int(body["topK"]) if body.get("topK") else config.DEFAULT_TOP_K,
            weights=body.get("weights"),
            min_score=float(body["minScore"]) if body.get("minScore") is not None else None,
            history=body.get("history"),
            asset_ids=_asset_ids(body),
            upload_id=_upload_id(body),
        )
    except parse.ParseError as exc:
        raise ApiError(422, exc.code, str(exc)) from exc
    except ValueError as exc:  # history/上传/参数形状不合法
        raise ApiError(400, "INVALID_REQUEST", str(exc)) from exc
    return 200, result, {}


def get_healthz(req: Request) -> tuple[int, Any, dict]:
    return 200, {"ok": True, "stats": store.stats(), "embed": config.EMBED_PROVIDER}, {}


ROUTES: list[tuple[str, re.Pattern[str], Callable[..., tuple[int, Any, dict]]]] = [
    ("POST", re.compile(r"^/api/v1/session$"), post_session),
    ("GET", re.compile(r"^/api/v1/session$"), get_session),
    ("POST", re.compile(r"^/api/v1/uploads$"), post_uploads),
    ("POST", re.compile(r"^/api/v1/assets$"), post_assets),
    ("GET", re.compile(r"^/api/v1/assets$"), get_assets),
    ("GET", re.compile(r"^/api/v1/library$"), get_library),
    ("GET", re.compile(r"^/api/v1/assets/(\d+)$"), get_asset),
    ("PATCH", re.compile(r"^/api/v1/assets/(\d+)$"), patch_asset),
    ("DELETE", re.compile(r"^/api/v1/assets/(\d+)$"), delete_asset),
    ("POST", re.compile(r"^/api/v1/assets/(\d+)/index$"), post_reindex),
    ("GET", re.compile(r"^/api/v1/assets/(\d+)/document$"), get_document),
    ("GET", re.compile(r"^/api/v1/assets/(\d+)/chunks$"), get_chunks),
    ("POST", re.compile(r"^/api/v1/retrieval/search$"), post_search),
    ("POST", re.compile(r"^/api/v1/assistant/ask$"), post_ask),
    ("GET", re.compile(r"^/api/v1/healthz$"), get_healthz),
]


# ---------------------------------------------------------------- multipart

def _parse_multipart(req: Request) -> dict[str, dict]:
    content_type = req.headers.get("content-type", "")
    match = re.search(r"boundary=([^;]+)", content_type)
    if "multipart/form-data" not in content_type or not match:
        raise ApiError(400, "INVALID_REQUEST", "需要 multipart/form-data")
    boundary = match.group(1).strip().strip('"').encode("utf-8")
    delimiter = b"--" + boundary
    fields: dict[str, dict] = {}
    for chunk in req.body.split(delimiter):
        # 只去掉紧贴 boundary 的一对 CRLF，不能 strip 任意空白：
        # 否则文件末尾的 \n、\r 会被吞掉，sha256 与原始文件不一致，内容去重会失效。
        if chunk.startswith(b"\r\n"):
            chunk = chunk[2:]
        if chunk.endswith(b"\r\n"):
            chunk = chunk[:-2]
        if not chunk or chunk.startswith(b"--"):
            continue
        head, _, data = chunk.partition(b"\r\n\r\n")
        headers = {}
        for line in head.decode("utf-8", errors="replace").split("\r\n"):
            key, _, value = line.partition(":")
            headers[key.strip().lower()] = value.strip()
        disposition = headers.get("content-disposition", "")
        name_match = re.search(r'name="([^"]*)"', disposition)
        if not name_match:
            continue
        name = name_match.group(1)
        file_match = re.search(r'filename="([^"]*)"', disposition)
        if file_match:
            fields[name] = {
                "filename": file_match.group(1),
                "content_type": headers.get("content-type", ""),
                "data": data,
            }
        else:
            fields[name] = {"data": data}
    return fields


# ---------------------------------------------------------------- server

class Handler(BaseHTTPRequestHandler):
    server_version = "AgenDoRAG/0.1"

    def do_OPTIONS(self) -> None:  # noqa: N802
        self._respond(204, None, self._cors_headers())

    def do_GET(self) -> None:  # noqa: N802
        self._dispatch("GET")

    def do_POST(self) -> None:  # noqa: N802
        self._dispatch("POST")

    def do_PATCH(self) -> None:  # noqa: N802
        self._dispatch("PATCH")

    def do_DELETE(self) -> None:  # noqa: N802
        self._dispatch("DELETE")

    def _dispatch(self, method: str) -> None:
        parsed = urllib.parse.urlparse(self.path)
        query = urllib.parse.parse_qs(parsed.query)
        length = int(self.headers.get("content-length") or 0)
        if length > MAX_BODY:
            self._respond(413, {"code": "INPUT_TOO_LARGE", "message": "请求体过大"}, self._cors_headers())
            return
        body = self.rfile.read(length) if length else b""

        for route_method, pattern, handler in ROUTES:
            if route_method != method:
                continue
            match = pattern.match(parsed.path)
            if not match:
                continue
            req = Request(method, parsed.path, query, {k.lower(): v for k, v in self.headers.items()}, body)
            try:
                args = [int(g) for g in match.groups()]
                status, payload, headers = handler(req, *args)
            except ApiError as exc:
                status, payload, headers = exc.status, {"code": exc.code, "message": exc.message}, {}
            except Exception as exc:  # 兜底，避免连接直接断掉
                log.exception("unhandled error %s %s", method, parsed.path)
                status, payload, headers = 500, {"code": "INTERNAL_ERROR", "message": str(exc)}, {}
            self._respond(status, payload, {**self._cors_headers(), **headers})
            return

        self._respond(404, {"code": "RESOURCE_NOT_FOUND", "message": f"未知路径 {parsed.path}"}, self._cors_headers())

    def _cors_headers(self) -> dict[str, str]:
        origin = self.headers.get("origin", "")
        headers = {
            "Access-Control-Allow-Methods": "GET, POST, PATCH, DELETE, OPTIONS",
            "Access-Control-Allow-Headers": "Content-Type, X-CSRF-Token",
        }
        if re.match(r"^http://(localhost|127\.0\.0\.1):\d+$", origin):
            headers["Access-Control-Allow-Origin"] = origin
            headers["Access-Control-Allow-Credentials"] = "true"
        return headers

    def _respond(self, status: int, payload: Any, headers: dict[str, str]) -> None:
        body = b""
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            for key, value in headers.items():
                self.send_header(key, value)
            if body:
                self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if body:
                self.wfile.write(body)
        except (BrokenPipeError, ConnectionAbortedError, ConnectionResetError):
            # 客户端已断开（例如超时取消），属正常现象，不打印堆栈
            log.debug("client disconnected before response was written")

    def log_message(self, fmt: str, *args: Any) -> None:  # 降噪
        log.debug("%s - %s", self.address_string(), fmt % args)


def serve(host: str = "127.0.0.1", port: int = 8011) -> None:
    store.init_db()
    stats = store.stats()
    log.info("ready http://%s:%s  assets=%s documents=%s chunks=%s", host, port, stats["assets"], stats["documents"], stats["chunks"])
    httpd = ThreadingHTTPServer((host, port), Handler)
    log.info("docs: POST /api/v1/retrieval/search  |  health: GET /api/v1/healthz")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()
