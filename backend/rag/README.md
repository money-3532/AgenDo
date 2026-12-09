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
cd backend
python -m pip install numpy pypdf        # 只有这两个可选依赖
python tools/seed_tuning.py --reset      # 把 02-tuning 的 7 份 PDF 导入 A/B 两个账号
python run.py --port 8011                # 启动（随后另开终端）
python tools/run_tuning.py               # 跑 12 条里的 8 条检索题
python tools/smoke_test.py               # 上传→检索→回答→删除→隔离 全链路
```

预期输出：

```
通过 8/8  通过率 100%  MRR 1.000  跨账号泄露 0
```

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
排名用**最高分块**，摘录用**最有信息量的块**——否则标题块经常因为字少而 BM25 虚高，
回答就变成"根据《X》第 1 页：X"这种废话。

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
| POST | `/api/v1/retrieval/search` | `{query, topK, weights?, minScore?, assetIds?}` |
| POST | `/api/v1/assistant/ask` | 同上，返回 `answer + citations` |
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
```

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
| 多轮 | 单轮问答 | 加 `conversations`，把历史当上下文重写 query |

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

19 条用例，7 类判定：

| 类型 | 判定 | 当前 |
|---|---|---|
| retrieval | 目标文件进前 5（`mustHave` / `anyOf`） | 6/6 |
| disambiguation | 同名两份都在前 5，且 `requiresChoice=true` | 1/1 |
| page | 引用页码 == 预期页码 | 2/2 |
| generation | 答案含关键事实 + 引用指向正确文件 | 5/5 |
| citation_support | 答案每句能否被引用片段支持（词覆盖 ≥ 0.5） | 9/9 |
| refusal | 无结果 / 无权限时如实拒答，且不出现他人文件 | 4/4 |
| dedupe | 重复上传返回 `EXISTING`，不产生第二份 | 1/1 |
| leakage | 任一命中来自其他账号 | **0** |

```bash
python tools/make_eval_fixtures.py          # 生成语料（已生成可跳过）
python tools/eval_v2.py                     # 跑一遍，非 0 退出码 = 有失败
python tools/eval_v2.py --json data/eval_baseline.json --label baseline
```

> **这套题会真的挂人**。开发中它抓出三个问题：编号条款没有空行时被粘成一个块、`2027 年搬迁计划` 被"场馆/计划"关键词带出结果、同名两份文件不触发选择。修完才到 19/19。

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
