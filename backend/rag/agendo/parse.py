"""文件解析：把文件变成 [(page_no, text)]。

解析器按优先级自动挑选：
1. pypdf（pip 安装，纯 Python，跨平台）—— 推荐
2. pdftotext（poppler 命令行，存在则用，适合本地开发）
不支持的格式返回 ParseError，接口层转成 422 PARSE_FAILED / 415 UNSUPPORTED_FILE_TYPE。
"""
from __future__ import annotations

import html
import re
import shutil
import subprocess
import zipfile
from pathlib import Path

from . import parse_extra

SUPPORTED = {
    ".pdf": "application/pdf",
    ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    ".txt": "text/plain",
    ".md": "text/markdown",
    ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    ".html": "text/html",
    ".htm": "text/html",
    ".csv": "text/csv",
}


class ParseError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def parse_file(path: str | Path, media_type: str | None = None) -> tuple[list[tuple[int, str]], str]:
    path = Path(path)
    suffix = path.suffix.lower()
    if suffix not in SUPPORTED:
        raise ParseError("UNSUPPORTED_FILE_TYPE", f"不支持的格式：{suffix or '(无扩展名)'}")
    if suffix in parse_extra.SUFFIXES:
        try:
            pages, parser = parse_extra.parse_extra(path)
        except parse_extra.ParseExtraError as exc:
            raise ParseError(exc.code, str(exc)) from exc
    elif suffix == ".pdf":
        pages, parser = _parse_pdf(path)
    elif suffix == ".docx":
        pages, parser = _parse_docx(path)
    else:
        pages, parser = _parse_text(path), "plain"
    pages = [(no, _clean(text)) for no, text in pages]
    pages = [(no, text) for no, text in pages if text.strip()]
    if not pages:
        raise ParseError("PARSE_FAILED", "没有解析出任何文本（可能是扫描件或加密文件）")
    return pages, parser


def _clean(text: str) -> str:
    text = text.replace("\u00a0", " ").replace("\u3000", " ").replace("\r\n", "\n").replace("\r", "\n")
    lines = [re.sub(r"[ \t]+$", "", line) for line in text.split("\n")]
    # 折叠 3 个以上连续空行
    out: list[str] = []
    blank = 0
    for line in lines:
        if line.strip():
            blank = 0
            out.append(line)
        else:
            blank += 1
            if blank <= 1:
                out.append("")
    return "\n".join(out).strip()


def _parse_pdf(path: Path) -> tuple[list[tuple[int, str]], str]:
    try:
        from pypdf import PdfReader  # type: ignore
    except ImportError:
        PdfReader = None  # type: ignore[assignment]

    if PdfReader is not None:
        try:
            reader = PdfReader(str(path))
            pages = [(i + 1, page.extract_text() or "") for i, page in enumerate(reader.pages)]
            if any(text.strip() for _, text in pages):
                return pages, "pypdf"
        except Exception:
            pass  # 落到 pdftotext

    exe = shutil.which("pdftotext")
    if exe:
        proc = subprocess.run(
            [exe, "-layout", "-enc", "UTF-8", str(path), "-"],
            capture_output=True,
            timeout=120,
        )
        if proc.returncode == 0:
            raw = proc.stdout.decode("utf-8", errors="replace")
            return [(i + 1, part) for i, part in enumerate(raw.split("\f")) if part.strip()], "pdftotext"

    raise ParseError("PARSE_FAILED", "缺少 PDF 解析器：请安装 pypdf 或 pdftotext")


_W_P = re.compile(r"</w:p>")
_W_T = re.compile(r"<w:t[^>]*>(.*?)</w:t>", re.S)


def _parse_docx(path: Path) -> tuple[list[tuple[int, str]], str]:
    try:
        with zipfile.ZipFile(path) as zf:
            xml = zf.read("word/document.xml").decode("utf-8", errors="replace")
    except (KeyError, zipfile.BadZipFile) as exc:
        raise ParseError("PARSE_FAILED", f"不是有效的 DOCX：{exc}") from exc

    paragraphs = []
    for block in _W_P.split(xml):
        texts = _W_T.findall(block)
        if texts:
            paragraphs.append(html.unescape("".join(texts)))
    text = "\n\n".join(p.strip() for p in paragraphs if p.strip())
    return [(1, text)], "python-docx-lite"


def _parse_text(path: Path) -> list[tuple[int, str]]:
    raw = path.read_bytes().decode("utf-8", errors="replace")
    parts = raw.split("\f")
    return [(i + 1, part) for i, part in enumerate(parts)]
