"""集中配置：所有可调参数走环境变量，方便做检索调优实验。"""
from __future__ import annotations

import os
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parent.parent
DATA_DIR = Path(os.environ.get("AGENDO_DATA", BACKEND_DIR / "data"))
BLOB_DIR = DATA_DIR / "blobs"
DB_PATH = DATA_DIR / "agendo.db"
TMP_DIR = DATA_DIR / "tmp"

# 上传限制（对齐《AgenDO 后端接口文档》§5.2）
MAX_UPLOAD_BYTES = int(os.environ.get("AGENDO_MAX_UPLOAD_BYTES", 10 * 1024 * 1024))
UPLOAD_TTL_SECONDS = int(os.environ.get("AGENDO_UPLOAD_TTL", 24 * 3600))

# 切块
CHUNK_TARGET_CHARS = int(os.environ.get("AGENDO_CHUNK_TARGET", 300))
CHUNK_MIN_CHARS = int(os.environ.get("AGENDO_CHUNK_MIN", 12))

# 向量：默认 hash（零依赖，开箱即用）；生产换 http（bge-m3 等 OpenAI 兼容端点）
EMBED_PROVIDER = os.environ.get("AGENDO_EMBED_PROVIDER", "hash")  # hash | http
EMBED_DIM = int(os.environ.get("AGENDO_EMBED_DIM", 512))
EMBED_BASE_URL = os.environ.get("AGENDO_EMBED_BASE_URL", "").rstrip("/")
EMBED_MODEL = os.environ.get("AGENDO_EMBED_MODEL", "bge-m3")
EMBED_API_KEY = os.environ.get("AGENDO_EMBED_API_KEY", "")

# 回答生成：默认抽取式（无幻觉）；配置后走 OpenAI 兼容 /chat/completions
LLM_BASE_URL = os.environ.get("AGENDO_LLM_BASE_URL", "").rstrip("/")
LLM_MODEL = os.environ.get("AGENDO_LLM_MODEL", "deepseek-chat")
LLM_API_KEY = os.environ.get("AGENDO_LLM_API_KEY", "")

# 混合检索权重（可用请求体覆盖，便于扫参）
# lex 词法 / vec 向量 / meta 元数据 / cov 查询词在块内的覆盖率
W_LEX = float(os.environ.get("AGENDO_W_LEX", "0.45"))
W_VEC = float(os.environ.get("AGENDO_W_VEC", "0.10"))
W_META = float(os.environ.get("AGENDO_W_META", "0.30"))
W_COV = float(os.environ.get("AGENDO_W_COV", "0.15"))

# 低于该分数视为"没有相关内容"
MIN_SCORE = float(os.environ.get("AGENDO_MIN_SCORE", "0.22"))

# 同名文件判定为"需要用户选择"的分数差比例
CHOICE_GAP_RATIO = float(os.environ.get("AGENDO_CHOICE_GAP", "0.20"))

DEFAULT_TOP_K = int(os.environ.get("AGENDO_TOP_K", "5"))

# 重排：默认关闭；开启后只改变顺序，不改变阈值判定
RERANK_ENABLED = os.environ.get("AGENDO_RERANK", "0") not in ("0", "", "false", "False")
RERANK_PROVIDER = os.environ.get("AGENDO_RERANK_PROVIDER", "heuristic")  # heuristic | http
RERANK_BASE_URL = os.environ.get("AGENDO_RERANK_BASE_URL", "").rstrip("/")
RERANK_MODEL = os.environ.get("AGENDO_RERANK_MODEL", "bge-reranker-v2-m3")
RERANK_POOL = int(os.environ.get("AGENDO_RERANK_POOL", "30"))
