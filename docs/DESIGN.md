# 供应商报价单审核入库 Workflow — 系统架构与技术设计文档（DESIGN）

- **文档版本**：v1.1（Java 21 + Maven + Spring Boot 3.4 + Temporal Java SDK）
- **配套文档**：[PRD.md](./PRD.md) · [SPEC.md](./SPEC.md) · [EVAL_AND_TEST_PLAN.md](./EVAL_AND_TEST_PLAN.md) · [IMPLEMENTATION_PLAN.md](./IMPLEMENTATION_PLAN.md)

---

## 1. 技术选型与总体架构

### 1.1 技术栈清单（精准匹配本机环境：Java 21 LTS + Maven 3.9）

| 组件 | 选型 | 职责与选型理由 |
| --- | --- | --- |
| 语言与构建 | **Java 21 LTS + Maven 3.9** | `record`、模式匹配、强静态类型、`BigDecimal` 原生支持，编译期拦截大量契约错误 |
| Web 与 DI | **Spring Boot 3.4** (`spring-boot-starter-web`, `validation`, `jdbc`) | REST API、参数校验、依赖注入、统一异常处理与配置绑定 |
| 工作流编排 | **Temporal Java SDK** (`temporal-sdk` + `temporal-testing` 1.27+) | 长周期异步编排、`@UpdateMethod` 同步人工复核、Activity 退避重试、崩溃 Replay 恢复；`TestWorkflowEnvironment` 内置内存测试服务器，`mvn test` 零外部依赖 |
| PDF 解析与生成 | **Apache PDFBox 3.0.x** | 一套纯 Java 库同时搞定坐标排序表格提取与 40 份中文合成报价单 PDF 生成，零原生依赖冲突 |
| LLM 接入 | **JDK 21 `java.net.http.HttpClient` + Jackson** | 直接调用 OpenAI 兼容 `/v1/chat/completions`（`response_format: json_schema`），兼容 OpenAI / DeepSeek / 通义千问 / vLLM，无第三方 SDK 版本漂移 |
| 持久化 | **SQLite (`org.xerial:sqlite-jdbc`) + 本地文件存储** | WAL 模式 + `BEGIN IMMEDIATE` + 唯一键幂等单事务入库，原文件按 SHA-256 内容寻址落盘 |
| 测试 | **JUnit 5 + AssertJ + Spring MockMvc + Temporal Testing** | 单元、集成、故障注入全自动覆盖 |

### 1.2 总体架构图

```mermaid
flowchart TB
    Client["采购经办人 / 测试客户端"] -->|HTTP REST| API["Spring Boot Web Controller"]
    API -->|1. 原子落盘原始PDF| Storage["LocalBlobStore"]
    API -->|2. 幂等登记 & 查读模型| DB[("SQLite (WAL)")]
    API -->|3. Start Workflow / Execute Update| Temporal["Temporal Server / TestWorkflowEnvironment"]

    Temporal <-->|Poll Tasks & Event History| Worker["Temporal Java Worker"]
    Worker -->|Activity 1: Parse PDF| Storage
    Worker -->|Activity 2: Extract Quote| LLM["QuoteExtractor (LLM / Fake / Rule)"]
    Worker -->|Activity 3/4/5: Validate, Audit, Ingest Tx| DB
```

### 1.3 核心架构原则
1. **Workflow 严格确定性（Determinism）**：`QuoteIngestionWorkflowImpl` 内禁止直接做文件 I/O、HTTP 请求、JDBC 查询、`System.currentTimeMillis()`、`Instant.now()`、`UUID.randomUUID()`、`Thread.sleep()` 或随机操作；时间用 `Workflow.currentTimeMillis()`，等待用 `Workflow.await(Duration, Supplier)`，UUID 用 `Workflow.randomUUID()`，日志用 `Workflow.getLogger(...)`，所有外部交互全部放进 Activity。
2. **零大 Payload 进 Temporal History**：PDF 字节流、整本提取文本全部由 `LocalBlobStore` 落盘为本地文件（`data/uploads/{sha256}.pdf`、`data/artifacts/{jobId}/pages.json`、`extraction.json`），Workflow 与 Activity 间只传递路径/ID 与轻量结构化 DTO。
3. **单一真相源与读写分离边界**：
   - **执行态真相源**：Temporal Workflow（驱动流转、重试、等待人工复核、超时）。
   - **查询态读模型与业务真相源**：SQLite（`documents`、`jobs`、`quote_batches`、`quote_items`、`review_records`）。Workflow 在关键状态切换点通过幂等 Activity 更新 SQLite；已入库报价以 SQLite 事务提交为准。
4. **面向接口的可替换设计**：
   - `QuoteExtractor` 接口：三种实现——`OpenAiCompatibleQuoteExtractor`、`RuleBasedQuoteExtractor`、`FakeQuoteExtractor`。
   - `QuoteRepository` / `BlobStore` 接口：隔离底层 SQLite 与本地文件系统，方便未来替换 PostgreSQL 与 S3/MinIO。

---

## 2. 任务状态机设计

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /documents 首次登记
    PENDING --> PARSING: Workflow 启动，提取 PDF 表格与文本
    PARSING --> EXTRACTING: 文本提取成功
    PARSING --> NEEDS_REVIEW: 无文字层/解析异常
    EXTRACTING --> VALIDATING: 模型返回结构化候选明细
    EXTRACTING --> NEEDS_REVIEW: 调用重试耗尽
    VALIDATING --> INGESTING: 全部规则通过
    VALIDATING --> NEEDS_REVIEW: 存在字段/证据/算术问题
    NEEDS_REVIEW --> VALIDATING: 人工提交修正 (@UpdateMethod)
    NEEDS_REVIEW --> REJECTED: 人工驳回 (@UpdateMethod)
    NEEDS_REVIEW --> EXPIRED: 等待复核超时 (Workflow.await SLA)
    INGESTING --> INGESTED: 事务写入 quote_batches & quote_items 成功
    INGESTED --> [*]
    REJECTED --> [*]
    EXPIRED --> [*]
```

### 状态定义与重传策略
- **非终态**：`PENDING`、`PARSING`、`EXTRACTING`、`VALIDATING`、`NEEDS_REVIEW`、`INGESTING`。
- **终态**：`INGESTED`、`REJECTED`、`EXPIRED`。
- **重传策略（首版约定）**：同一 `(supplier_id, file_sha256)` 无论处于非终态还是终态，重复调用 `POST /documents` 均返回已有 `job_id`（HTTP `200`，`deduplicated: true`），严禁产生第二个入库任务。

---

## 3. Temporal Java SDK 编排设计

### 3.1 幂等启动与防双写崩溃
`POST /documents` 必须严格按以下顺序执行，消除“DB 写完但 Workflow 未启动”或“10 并发上传启动 2 个 Workflow”两类竞态：
1. 计算上传 PDF 的 SHA-256，内容寻址原子写入 `data/uploads/{sha256}.pdf`（先写 `.tmp` 再 `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`，若目标已存在直接跳过）。
2. 在 SQLite `BEGIN IMMEDIATE` 事务中执行 `INSERT OR IGNORE INTO documents` + `INSERT INTO jobs`（`jobId = "job_" + 16位hex`，`workflowId = "quote-" + jobId`）。若 `(supplier_id, file_sha256)` 已存在，直接查出已有 `documents` 与 `jobs` 记录并标记 `deduplicated = true`。
3. 若任务状态仍为 `PENDING`（包括首次创建或上次 API 写完 DB 后但在调用 Temporal 前崩溃），使用确定性 `workflowId` 调用 `WorkflowClient.start(stub::processQuote, input)`，设置 `WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE`；若捕获 `WorkflowExecutionAlreadyStarted`，视为幂等成功并忽略。
4. 首次创建返回 HTTP `202 Accepted`（`deduplicated=false`），重复上传返回 HTTP `200 OK`（`deduplicated=true`）。

### 3.2 Activity 划分与重试策略

| Activity 方法 | 职责 | 超时 (`StartToClose`) | `RetryOptions` | 失败处理 |
| --- | --- | --- | --- | --- |
| `parsePdf` | 读取原始 PDF，用 PDFBox 按页提取坐标对齐表格与文本，写出 `pages.json` Artifact，更新 DB 状态 | `30s` | `maxAttempts=2` | 无文字层或解析异常返回 `ParsePdfResult(hasTextLayer=false, ...)`，Workflow 转 `NEEDS_REVIEW` |
| `extractQuote` | 读取 `pages.json`，调用 `QuoteExtractor` 抽取候选明细，写出 `extraction.json` | `60s` | `initialInterval=1s`, `backoffCoefficient=2.0`, `maxAttempts=3`；`PermanentExtractionException` 设 `doNotRetry` | 瞬时超时/429/5xx 由 Temporal 自动重试；**重试耗尽后** Workflow 捕获 `ActivityFailure`，写入原因 `EXTRACTION_FAILED_AFTER_RETRIES` 与 `V009_EXTRACTION_FAILED` 并转 `NEEDS_REVIEW` |
| `validateQuote` | 读取 `pages.json` 与候选明细，调用纯函数 `QuoteValidator.validate(...)`，更新 DB 候选快照/问题列表/状态 | `15s` | `maxAttempts=3` | 返回 `ValidationResult(passed, issues)` |
| `recordReview` | 幂等写入 `review_records` 审计表与修正前后快照，递增 `jobs.review_version` | `15s` | `maxAttempts=3` | 唯一键 `(job_id, review_version, request_id)` 防重试重复写审计 |
| `ingestQuote` | 单事务写入 `quote_batches`、`quote_items` 并更新 `jobs.status='INGESTED', batch_id=?` | `20s` | `maxAttempts=5` | **强幂等**：基于 `UNIQUE(source_document_id)`，重试时若批次已存在，补齐 `jobs` 状态并直接返回已有 `batchId` |
| `markTerminalStatus` | 更新终态（`REJECTED` / `EXPIRED`）与原因到 SQLite | `15s` | `maxAttempts=5` | 幂等更新 |

### 3.3 人工复核通道：`@UpdateMethod` + `@UpdateValidatorMethod`
使用 Temporal Java SDK 原生 Workflow Update 处理 `POST /jobs/{job_id}/review`：
- **Workflow 接口**：
  ```java
  @WorkflowInterface
  public interface QuoteIngestionWorkflow {
      @WorkflowMethod
      WorkflowResult processQuote(WorkflowInput input);

      @UpdateMethod
      ReviewUpdateResult submitReview(ReviewCommand command);

      @UpdateValidatorMethod(updateName = "submitReview")
      void validateSubmitReview(ReviewCommand command);

      @QueryMethod
      WorkflowStateSnapshot getState();
  }
  ```
- **并发与状态校验（`@UpdateValidatorMethod`）**：
  - 校验当前处于 `NEEDS_REVIEW`，否则抛 `ApplicationFailure.newNonRetryableFailure("...", "INVALID_JOB_STATE")` -> Controller 映射为 HTTP `409 INVALID_JOB_STATE`。
  - 校验 `command.expectedReviewVersion() == this.reviewVersion`，否则抛 `ApplicationFailure.newNonRetryableFailure("...", "VERSION_CONFLICT")` -> Controller 映射为 HTTP `409 VERSION_CONFLICT`。
  - 校验当前没有另一笔正在处理中的复核请求（`!this.processingReview`），防止同版本并发竞态。
- **同步执行与返回（`@UpdateMethod`）**：
  - `REJECT`：落盘审计 -> 标记 `REJECTED` -> 唤醒主循环结束 Workflow -> 同步返回 `{status: "REJECTED", ...}`。
  - `SUBMIT_CORRECTIONS`：复用 `validateQuote` Activity 执行二次校验 -> 落盘审计并递增 `reviewVersion`：
    - 若校验仍不通过 -> 状态保持 `NEEDS_REVIEW`，同步返回 `validationPassed=false` 与最新 `issues` 列表。
    - 若校验通过 -> 在主循环或当前步执行 `ingestQuote` Activity 完成事务入库 -> 同步返回 `status="INGESTED"`, `validationPassed=true`, `batchId=...`。
- **复核超时 SLA**：
  - 主循环调用 `boolean completed = Workflow.await(reviewTimeout, () -> this.finished);`（默认 7 天，配置项 `app.workflow.review-timeout-seconds`，测试中可注入 2 秒或用 `TestWorkflowEnvironment.sleep(...)` 瞬时快进验证！）。超时未完成则调用 `markTerminalStatus(EXPIRED)` 结束。

---

## 4. PDF 坐标对齐表格解析策略（Apache PDFBox 3）

普通 `PDFTextStripper.getText()` 在表格 PDF 上容易打乱列顺序。本系统在 `PdfQuoteParser` 中基于 PDFBox 3 实现确定性表格保序提取：
1. 逐页提取（`pageNo` 从 1 开始），重写 `PDFTextStripper.writeString(String text, List<TextPosition> textPositions)` 收集每个文本块的 `(x, y, width, text)`。
2. **行聚簇**：按 `y` 坐标升序分组，容差 `±2.5pt` 内的文本归为同一视觉行。
3. **列分隔保留**：同一行内按 `x` 坐标升序排列；相邻文本块水平间距超过阈值（如 `> 1.8 * avgCharWidth` 或 `> 10pt`）时插入 ` | ` 列分隔符，否则拼接为同一单元格文本。这样表格行天然变成 `SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00 | CNY | 800.00` 的整洁格式。
4. **跨页表格续接**：调用 LLM 时将各页按 `=== PAGE 1 === ... === PAGE 2 ===` 合并传入，使第 2 页无表头续表仍能共享第 1 页表头，且每行精确标注实际 `page_no`；超过 `32,000` 字符时按页分块并携带第 1 页表头上下文。
5. **扫描件检测**：整份 PDF 提取出的非空白字符数 `< 20` 时，直接返回 `hasTextLayer = false`，由 Workflow 转 `NEEDS_REVIEW`（`V000_NO_TEXT_LAYER`）。

---

## 5. 三层确定性校验引擎（`QuoteValidator`）

纯 Java 无状态组件，不依赖 DB、文件或网络，支持毫秒级高频单元测试与评测脚本直接复用：

1. **防线一（Schema 与基础规则）**：非空字段检查、`BigDecimal` 严格大于 0（`quantity > 0`、`unit_price > 0`、`line_subtotal >= 0`）、币种白名单、行号 `>= 1` 且单内唯一、明细列表非空。
2. **防线二（原文证据存在性 + 字段一致性反查）**：
   - **存在性（`V003`）**：`page_no` 在有效页码范围内，归一化后的 `evidence.quote` 必须是对应页归一化 `page_text` 的子串。
   - **数值反查（`V004`/`V005`）**：从 `evidence.quote` 中剥离字母前缀编号（如 `SKU-1001`）后正则提取全部数字（支持千分位 `1,250.00`）转为 `BigDecimal`，校验 `unit_price` 与 `quantity` 分别存在 `compareTo(...) == 0` 的数值匹配。
   - **单位反查（`V006`）**：通过 `UnitNormalizer` 维护互斥包装单位词典（`BOX` / `PACK` / `PIECE` / `SET` / `DOZEN` / `KG` / `G` / `TON` / `METER` / `LITER`），从 `evidence.quote` 识别单位集合（中文单位优先识别紧跟数字、`/` 或表格分隔符 `|` 后的单位，防品名如“箱式外壳”干扰；英文单位严格词边界匹配），校验识别集合非空且包含 `canonicalUnit(item.unit)`。
   - **币种反查（`V007`）**：若 `evidence.quote` 显式包含币种符号/词（`¥`/`元`/`RMB`/`CNY` vs `$`/`USD` vs `€`/`EUR`），必须与 `item.currency` 一致。
3. **防线三（`BigDecimal` 算术校验，`V008`）**：
   - 当 `line_subtotal != null` 时，校验 `quantity.multiply(unitPrice).subtract(lineSubtotal).abs().compareTo(new BigDecimal("0.01")) <= 0`。
   - 原单本身算错时，仅允许人工复核显式设置 `overrideSubtotalMismatch = true` 且 `overrideReason` 非空（>= 4 字符）放行，并完整留痕审计。

---

## 6. SQLite 并发与事务一致性设计

1. **连接配置**：通过 `SQLiteConfig` 初始化连接，强制开启：
   - `PRAGMA journal_mode = WAL;`
   - `PRAGMA synchronous = NORMAL;`
   - `PRAGMA foreign_keys = ON;`
   - `PRAGMA busy_timeout = 5000;`
2. **事务隔离与防锁冲突**：写操作使用 `BEGIN IMMEDIATE`（在 `SqliteTransactionRunner` 封装中统一管理），避免并发读升级写锁触发 `SQLITE_BUSY`；连接池大小保守配置（如 HikariCP `maximumPoolSize=4`，或写操作串行锁 + WAL 并发读）。
3. **十进制持久化**：所有金额、数量列定义为 `TEXT`，写入前用 `BigDecimal.stripTrailingZeros().toPlainString()` 或保留规范小数位的 `toPlainString()`，严禁使用 SQLite `REAL`。
4. **写库幂等与崩溃钩子**：`ingestQuote` 先查 `quote_batches` 是否已有 `source_document_id`，有则直接补齐 `jobs` 状态并返回已有 `batchId`；新写入完成 `COMMIT` 后预留仅测试开关启用的 `FaultInjector.afterIngestCommit(jobId)` 钩子，用于确定性复现“提交后崩溃重试”。

---

## 7. Maven 项目目录结构蓝图

```text
D:\Aprogram\workflow\
├── AGENTS.md
├── README.md
├── pom.xml
├── .gitignore
├── docs/
│   ├── PRD.md
│   ├── DESIGN.md
│   ├── SPEC.md
│   ├── EVAL_AND_TEST_PLAN.md
│   └── IMPLEMENTATION_PLAN.md
├── src/
│   ├── main/
│   │   ├── resources/
│   │   │   ├── application.yml
│   │   │   └── db/schema.sql
│   │   └── java/com/quote/workflow/
│   │       ├── QuoteWorkflowApplication.java
│   │       ├── config/
│   │       │   ├── AppProperties.java
│   │       │   ├── JacksonConfig.java
│   │       │   ├── SqliteConfig.java
│   │       │   └── TemporalConfig.java
│   │       ├── domain/
│   │       │   ├── JobStatus.java
│   │       │   ├── ReviewAction.java
│   │       │   ├── CanonicalUnit.java
│   │       │   ├── CurrencyCode.java
│   │       │   ├── EvidenceSpan.java
│   │       │   ├── QuoteHeader.java
│   │       │   ├── QuoteLineItem.java
│   │       │   ├── QuoteCandidate.java
│   │       │   ├── ParsedPage.java
│   │       │   ├── ValidationIssue.java
│   │       │   ├── UnitNormalizer.java
│   │       │   └── QuoteValidator.java
│   │       ├── storage/
│   │       │   ├── BlobStore.java
│   │       │   ├── LocalBlobStore.java
│   │       │   ├── SqliteTransactionRunner.java
│   │       │   ├── QuoteRepository.java
│   │       │   └── SqliteQuoteRepository.java
│   │       ├── parsing/
│   │       │   └── PdfQuoteParser.java
│   │       ├── extraction/
│   │       │   ├── QuoteExtractor.java
│   │       │   ├── TransientExtractionException.java
│   │       │   ├── PermanentExtractionException.java
│   │       │   ├── OpenAiCompatibleQuoteExtractor.java
│   │       │   ├── RuleBasedQuoteExtractor.java
│   │       │   └── FakeQuoteExtractor.java
│   │       ├── temporal/
│   │       │   ├── WorkflowDtos.java
│   │       │   ├── FaultInjector.java
│   │       │   ├── QuoteActivities.java
│   │       │   ├── QuoteActivitiesImpl.java
│   │       │   ├── QuoteIngestionWorkflow.java
│   │       │   ├── QuoteIngestionWorkflowImpl.java
│   │       │   └── WorkerLauncher.java
│   │       ├── api/
│   │       │   ├── ApiDtos.java
│   │       │   ├── QuoteService.java
│   │       │   ├── QuoteController.java
│   │       │   └── GlobalExceptionHandler.java
│   │       └── eval/
│   │           ├── SyntheticDatasetGenerator.java   # 生成 40 份多模板中文 PDF + Ground Truth
│   │           └── EvalRunner.java                  # Holdout 规则基线 vs LLM 评测与报告输出
│   └── test/
│       └── java/com/quote/workflow/
│           ├── unit/
│           │   ├── UnitNormalizerTest.java
│           │   ├── QuoteValidatorTest.java
│           │   ├── PdfQuoteParserTest.java
│           │   ├── SqliteQuoteRepositoryTest.java
│           │   └── EvalPipelineTest.java
│           ├── integration/
│           │   ├── QuoteWorkflowPathsTest.java      # FUNC-01 ~ FUNC-10
│           │   └── QuoteApiE2eTest.java             # MockMvc + TestWorkflowEnvironment
│           └── fault/
│               └── FaultRecoveryTest.java           # 4 类故障注入专项验收
└── eval/
    ├── dataset/                                     # 生成的 40 份 PDF + manifest.json + ground_truth/
    └── reports/                                     # holdout_report.json & holdout_report.md
```
