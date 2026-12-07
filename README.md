# 供应商报价单审核入库 Workflow（Java 21）

一个基于 **Java 21 + Spring Boot 3.4 + Temporal Java SDK + Apache PDFBox 3 + SQLite（WAL）** 的后端异步审核入库工作流系统。

系统将不同版式的带文字层 PDF 供应商报价单抽取为统一结构的候选报价明细，为每条明细绑定**原文页码与证据片段**，通过**三层确定性校验引擎**（结构校验 + 原文证据存在性与字段一致性反查 + `BigDecimal` 算术校验）拦截异常，将缺失、冲突或模型重试耗尽的任务转入**人工复核（HITL）**，并在审核通过后通过单事务幂等写入报价库。

---

## 文档索引（实施前必读）

| 文档 | 内容说明 |
| --- | --- |
| [AGENTS.md](./AGENTS.md) | 面向 AI 协作开发的强制工程约束、Java 21/`BigDecimal`/Temporal 确定性红线与防造假守则 |
| [docs/PRD.md](./docs/PRD.md) | 产品需求、核心业务流程、首版范围与 Non-Goals、验收标准 |
| [docs/DESIGN.md](./docs/DESIGN.md) | 系统架构、状态机、Temporal 编排（`@UpdateMethod`/重试/SLA）、PDFBox 表格提取、三层校验设计与 Maven 目录蓝图 |
| [docs/SPEC.md](./docs/SPEC.md) | REST API 精确契约、Java `record` 模型、Jackson 配置、SQLite DDL、校验规则目录（`V000`～`V009`） |
| [docs/EVAL_AND_TEST_PLAN.md](./docs/EVAL_AND_TEST_PLAN.md) | 10 项功能用例、4 类确定性故障注入方案、40 份多模板合成集评测规范 |
| [docs/IMPLEMENTATION_PLAN.md](./docs/IMPLEMENTATION_PLAN.md) | M0～M6 分阶段开发路线图与每阶段 Maven 退出门槛（DoD） |

---

## 核心技术栈

- **运行环境**：Java 21 LTS + Apache Maven 3.9+
- **Web 与框架**：Spring Boot 3.4（Web / Validation / JDBC）、`java.math.BigDecimal`、Jackson
- **工作流编排**：Temporal Java SDK（Durable Execution、`@UpdateMethod` 同步复核与乐观锁校验、Activity 退避重试、复核超时 SLA、`TestWorkflowEnvironment` + `WorkflowReplayer`）
- **文档解析与合成**：Apache PDFBox 3.x（坐标对齐表格提取 + 40 份中文合成报价单生成）
- **LLM 接入**：JDK 21 `java.net.http.HttpClient` 直接对接 OpenAI 兼容 `/v1/chat/completions` Structured Outputs（支持 Fake / 规则基线 / 真实 LLM 可插拔切换）
- **持久化存储**：SQLite（`sqlite-jdbc` + `WAL` + `BEGIN IMMEDIATE` + 唯一键幂等事务）与本地内容寻址文件存储

---

## 给后续执行 AI 的启动指令

按照以下顺序推进即可完整落地本项目：
1. 先通读 `AGENTS.md` 与 `docs/` 目录下全部 5 份文档。
2. 严格按 `docs/IMPLEMENTATION_PLAN.md` 从 **Milestone 0** 到 **Milestone 6** 逐个实施，每完成一个 Milestone 运行对应的 `mvn test` 退出门槛确认通过后再继续。
3. 全部完成后执行 `mvn clean test`、生成 40 份合成报价单数据集并运行规则基线评测脚本，汇报最终验收结果。
