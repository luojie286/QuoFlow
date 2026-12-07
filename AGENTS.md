# AGENTS.md — AI 协作开发约束与工程守则（Java 21）

本文件对在此仓库中执行编码、测试、重构与评测的所有 AI Agent 具有**强制约束力**。在编写任何代码之前，必须先完整阅读以下文档并严格按契约执行：

1. `docs/PRD.md`（业务边界与非目标）
2. `docs/DESIGN.md`（架构分层、Temporal Java SDK 编排与目录蓝图）
3. `docs/SPEC.md`（API、Java `record` 模型、SQLite DDL、校验规则 ID 唯一契约）
4. `docs/EVAL_AND_TEST_PLAN.md`（10 条功能用例、4 类故障注入与评测指标）
5. `docs/IMPLEMENTATION_PLAN.md`（M0～M6 实施顺序与退出门槛）

---

## 1. 核心架构红线（绝不可违反）

### 1.1 金融与数值精度红线
- **严禁使用 `double`、`float`、`Double`、`Float`** 表示、传递、计算或存储 `quantity`、`unitPrice`、`lineSubtotal` 或任何金额/数量差值。
- 必须全程使用 `java.math.BigDecimal`；构造 `BigDecimal` 必须使用 `new BigDecimal(String)`（禁止 `new BigDecimal(double)`）；比较数值相等必须使用 `compareTo(...) == 0`（禁止 `equals` 比较不同 scale 的 `80` 和 `80.00`）。
- SQLite 中必须以 `TEXT` 存储十进制字符串（禁止 `REAL`）；Jackson 序列化必须开启 `WRITE_BIGDECIMAL_AS_PLAIN` 与 `@JsonFormat(shape = JsonFormat.Shape.STRING)`。

### 1.2 Temporal Java SDK 确定性红线（Determinism）
- `QuoteIngestionWorkflowImpl` 及 Workflow 代码路径内：
  - **禁止**直接执行文件 I/O、HTTP 调用、JDBC 数据库访问、`System.currentTimeMillis()`、`Instant.now()`、`LocalDateTime.now()`、`UUID.randomUUID()`、`Thread.sleep()`、`new Random()` 或读取环境变量。
  - 时间统一用 `Workflow.currentTimeMillis()`，等待用 `Workflow.await(Duration, Supplier)`，随机 ID 用 `Workflow.randomUUID()`，日志用 `Workflow.getLogger(...)`。
  - 所有外部 I/O 必须封装在 `QuoteActivitiesImpl` 中。
- **禁止把 PDF 字节数组或大段提取文本放进 Temporal Event History**：必须由 `LocalBlobStore` 落盘，Workflow 与 Activity 之间只传递路径/ID 与精简 DTO。
- 所有写库与审计 Activity（特别是 `recordReview` 与 `ingestQuote`）必须**天然幂等**，能安全承受 Temporal 的 At-least-once 重试。
- Temporal `WorkflowClient` 必须配置与 API 一致的 Jackson `DataConverter`（避免 `BigDecimal` 经由 Temporal 反序列化退化为 `Double`）。

### 1.3 三层校验与防幻觉红线
- **严禁把原文证据校验简化为“仅做子串存在检查”**。必须完整实现 `docs/SPEC.md` 第 4 节全部规则（`V000`～`V009`）：
  - `V003` 原文存在性校验；
  - `V004`/`V005`/`V006`/`V007` 原文片段内反查数值、互斥包装单位组（`BOX`/`PACK`/`PIECE`/`SET`/`DOZEN`）与币种一致性，且必须防 SKU 编号与品名干扰（如“箱式外壳”不应被误识别为 `BOX` 计价单位）；
  - `V008` `BigDecimal` 算术小计核对（仅当 `overrideSubtotalMismatch == true` 且 `overrideReason` 非空且长度 `>= 4` 时允许人工覆盖）。
- **人工修正闭环不可绕过**：`@UpdateMethod` 收到 `SUBMIT_CORRECTIONS` 后，必须复用完全相同的 `QuoteValidator.validate(...)` 校验；不通过时必须保持 `NEEDS_REVIEW` 并同步返回最新 `issues`，严禁直接入库。

### 1.4 数据一致性与 SQLite 并发红线
- SQLite 连接必须强制开启：`journal_mode=WAL`、`synchronous=NORMAL`、`foreign_keys=ON`、`busy_timeout=5000`。
- 写事务与去重判断必须使用 `BEGIN IMMEDIATE`，避免并发升级锁导致 `SQLITE_BUSY`。
- `quote_batches`、`quote_items` 写入与 `jobs.status = 'INGESTED'` 更新必须在**同一个事务**中原子提交。
- 严禁在未检查 `(supplier_id, file_sha256)` 唯一性的情况下创建第二个任务或启动第二个 Workflow。

---

## 2. 测试与故障注入红线（防造假）

1. **禁止弱化测试或绕过真实故障机制**：
   - 故障 2（等待复核时重启 Worker）必须真正调用 `workerFactoryA.shutdownNow()` 并创建全新的 `WorkerFactory` + `Worker` 接管未完成的 Workflow，断言 `extractCallCount == 1`（未重跑抽取），并必须通过 `WorkflowReplayer.replayWorkflowExecution(...)` 校验确定性重放。
   - 故障 4（数据库提交后崩溃）必须在真实 SQLite `conn.commit()` 之后通过 `FaultInjector` 抛出异常触发 Temporal 真实 Activity 重试，验证幂等返回同一 `batchId` 且无重复明细。
   - 故障 3（重复上传）必须使用 `ExecutorService` + `CountDownLatch` 发起真实 10 线程并发上传 + 1 次串行上传，断言严格 1 次 HTTP `202`、10 次 HTTP `200`、数据库仅 1 条批次。
2. **故障注入钩子隔离**：`FaultInjector` 默认处于关闭状态，仅在测试代码中显式武装（arm）并在 `@AfterEach` 中复位，不得影响正常逻辑。
3. **禁止跳过失败测试**：未经用户明确批准，不得对失败用例添加 `@Disabled` 或降低断言标准。

---

## 3. 抽取评测完整性红线（防数据泄露与虚报）

1. **严禁针对 Holdout 模板（`T07`～`T10`）硬编码特判规则或把 Holdout 样本写进 Prompt**：
   - `RuleBasedQuoteExtractor` 和 `OpenAiCompatibleQuoteExtractor` 的 Prompt 只能依据通用报价单规律和 Dev 集（`T01`～`T06`）调优。
2. **严禁伪造评测报告数据**：
   - `eval/reports/holdout_report.json` / `.md` 必须由 `EvalRunner` 实际运行产出。
   - 若环境中未配置真实 `LLM_API_KEY`，只能如实运行并输出规则基线报告，并提示用户配置环境变量后补跑 LLM 对比，**严禁编造模型准确率**。
3. **中文合成 PDF 必须验证可读性**：`SyntheticDatasetGenerator` 必须通过 `PDType0Font` 嵌入真实中文字体，且 `EvalPipelineTest` 必须使用 `PdfQuoteParser` 回读验证中文字段与金额无乱码。

---

## 4. 开发与交付工作流

1. **严格按 Milestone 推进**：依照 `docs/IMPLEMENTATION_PLAN.md` 从 `M0` 到 `M6` 依次实现，每完成一个 Milestone 必须先跑通其 Maven 退出门槛命令，再进入下一个。
2. **严控范围**：严格遵守 `docs/PRD.md` 第 5 节 Non-Goals——不要擅自引入前端 UI、Redis、Kafka、PostgreSQL、MyBatis/JPA 复杂 ORM、Spring Security 或 Docker/K8s 配置。
3. **保持契约一字不差**：HTTP 路径、状态码、snake_case JSON 字段名、错误码、规则 ID 与表结构必须与 `docs/SPEC.md` 完全一致；若确有必要调整，必须同步更新 `docs/SPEC.md`。
4. **交付前必须执行全量验证**：
   ```bash
   mvn clean test
   ```
   确保编译零警告/零错误、全部单元/集成/故障注入测试通过。
5. **依赖卫生与安全**：
   - 优先使用 JDK 21 标准库（如 `java.net.http.HttpClient` 调用 OpenAI 兼容接口）与 `pom.xml` 约定的最小依赖集，禁止随意引入冷门或不兼容库。
   - 严禁在日志或异常堆栈中打印 `LLM_API_KEY`。
