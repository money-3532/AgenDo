"""向量化。

默认 HashEmbedder：字符 n-gram 哈希到固定维度，零依赖、确定性、可离线跑通全链路。
生产替换为 HttpEmbedder（任何 OpenAI 兼容 /embeddings 端点，如 bge-m3、text-embedding-3），
只改环境变量 AGENDO_EMBED_PROVIDER=http 即可，其余代码不动。
"""
from __future__ import annotations

import hashlib
import json
import re
import urllib.error
import urllib.request

import numpy as np

from . import config

_CJK = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff]+")
_WORD = re.compile(r"[a-zA-Z0-9]+")
_PUNCT = re.compile(r"[^\w\u4e00-\u9fff]+")


def analyze(text: str) -> list[str]:
    """中文按 bigram、英文数字按词切分。BM25 与哈希向量共用同一套分词，保证口径一致。"""
    if not text:
        return []
    text = text.lower()
    tokens: list[str] = []
    for match in _CJK.finditer(text):
        run = match.group(0)
        if len(run) == 1:
            tokens.append(run)
        else:
            tokens.extend(run[i : i + 2] for i in range(len(run) - 1))
    tokens.extend(_WORD.findall(text))
    return tokens


def normalize_keywords(values) -> list[str]:
    return [str(v).strip() for v in values if str(v).strip()]


class HashEmbedder:
    name = "hash-bigram"

    def __init__(self, dim: int | None = None):
        self.dim = dim or config.EMBED_DIM

    def _bucket(self, token: str) -> tuple[int, float]:
        digest = hashlib.blake2b(token.encode("utf-8"), digest_size=8).digest()
        value = int.from_bytes(digest, "big")
        idx = value % self.dim
        sign = 1.0 if (value >> 63) & 1 else -1.0
        return idx, sign

    def embed_one(self, text: str) -> np.ndarray:
        vec = np.zeros(self.dim, dtype=np.float32)
        for token in analyze(text):
            idx, sign = self._bucket(token)
            vec[idx] += sign
        norm = float(np.linalg.norm(vec))
        if norm > 0:
            vec /= norm
        return vec

    def embed(self, texts: list[str]) -> np.ndarray:
        if not texts:
            return np.zeros((0, self.dim), dtype=np.float32)
        return np.vstack([self.embed_one(t) for t in texts])


class HttpEmbedder:
    """OpenAI 兼容端点：POST {base}/embeddings {"model": ..., "input": [...]}"""

    name = "http"

    def __init__(self) -> None:
        if not config.EMBED_BASE_URL:
            raise RuntimeError("AGENDO_EMBED_BASE_URL 未配置")
        self.dim = config.EMBED_DIM
        self._fallback = HashEmbedder()

    def embed(self, texts: list[str]) -> np.ndarray:
        if not texts:
            return np.zeros((0, self.dim), dtype=np.float32)
        payload = json.dumps({"model": config.EMBED_MODEL, "input": texts}).encode("utf-8")
        req = urllib.request.Request(
            f"{config.EMBED_BASE_URL}/embeddings",
            data=payload,
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {config.EMBED_API_KEY or 'none'}",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=60) as resp:
                body = json.loads(resp.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError) as exc:
            raise RuntimeError(f"embedding 服务不可用：{exc}") from exc
        vectors = [item["embedding"] for item in body["data"]]
        matrix = np.asarray(vectors, dtype=np.float32)
        self.dim = matrix.shape[1]
        norms = np.linalg.norm(matrix, axis=1, keepdims=True)
        norms[norms == 0] = 1.0
        return matrix / norms

    def embed_one(self, text: str) -> np.ndarray:
        return self.embed([text])[0]


_embedder = None


def get_embedder():
    global _embedder
    if _embedder is None:
        _embedder = HttpEmbedder() if config.EMBED_PROVIDER == "http" else HashEmbedder()
    return _embedder


def cosine_matrix(query: np.ndarray, matrix: np.ndarray) -> np.ndarray:
    if matrix.size == 0:
        return np.zeros((0,), dtype=np.float32)
    return matrix @ query.astype(np.float32)
