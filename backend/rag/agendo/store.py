"""SQLite 存储层：账号 / 会话 / 上传 / 文件（asset）/ 文档 / 分块 / 向量。

只依赖标准库。表结构与接口文档的 DTO 一一对应，换 Postgres 时把 SQL 换掉即可。
"""
from __future__ import annotations

import json
import sqlite3
import time
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from typing import Any, Iterable

from . import config

SCHEMA = """
create table if not exists accounts (
  id            text primary key,
  username      text not null unique,
  display_name  text not null
);

create table if not exists sessions (
  token       text primary key,
  account_id  text not null references accounts(id),
  csrf        text not null,
  created_at  text not null
);

create table if not exists uploads (
  id          text primary key,
  account_id  text not null,
  file_name   text not null,
  media_type  text not null,
  size_bytes  integer not null,
  sha256      text not null,
  path        text not null,
  created_at  text not null,
  expires_at  text not null
);

create table if not exists assets (
  id           integer primary key autoincrement,
  account_id   text not null,
  file_name    text not null,
  media_type   text not null,
  size_bytes   integer not null,
  display_name text not null,
  purpose      text,
  keywords     text not null default '[]',
  in_library   integer not null default 1,
  sha256       text not null,
  storage_path text not null,
  revision     integer not null default 1,
  uploaded_at  text not null,
  deleted_at   text
);

create table if not exists documents (
  id          integer primary key autoincrement,
  asset_id    integer not null references assets(id),
  revision    integer not null,
  parser      text not null,
  page_count  integer not null default 0,
  char_count  integer not null default 0,
  status      text not null,
  error_code  text,
  parsed_at   text
);

create table if not exists pages (
  document_id integer not null references documents(id),
  page_no     integer not null,
  text        text not null,
  primary key (document_id, page_no)
);

create table if not exists chunks (
  id           integer primary key autoincrement,
  document_id  integer not null references documents(id),
  asset_id     integer not null references assets(id),
  account_id   text not null,
  ordinal      integer not null,
  kind         text not null default 'text',
  page_from    integer not null default 1,
  page_to      integer not null default 1,
  heading_path text,
  text         text not null,
  char_count   integer not null default 0
);

create table if not exists vectors (
  chunk_id integer primary key references chunks(id) on delete cascade,
  dim      integer not null,
  vec      blob not null
);

create index if not exists idx_assets_account on assets(account_id, deleted_at);
create index if not exists idx_chunks_asset on chunks(asset_id);
create index if not exists idx_chunks_account on chunks(account_id);
create index if not exists idx_documents_asset on documents(asset_id);
"""


def now_iso() -> str:
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


@contextmanager
def connect():
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(config.DB_PATH, timeout=30)
    conn.row_factory = sqlite3.Row
    conn.execute("pragma journal_mode=wal")
    conn.execute("pragma foreign_keys=on")
    try:
        yield conn
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def init_db() -> None:
    config.DATA_DIR.mkdir(parents=True, exist_ok=True)
    config.BLOB_DIR.mkdir(parents=True, exist_ok=True)
    config.TMP_DIR.mkdir(parents=True, exist_ok=True)
    with connect() as conn:
        conn.executescript(SCHEMA)


def row_to_dict(row: sqlite3.Row | None) -> dict[str, Any] | None:
    if row is None:
        return None
    data = dict(row)
    if "keywords" in data and isinstance(data["keywords"], str):
        try:
            data["keywords"] = json.loads(data["keywords"])
        except json.JSONDecodeError:
            data["keywords"] = []
    return data


# ---------------------------------------------------------------- accounts

def ensure_account(username: str, display_name: str | None = None) -> str:
    account_id = f"acc-{username}"
    with connect() as conn:
        row = conn.execute("select id from accounts where username = ?", (username,)).fetchone()
        if row:
            return row["id"]
        conn.execute(
            "insert into accounts (id, username, display_name) values (?, ?, ?)",
            (account_id, username, display_name or username),
        )
    return account_id


def get_account_by_username(username: str) -> dict[str, Any] | None:
    with connect() as conn:
        return row_to_dict(
            conn.execute("select * from accounts where username = ?", (username,)).fetchone()
        )


# ---------------------------------------------------------------- sessions

def create_session(account_id: str) -> dict[str, str]:
    token = uuid.uuid4().hex
    csrf = uuid.uuid4().hex
    with connect() as conn:
        conn.execute(
            "insert into sessions (token, account_id, csrf, created_at) values (?, ?, ?, ?)",
            (token, account_id, csrf, now_iso()),
        )
    return {"token": token, "csrf": csrf}


def resolve_session(token: str | None) -> dict[str, Any] | None:
    if not token:
        return None
    with connect() as conn:
        row = conn.execute(
            """select s.token, s.csrf, a.id as account_id, a.username, a.display_name
                 from sessions s join accounts a on a.id = s.account_id
                where s.token = ?""",
            (token,),
        ).fetchone()
    return dict(row) if row else None


# ---------------------------------------------------------------- uploads

def save_upload(account_id: str, file_name: str, media_type: str, data: bytes) -> dict[str, Any]:
    import hashlib

    digest = hashlib.sha256(data).hexdigest()
    upload_id = str(uuid.uuid4())
    ext = "." + file_name.rsplit(".", 1)[-1].lower() if "." in file_name else ".bin"
    path = config.TMP_DIR / f"{upload_id}{ext}"
    path.write_bytes(data)
    expires = datetime.fromtimestamp(time.time() + config.UPLOAD_TTL_SECONDS).astimezone().isoformat(
        timespec="seconds"
    )
    with connect() as conn:
        conn.execute(
            """insert into uploads (id, account_id, file_name, media_type, size_bytes,
                                    sha256, path, created_at, expires_at)
               values (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            (upload_id, account_id, file_name, media_type, len(data), digest, str(path), now_iso(), expires),
        )
    return {
        "id": upload_id,
        "fileName": file_name,
        "mediaType": media_type,
        "sizeBytes": len(data),
        "expiresAt": expires,
    }


def pop_upload(account_id: str, upload_id: str) -> dict[str, Any] | None:
    with connect() as conn:
        row = conn.execute(
            "select * from uploads where id = ? and account_id = ?", (upload_id, account_id)
        ).fetchone()
        if row:
            conn.execute("delete from uploads where id = ?", (upload_id,))
    return row_to_dict(row)


def get_upload(account_id: str, upload_id: str) -> dict[str, Any] | None:
    """只读暂存文件（不消费），供"仅分析这一轮附件"使用。"""
    with connect() as conn:
        row = conn.execute(
            "select * from uploads where id = ? and account_id = ?", (upload_id, account_id)
        ).fetchone()
    data = row_to_dict(row)
    if not data:
        return None
    try:
        if datetime.fromisoformat(data["expires_at"]) < datetime.now(timezone.utc):
            return None
    except (KeyError, TypeError, ValueError):
        pass
    return data


# ---------------------------------------------------------------- assets

def create_asset(
    account_id: str,
    *,
    file_name: str,
    media_type: str,
    size_bytes: int,
    sha256: str,
    storage_path: str,
    display_name: str | None = None,
    purpose: str | None = None,
    keywords: Iterable[str] = (),
    in_library: bool = True,
) -> dict[str, Any]:
    with connect() as conn:
        cur = conn.execute(
            """insert into assets (account_id, file_name, media_type, size_bytes, display_name,
                                   purpose, keywords, in_library, sha256, storage_path,
                                   revision, uploaded_at)
               values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)""",
            (
                account_id,
                file_name,
                media_type,
                size_bytes,
                display_name or file_name,
                purpose,
                json.dumps(list(keywords), ensure_ascii=False),
                1 if in_library else 0,
                sha256,
                storage_path,
                now_iso(),
            ),
        )
        asset_id = cur.lastrowid
    return get_asset(account_id, asset_id)  # type: ignore[return-value]


def get_asset(account_id: str, asset_id: int, include_deleted: bool = False) -> dict[str, Any] | None:
    sql = "select * from assets where id = ? and account_id = ?"
    if not include_deleted:
        sql += " and deleted_at is null"
    with connect() as conn:
        return row_to_dict(conn.execute(sql, (asset_id, account_id)).fetchone())


def find_asset_by_hash(account_id: str, sha256: str) -> dict[str, Any] | None:
    """同一账号重复上传同一文件时复用已有记录（内容寻址去重）。"""
    with connect() as conn:
        row = conn.execute(
            "select * from assets where account_id = ? and sha256 = ? and deleted_at is null order by id limit 1",
            (account_id, sha256),
        ).fetchone()
    return row_to_dict(row)


def list_assets(
    account_id: str,
    *,
    in_library: bool | None = None,
    q: str | None = None,
) -> list[dict[str, Any]]:
    sql = "select * from assets where account_id = ? and deleted_at is null"
    args: list[Any] = [account_id]
    if in_library is not None:
        sql += " and in_library = ?"
        args.append(1 if in_library else 0)
    sql += " order by id desc"
    with connect() as conn:
        rows = [row_to_dict(r) for r in conn.execute(sql, args).fetchall()]
    if q:
        needle = q.strip().lower()
        rows = [
            r
            for r in rows
            if needle in (r["display_name"] or "").lower()
            or needle in (r["purpose"] or "").lower()
            or any(needle in k.lower() for k in r["keywords"])
        ]
    return rows  # type: ignore[return-value]


def update_asset(account_id: str, asset_id: int, patch: dict[str, Any]) -> dict[str, Any] | None:
    asset = get_asset(account_id, asset_id)
    if not asset:
        return None
    fields: dict[str, Any] = {}
    if "displayName" in patch and patch["displayName"] is not None:
        fields["display_name"] = str(patch["displayName"])[:255]
    if "purpose" in patch:
        fields["purpose"] = patch["purpose"]
    if "keywords" in patch and patch["keywords"] is not None:
        fields["keywords"] = json.dumps(list(patch["keywords"])[:12], ensure_ascii=False)
    if "inLibrary" in patch and patch["inLibrary"] is not None:
        fields["in_library"] = 1 if patch["inLibrary"] else 0
    if not fields:
        return asset
    fields["revision"] = asset["revision"] + 1
    assignments = ", ".join(f"{k} = ?" for k in fields)
    with connect() as conn:
        conn.execute(
            f"update assets set {assignments} where id = ? and account_id = ?",
            (*fields.values(), asset_id, account_id),
        )
    return get_asset(account_id, asset_id)


def soft_delete_asset(account_id: str, asset_id: int) -> bool:
    with connect() as conn:
        cur = conn.execute(
            "update assets set deleted_at = ? where id = ? and account_id = ? and deleted_at is null",
            (now_iso(), asset_id, account_id),
        )
        return cur.rowcount > 0


def purge_index(asset_id: int) -> None:
    """删除某文件的全部向量与分块（软删/永久删除/重建索引时调用）。"""
    with connect() as conn:
        conn.execute(
            "delete from vectors where chunk_id in (select id from chunks where asset_id = ?)", (asset_id,)
        )
        conn.execute("delete from chunks where asset_id = ?", (asset_id,))


# ---------------------------------------------------------------- documents & chunks

def start_document(asset_id: int, revision: int, parser: str) -> int:
    with connect() as conn:
        # 先删子表再删父表，否则触发外键约束
        conn.execute("delete from vectors where chunk_id in (select id from chunks where asset_id = ?)", (asset_id,))
        conn.execute("delete from chunks where asset_id = ?", (asset_id,))
        conn.execute("delete from pages where document_id in (select id from documents where asset_id = ?)", (asset_id,))
        conn.execute("delete from documents where asset_id = ?", (asset_id,))
        cur = conn.execute(
            """insert into documents (asset_id, revision, parser, status)
               values (?, ?, ?, 'PARSING')""",
            (asset_id, revision, parser),
        )
        return int(cur.lastrowid)


def finish_document(
    document_id: int,
    *,
    pages: list[tuple[int, str]],
    status: str = "READY",
    error_code: str | None = None,
    parser: str | None = None,
) -> None:
    char_count = sum(len(text) for _, text in pages)
    with connect() as conn:
        conn.execute("delete from pages where document_id = ?", (document_id,))
        conn.executemany(
            "insert into pages (document_id, page_no, text) values (?, ?, ?)",
            [(document_id, page_no, text) for page_no, text in pages],
        )
        conn.execute(
            """update documents set status = ?, page_count = ?, char_count = ?,
                                    error_code = ?, parser = coalesce(?, parser),
                                    parsed_at = ? where id = ?""",
            (status, len(pages), char_count, error_code, parser, now_iso(), document_id),
        )


def insert_chunks(
    account_id: str,
    asset_id: int,
    document_id: int,
    chunks: list[dict[str, Any]],
    vectors: list[Any],
) -> int:
    with connect() as conn:
        for ordinal, (chunk, vec) in enumerate(zip(chunks, vectors)):
            cur = conn.execute(
                """insert into chunks (document_id, asset_id, account_id, ordinal, kind,
                                       page_from, page_to, heading_path, text, char_count)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    document_id,
                    asset_id,
                    account_id,
                    ordinal,
                    chunk.get("kind", "text"),
                    chunk.get("page_from", 1),
                    chunk.get("page_to", 1),
                    chunk.get("heading_path"),
                    chunk["text"],
                    len(chunk["text"]),
                ),
            )
            conn.execute(
                "insert into vectors (chunk_id, dim, vec) values (?, ?, ?)",
                (cur.lastrowid, len(vec), vec.astype("float32").tobytes()),
            )
    return len(chunks)


def get_document(asset_id: int) -> dict[str, Any] | None:
    with connect() as conn:
        row = conn.execute(
            "select * from documents where asset_id = ? order by id desc limit 1", (asset_id,)
        ).fetchone()
    return row_to_dict(row)


def list_chunks(account_id: str, asset_id: int) -> list[dict[str, Any]]:
    with connect() as conn:
        rows = conn.execute(
            """select c.*, d.status as doc_status from chunks c
                 join documents d on d.id = c.document_id
                where c.account_id = ? and c.asset_id = ? order by c.ordinal""",
            (account_id, asset_id),
        ).fetchall()
    return [row_to_dict(r) for r in rows]  # type: ignore[misc]


def load_index(account_id: str, asset_ids: list[int] | None = None) -> list[dict[str, Any]]:
    """取出该账号可检索分块；asset_ids 非空时只取这些文件（可含未入库的选中文件）。"""
    sql = """select c.id, c.asset_id, c.kind, c.text, c.heading_path, c.page_from, c.page_to,
                      a.display_name, a.file_name, a.purpose, a.keywords, v.vec
                 from chunks c
                 join assets a on a.id = c.asset_id
                 join documents d on d.id = c.document_id
                 join vectors v on v.chunk_id = c.id
                where c.account_id = ? and a.deleted_at is null and d.status = 'READY'"""
    args: list[Any] = [account_id]
    if asset_ids is None:
        sql += " and a.in_library = 1"
    else:
        if not asset_ids:
            return []
        marks = ",".join("?" for _ in asset_ids)
        sql += f" and a.id in ({marks})"
        args.extend(int(asset_id) for asset_id in asset_ids)
    with connect() as conn:
        rows = conn.execute(sql, args).fetchall()
    out = []
    for r in rows:
        item = dict(r)
        item["keywords"] = json.loads(item["keywords"]) if item.get("keywords") else []
        out.append(item)
    return out


def stats() -> dict[str, int]:
    with connect() as conn:
        return {
            "assets": conn.execute("select count(*) c from assets where deleted_at is null").fetchone()["c"],
            "documents": conn.execute("select count(*) c from documents").fetchone()["c"],
            "chunks": conn.execute("select count(*) c from chunks").fetchone()["c"],
        }
