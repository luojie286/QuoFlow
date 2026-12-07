# 供应商报价单审核入库 Workflow — 测试、故障注入与评测方案（EVAL & TEST PLAN）

- **文档版本**：v1.1（Java 21 + JUnit 5 + Temporal Testing + PDFBox 3）
- **核心目标**：确保系统在**功能正确性**、**四类核心故障恢复**以及**留出集抽取质量（重点关注零错误自动放行）**三个维度上均可通过 `mvn test` 与 Maven 评测命令 100% 确定性复现验证。

---

## 1. 分层测试架构

| 层级 | 包路径 | 依赖 | 运行速度 | 覆盖目标 |
| --- | --- | --- | --- | --- |
| **单元测试（Unit）** | `com.quote.workflow.unit` | 纯本地内存/临时 SQLite（`@TempDir`） | < 5s | 单位/币种归一化、三层校验规则（`V000`～`V009`）、PDFBox 表格解析、SQLite WAL 幂等事务 |
| **集成测试（Integration）** | `com.quote.workflow.integration` | Temporal `TestWorkflowEnvironment` + Spring `MockMvc` + `FakeQuoteExtractor` | < 20s | 10 条完整业务路径（`FUNC-01`～`FUNC-10`）与 HTTP REST API 全契约校验 |
| **故障注入测试（Fault）** | `com.quote.workflow.fault` | `TestWorkflowEnvironment` + `WorkerFactory` 重启 + `WorkflowReplayer` + `FaultInjector`（及可选真实 Temporal CLI 子进程测试） | < 30s | 4 类必测分布式故障场景（见第 3 节） |
| **真实模型冒烟测试（Smoke）** | `com.quote.workflow.smoke` | 需环境变量 `LLM_API_KEY`（JUnit `@EnabledIfEnvironmentVariable`） | ~15s | 端到端验证 OpenAI 兼容 Structured Output |

---

## 2. 功能验收用例矩阵（必须全部自动化）

使用确定性 `FakeQuoteExtractor`（按 `supplierId` / `documentId` / 预设场景返回固定结果）覆盖以下 10 条路径：

| 用例编号 | 场景 | 预期状态流转 | 核心断言 |
| --- | --- | --- | --- |
| `FUNC-01` | 正常报价单自动入库 | `PENDING -> PARSING -> EXTRACTING -> VALIDATING -> INGESTING -> INGESTED` | `batch_id` 非空；`quote_batches` 有 1 条、`quote_items` 行数与 `BigDecimal` 金额完全匹配且保留 `evidence_page_no` 与 `evidence_quote` |
| `FUNC-02` | 单位冲突转人工（原文 `80元/箱` 抽成 `80元/件`） | `... -> VALIDATING -> NEEDS_REVIEW` | `issues` 含 `V006_EVIDENCE_UNIT_MISMATCH`；报价库 0 写入 |
| `FUNC-03` | 小计算术不符转人工（`10 * 80 != 850`） | `... -> VALIDATING -> NEEDS_REVIEW` | `issues` 含 `V008_SUBTOTAL_MISMATCH`；报价库 0 写入 |
| `FUNC-04` | 人工修正后**仍有错**被二次校验拦截 | `NEEDS_REVIEW -> VALIDATING -> NEEDS_REVIEW` | Update 返回 `validation_passed=false`；`review_version` 递增；`review_records` 记录修正前后快照与 `validation_passed=0` |
| `FUNC-05` | 人工修正合法后通过二次校验并入库 | `NEEDS_REVIEW -> VALIDATING -> INGESTING -> INGESTED` | Update 返回 `validation_passed=true` 与 `batch_id`；`review_records` 完整留痕；入库明细为修正后值 |
| `FUNC-06` | 原单算错小计，人工显式填写 `override_subtotal_mismatch=true` + `override_reason` 放行 | `NEEDS_REVIEW -> VALIDATING -> INGESTING -> INGESTED` | 仅当 `override_reason` 长度 `>= 4` 时通过；`quote_items.override_reason` 落库可追溯 |
| `FUNC-07` | 人工驳回报价单 | `NEEDS_REVIEW -> REJECTED` | `quote_batches` 0 写入；`review_records` 记录驳回原因；再次提交复核返回 `409 INVALID_JOB_STATE` |
| `FUNC-08` | 并发/过期版本提交复核（乐观锁） | 同一 `expected_review_version` 提交 2 次 | 第 1 次返回 `200`，另 1 次返回 `409 VERSION_CONFLICT` |
| `FUNC-09` | 无文字层扫描 PDF | `PENDING -> PARSING -> NEEDS_REVIEW` | `issues` 含 `V000_NO_TEXT_LAYER`，不调用 LLM，不入库 |
| `FUNC-10` | 人工复核超时（`TestWorkflowEnvironment.sleep` 快进或短 SLA） | `NEEDS_REVIEW -> EXPIRED` | 超时后自动置 `EXPIRED`，报价库 0 写入 |

---

## 3. 四类故障注入验收设计（100% 确定性复现）

严禁靠随机 `Thread.sleep` 碰运气，全部通过可控 `FaultInjector`、并发栅栏（`CountDownLatch`）与真实 Temporal 重放机制精确复现：

### 故障 1：模型超时 / 瞬时失败与重试耗尽
- **子用例 1A（瞬时超时重试成功）**：配置 `FakeQuoteExtractor` 前 2 次调用抛出 `TransientExtractionException("LLM read timeout")`，第 3 次返回合法候选明细。
  - **断言**：Activity 共执行 3 次（`attempt == 3`）后成功，任务最终 `INGESTED`，`quote_batches` 仅 1 条记录。
- **子用例 1B（重试耗尽转人工）**：配置 `FakeQuoteExtractor` 连续 3 次抛出 `TransientExtractionException`。
  - **断言**：Workflow 捕获 `ActivityFailure` 后**不崩溃、不丢任务**，状态转为 `NEEDS_REVIEW`，`failure_reason == "EXTRACTION_FAILED_AFTER_RETRIES"`，`issues` 含 `V009_EXTRACTION_FAILED`。随后人工通过 `POST /jobs/{job_id}/review` 手工补充合法明细 -> 二次校验通过 -> 正常进入 `INGESTED`。

### 故障 2：等待人工复核时强制终止并重启 Worker（Durable Replay）
- **默认自动化验收（无需外部进程，`mvn test` 必跑）**：
  1. 启动 `TestWorkflowEnvironment` 与 Worker A（注册 `QuoteIngestionWorkflowImpl` 与 Activities，并记录 `extractQuote` 调用次数 `AtomicInteger extractCallCount`）。
  2. 提交一份触发 `V006_EVIDENCE_UNIT_MISMATCH` 的报价单，等待状态变为 `NEEDS_REVIEW`（确认 `extractCallCount.get() == 1`）。
  3. **强制终止 Worker A**：调用 `workerFactoryA.shutdownNow()` 并 `awaitTermination`，彻底销毁原有 Worker 实例与内存中的 Workflow 粘性缓存（Sticky Cache）。
  4. **拉起全新 Worker B**：基于同一 `WorkflowClient`（同一个 Temporal 服务端 Event History）和同一 SQLite 数据库文件，新建 `WorkerFactory.newInstance(client)` + 新 `Worker` 并启动。
  5. 向 API / Workflow 提交人工复核修正（将单位修正为 `箱`）。
  6. 额外导出该 Workflow 的完整 `WorkflowExecutionHistory`，使用 `WorkflowReplayer.replayWorkflowExecution(history, QuoteIngestionWorkflowImpl.class)` 校验**零非确定性异常（NonDeterministicException）**。
- **断言**：
  - 新 Worker B 通过 Replay Event History 自动恢复等待态并处理 Update，**`extractCallCount.get()` 仍为 `1`**（绝未重复调用 PDF 解析与 LLM 抽取）；
  - 任务成功进入 `INGESTED`，`quote_batches` 仅 1 条；
  - `WorkflowReplayer` 确定性重放校验通过。
- **扩展真实进程测试（可选 Profile）**：当本机运行 `temporal server start-dev` 时，可通过 `@EnabledIfEnvironmentVariable(named = "TEMPORAL_LIVE_ADDRESS", ...)` 运行独立 JVM 子进程（`ProcessBuilder` 启动 `WorkerLauncher` -> `destroyForcibly()` -> 重启）验证 OS 进程级恢复。

### 故障 3：重复上传（并发 + 串行去重）
- **步骤**：
  1. 针对同一 `supplier_id` 与同一 PDF 字节数组，使用 `ExecutorService` + `CountDownLatch` 同时并发发起 **10 个** `POST /documents` 请求。
  2. 待任务完成后，再串行发起第 11 次上传。
- **断言**：
  - 11 次请求返回**完全相同的 `job_id` 与 `document_id`**；
  - 严格仅有 **1 次**返回 HTTP `202`（`deduplicated = false`），其余 **10 次**返回 HTTP `200`（`deduplicated = true`）；
  - SQLite 中 `documents`、`jobs`、`quote_batches` 均仅有 **1 条**记录。

### 故障 4：数据库 `COMMIT` 成功后、Activity 返回前崩溃（写库幂等）
- **步骤**：
  1. 开启 `FaultInjector.armCrashAfterIngestCommitOnce(jobId)`（仅对首次触发抛出异常）。
  2. `ingestQuote` Activity 在真实 SQLite `conn.commit()` 完成之后、`return batchId` 之前，触发钩子抛出 `RuntimeException("Simulated crash after SQLite commit")`。
  3. Temporal 检测到 Activity 失败并自动发起第 2 次重试。
- **断言**：
  - 第 1 次调用已完成 `COMMIT` 并抛异常；
  - 第 2 次重试命中 `UNIQUE(source_document_id)` 幂等路径（不报约束异常、不重复插入），直接返回同一个 `batchId`；
  - 最终状态为 `INGESTED`，`quote_batches` 数量严格为 `1`，`quote_items` 数量等于原单行数。

---

## 4. 抽取评测方案（40 份多模板中文合成报价单）

### 4.1 确定性合成数据集（Java + Apache PDFBox 3）
编写 `SyntheticDatasetGenerator`（主类入口，支持 `mvn exec:java`，固定随机种子 `seed = 20261207L`），生成 **40 份**带文字层的 PDF 报价单及精确 Ground Truth JSON（含每单是否为脏单的标注 `expectAutoApprove`）。

**中文字体嵌入要求**：
- 自动按顺序查找系统 TrueType 中文字体（Windows：`C:\Windows\Fonts\simhei.ttf`、`msyh.ttc`、`simsun.ttc`、`STZHONGS.TTF`；Linux：`/usr/share/fonts/...`），也支持通过 `--font-path` 显式传入。
- 使用 `PDType0Font.load(document, fontFile)` 嵌入字体，生成后立即用 `PdfQuoteParser` 回读校验中文字段与数字 100% 可提取、无乱码。

**10 套视觉/排版模板（严格按模板切分 Dev / Holdout）**：
- **Dev 集（T01～T06，每模板 4 份，共 24 份）**：
  - `T01`：标准中式网格表格（物料编码/品名/数量/单位/单价/小计，`CNY`）。
  - `T02`：英文外贸 Commercial Quotation（Item Code / Description / Qty / UOM / Unit Price / Amount，`USD`）。
  - `T03`：紧凑单价格式（`80.00元/箱`，含千分位逗号如 `1,250.00`）。
  - `T04`：无小计列报价单（仅数量与单价，验证可选小计逻辑）。
  - `T05`：两页跨页续表（第 2 页无表头，18～24 行明细）。
  - `T06`：异构列名与中英单位混排（`RMB`/`¥`、`CTN`/`PCS`）。
- **Holdout 留出集（T07～T10，每模板 4 份，共 16 份；严禁针对性硬编码）**：
  - `T07`：左右分栏单头 + 无线框横线极简表格 + 中文单位（`盒`/`打`/`套`）。
  - `T08`：中英双语表头 + 跨页表格 + 干扰备注段（含历史价格与运费说明）。
  - `T09`：列顺序打乱（品名在前、单价在数量前、SKU 在末尾）+ `EUR` / `HKD`。
  - `T10`：**对抗脏单模板**：
    - 供应商原单自己算错小计（`quantity * unit_price != line_subtotal`）——正确系统**必须拦截**；
    - 某行缺失单位或缺失单价——**必须拦截**；
    - 易混淆词干扰（品名含“箱式外壳”，实际计价单位为“台”）。

### 4.2 对比方案与评测指标
在完全相同的 **Holdout 集（16 份）** 上运行 `EvalRunner`，对比 `RuleBasedQuoteExtractor`（规则基线）与 `OpenAiCompatibleQuoteExtractor`（LLM 方案），两者共用同一套 `QuoteValidator`：

1. **字段级准确率（Field Accuracy）**：按 `sku` / 行序对齐，统计 `sku`、`quantity`、`canonical_unit`、`unit_price`、`currency`、`line_subtotal` 的精确匹配率（数值按 `BigDecimal.compareTo == 0`）。
2. **整单完全正确率（Exact Document Match）**：整单所有行核心字段 100% 正确的文档占比。
3. **错误自动放行数（False Pass Count）—— 最核心安全指标**：
   - `QuoteValidator` 放行（`issues.isEmpty()`），但实际该单是**脏单**（`expectAutoApprove == false`）或**任意核心字段与 Ground Truth 不一致**的文档数（及行级计数）。目标：**`0`**。
4. **人工复核率（Human Review Rate）**：被拦截转入 `NEEDS_REVIEW` 的文档占比。
5. **自动放行准确率（Auto-Approve Precision）**：自动放行文档中 100% 正确的比例。

### 4.3 报告产物
运行 `EvalRunner` 自动输出：
- `eval/reports/holdout_report.json`（完整逐单结果、指标、时间戳、模型信息）
- `eval/reports/holdout_report.md`（规则基线 vs LLM 方案对比表格 + False Pass 根因分析）
