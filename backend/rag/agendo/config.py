"""集中配置：所有可调参数走环境变量，方便做检索调优实验。"""
from __future__ import annotations

import os
from pathlib import Path

from .localenv import load_env_file

BACKEND_DIR = Path(__file__).resolve().parent.parent
# 本地 .env（可选）：进程环境变量优先，其次 .env，最后是下面的默认值
load_env_file()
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
LLM_TIMEOUT = float(os.environ.get("AGENDO_LLM_TIMEOUT", "30"))
LLM_MAX_TOKENS = int(os.environ.get("AGENDO_LLM_MAX_TOKENS", "400"))
LLM_TEMPERATURE = float(os.environ.get("AGENDO_LLM_TEMPERATURE", "0.1"))
# 生成答案的"引用支持率"低于该值时回退抽取式，避免带引用的空话
LLM_MIN_SUPPORT = float(os.environ.get("AGENDO_LLM_MIN_SUPPORT", "0.6"))

# 检索结果 LLM 筛选：默认关闭，开启后在规则检索之后剔除版本/时段/角色等干扰项
LLM_FILTER = os.environ.get("AGENDO_LLM_FILTER", "0") not in ("0", "", "false", "False")
LLM_FILTER_POOL = int(os.environ.get("AGENDO_LLM_FILTER_POOL", "10"))

# 多轮对话：只保留最近若干条，避免 prompt 无限增长
HISTORY_MAX_MESSAGES = int(os.environ.get("AGENDO_HISTORY_MAX_MESSAGES", "8"))
HISTORY_MAX_CHARS = int(os.environ.get("AGENDO_HISTORY_MAX_CHARS", "4000"))

# 检索查询扩展：规则召回较弱时，让 LLM 补充同义/相关检索词再召回一次。
# auto = 已配置 LLM 且未启用 HTTP 向量时启用；1 = 强制启用；0 = 关闭
QUERY_EXPANSION = os.environ.get("AGENDO_QUERY_EXPANSION", "auto").strip().lower()
QUERY_EXPANSION_LIMIT = int(os.environ.get("AGENDO_QUERY_EXPANSION_LIMIT", "2"))
QUERY_EXPANSION_TRIGGER = float(os.environ.get("AGENDO_QUERY_EXPANSION_TRIGGER", "0.45"))
QUERY_EXPANSION_TIMEOUT = float(os.environ.get("AGENDO_QUERY_EXPANSION_TIMEOUT", "6"))

# 选定/暂存文件问答时，答案最多带多少个原文块、多少字符作为证据
ASK_EVIDENCE_CHUNKS = int(os.environ.get("AGENDO_ASK_EVIDENCE_CHUNKS", "8"))
ASK_EVIDENCE_CHARS = int(os.environ.get("AGENDO_ASK_EVIDENCE_CHARS", "6000"))

# Agent 检索结果附带上下文：前 N 个命中文件各补若干原文块，避免只看一段就回答/对比
AGENT_EVIDENCE_HITS = int(os.environ.get("AGENDO_AGENT_EVIDENCE_HITS", "3"))
AGENT_EVIDENCE_CHUNKS = int(os.environ.get("AGENDO_AGENT_EVIDENCE_CHUNKS", "4"))
AGENT_EVIDENCE_CHARS = int(os.environ.get("AGENDO_AGENT_EVIDENCE_CHARS", "2400"))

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
