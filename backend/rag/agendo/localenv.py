"""轻量 .env 加载（无第三方依赖）。

优先级：进程环境变量 > .env 文件 > 代码默认值。
文件位置默认是 backend/rag/.env，可用 AGENDO_ENV_FILE 指向别处。
"""
from __future__ import annotations

import os
import re
from pathlib import Path
from typing import MutableMapping

DEFAULT_ENV_FILE = Path(__file__).resolve().parent.parent / ".env"
_KEY_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")


def load_env_file(
    path: Path | str | None = None,
    environ: MutableMapping[str, str] | None = None,
) -> dict[str, str]:
    """把 KEY=VALUE 写进 environ（默认 os.environ），已存在的变量不覆盖。"""
    target = Path(path) if path else Path(os.environ.get("AGENDO_ENV_FILE") or DEFAULT_ENV_FILE)
    env = environ if environ is not None else os.environ
    loaded: dict[str, str] = {}
    if not target.is_file():
        return loaded
    for raw_line in target.read_text(encoding="utf-8-sig").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[len("export ") :].lstrip()
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        value = value.strip()
        if not _KEY_RE.match(key):
            continue
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            quote, value = value[0], value[1:-1]
            if quote == '"':
                value = value.replace('\\"', '"').replace("\\n", "\n")
        if key not in env:
            env[key] = value
            loaded[key] = value
    return loaded
