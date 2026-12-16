"""启动入口：python run.py [--host 127.0.0.1] [--port 8011]

零依赖（标准库 + numpy；PDF 解析优先 pypdf，其次 pdftotext 命令行）。
"""
from __future__ import annotations

import argparse
import logging
import sys

from agendo.server import serve


def main() -> int:
    parser = argparse.ArgumentParser(description="AgenDo RAG backend")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8011)
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )
    serve(args.host, args.port)
    return 0


if __name__ == "__main__":
    sys.exit(main())
