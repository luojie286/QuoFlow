# 供应商报价单审核入库 Workflow — 分阶段实施计划（IMPLEMENTATION PLAN）

- **目标**：基于本机环境（**Java 21 LTS + Apache Maven 3.9**），为后续执行开发的 AI 代理提供清晰、按依赖排序、每步可独立验证的实施路线图。
- **执行原则**：严格按 `M0 -> M6` 顺序推进；**每个 Milestone 必须跑通对应的退出门槛（DoD）命令后，才能进入下一个 Milestone**。

---

## Milestone 0：Maven 项目脚手架与 Spring Boot 基础配置

### 创建文件
- `pom.xml`：
  - `java.version = 21`，`project.build.sourceEncoding = UTF-8`
  - Spring Boot Parent `3.4.x`（`spring-boot-starter-web`, `spring-boot-starter-validation`, `spring-boot-starter-jdbc`, `spring-boot-starter-test`）
  - Temporal Java SDK：`io.temporal:temporal-sdk`（`1.27.x` 或最新稳定版）+ test 范围 `io.temporal:temporal-testing`
  - PDFBox：`org.apache.pdfbox:pdfbox`（`3.0.x`）
  - SQLite：`org.xerial:sqlite-jdbc`（`3.47.x`+）
  - 插件：`maven-compiler-plugin`（Java 21）、`maven-surefire-plugin`（JUnit 5）、`exec-maven-plugin`（方便一键运行合成数据集与评测主类）
- `.gitignore`（忽略 `target/`, `data/`, `.idea/`, `*.iml`, `.env`）
- `src/main/resources/application.yml`（端口、数据目录、SQLite 路径、Temporal 地址/队列、默认复核 SLA 超时、抽取器模式 `fake|rule|llm`、LLM Base URL / API Key / Model）
- `src/main/java/com/quote/workflow/QuoteWorkflowApplication.java`
- `src/main/java/com/quote/workflow/config/AppProperties.java`
- `src/main/java/com/quote/workflow/config/JacksonConfig.java`（统一 `SNAKE_CASE` + `WRITE_BIGDECIMAL_AS_PLAIN` + `USE_BIG_DECIMAL_FOR_FLOATS` + JavaTimeModule）

### 退出门槛（DoD）
- `mvn test-compile` 零错误通过；基础上下文加载测试通过。

---

## Milestone 1：领域模型、单位词典与 SQLite WAL 存储层

### 创建文件
- `src/main/resources/db/schema.sql`（严格对齐 `docs/SPEC.md` 第 3 节 DDL）
- `src/main/java/com/quote/workflow/domain/`：
  - `JobStatus.java`, `ReviewAction.java`, `CanonicalUnit.java`, `CurrencyCode.java`
  - `EvidenceSpan.java`, `QuoteHeader.java`, `QuoteLineItem.java`, `QuoteCandidate.java`, `ParsedPage.java`, `ValidationIssue.java`
  - `UnitNormalizer.java`（币种归一化、`CanonicalUnit` 映射、从 `evidence.quote` 安全提取 `BigDecimal` 数值与结构化位置单位词）
- `src/main/java/com/quote/workflow/storage/`：
  - `BlobStore.java`, `LocalBlobStore.java`（SHA-256、原子 `Files.move` 落盘、Artifact JSON 读写）
  - `SqliteTransactionRunner.java`（强制 `WAL`、`busy_timeout=5000`、`foreign_keys=ON`、`BEGIN IMMEDIATE`）
  - `QuoteRepository.java`, `SqliteQuoteRepository.java`（幂等登记文档+任务、更新任务状态/读模型、写入审计记录、幂等单事务入库、查询任务与批次）
- `src/main/java/com/quote/workflow/config/SqliteConfig.java`
- 单元测试：`UnitNormalizerTest.java`、`SqliteQuoteRepositoryTest.java`

### 退出门槛（DoD）
- `mvn test -Dtest=UnitNormalizerTest,SqliteQuoteRepositoryTest` 全绿（含多线程并发登记同一 `(supplier_id, sha256)` 仅创建 1 条记录测试、重复调用入库幂等返回同一 `batchId` 测试）。

---

## Milestone 2：PDFBox 坐标表格解析与三层确定性校验引擎

### 创建文件
- `src/main/java/com/quote/workflow/parsing/PdfQuoteParser.java`（基于 PDFBox 3 `PDFTextStripper` 坐标行聚簇 + `|` 列分隔符保留，输出 `List<ParsedPage>` 与 `hasTextLayer`）
- `src/main/java/com/quote/workflow/domain/QuoteValidator.java`（纯函数实现 `V000`～`V008` 全部规则）
- 单元测试：
  - `PdfQuoteParserTest.java`（使用 PDFBox 动态在 `@TempDir` 生成单页表格、跨页表格、中文字符与空白扫描 PDF 进行解析断言）
  - `QuoteValidatorTest.java`（逐条覆盖 `V001`～`V008`，重点覆盖「80元/箱 vs 80元/件」、品名含“箱式外壳”干扰、千分位、SKU 数字防误匹配、原单算错及 `overrideReason` 规则）

### 退出门槛（DoD）
- `mvn test -Dtest="com.quote.workflow.unit.*Test"` 全部通过。

---

## Milestone 3：抽取器适配器与 Temporal Java SDK Workflow 编排

### 创建文件
- `src/main/java/com/quote/workflow/extraction/`：
  - `QuoteExtractor.java`, `TransientExtractionException.java`, `PermanentExtractionException.java`
  - `FakeQuoteExtractor.java`（支持正常、单位冲突、算术错误、前 N 次超时后成功、始终超时等可编程场景）
  - `OpenAiCompatibleQuoteExtractor.java`（JDK 21 `HttpClient` + `response_format: json_schema` + 跨页上下文拼接 + 超时与异常分类）
  - `RuleBasedQuoteExtractor.java`（基于表格列关键词与正则的规则基线抽取器）
- `src/main/java/com/quote/workflow/temporal/`：
  - `WorkflowDtos.java`（全部 Workflow/Activity/Update DTO，统一使用自定义 Jackson `DataConverter` 保证 `BigDecimal` 精度与 snake_case 一致）
  - `FaultInjector.java`（默认关闭的测试专用崩溃钩子）
  - `QuoteActivities.java`, `QuoteActivitiesImpl.java`（6 个幂等 Activity）
  - `QuoteIngestionWorkflow.java`, `QuoteIngestionWorkflowImpl.java`（主流程 + `@UpdateMethod` + `@UpdateValidatorMethod` + `@QueryMethod` + `Workflow.await(timeout, ...)`）
  - `WorkerLauncher.java`（可独立启动连接真实 Temporal Server 的入口）
- `src/main/java/com/quote/workflow/config/TemporalConfig.java`（支持 `test-in-memory` 与 `remote` 两种模式，且配置与 API 一致的 Jackson `DataConverter`）
- 集成测试：`QuoteWorkflowPathsTest.java`（基于 `TestWorkflowEnvironment` 完整跑通 `FUNC-01`～`FUNC-10`）

### 退出门槛（DoD）
- `mvn test -Dtest=QuoteWorkflowPathsTest` 全部 10 条核心路径通过。

---

## Milestone 4：Spring Boot REST 接口层与端到端联调

### 创建文件
- `src/main/java/com/quote/workflow/api/`：
  - `ApiDtos.java`（严格对应 `docs/SPEC.md` 第 2 节 Request/Response 与统一 Error Envelope）
  - `QuoteService.java`（协调 BlobStore、Repository 与 Temporal `WorkflowClient`，包含防双写崩溃启动逻辑与 Update 调用）
  - `QuoteController.java`（`POST /documents`、`GET /jobs/{jobId}`、`POST /jobs/{jobId}/review`、`GET /quotes/batches/{batchId}`、`GET /health`）
  - `GlobalExceptionHandler.java`（精准映射 `400`/`404`/`409`/`413`/`422` 与 Temporal `WorkflowUpdateException`/`ApplicationFailure`）
- 端到端测试：`QuoteApiE2eTest.java`（Spring Boot `MockMvc` + 内存 `TestWorkflowEnvironment`，完整覆盖 HTTP 状态码、去重 `202` vs `200`、乐观锁 `409`、二次校验拦截、入库查询）

### 退出门槛（DoD）
- `mvn test -Dtest="com.quote.workflow.integration.*Test"` 全绿。

---

## Milestone 5：四类故障注入专项验收测试

### 创建文件
- `src/test/java/com/quote/workflow/fault/FaultRecoveryTest.java`：
  1. `testLlmTimeoutRetrySuccessAndExhaustionToReview`（前 2 次超时重试成功 + 3 次耗尽转 `NEEDS_REVIEW` 再人工补齐入库）
  2. `testWorkerRestartDuringReviewWithDeterministicReplay`（`WorkerFactory.shutdownNow()` + 新建 `WorkerFactory` 接管 + `extractCallCount == 1` + `WorkflowReplayer` 确定性重放验证）
  3. `testConcurrentAndSerialDuplicateUploads`（10 线程 `CountDownLatch` 并发 + 1 次串行上传，严格 1 次 `202`、10 次 `200`、1 条批次）
  4. `testCrashAfterSqliteCommitBeforeActivityReturn`（真实 `COMMIT` 后触发 `FaultInjector` 抛异常 -> Temporal 重试命中 `UNIQUE(source_document_id)` 幂等返回同一 `batchId`，无重复明细）

### 退出门槛（DoD）
- 连续执行 2 遍 `mvn test -Dtest=FaultRecoveryTest` 全绿（零 flaky）。

---

## Milestone 6：40 份合成报价单评测流水线与全量回归

### 创建文件
- `src/main/java/com/quote/workflow/eval/SyntheticDatasetGenerator.java`（PDFBox 3 + Windows/Linux 自动中文字体探测，生成 10 套模板 × 4 份 = 40 份 PDF、`eval/dataset/manifest.json` 与 `eval/dataset/ground_truth/*.json`）
- `src/main/java/com/quote/workflow/eval/EvalRunner.java`（在 `holdout` 16 份上评测 `RuleBasedQuoteExtractor` 与可选 `OpenAiCompatibleQuoteExtractor`，产出 `eval/reports/holdout_report.json` 与 `eval/reports/holdout_report.md`）
- 单元测试：`EvalPipelineTest.java`（验证 40 份 PDF 全部生成、中文文字层 100% 可被 `PdfQuoteParser` 回读、评测指标与 False Pass 计算逻辑正确）

### 退出门槛（DoD）
- 运行生成器成功产出 40 份 PDF（24 Dev + 16 Holdout）且中文回读无乱码：
  ```bash
  mvn -q exec:java -Dexec.mainClass="com.quote.workflow.eval.SyntheticDatasetGenerator"
  ```
- 运行规则基线评测并产出报告（若已配置 `LLM_API_KEY` 则一并产出 LLM 对比报告）：
  ```bash
  mvn -q exec:java -Dexec.mainClass="com.quote.workflow.eval.EvalRunner" -Dexec.args="--split holdout --baseline-only"
  ```
- 全仓库构建与测试零失败：`mvn clean test`。
