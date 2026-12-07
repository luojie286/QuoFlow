# QuoFlow — 供应商报价单审核入库 Workflow（Java 21）

> Evidence-backed supplier quote PDF ingestion workflow with deterministic anti-hallucination validation, HITL review, and Temporal durability.

一个基于 **Java 21 + Spring Boot 3.4 + Temporal Java SDK + Apache PDFBox 3 + SQLite（WAL）** 的高可靠后端异步审核入库工作流系统。

系统将不同版式的带文字层供应商 PDF 报价单抽取为统一结构的候选明细，为每条明细强制绑定**原文页码与原文证据片段**，通过**三层确定性校验引擎**（结构与类型校验 + 原文证据存在性与字段列对齐反查 + `BigDecimal` 算术核对）拦截幻觉与脏单；异常任务无缝挂起等待**人工复核（HITL）**，审核通过后通过单事务幂等写入报价库。**宁可转人工复核，绝不静默放行错误数据（False Pass = 0）。**

---

## 核心工程特性

- **金融级数值精度**：全链路禁用 `double` / `float`，统一使用 `java.math.BigDecimal`（SQLite 以 `TEXT` 存储，Jackson 开启 `WRITE_BIGDECIMAL_AS_PLAIN` 与字符串序列化）。
- **三层确定性防幻觉校验（`V000`～`V009`）**：
  - 防线一：必填字段、正数边界、币种白名单、行号唯一性与占位符 SKU 拦截（`V000`～`V002`）。
  - 防线二：原文存在性、同页多表按行表头对齐（防数量/单价互换、防截断证据遗漏小计、防 SKU 后缀误匹配）、带符号与会计括号负数保留、互斥包装单位组（`BOX`/`PACK`/`PIECE`/`SET`/`DOZEN`）与品名干扰隔离（如 `箱式外壳`/`12 件装`）、文档级 `JPY`/`￥` 币种上下文反查、1 对 1 表格行完整性防漏抽（`V003`～`V007`）。
  - 防线三：`BigDecimal` 行小计核对，禁止漏填或重算覆盖原单算错小计；仅允许人工显式 `override_subtotal_mismatch=true` + 原因（`>= 4` 字符）覆盖并留痕（`V008`）。
- **Temporal Durable Execution + 同步人工复核**：
  - `@UpdateMethod` + `@UpdateValidatorMethod` 同步受理修正与驳回，乐观锁版本号校验（并发冲突返回 `409 VERSION_CONFLICT`），人工修正强制复跑完全相同的 `QuoteValidator`。
  - 支持复核超时 SLA 自动过期（`EXPIRED`）、Activity 退避重试与耗尽转人工（`V009`）、Worker 崩溃重启零重复抽取（`WorkflowReplayer` 确定性重放验证）及异常恢复后的版本一致性同步。
- **SQLite WAL 并发与幂等事务**：强制开启 `WAL`、`foreign_keys=ON`、`busy_timeout=5000` 与 `BEGIN IMMEDIATE`；同一 `(supplier_id, file_sha256)` 并发/串行重复上传严格去重；`quote_batches` / `quote_items` / `jobs` 单事务原子提交且基于 `UNIQUE(source_document_id)` 强幂等；状态更新带单调非终态保护。
- **可插拔抽取与离线评测流水线**：支持 `FakeQuoteExtractor`、`RuleBasedQuoteExtractor` 与 OpenAI 兼容 `OpenAiCompatibleQuoteExtractor`（JDK 21 `HttpClient` + Structured Outputs / `json_object` 自动降级）；内置 PDFBox 3 + 真实中文字体合成的 **40 份多模板报价单**（24 Dev + 16 Holdout）与自动化对比评测。

---

## 系统架构与状态流转

```mermaid
flowchart TB
    Client["采购经办人 / API 客户端"] -->|HTTP REST| API["Spring Boot REST API"]
    API -->|1. SHA-256 原子落盘| Storage["LocalBlobStore"]
    API -->|2. BEGIN IMMEDIATE 去重 & 查询| DB[("SQLite WAL")]
    API -->|3. Start Workflow / Sync Update| Temporal["Temporal Server / TestWorkflowEnvironment"]

    Temporal <-->|Poll & Replay History| Worker["Temporal Java Worker"]
    Worker -->|parsePdf| Storage
    Worker -->|extractQuote| Extractor["QuoteExtractor (LLM / Rule / Fake)"]
    Worker -->|validateQuote / recordReview / ingestQuote| DB
```

**任务状态机**：`PENDING -> PARSING -> EXTRACTING -> VALIDATING -> INGESTING -> INGESTED`；任意解析/抽取耗尽/校验异常转 `NEEDS_REVIEW`，经人工复核进入 `INGESTED`（二次校验通过）、`REJECTED`（驳回）或 `EXPIRED`（超时）。

---

## REST API 一览

| 方法与路径 | 说明 | 核心状态码 |
| --- | --- | --- |
| `POST /documents` | 上传 `multipart/form-data`（`supplier_id` + PDF `file`），SHA-256 去重并幂等启动 Workflow | `202` 首次创建 / `200` 去重命中 / `400` / `413` |
| `GET /jobs/{job_id}` | 查询任务状态、当前 `review_version`、候选明细、原文证据、逐行校验问题、复核审计与 `batch_id` | `200` / `404` |
| `POST /jobs/{job_id}/review` | 提交人工复核（`SUBMIT_CORRECTIONS` / `REJECT`），同步返回二次校验或入库结果 | `200` / `404` / `409 VERSION_CONFLICT` / `409 INVALID_JOB_STATE` / `422` |
| `GET /quotes/batches/{batch_id}` | 查询已入库标准报价批次头与明细（含 `evidence_page_no`、`evidence_quote`） | `200` / `404` |
| `GET /health` | 健康检查 | `200` |

详细请求/响应契约与错误码见 [docs/SPEC.md](./docs/SPEC.md)。

---

## 快速开始与验证

### 环境要求
- **Java 21 LTS**
- **Apache Maven 3.9+**
- 离线运行全量测试与合成集评测**无需** Docker、外网或外部 Temporal Server。

### 1. 运行全量自动化测试（67 项用例）
```bash
mvn clean test
```
测试分层覆盖：
- **单元测试（`unit`）**：单位/币种/负数归一化、三层校验与边界防绕过、PDFBox 坐标表格提取、SQLite WAL 幂等事务与旧复核防回退、40 份合成集生成与回读校验。
- **集成测试（`integration`）**：10 条核心业务路径（`FUNC-01`～`FUNC-10`）、Spring Boot `MockMvc` 全链路 API 契约、复核故障恢复与并发版本冲突。
- **故障注入测试（`fault`）**：模型超时重试与耗尽转人工、等待复核期间强杀并重启 `WorkerFactory` + `WorkflowReplayer` 确定性重放、10 线程并发 + 串行去重、SQLite `COMMIT` 后崩溃重试幂等。

### 2. 生成 40 份多模板中文合成报价单
```bash
# PowerShell 中建议对 -D 参数加引号
mvn -q exec:java "-Dexec.mainClass=com.quote.workflow.eval.SyntheticDatasetGenerator"
```
输出至 `eval/dataset/`（24 份 Dev `T01`～`T06` + 16 份 Holdout `T07`～`T10`、`manifest.json` 与 `ground_truth/*.json`），生成后自动用 `PdfQuoteParser` 回读校验中文无乱码。

### 3. 运行 Holdout 留出集对比评测
```bash
# 仅运行规则基线
mvn -q exec:java "-Dexec.mainClass=com.quote.workflow.eval.EvalRunner" "-Dexec.args=--split holdout --baseline-only"

# 配置 LLM_API_KEY / LLM_BASE_URL / LLM_MODEL 后同时对比真实 LLM
mvn -q exec:java "-Dexec.mainClass=com.quote.workflow.eval.EvalRunner" "-Dexec.args=--split holdout"
```
报告输出至 [eval/reports/holdout_report.md](./eval/reports/holdout_report.md) 与 [eval/reports/holdout_report.json](./eval/reports/holdout_report.json)。

### 4. 启动本地服务（对接真实 Temporal Server）
```bash
# 1) 启动本地 Temporal dev server
temporal server start-dev

# 2) 启动 Spring Boot API 服务（设置 APP_TEMPORAL_AUTO_START_WORKER=true 可同进程拉起 Worker，
#    或单独运行 com.quote.workflow.temporal.WorkerLauncher）
mvn spring-boot:run
```

---

## Holdout 留出集评测结果（16 份文档，134 行明细）

在 4 套留出模板（`T07` 左右分栏极简表、`T08` 双语跨页+干扰备注、`T09` 列顺序打乱 EUR/HKD、`T10` 算错小计/缺单位/缺单价/易混淆品名）上共用同一套 `QuoteValidator` 的实测数据（详见 [holdout_report.md](./eval/reports/holdout_report.md)）：

| 指标 | `RuleBasedQuoteExtractor`（规则基线） | `OpenAiCompatibleQuoteExtractor`（`deepseek-chat`） |
| --- | --- | --- |
| **错误自动放行数（False Pass 文档 / 行）** | **0 / 0** | **0 / 0** |
| 自动放行准确率（Auto-Approve Precision） | 100.00% (13/13) | 100.00% (13/13) |
| 脏单拦截率（Dirty Interception） | 100.00% (3/3) | 100.00% (3/3) |
| 人工复核率（Human Review Rate） | 18.75% (3/16) | 18.75% (3/16) |
| 整单完全正确率（Exact Document Match） | 100.00% (16/16) | 100.00% (16/16) |
| 综合字段级准确率（Overall Field Accuracy） | 100.00% | 100.00% |
| 平均单文档耗时 | 3 ms | 3,180 ms |

---

## 项目目录与文档索引

```text
├── src/main/java/com/quote/workflow/
│   ├── api/            # REST Controller, QuoteService, GlobalExceptionHandler, ApiDtos
│   ├── config/         # AppProperties, JacksonConfig, SqliteConfig, TemporalConfig
│   ├── domain/         # 领域模型 record, UnitNormalizer, QuoteValidator (V000~V009)
│   ├── parsing/        # PdfQuoteParser (PDFBox 3 坐标行聚簇与列对齐提取)
│   ├── extraction/     # QuoteExtractor, OpenAiCompatible / RuleBased / Fake 实现
│   ├── storage/        # LocalBlobStore, SqliteTransactionRunner, SqliteQuoteRepository
│   ├── temporal/       # QuoteIngestionWorkflowImpl, QuoteActivitiesImpl, WorkerLauncher
│   └── eval/           # SyntheticDatasetGenerator, EvalRunner, EvalModels
├── src/test/java/com/quote/workflow/
│   ├── unit/           # 单元测试与评测流水线验证
│   ├── integration/    # FUNC-01~FUNC-10 Workflow 与 MockMvc E2E 测试
│   └── fault/          # 4 类故障注入与确定性重放专项测试
└── eval/               # 40 份合成数据集 (dataset/) 与 Holdout 评测报告 (reports/)
```

| 文档 | 内容说明 |
| --- | --- |
| [AGENTS.md](./AGENTS.md) | 工程约束、Java 21/`BigDecimal`/Temporal 确定性红线与评测完整性守则 |
| [docs/PRD.md](./docs/PRD.md) | 产品需求、业务流程、首版边界与 Non-Goals |
| [docs/DESIGN.md](./docs/DESIGN.md) | 系统架构、状态机、Temporal 编排、PDFBox 表格提取与 SQLite 并发设计 |
| [docs/SPEC.md](./docs/SPEC.md) | REST API 精确契约、Java `record` 模型、SQLite DDL 与 `V000`～`V009` 规则目录 |
| [docs/EVAL_AND_TEST_PLAN.md](./docs/EVAL_AND_TEST_PLAN.md) | 10 项功能用例、4 类故障注入方案与 40 份多模板合成集评测规范 |
| [docs/IMPLEMENTATION_PLAN.md](./docs/IMPLEMENTATION_PLAN.md) | M0～M6 分阶段实施路线图与验收门槛 |
