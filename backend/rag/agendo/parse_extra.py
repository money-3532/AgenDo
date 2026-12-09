"""多格式解析：PPTX / XLSX / HTML / CSV / Markdown 表格。

与 parse.py 的分工：这里只管"把结构还原成带页码的纯文本"，
页码语义按格式取最自然的单位——
  PPTX  一页 = 一张幻灯片（引用能落到"第 3 页"）
  XLSX  一页 = 一个工作表，表格按行展开，保留表头
  HTML  一页 = 整篇
  CSV   一页 = 整表

全部只用标准库（zipfile + re + html），不引入第三方依赖。
"""
from __future__ import annotations

import csv
import html
import io
import re
import zipfile
from pathlib import Path

SUFFIXES = (".pptx", ".xlsx", ".html", ".htm", ".csv")

_A_T = re.compile(r"<a:t[^>]*>(.*?)</a:t>", re.S)
_P = re.compile(r"</a:p>")
_W_P = re.compile(r"</w:p>")
_W_T = re.compile(r"<w:t[^>]*>(.*?)</w:t>", re.S)
_TAG = re.compile(r"<[^>]+>")
_CELL = re.compile(r'<c r="([A-Z]+)(\d+)"([^>]*)>(.*?)</c>', re.S)
_V = re.compile(r"<v>(.*?)</v>", re.S)
_IS_T = re.compile(r"<is>.*?<t[^>]*>(.*?)</t>", re.S)


class ParseExtraError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def parse_extra(path: Path) -> tuple[list[tuple[int, str]], str]:
    suffix = path.suffix.lower()
    if suffix == ".pptx":
        return _parse_pptx(path)
    if suffix == ".xlsx":
        return _parse_xlsx(path)
    if suffix in (".html", ".htm"):
        return _parse_html(path)
    if suffix == ".csv":
        return _parse_csv(path)
    raise ParseExtraError("UNSUPPORTED_FILE_TYPE", f"不支持的格式：{suffix}")


def _natural_key(name: str) -> list:
    return [int(part) if part.isdigit() else part for part in re.split(r"(\d+)", name)]


def _parse_pptx(path: Path) -> tuple[list[tuple[int, str]], str]:
    try:
        with zipfile.ZipFile(path) as zf:
            slides = sorted(
                (n for n in zf.namelist() if re.match(r"^ppt/slides/slide\d+\.xml$", n)),
                key=_natural_key,
            )
            if not slides:
                raise ParseExtraError("PARSE_FAILED", "PPTX 中没有幻灯片")
            pages: list[tuple[int, str]] = []
            for index, name in enumerate(slides, start=1):
                xml = zf.read(name).decode("utf-8", errors="replace")
                paragraphs = []
                for block in _P.split(xml):
                    texts = _A_T.findall(block)
                    if texts:
                        paragraphs.append(html.unescape("".join(texts)).strip())
                text = "\n".join(p for p in paragraphs if p)
                if text:
                    pages.append((index, text))
    except zipfile.BadZipFile as exc:
        raise ParseExtraError("PARSE_FAILED", f"不是有效的 PPTX：{exc}") from exc
    if not pages:
        raise ParseExtraError("PARSE_FAILED", "PPTX 中没有可提取文本")
    return pages, "pptx-lite"


def _col_index(letters: str) -> int:
    value = 0
    for ch in letters:
        value = value * 26 + (ord(ch) - ord("A") + 1)
    return value - 1


def _parse_xlsx(path: Path) -> tuple[list[tuple[int, str]], str]:
    try:
        with zipfile.ZipFile(path) as zf:
            names = zf.namelist()
            shared: list[str] = []
            if "xl/sharedStrings.xml" in names:
                xml = zf.read("xl/sharedStrings.xml").decode("utf-8", errors="replace")
                shared = [html.unescape(re.sub(r"<[^>]+>", "", si)) for si in re.findall(r"<si>(.*?)</si>", xml, re.S)]

            sheets = sorted(
                (n for n in names if re.match(r"^xl/worksheets/sheet\d+\.xml$", n)),
                key=_natural_key,
            )
            if not sheets:
                raise ParseExtraError("PARSE_FAILED", "XLSX 中没有工作表")

            pages: list[tuple[int, str]] = []
            for index, name in enumerate(sheets, start=1):
                xml = zf.read(name).decode("utf-8", errors="replace")
                lines = [f"工作表 {index}"]
                for row_xml in re.findall(r"<row[^>]*>(.*?)</row>", xml, re.S):
                    cells: dict[int, str] = {}
                    for col, _row, attrs, inner in _CELL.findall(row_xml):
                        if 't="s"' in attrs:
                            match = _V.search(inner)
                            if match and match.group(1).isdigit():
                                idx = int(match.group(1))
                                cells[_col_index(col)] = shared[idx] if idx < len(shared) else ""
                        elif 't="inlineStr"' in attrs:
                            match = _IS_T.search(inner)
                            if match:
                                cells[_col_index(col)] = html.unescape(match.group(1))
                        else:
                            match = _V.search(inner)
                            if match:
                                cells[_col_index(col)] = html.unescape(match.group(1))
                    if not cells:
                        continue
                    width = max(cells) + 1
                    values = [cells.get(i, "") for i in range(width)]
                    line = " | ".join(v for v in values).strip(" |")
                    if line:
                        lines.append(line)
                text = "\n".join(lines).strip()
                if text:
                    pages.append((index, text))
    except zipfile.BadZipFile as exc:
        raise ParseExtraError("PARSE_FAILED", f"不是有效的 XLSX：{exc}") from exc
    if not pages:
        raise ParseExtraError("PARSE_FAILED", "XLSX 中没有可提取文本")
    return pages, "xlsx-lite"


def _parse_html(path: Path) -> tuple[list[tuple[int, str]], str]:
    raw = path.read_bytes().decode("utf-8", errors="replace")
    raw = re.sub(r"(?is)<(script|style)[^>]*>.*?</\1>", " ", raw)
    raw = re.sub(r"(?i)<br\s*/?>|</(p|div|li|h[1-6]|tr)>", "\n", raw)
    text = html.unescape(_TAG.sub(" ", raw))
    lines = [re.sub(r"[ \t]+", " ", line).strip() for line in text.splitlines()]
    text = "\n".join(line for line in lines if line)
    if not text.strip():
        raise ParseExtraError("PARSE_FAILED", "HTML 中没有可提取文本")
    return [(1, text)], "html-lite"


def _parse_csv(path: Path) -> tuple[list[tuple[int, str]], str]:
    raw = path.read_bytes().decode("utf-8-sig", errors="replace")
    rows = list(csv.reader(io.StringIO(raw)))
    lines = [" | ".join(cell.strip() for cell in row) for row in rows if any(cell.strip() for cell in row)]
    if not lines:
        raise ParseExtraError("PARSE_FAILED", "CSV 为空")
    return [(1, "\n".join(lines))], "csv-lite"
