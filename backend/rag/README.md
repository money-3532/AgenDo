# AgenDo RAG 后端（垂直切片）

`backend/` 之前是空的，这里落地了一条**能跑通、可评测**的 RAG 链路：

```
上传 → 解析 → 切块 → 向量化 → SQLite 索引
                                   ↓
             查询 → 元数据过滤 + BM25 + 向量 → 融合 → 阈值 → 带引用回答
```

目标不是"功能全"，而是**先把检索跑准**：用仓库外的 `02-tuning` 调优集做验收，8/8 通过、跨账号零泄露。
文件管理里的"写操作"（移动/改名/合并）留给下一步，见文末。

---

## 1. 一分钟跑起来

```bash
cd backend/rag
python -m pip install numpy pypdf        # 只有这两个可选依赖
export AGENDO_TUNING_DIR=/path/to/rag-tuning-v2   # 调优集不在包内时指向它
python tools/seed_tuning.py --reset      # 把调优集的 21 份 PDF 导入 A/B 两个账号
python run.py --port 8011                # 启动（随后另开终端）
python tools/run_tuning.py               # 22 道检索题；严格口径见 §16
python tools/smoke_test.py               # 上传→检索→回答→删除→隔离 全链路
```

开启 §5 的 LLM 变量并设置 `AGENDO_LLM_FILTER=1` 后，预期输出：

```
通过 22/22  通过率 100%  MRR 0.971  首位命中 10/10  误推荐 0  跨账号泄露 0
```

> 纯规则检索（不开 LLM 筛选）也能跑，但调优集 v2 的 `excludedAssetIds`
> （不得推荐同主题干扰项）与首位命中约束需要 LLM 判断，结果见 §16。

> 没有 `pdftotext` 也没关系：优先用 `pypdf`，其次退回命令行；两者都没有会在入库时返回
> `PARSE_FAILED` 并给出可读原因。

---

## 2. 目录结构

```
backend/
├── run.py                 # 启动入口
├── agendo/
│   ├── config.py          # 所有可调参数（权重、阈值、切块、rerank、embedding/LLM 地址）
│   ├── store.py           # SQLite：accounts/sessions/uploads/assets/documents/pages/chunks/vectors
│   ├── parse.py           # 分发解析：PDF/DOCX/TXT/MD + parse_extra 的多格式
│   ├── parse_extra.py     # PPTX / XLSX / HTML / CSV（标准库实现，页码=幻灯片/工作表）
│   ├── chunk.py           # 结构感知切块：标题/编号条款各自成块，页脚丢弃
│   ├── embed.py           # 分词 + HashEmbedder（默认）/ HttpEmbedder（bge-m3 等）
│   ├── index.py           # 入库管线：解析→切块→向量→落库，状态机 PARSING/READY/FAILED
│   ├── retrieve.py        # 混合检索：BM25 + 向量 + 元数据 + 覆盖率；阈值、实体校验、同名消歧
│   ├── rerank.py          # 重排：heuristic（零依赖）/ http（TEI、Cohere、bge-reranker）
│   ├── answer.py          # 抽取式回答（默认）/ LLM 回答（OpenAI 兼容）
│   └── server.py          # 标准库 HTTP，会话 Cookie + CSRF，接口对齐 v1 DTO
├── tools/
│   ├── seed_tuning.py     # 02-tuning 导入脚本
│   ├── run_tuning.py      # 02-tuning 指标：通过率 / MRR / 泄露，支持 --sweep 扫参
│   ├── make_eval_fixtures.py  # 生成独立语料（长文档/同名/近重复/PPTX/XLSX/HTML）
│   ├── eval_v2.py         # 验收集 v2：检索/消歧/页码/生成+引用/拒答/去重/隔离
│   ├── ab_report.py       # 两份 eval JSON 的 A/B 对比
│   ├── bench.py           # 延迟 p50/p95 + token 成本基准
│   └── data/eval_v2/      # 独立语料与用例（不覆盖 02-tuning）
└── data/                  # 运行时数据（已 gitignore）
```

数据落在 `backend/data/`（已 gitignore）；评测产物另外留档在 `tools/data/reports/`。

---

## 3. 为什么这样设计（三个关键决定）

### 3.1 混合检索，而不是纯向量

AgenDo 的文件有 `purpose` / `keywords` / `displayName` 三个人工字段，这在资料整理场景里是**最强信号**。
`02-tuning` 的 8 条检索题里，4 条实际考的是元数据：

| 题 | 问法 | 真正靠什么命中 |
|---|---|---|
| D-R01 | 「我想借录音笔」 | `purpose=借用录音笔`，且要压过同关键词的「选购指南」 |
| D-R03 | 「只看**秋季**展台值班」 | `purpose=秋季值班` |
| D-R07 | 「找到**只用于**参观指引的说明」 | `purpose=参观指引` |
| D-R08 | 「找用于**器材采购**的文件」 | `purpose=器材采购` |

所以打分是三段加权：

```python
score = w_lex * sat( BM25(q, chunk) )        # 词法：原文里真的有这些词
      + w_vec * cos( e(q), e(chunk) )        # 语义：换了说法也能命中
      + w_meta * field_recall(purpose/keywords/name, q)   # 元数据
```

`saturate(x) = x/(x+1)` 把 BM25 压到 0–1，**保证分数是绝对值**，这样才可以用统一阈值判断
"没有相关内容"（D-R04 / D-R05）。如果改成按名次归一化，无结果题就永远无法判空。

默认权重 `lex=0.40 / vec=0.10 / meta=0.50` 来自 `--sweep` 的扫描结果：元数据权重高，向量只做兜底。

### 3.2 切块保留"条款"边界

每份文件切成 `heading` + 若干 `clause`，引用能精确到「第 1 页 · 第 2 条」。
排名用**最高分块**；摘录/引用不用最高分块，而是先把问题里重复文件名的词去掉，
再选**最能覆盖剩余内容词的条款块**（`kind != heading`，覆盖相同取更长）——
否则问「2026 版手册闭馆时间」会引用到手册标题页，回答就变成
"根据《X》第 1 页：X"这种废话。

### 3.3 默认不生成，先证明检索

默认 `answer.py` 走抽取式：把命中的原文条款摘出来 + 引用。没有 LLM 也不会幻觉，
这样调检索时**不会被模型的话术掩盖**。配好 LLM 后同一个接口自动切换，失败回退抽取式。

---

## 4. 接口（对齐《AgenDO 后端接口文档》v1 的形状）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/v1/session` | `{username}` 登录，返回 `csrfToken`，种会话 Cookie |
| POST | `/api/v1/uploads` | multipart，字段名 `file`，≤10 MiB |
| POST | `/api/v1/assets` | `{uploadId, displayName, purpose, keywords, inLibrary}` → 建档并**同步入库** |
| GET | `/api/v1/assets` / `/api/v1/library` | 列表，支持 `?q=` |
| PATCH | `/api/v1/assets/{id}` | 改元数据（会自动重建索引，因为元数据参与打分） |
| DELETE | `/api/v1/assets/{id}` | 软删，**立即移出索引** |
| GET | `/api/v1/assets/{id}/document` | 解析状态、页数、分块数 |
| GET | `/api/v1/assets/{id}/chunks` | 分块正文（前端溯源高亮） |
| POST | `/api/v1/retrieval/search` | `{query, topK, weights?, minScore?, assetIds?, uploadId?}` |
| POST | `/api/v1/assistant/ask` | 同上，可带 `history`，返回 `answer + citations`；支持选定文件/暂存附件范围，见 §17 |
| GET | `/api/v1/healthz` | 状态与统计 |

写请求需要 `X-CSRF-Token`；`asset` / `document` / `chunk` 已按接口文档转成 camelCase DTO。

检索命中长这样（`breakdown` 是调参用的分项得分）：

```json
{
  "query": "摄影展什么时候截止报名？",
  "hits": [{
    "assetId": 1, "displayName": "摄影展报名通知", "score": 0.5977, "page": 1,
    "chunkId": 2, "excerpt": "1. 摄影展报名截止 2099-04-12 17:00。",
    "breakdown": {"lex": 0.447, "vec": 0.021, "meta": 0.129}
  }],
  "requiresChoice": false
}
```

问答返回：

```json
{
  "answer": "根据《摄影展报名通知》第 1 页：1. 摄影展报名截止 2099-04-12 17:00。 [1]",
  "citations": [{"assetId": 1, "displayName": "摄影展报名通知", "page": 1, "chunkId": 2, "score": 0.5977}],
  "confidence": "high",
  "generator": "extractive"
}
```

多轮追问在请求体里带 `history`（只收 `user`/`assistant`，最多 8 条）：

```json
{
  "query": "那 2024 版呢",
  "history": [
    {"role": "user", "content": "2026 版手册闭馆时间是几点"},
    {"role": "assistant", "content": "21:30 [1]"}
  ]
}
```

响应会多 `rewrittenQuery`（真正用于检索的独立查询）和 `historyUsed`。改写优先走 LLM，
未配置时用规则（年份/版本替换、指代词继承上一轮问题）；生成器为 `llm`，
模型失败或**引用支持率低于 `AGENDO_LLM_MIN_SUPPORT`（默认 0.6）**时回退 `extractive`。

---

## 5. 换成真模型（改环境变量，不改代码）

```bash
# 向量：任何 OpenAI 兼容 /embeddings 端点（bge-m3 / text-embedding-3 / Ollama）
export AGENDO_EMBED_PROVIDER=http
export AGENDO_EMBED_BASE_URL=http://127.0.0.1:11434/v1
export AGENDO_EMBED_MODEL=bge-m3
export AGENDO_EMBED_DIM=1024

# 生成：任何 OpenAI 兼容 /chat/completions
export AGENDO_LLM_BASE_URL=https://api.deepseek.com
export AGENDO_LLM_MODEL=deepseek-chat
export AGENDO_LLM_API_KEY=sk-xxx
export AGENDO_LLM_TIMEOUT=25            # 单次请求秒数；失败重试一次
export AGENDO_LLM_MIN_SUPPORT=0.6       # 引用支持率低于此值回退抽取式
export AGENDO_LLM_MAX_TOKENS=400
export AGENDO_LLM_TEMPERATURE=0.1
```

也可以把配置写进 `backend/rag/.env`，启动时自动加载，不必每次 export：

```bash
cp .env.example .env
# 编辑 .env，填入 AGENDO_LLM_API_KEY=...
```

优先级：**进程环境变量 > `.env` > 代码默认值**。`.env` 已加入 `.gitignore`，
`.env.example` 是占位模板，可以入库。换电脑时把 `.env` 一起拷过去即可直接调用；
不想随包携带密钥时就不拷 `.env`，在新机器上按 `.env.example` 重新填写。
也可用 `AGENDO_ENV_FILE=/path/to/other.env` 指定其他位置。

换 embedding 后必须重建索引（维度变了）：

```bash
python tools/seed_tuning.py --reset
```

第一件事应该是**用新模型重跑 `run_tuning.py`**：如果 bge-m3 反而让 D-R07 掉出前 5，
说明语义信号在稀释元数据信号，把 `AGENDO_W_META` 调高即可——这正是调优集存在的意义。

---

## 6. 接前端（只改一个文件）

前端现在全走 `src/api/index.js` 的 mock。新增一个 HTTP 适配层，保持函数签名不变：

```js
const BASE = import.meta.env.VITE_API_BASE ?? 'http://127.0.0.1:8011'
let csrf = sessionStorage.getItem('agendo_csrf') ?? ''

async function request(path, { method = 'GET', body, form } = {}) {
  const headers = form ? {} : { 'Content-Type': 'application/json' }
  if (method !== 'GET' && csrf) headers['X-CSRF-Token'] = csrf
  const res = await fetch(BASE + path, {
    method, credentials: 'include', headers,
    body: form ?? (body ? JSON.stringify(body) : undefined),
  })
  if (!res.ok) throw new Error((await res.json().catch(() => ({}))).message ?? res.status)
  return res.status === 204 ? null : res.json()
}

export async function login(username) {
  const data = await request('/api/v1/session', { method: 'POST', body: { username } })
  csrf = data.csrfToken
  sessionStorage.setItem('agendo_csrf', csrf)
  return data.user
}
export const searchLibrary = (query, opts = {}) =>
  request('/api/v1/retrieval/search', { method: 'POST', body: { query, ...opts } })
export const askLibrary = (query, opts = {}) =>
  request('/api/v1/assistant/ask', { method: 'POST', body: { query, ...opts } })
```

配套前端改动：
- 新增 `/library` 路由 + `LibraryView`（列表 + 上传 + 解析状态角标）；
- 顶栏搜索框调 `searchLibrary`，结果点开用 `page` 定位到原文；
- AI 浮窗挂到 `AppLayout`，消息渲染直接吃 `citations`（文件名 + 页码 chip）。

开发期跨域：后端已对 `http://localhost:*` / `http://127.0.0.1:*` 放开 CORS 并允许带 Cookie；
也可以在 `vite.config.js` 里配 `server.proxy` 把 `/api` 转发到 8011。

---

## 7. 这版**没有**做的（按优先级）

| 缺项 | 影响 | 下一步 |
|---|---|---|
| **写操作**（移动/改名/合并/批量整理） | 还只是"问答"，不能"整理" | 接 `operations` 计划/确认/撤销，动作表加 `ASSET_MOVE/RENAME/TAG_SET/MERGE` |
| **文件夹 / 标签** | 整理结果无处安放 | 加 `collection` / `tag` 表 + 资料库 facets |
| 权限与配额 | 只有"按账号过滤"这一层 | 会话保持，加 RLS 风格过滤与限流 |
| 异步队列 | 入库同步，大文件会阻塞 | 解析/向量化丢 Celery/RQ，前端轮询 `document.status` |
| 规模 | SQLite + 全量加载向量，约 10⁴ 块量级 | 换 Postgres + pgvector，`store.load_index` 改一条 SQL |
| 格式 | 已有 PDF/DOCX/TXT/MD/PPTX/XLSX/HTML/CSV | 还差扫描件 OCR、老格式 `.doc/.xls`、压缩包批量 |
| 多轮会话持久化 | 已支持 `history` 改写与多轮回答，但历史由调用方传入，不落库 | 加 `conversations` 表、TTL 与摘要 |

**建议顺序**：先把 `collection/tag` 和 `ASSET_MOVE/RENAME` 做出来，再接 `operations` 的确认/撤销——
AgenDo 的 `operations` 状态机（DRAFT/READY/RUNNING/RECONCILING/FINISHED + fingerprint + undoBatch）
本来就是为"安全的批量写"设计的，直接复用比另起一套省事。

---

## 8. 调试技巧

```bash
# 单题定位：看每一段的 lex/vec/meta 分项
curl -s localhost:8011/api/v1/retrieval/search -b c.txt \
  -H 'Content-Type: application/json' \
  -d '{"query":"只看秋季展台值班的文件","topK":5}'

# 扫参：找更稳的权重/阈值组合（会打印每题的 top/2nd 分数）
python tools/run_tuning.py --sweep

# 单文件重建索引（改了 purpose/keywords 后）
curl -X POST localhost:8011/api/v1/assets/1/index -b c.txt -H "X-CSRF-Token: $CSRF"
```

阈值 `AGENDO_MIN_SCORE` 是最该小心的参数：调高会让"无结果"更准但漏召回，
调低会让不相关文件混进来。02-tuning 只有 7 份文档，**扩到 50+ 份再定这个值**。

---

## 9. 验收集 v2（`tools/eval_v2.py`）

02-tuning 只有 7 份**单页** PDF、8 条检索题，只能验证"选对文件"，验证不了片段定位、生成质量和多格式。
v2 另建一套独立语料（**不覆盖、不修改 02-tuning**），语料由 `tools/make_eval_fixtures.py` 生成：

| 语料 | 内容 | 考点 |
|---|---|---|
| L01 | 场馆运营手册 2026 版，8 页 / 56 块 | 长文档页码定位 |
| L02 | 同名「场馆运营手册」2024 版，6 页 / 33 块 | 同名消歧、近重复 |
| L03 | 消防检查记录 3 页 | 干扰项（同样有"消防""检查"字样） |
| B01 | 内部审计报告（属 eval-B） | 跨账号隔离 |
| F01 | 布展流程培训 PPTX 5 页 / 13 块 | 多格式 + 页码=幻灯片 |
| F02 | 器材清单 XLSX 2 个工作表 | 表格解析 |
| F03 | 夏季开放时间通知 HTML | 网页解析 |

22 条用例（含 M01–M03 三条多轮追问），8 类判定：

| 类型 | 判定 | 当前 |
|---|---|---|
| retrieval | 目标文件进前 5（`mustHave` / `anyOf`） | 6/6 |
| disambiguation | 同名两份都在前 5，且 `requiresChoice=true` | 1/1 |
| page | 引用页码 == 预期页码 | 2/2 |
| generation | 答案含关键事实 + 引用指向正确文件（含多轮） | 8/8 |
| citation_support | 答案每句能否被引用片段支持（词覆盖 ≥ 0.5） | 9/9（LLM）/ 17/17（抽取式） |
| refusal | 无结果 / 无权限时如实拒答，且不出现他人文件 | 4/4 |
| dedupe | 重复上传返回 `EXISTING`，不产生第二份 | 1/1 |
| leakage | 任一命中来自其他账号 | **0** |

```bash
python tools/make_eval_fixtures.py          # 生成语料（已生成可跳过）
python tools/eval_v2.py                     # 跑一遍，非 0 退出码 = 有失败
python tools/eval_v2.py --json data/eval_baseline.json --label baseline
python tools/test_rag_units.py              # 纯函数单测，不需要起服务/LLM
```

> 语料与用例已入库到 `tools/data/eval_v2/`（`.gitignore` 只忽略运行时 `data/`，
> 不要再用裸 `data/` 规则把它们挡掉）。当前结果：**22/22，跨账号泄露 0**。
> 这套题会真的挂人：除了编号条款粘连、`2027 年搬迁计划`、同名不触发选择，
> 还抓出过「问 2026 版手册却引用标题页」——修法是摘录按"去掉文件名后的内容词覆盖"选条款块。

---

## 10. 重排（rerank，默认关闭）

```bash
AGENDO_RERANK=1 AGENDO_RERANK_PROVIDER=heuristic python run.py   # 零依赖
AGENDO_RERANK=1 AGENDO_RERANK_PROVIDER=http \
  AGENDO_RERANK_BASE_URL=http://127.0.0.1:8080 python run.py     # TEI / Cohere / bge-reranker
```

设计上把 rerank 定位成**只改顺序、不改是否命中**：阈值仍由召回分数决定，重排模型不可用时静默退回原顺序，
不会让检索整体挂掉。返回里会多一个 `rerankScore`。

同一套题上的 A/B（`tools/ab_report.py`）：

```
metric            baseline    rerank
total             19/19       19/19      +0.000
E-P01 page         margin 0.050 → 0.108  +0.058
E-R01 retrieval    margin 0.112 → 0.287  +0.175
search p50 15.6ms → 16.7ms
```

**结论**：这套小语料上 rerank 不改变通过率，但把两个易混题的领先幅度拉开了 5–17 个百分点——
真正的价值要在扩到 50+ 用例、加更多难负例后才看得出来。

---

## 11. 性能与成本基准（`tools/bench.py`）

```
stage     n     p50(ms)   p95(ms)   in_tok   out_tok  USD/1k
reindex   3     32.0      32.3      0        0        0.000
search    195   15.6      29.2      102      0        0.051
ask       39    16.3      29.5      102      48       0.123
```

- `reindex` = 解析 + 切块 + 向量化一份 8 页文档（本机、SQLite、hash 向量）；
- `search` 每次约 100 token 上下文（5 个块），**每千次查询约 0.05 美元**；
- `ask` 含 48 token 输出，每千次约 0.12 美元；
- token 是按 1.6 字符/token 折算的近似值，用于量级判断，不是计费口径。

真实成本的大头在 **OCR 与 reranker 的 GPU**，不在 embedding。

---

## 12. 权重与调参记录

默认：`lex=0.45 / vec=0.10 / meta=0.30 / cov=0.15`（`AGENDO_W_*` 可覆盖，也可在请求体传 `weights`）。

两次调参都是被评测逼出来的：

1. **加 `cov`（查询词在块内的覆盖率）**：`灭火器多久检查一次` 原本命中《消防检查记录》（那份写的是"压力正常、24 只"），
   而正确答案在《运营手册》第 5 页。原因是元数据（purpose 含"消防检查"）压过了内容。加入覆盖率后，
   精确条款胜出，同时 02-tuning 仍保持 8/8。
2. **实体校验**：`2027 年场馆搬迁计划` 因为"场馆""计划"两个词在资料里都有，BM25 给了 0.36 分（高于阈值）。
   现在问题里出现的年份若在全语料中不存在，直接判无结果（`reason=ENTITY_NOT_FOUND`）。

⚠️ 这只 26 条用例（02-tuning 8 + v2 19，去重后）的集合上，权重是被"拟合"过的。
换语料前请先跑一遍 `eval_v2.py`，**不要直接相信默认权重**。

---

## 13. 资料抽取（extract）：从"找得到"到"抽得准"

产品方向是资料分析：给一份通知，抽出与日程相关的截止时间、待办，再落到待办。
这条链路不依赖检索排序，核心是**抽取 + 日期归一化 + 不脑补**。

| 文件 | 作用 |
|---|---|
| `agendo/dates.py` | 中文日期/时间归一化：绝对日期、时刻、区间、相对日期（只标记，不猜） |
| `agendo/extract.py` | 规则版抽取器：输出 `CANDIDATES / NO_ACTION`，带页码、条款、原句 |
| `tools/build_extract_dataset.py` | 把 tuning v2 / v2.2 的**问答式金标**转成 `dataset.json` + `sft.jsonl` |
| `tools/eval_extract.py` | 基于问答式金标的评测（只覆盖"被问到的事实"） |
| `tools/annotate_full_gold.py` | **全量金标**：21 份资料逐条定性（deadline/event/task/no_action） |
| `tools/eval_extract_full.py` | 基于全量金标的评测：有日期事实 P/R、待办召回、no_action 误报率 |
| `tools/build_sft_full.py` | 用全量金标生成 21 条 SFT 样本 |

```bash
python tools/build_extract_dataset.py   # 问答式金标（两套包自动去重）
python tools/eval_extract.py
python tools/annotate_full_gold.py      # 全量金标
python tools/eval_extract_full.py        # 真正的抽取评测
python tools/build_sft_full.py           # 21 条 SFT 样本
```

**全量金标口径**：21 份资料、38 条条款 —— 4 条 deadline、4 条 event、10 条 task、20 条 no_action。
每条条款都被定性一次，所以 precision 不会被"没标"冤枉。

规则抽取器基线：

```
有日期事实 P=1.00 R=1.00 F1=1.00 (TP=8 FP=0 FN=0)
待办召回 10/10
no_action 误报 1 条 / 预测 19 条（5%）
时刻准确 8/8   脑补时刻 0 次
```

唯一误报是 T05「若预约码无法读取，请到南门服务台核对预约」——条件性应急指引，本质上可有可无，属于边界条款。

三个口径问题必须知道：
1. **问答式金标不能算 precision**：它只标被问到的那几条，文档里还有别的日程没标（旧口径 P=0.83 的原因）；
2. **全量金标才是抽取的评测标准**；扩到 200+ 条资料后，`sft_full.jsonl` 才够微调；
3. **规则版的天花板**在"证据不足"判断（T-G06 采购表不能推借用规则）和相对日期，最终要上 LLM。

---

## 14. 批量标注语料（160 份）

21 份手标资料不够训练，所以做了"生成即金标"的批量语料：

```bash
python tools/gen_corpus.py --per-template 20     # 8 类模板 × 20 = 160 份
python tools/eval_extract_corpus.py              # P/R、待办召回、误报
python tools/build_sft_corpus.py                 # 160 条 SFT 样本
```

语料统计：**620 条条款**（deadline 60 / event 140 / task 140 / no_action 280），
日期写法覆盖 `2099-04-12`、`2099 年 4 月 12 日`、`4 月 12 日`（无年份）、
`活动当天 08:30`、`借用当日 18:00 前`（相对）。

规则抽取器结果：

```
有日期事实 P=1.00 R=1.00 F1=1.00 (TP=200 FP=0 FN=0)
待办召回 140/140
no_action 误报 0/340
时刻准确 200/200   脑补时刻 0
按日期写法：cn 49/49  iso 53/53  monthday 47/47  relative 51/51
```

这批语料逼出了三个真 bug：
1. **条款编号被当成日期**：`1. 2099-07-12 ...` 里的 `1.` 被正则读成"1 月..." → 日期变 None（剥掉编号前缀后修复）；
2. **动作词缺失**：`携带`、`自带` 不在动词表 → 考试/培训类待办全漏；
3. **否定词不全**：`不予受理`、`不再`、`本通知为…适用于…` 被误抽成待办 → 误报从 12% 降到 0。

⚠️ **满分是"同分布"的结果，不要当泛化指标**：模板与规则都是自己写的，规则覆盖模板是必然的。
这 160 份的真正用途是 **回归测试**（改一条规则立刻看是否退化）和 **SFT 数据规模**（340 个可执行事实）。
要衡量真实泛化，必须用真人写的通知——见下一节。

### 接真实资料

`schema` 已经稳定，真人标注只需产出同样结构的 `gold.json`：
每条条款给 `kind / date / times / relative / reason`，`quote` 与原文逐字一致。
建议流程：规则先预标 → 人工只改错 → 用 `eval_extract_corpus.py --dir <新目录>` 直接评。

---

## 15. 多轮追问与引用校验

这一版把「多轮」和「生成可核验」补上了，仍保持默认零依赖可跑。

### 15.1 多轮：先改写，再检索

`POST /api/v1/assistant/ask` 接受 `history`（最多 8 条、总计 4000 字，超了从最旧的丢）：

```json
{
  "query": "那 2024 版呢",
  "history": [
    {"role": "user", "content": "2026 版手册闭馆时间是几点"},
    {"role": "assistant", "content": "21:30 [1]"}
  ]
}
```

处理顺序：

1. `normalize_history` 校验 role/content，非法形状直接 400 `INVALID_REQUEST`；
2. `rewrite_query` 生成独立查询：配了 LLM 就让模型改写，没配/失败则用规则
   （年份替换 `2026→2024`、指代词/短追问拼上一轮问题）；
3. 检索使用改写后的查询；回答 prompt 仍带最近 4 条对话；
4. 响应增加 `rewrittenQuery`、`historyUsed`，方便排查"为什么搜到这份文件"。

实测：`那 2024 版呢` → `2024 版场馆运营手册规定的闭馆时间是多少`，
`对讲机呢` → `器材清单中对讲机有几台`，都命中正确文件与页码。

### 15.2 生成：引用编号 + 支持率双闸门

LLM 回答返回后不是直接采信，而是过两道检查：

- `_valid_citations`：至少一个 `[n]`，且编号不越界；
- `_support_ratio`：每个句子能在引用片段里找到 ≥50% 的词（与 `eval_v2` 同口径），
  整段低于 `AGENDO_LLM_MIN_SUPPORT`（默认 0.6）就回退抽取式。

这样模型偶尔"自由发挥"时不会把无依据的句子带出去；代价是部分本可回答的问题会退回
抽取式答案（`generator=extractive`），但引用仍然准确。实测 LLM 模式
`citation_support 9/9`，回退时抽取式 `17/17`。

### 15.3 摘录选块：从标题页改到条款页

`retrieve.py` 的 `chosen` 不再是最高分块，而是：

1. 先从问题词里去掉文件名（`display_name`）的 bigram，避免问题重复文件名时标题块得分虚高；
2. 去掉后不足 4 个词就退回完整问题词（问题本身基本就是文件名时）；
3. 只在 `kind != heading` 的块里选，按「内容词覆盖率 → 文本长度 → 分数」排序。

这修掉了「问 2026 版手册闭馆时间，却引用第 1 页标题」的问题；`P01` 仍稳定引用第 5 页消防条款。

### 15.4 配置与测试

| 变量 | 默认 | 作用 |
|---|---|---|
| `AGENDO_LLM_BASE_URL` | 空 | 配了才走 LLM 回答/改写 |
| `AGENDO_LLM_MODEL` | `deepseek-chat` | 模型名 |
| `AGENDO_LLM_API_KEY` | 空 | 密钥，不要写进仓库 |
| `AGENDO_LLM_TIMEOUT` | `30` | 单次请求秒数，失败重试一次 |
| `AGENDO_LLM_MAX_TOKENS` | `400` | 回答长度上限 |
| `AGENDO_LLM_MIN_SUPPORT` | `0.6` | 引用支持率闸门 |
| `AGENDO_HISTORY_MAX_MESSAGES` | `8` | 多轮保留条数 |

```bash
python tools/test_rag_units.py        # 30 个纯函数单测，无网络
python tools/smoke_test.py            # 自带 A/B 账号与隔离语料，可独立跑
python tools/eval_v2.py               # 22 条端到端用例
```

冒烟测试以前依赖 `seed_tuning.py` 先建好 A/B 账号和 D05；现在 `ensure_accounts()` /
`seed_b()` 会自己补齐，换台机器也能直接验证。评测用例 `eval_v2_cases.json`
与 7 份 fixtures 已入库，不再依赖仓库外的 02-tuning。

已知边界：
- 会话不落库，历史由调用方传；要支持"跨设备继续对话"得加 `conversations` 表；
- LLM 改写可能过度补全（把无关上下文带进来），目前靠改写结果长度与回退规则兜底；
- `citation_support` 是词覆盖启发式，同义改写会误判为"不支持"，只适合做回归闸门，不是语义蕴含。

---

## 16. 调优集 v2 与 LLM 结果筛选

同级目录 `rag-tuning-v2` 是 42 题调优集（22 检索 / 16 生成 / 2 抽取 / 2 事项回归），
带 21 份合成 PDF（A 账号 17 份入库、2 份未入库，B 账号 2 份）。检索部分可直接跑：

```bash
export AGENDO_TUNING_DIR=/abs/path/to/rag-tuning-v2
python tools/seed_tuning.py --reset
python run.py --port 8011
python tools/run_tuning.py --base http://127.0.0.1:8011
```

`run_tuning.py` 已按调优集 README 收紧口径：除 Recall@5 / `requiresChoice` 外，
还核对 `firstAssetIds`（首位必须命中）与 `excludedAssetIds`（前 5 不得出现排除项），
并在失败时打印具体原因。

### 16.1 纯规则检索修了三个问题

1. **未入库文件被搜到**：`store.load_index` 现在过滤 `a.in_library = 1`，暂存的 T12 /
   未入库的 T13 不会再出现在资料库检索里（修掉 T-R13 / T-R14）。
2. **书名不存在却硬凑**：问题里用 `《》` 点名、但可检索语料里完全没有该标题 →
   `ENTITY_NOT_FOUND`（如查《天文观测临时备用清单》）。
3. **长问题只蹭到一个泛词**：查询词里至少要有 2 个能在语料里找到，否则
   `INSUFFICIENT_MATCH`（问"海港潮汐观测底稿"时只有"观测"命中，应判无结果，修掉 D-R05）。

纯规则结果：**通过 13/22，MRR 0.853，首位命中 6/10，误推荐 11**——失败集中在
"问夜班却推荐晨场""问采购却推荐借用""问互评却推荐提交"这类需要语义判断的排除项上。

### 16.2 开启 LLM 筛选

```bash
export AGENDO_LLM_BASE_URL=https://api.deepseek.com
export AGENDO_LLM_MODEL=deepseek-chat
export AGENDO_LLM_API_KEY=sk-xxx
export AGENDO_LLM_FILTER=1          # 默认 0，关闭
export AGENDO_LLM_FILTER_POOL=10    # 送给模型筛选的规则候选数
```

流程：规则检索先取 `max(topK, LLM_FILTER_POOL)` 个候选 → 模型根据问题只保留符合
版本/时段/角色/用途限定的文件，丢弃旧版或反向干扰项 → 同名且用户未限定时保留多份并
标记 `requiresChoice` → 按原召回顺序截取 `topK`。模型失败、JSON 非法或格式不对时
自动回退规则结果。

调优集检索结果（2026-12-15 实测）：

```
通过 22/22  通过率 100%  MRR 0.971  首位命中 10/10  误推荐 0  跨账号泄露 0
```

`eval_v2.py` 回归（同一个筛选开关）：**22/22**（retrieval 6/6、disambiguation 1/1、
page 2/2、generation 8/8、citation_support 8/8、refusal 4/4、dedupe 1/1、leakage 0）。

### 16.3 本次没覆盖的部分

调优集 16 道生成题中的 `mode: "selected"` 和 T-G16 的当轮暂存附件，现在 RAG HTTP 服务
已经支持对应入口（见 §17），并逐题做了手工验证（含 T-G16 暂存上传）；暂未为 16 道
生成题写完整的自动评分脚本。2 道抽取题和 2 道事项回归仍需要
Java 后端的 `/api/v1/agent/analyze` 与待办确认/撤销能力，不在本 HTTP 服务范围内。

---

## 17. 选定文件与暂存附件问答

`/retrieval/search` 和 `/assistant/ask` 除了默认资料库范围，还支持两种显式范围。

### 17.1 `assetIds`：只分析选中的已保存文件

```json
{
  "query": "我只借三脚架，这份手册上领用与归还分别要带什么？",
  "assetIds": [10]
}
```

- 只检索传入的 asset（必须属于当前账号），**即使 `inLibrary=false` 也可以**；
- 不传 `assetIds` 时仍只搜 `inLibrary=true` 的资料库；
- 检索响应和问答响应都会带 `scope.mode = "selected"`；
- 引用里的 `source` 为 `"selected"`。

### 17.2 `uploadId`：只分析这一轮暂存上传

上传接口返回的 `uploadId` 可以直接传给搜索/问答：

```json
{
  "query": "这份临时备用清单读出备用观测点",
  "uploadId": "9ceb3d15-2206-452e-a3bd-fb57d4191f84"
}
```

- 暂存文件按与入库相同的解析/切块/向量化流程在**请求内**处理，不创建 asset、不写索引；
- 上传命中用 `assetId = 0`、`chunkId < 0` 表示，引用带 `source: "upload"` 和 `uploadId`；
- 暂存文件不存在或过期返回 400，解析失败返回 422。

### 17.3 多块证据

资料库、选定文件和暂存范围下，`/assistant/ask` 不再只拿"一个文件一条摘录"，而是把命中
文件的其他非标题条款也补进 LLM 上下文（先放命中块，再按页码补），让跨页问题能同时看到
领取和归还、报名和集合等信息。上限由两个环境变量控制：

| 变量 | 默认 | 作用 |
|---|---|---|
| `AGENDO_ASK_EVIDENCE_CHUNKS` | `8` | 最多带多少块证据 |
| `AGENDO_ASK_EVIDENCE_CHARS` | `6000` | 证据总字符预算 |

`answer.citations` 会按块给出多条引用（同一文件可能有多页），`[1]` 仍指向检索首位块。
LLM 筛选开关只作用于资料库检索；选定/暂存范围下文件已经是用户指定的，只做证据扩展。

手工验证（调优集 v2，DeepSeek）：
- T-G03 日期缺失：回答"报名顺延至 2099-09-12，但未设置具体截止时刻"；
- T-G05 跨页：同时答出"领取要登记回执"和"归还要附借用确认单"；
- T-G16 暂存附件：答出"备用观测点是钟楼顶层"，引用 `source=upload`；
- 回归：`eval_v2.py` 22/22、`run_tuning.py` 22/22、`smoke_test.py` 全通过、单测 30/30。

---

## 18. 澄清、拒答与证据扩展

### 18.1 先澄清再回答

现在 `/assistant/ask` 有两种澄清入口，命中时不返回答案和引用：

- 检索结果触发 `requiresChoice`（同名的多份文件分数接近）：直接返回
  `generator = "clarify"`、`requiresChoice = true`、`choices`（文件、用途）和
  `clarification` 问题，由用户选择后再提问。例：
  "检测到多份同名或相近的资料，请先确认要查哪一份：《观测活动值班表》（晨场…）；《观测活动值班表》（夜场…）。"
- 问题缺少身份/角色/版本/时段线索，而资料里有不同规则：LLM 被要求只输出
  `需要澄清：<问题>`，后端识别标记后返回 `generator = "clarify"` 与 `clarification`，
  不输出引用。例："需要澄清：你是开放日工作人员/志愿者，还是校外访客？"

LLM 结果筛选的提示词也同步调整：角色/版本未指定时保留不同角色或版本的资料，
不提前替用户挑一份，让后续问答有机会澄清或综合回答。

用户明确要求“对比/比较/区别/差异/新旧/分别”等时是例外：同名多版本不再先强制澄清，
而是带着多份证据进入对比回答，规则见 §19.4。澄清候选现在会同时带原始文件名。

### 18.2 否定性说明不再被引用支持率误杀

`_support_ratio` 会跳过"没有找到 / 未指定 / 未提及 / 没有写"这类否定说明——
原文不可能正向支持"资料里没写"。这样模型正确回答

> 资料库中没有找到双筒望远镜的借还规定；该采购对照表明确不用于领取、借还或登记器材 [2]。

时不会被误判为引用不支持而回退成抽取式答案。

### 18.3 资料库范围也带多块证据

证据扩展现在对资料库范围同样生效（之前只对选定/暂存范围生效），因此"报名截止和
活动时间""领用与归还"这类跨页问题能让 LLM 同时看到同一文件的多个条款。手工逐条
检查调优集 16 道生成题，正常回答、资料不足、澄清和无结果四类表现均有对应：
资料不足会明确说未找到/未给出，同名或缺少角色时返回 `clarify`，无结果不给引用；
T-G01/T-G02/T-G04/T-G05/T-G10 等跨页题的答案更完整。自动判分脚本尚未实现。

回归：`eval_v2.py` 仍为 22/22，`run_tuning.py` 仍为 22/22，单测 30/30。

---

## 19. 文件名检索、语义补召回与 Agent 多文件证据

这一节对应 RAG 端的精确文件名、语义检索、多文件综合、资料内容问答和模糊文件候选问题。

### 19.1 原始文件名参与检索

- 资料库索引行现在带 `file_name`（Java Agent worker 也会传），与 `display_name`、`purpose`、`keywords`
  一起纳入元数据打分、实体校验、标题校验和词表匹配；
- 文件名（含/不含扩展名）与查询精确或包含匹配时，元数据直接给高置信度分数，避免正文没有年份/版本时误判无结果；
- 文件列表接口 `q` 同时匹配 `original_filename`，Agent 的 `search_owned` 在 RAG 之后还会用
  资料目录兜底，解析失败或正文为空的文件也能被找到；
- 检索命中响应增加 `fileName`，澄清候选和引用也带原始文件名，便于区分同名版本。

### 19.2 语义补召回（同义词查询扩展）

- Agent 的 Java worker 不再强制 `AGENDO_EMBED_PROVIDER=hash` / `AGENDO_RERANK_PROVIDER=heuristic`，
  会跟随 RAG 配置使用真实 embedding / rerank；
- 规则召回结果为空或最高分低于阈值，且配置了 LLM 时，使用同义词/近义词生成最多 2 条扩展查询，
  合并后按分数截断；精确文件名命中、缺少年份实体等确定性场景不触发扩展；
- 配置项：`AGENDO_QUERY_EXPANSION`（默认 `auto`）、`AGENDO_QUERY_EXPANSION_LIMIT`、
  `AGENDO_QUERY_EXPANSION_TRIGGER`、`AGENDO_QUERY_EXPANSION_TIMEOUT`。扩展失败或超时不影响原始检索。

### 19.3 Agent 多文件对比与内容问答

- `search_owned` 优先返回资料结果，资料最多 10 条，总结果上限 20，避免被待办/笔记结果挤掉；
- 前 3 个命中文件各附带最多 4 个相关原文块（单文件 2400 字符），其他命中保留摘录；
- `/assistant/ask` 的证据扩展也改为先保留每个命中文件的命中块，再轮流补其余块，避免第一份长文件挤掉第二份文件；
- Agent 提示词要求：资料问答必须依据检索原文、不得用通用知识替代；允许并行换 2-3 组关键词；
  多份同名/新旧版本要全部列出或逐份对比；找不到时明确说明缺少哪一份；
- 资料的检索结果同时带用途、原始文件名和来源位置，模型可以直接区分新旧版本；
- Agent 工具调用日志会记录 `searchByDate` / `search_owned` / `browse_module` 的查询词与命中数，
  `RagAssetSearch` 记录检索词、命中数和前 5 个命中的文件名。

### 19.4 问答侧对比请求

- 用户明确说“对比/比较/区别/差异/新旧/分别”等时，`/assistant/ask` 不再把同名多版本直接转成
  "请先确认要查哪一份"的澄清，而是带着多个来源让 LLM 逐项对比；LLM 提示词也新增了对应规则。
- 仍保留原澄清入口：未明确要求对比的同名歧义仍返回 `generator=clarify` + `choices`。
- `/assistant/ask` 的引用和 `choices` 会带 `fileName`；抽取式兜底仍保留单段证据的原行为。

### 19.5 回归

RAG 纯函数单测增加精确文件名、括号标题、文件名候选、语义扩展、缺失年份不扩展、Agent 证据扩展、
对比不澄清和候选文件名等用例后，共 **42/42** 通过。

```bash
cd backend/rag
python tools/test_rag_units.py
```
