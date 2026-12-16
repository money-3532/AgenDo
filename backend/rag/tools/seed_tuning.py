"""把 02-tuning 调优集导入成两个账号（A / B）的资料库。

用法：
    python tools/seed_tuning.py [--reset]

幂等：同一账号 + 同一 sha256 已存在则跳过。
"""
from __future__ import annotations

import argparse
import json
import shutil
import sys
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND_DIR))

from agendo import index, store  # noqa: E402


def find_tuning_dir() -> Path:
    import os

    env = os.environ.get("AGENDO_TUNING_DIR", "").strip()
    if env:
        candidate = Path(env)
        if (candidate / "library" / "manifest.json").exists():
            return candidate
    for parent in [BACKEND_DIR, *BACKEND_DIR.parents]:
        candidate = parent / "02-tuning"
        if (candidate / "library" / "manifest.json").exists():
            return candidate
    raise SystemExit("找不到 02-tuning 目录，请用 AGENDO_TUNING_DIR 指定")


def reset() -> None:
    from agendo import config

    for path in (config.DB_PATH,):
        if path.exists():
            path.unlink()
    if config.DATA_DIR.exists():
        shutil.rmtree(config.DATA_DIR, ignore_errors=True)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--reset", action="store_true", help="清空数据库后重新导入")
    args = parser.parse_args()

    if args.reset:
        reset()
    store.init_db()

    tuning = find_tuning_dir()
    manifest = json.loads((tuning / "library" / "manifest.json").read_text(encoding="utf-8"))
    print(f"tuning dir: {tuning}")

    for item in manifest:
        account_id = store.ensure_account(item["owner"], f"账号 {item['owner']}")
        existing = [
            a
            for a in store.list_assets(account_id)
            if a["sha256"] == item["sha256"]
        ]
        if existing:
            print(f"  skip {item['id']} (already imported)")
            continue

        pdf = tuning / "library" / item["path"]
        result = index.ingest_path(
            account_id,
            pdf,
            media_type=item["mimeType"],
            display_name=item["displayName"],
            purpose=item.get("purpose"),
            keywords=item.get("keywords") or [],
            in_library=item.get("ingestMode") == "library",
        )
        asset = result["asset"]
        print(
            f"  {item['id']} owner={item['owner']} asset={asset['id']} "
            f"status={result['status']} pages={result.get('pages')} chunks={result.get('chunks')}"
        )

    print("stats:", store.stats())
    return 0


if __name__ == "__main__":
    sys.exit(main())
