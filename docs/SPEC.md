# 供应商报价单审核入库 Workflow — 技术规范说明书（SPEC）

- **文档版本**：v1.1（Java 21 + Spring Boot 3.4 + Temporal Java SDK）
- **适用范围**：本规范是代码实现、接口测试与评测脚本的**唯一精确契约**。所有 JSON 字段名（snake_case）、枚举值、错误码、校验规则 ID 与表结构均以此文档为准。

---

## 1. 领域枚举与数据模型规范

### 1.1 任务状态枚举（`JobStatus`）
| 值 | 含义 | 是否终态 |
| --- | --- | --- |
| `PENDING` | 已登记文档，等待 Workflow 启动执行 | 否 |
| `PARSING` | 正在提取 PDF 表格与文本 | 否 |
| `EXTRACTING` | 正在调用模型抽取报价明细与原文证据 | 否 |
| `VALIDATING` | 正在执行字段、证据与算术规则校验 | 否 |
| `NEEDS_REVIEW` | 存在校验失败或抽取耗尽，挂起等待人工复核 | 否 |
| `INGESTING` | 校验通过，正在执行事务入库 | 否 |
| `INGESTED` | 已成功事务写入报价库 | 是 |
| `REJECTED` | 人工驳回，未入库 | 是 |
| `EXPIRED` | 等待人工复核超时关闭，未入库 | 是 |

### 1.2 复核动作枚举（`ReviewAction`）
- `SUBMIT_CORRECTIONS`：提交补充/修正后的明细，触发二次校验；通过则自动入库，不通过则保持 `NEEDS_REVIEW`。
- `REJECT`：驳回报价单，记录原因并进入 `REJECTED`。

### 1.3 支持币种与标准单位词典

**标准币种枚举（`CurrencyCode`）**：`CNY`, `USD`, `EUR`, `HKD`, `JPY`
输入/原文币种映射（归一化规则）：
- `CNY` <- `¥`, `￥`, `RMB`, `CNY`, `元`, `人民币`
- `USD` <- `$`, `US$`, `USD`, `美元`
- `EUR` <- `€`, `EUR`, `欧元`
- `HKD` <- `HK$`, `HKD`, `港币`
- `JPY` <- `JPY`, `日元`（中文报价单语境下 `¥` 默认映射为 `CNY`，仅当原文显式出现 `JPY`/`日元` 时映射为 `JPY`）

**标准计价单位词典（`CanonicalUnit`）**：
| 标准单位（Canonical） | 可匹配同义词（大小写不敏感） |
| --- | --- |
| `BOX` | `箱`, `box`, `boxes`, `ctn`, `ctns`, `carton`, `cartons` |
| `PACK` | `盒`, `包`, `袋`, `pack`, `packs`, `pkg`, `bag`, `bags` |
| `PIECE` | `件`, `个`, `支`, `把`, `台`, `张`, `根`, `片`, `pc`, `pcs`, `piece`, `pieces`, `ea`, `each`, `unit`, `units` |
| `SET` | `套`, `组`, `副`, `set`, `sets`, `kit`, `kits` |
| `DOZEN` | `打`, `doz`, `dozen` |
| `KG` | `千克`, `公斤`, `kg`, `kgs`, `kilogram`, `kilograms` |
| `G` | `克`, `g`, `gram`, `grams` |
| `TON` | `吨`, `t`, `ton`, `tons`, `mt` |
| `METER` | `米`, `m`, `meter`, `meters` |
| `LITER` | `升`, `l`, `liter`, `liters` |

> **关键规则**：`BOX`（箱）、`PACK`（盒/包）、`PIECE`（件/个）、`SET`（套）、`DOZEN`（打）属于**互斥包装单位组**，严禁互相匹配。例如原文为 `80 元/箱`（识别为 `BOX`），模型抽取为 `件`（识别为 `PIECE`），必然命中 `V006_EVIDENCE_UNIT_MISMATCH`。

### 1.4 核心 Java 21 `record` 领域模型定义

**JSON 序列化全局规则（Jackson）**：
- API 层与 Temporal `DataConverter` 统一启用 `PropertyNamingStrategies.SNAKE_CASE`（或显式 `@JsonProperty` 保持 JSON 为 snake_case），启用 `JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN` 与 `DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS`。
- 所有 `BigDecimal` 金额与数量字段加 `@JsonFormat(shape = JsonFormat.Shape.STRING)`，确保 JSON 始终输出字符串（如 `"80.00"`），反序列化同时兼容数字和字符串输入。

```java
public record EvidenceSpan(
    int pageNo,           // 1-based 页码
    String quote          // 原文连续证据片段（覆盖价格、单位、数量等关键信息）
) {}

public record QuoteLineItem(
    int lineNo,                                         // >= 1，单内唯一
    String sku,                                         // 商品编号（去空白后非空）
    String itemName,                                    // 商品名称（非空）
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    BigDecimal quantity,                                // 数量，> 0
    String unit,                                        // 原始/确认计价单位，如 "箱"、"件"、"PCS"
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    BigDecimal unitPrice,                               // 单价，> 0
    String currency,                                    // 归一化后 ISO 币种，如 "CNY"
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    BigDecimal lineSubtotal,                            // 可空：原单提供同口径小计时填写
    EvidenceSpan evidence,
    boolean overrideSubtotalMismatch,                   // 仅人工复核可用
    String overrideReason                               // override=true 时必填（>= 4 字符）
) {}

public record QuoteHeader(
    String quoteNumber,
    String quoteDate,                                   // YYYY-MM-DD（可空）
    String defaultCurrency                              // 可空
) {}

public record QuoteCandidate(
    QuoteHeader header,
    List<QuoteLineItem> items
) {}

public record ValidationIssue(
    String ruleId,                                      // 如 "V006_EVIDENCE_UNIT_MISMATCH"
    String severity,                                    // 固定 "ERROR"
    Integer lineNo,                                     // null 表示整单级问题
    String field,                                       // 如 "unit"、"line_subtotal"、"evidence.quote"
    String message,                                     // 人类可读中文说明
    String expected,                                    // 期望值/原文识别值
    String actual                                       // 实际抽取或提交值
) {}
```

---

## 2. HTTP REST API 规范

Base URL 默认为 `http://127.0.0.1:8080`，所有错误响应统一格式：
```json
{
  "error": {
    "code": "ERROR_CODE_ENUM",
    "message": "错误详情说明",
    "details": {}
  }
}
```

### 2.1 `POST /documents` — 上传供应商报价单并登记任务
- **Content-Type**：`multipart/form-data`
- **表单字段**：
  - `supplier_id`（string，必填，长度 1～64，正则 `^[A-Za-z0-9_-]{1,64}$`）
  - `file`（file，必填，PDF 文件，文件头必须以 `%PDF-` 开头，大小 `1 B` ~ `20 MB`）
- **行为**：
  - 计算 `file_sha256` 并检查 `(supplier_id, file_sha256)` 唯一性。
  - **首次上传**：落盘原文件、写入 `documents` + `jobs`、启动 Temporal Workflow，返回 **HTTP `202 Accepted`**。
  - **重复上传**：返回已有 `job_id` 与当前状态（若之前停在 `PENDING` 且未启动 Workflow，幂等补发启动），返回 **HTTP `200 OK`**。
- **响应体**：
```json
{
  "job_id": "job_a1b2c3d4e5f67890",
  "document_id": "doc_9f8e7d6c5b4a3210",
  "supplier_id": "SUP-001",
  "file_sha256": "e3b0c44298fc1c149afbf4c8996fb924...",
  "status": "PENDING",
  "deduplicated": false
}
```
- **错误码**：
  - `400 INVALID_FILE_TYPE`（非 PDF 或魔数不匹配或空文件）
  - `400 INVALID_SUPPLIER_ID`
  - `413 FILE_TOO_LARGE`

### 2.2 `GET /jobs/{job_id}` — 查询任务状态、候选明细、证据与复核记录
- **响应（HTTP `200 OK`）**：
```json
{
  "job_id": "job_a1b2c3d4e5f67890",
  "document_id": "doc_9f8e7d6c5b4a3210",
  "supplier_id": "SUP-001",
  "filename": "quote_2026_001.pdf",
  "file_sha256": "e3b0c442...",
  "status": "NEEDS_REVIEW",
  "review_version": 1,
  "failure_reason": null,
  "batch_id": null,
  "candidate": {
    "header": {
      "quote_number": "Q-2026-088",
      "quote_date": "2026-12-01",
      "default_currency": "CNY"
    },
    "items": [
      {
        "line_no": 1,
        "sku": "SKU-1001",
        "item_name": "不锈钢阀门 DN50",
        "quantity": "10",
        "unit": "件",
        "unit_price": "80.00",
        "currency": "CNY",
        "line_subtotal": "800.00",
        "evidence": {
          "page_no": 1,
          "quote": "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"
        },
        "override_subtotal_mismatch": false,
        "override_reason": null
      }
    ]
  },
  "issues": [
    {
      "rule_id": "V006_EVIDENCE_UNIT_MISMATCH",
      "severity": "ERROR",
      "line_no": 1,
      "field": "unit",
      "message": "抽取单位 '件'(PIECE) 与原文证据识别出的单位 [BOX] 冲突",
      "expected": "BOX",
      "actual": "PIECE"
    }
  ],
  "reviews": [],
  "created_at": "2026-12-07T04:30:00Z",
  "updated_at": "2026-12-07T04:30:05Z"
}
```
- **错误码**：`404 JOB_NOT_FOUND`

### 2.3 `POST /jobs/{job_id}/review` — 提交人工复核决定（同步 Workflow Update）
- **请求体（修正提交）**：
```json
{
  "action": "SUBMIT_CORRECTIONS",
  "reviewer": "buyer_zhangsan",
  "expected_review_version": 1,
  "request_id": "rev_req_001",
  "reason": "核对原件后将第1行单位从件修正为箱",
  "candidate": {
    "header": {
      "quote_number": "Q-2026-088",
      "quote_date": "2026-12-01",
      "default_currency": "CNY"
    },
    "items": [
      {
        "line_no": 1,
        "sku": "SKU-1001",
        "item_name": "不锈钢阀门 DN50",
        "quantity": "10",
        "unit": "箱",
        "unit_price": "80.00",
        "currency": "CNY",
        "line_subtotal": "800.00",
        "evidence": {
          "page_no": 1,
          "quote": "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"
        },
        "override_subtotal_mismatch": false,
        "override_reason": null
      }
    ]
  }
}
```
- **请求体（驳回）**：
```json
{
  "action": "REJECT",
  "reviewer": "buyer_zhangsan",
  "expected_review_version": 1,
  "request_id": "rev_req_002",
  "reason": "该报价单为扫描件且单价模糊，已退回供应商重发"
}
```
- **行为与响应（HTTP `200 OK`）**：
  - `SUBMIT_CORRECTIONS` 且二次校验**通过** -> 事务入库并同步返回：
    ```json
    {
      "job_id": "job_a1b2c3d4e5f67890",
      "status": "INGESTED",
      "review_version": 2,
      "validation_passed": true,
      "batch_id": "batch_1234567890abcdef",
      "issues": []
    }
    ```
  - `SUBMIT_CORRECTIONS` 但二次校验**未通过** -> 状态保持 `NEEDS_REVIEW`，`review_version` 递增，审计记录落库，同步返回 `validation_passed: false` 与最新 `issues`。
  - `REJECT` -> 状态变为 `REJECTED`，返回 `validation_passed: false, batch_id: null, issues: []`。
- **错误码**：
  - `404 JOB_NOT_FOUND`
  - `409 INVALID_JOB_STATE`（任务当前不是 `NEEDS_REVIEW`）
  - `409 VERSION_CONFLICT`（`expected_review_version` 不匹配或同版本并发冲突）
  - `422 VALIDATION_ERROR`（缺少 `reviewer`/`reason`/`request_id`，或 `SUBMIT_CORRECTIONS` 未提供 `candidate`）

### 2.4 `GET /quotes/batches/{batch_id}` — 查询已入库标准报价批次
- **响应（HTTP `200 OK`）**：返回 `quote_batches` 单头信息、`source_document_id`、`job_id` 以及按 `line_no` 升序排列的 `quote_items`（含 `evidence_page_no` 与 `evidence_quote`）。
- **错误码**：`404 BATCH_NOT_FOUND`

### 2.5 `GET /health` — 健康检查
- 返回 `200 OK`：`{"status": "UP"}`。

---

## 3. SQLite 数据库表结构（DDL，`src/main/resources/db/schema.sql`）

```sql
CREATE TABLE IF NOT EXISTS documents (
    id TEXT PRIMARY KEY,                      -- doc_<16hex>
    supplier_id TEXT NOT NULL,
    filename TEXT NOT NULL,
    file_sha256 TEXT NOT NULL,
    file_size_bytes INTEGER NOT NULL,
    storage_path TEXT NOT NULL,               -- 相对 dataDir 的原文件路径
    page_count INTEGER,
    created_at TEXT NOT NULL,                 -- ISO-8601 UTC
    UNIQUE (supplier_id, file_sha256)
);

CREATE TABLE IF NOT EXISTS jobs (
    id TEXT PRIMARY KEY,                      -- job_<16hex>
    document_id TEXT NOT NULL UNIQUE REFERENCES documents(id),
    workflow_id TEXT NOT NULL UNIQUE,         -- quote-<job_id>
    status TEXT NOT NULL,                     -- JobStatus 枚举名
    review_version INTEGER NOT NULL DEFAULT 0,
    failure_reason TEXT,                      -- 如 EXTRACTION_FAILED_AFTER_RETRIES / NO_TEXT_LAYER
    parsed_artifact_path TEXT,                -- pages.json 路径
    candidate_json TEXT,                      -- 最新 QuoteCandidate JSON 快照
    issues_json TEXT NOT NULL DEFAULT '[]',   -- 最新 List<ValidationIssue> JSON
    batch_id TEXT,                            -- 入库成功后关联 quote_batches.id
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS quote_batches (
    id TEXT PRIMARY KEY,                      -- batch_<16hex>
    source_document_id TEXT NOT NULL UNIQUE REFERENCES documents(id),
    job_id TEXT NOT NULL UNIQUE REFERENCES jobs(id),
    supplier_id TEXT NOT NULL,
    quote_number TEXT,
    quote_date TEXT,
    default_currency TEXT,
    item_count INTEGER NOT NULL,
    ingested_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS quote_items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL REFERENCES quote_batches(id) ON DELETE CASCADE,
    line_no INTEGER NOT NULL,
    sku TEXT NOT NULL,
    item_name TEXT NOT NULL,
    quantity TEXT NOT NULL,                   -- BigDecimal plain string
    unit TEXT NOT NULL,
    canonical_unit TEXT NOT NULL,             -- CanonicalUnit 枚举名
    unit_price TEXT NOT NULL,                 -- BigDecimal plain string
    currency TEXT NOT NULL,
    line_subtotal TEXT,                       -- 可空，BigDecimal plain string
    evidence_page_no INTEGER NOT NULL,
    evidence_quote TEXT NOT NULL,
    override_subtotal_mismatch INTEGER NOT NULL DEFAULT 0,
    override_reason TEXT,
    UNIQUE (batch_id, line_no)
);

CREATE TABLE IF NOT EXISTS review_records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id TEXT NOT NULL REFERENCES jobs(id),
    review_version INTEGER NOT NULL,          -- 提交前的版本号
    request_id TEXT NOT NULL,                 -- 幂等键
    action TEXT NOT NULL,                     -- SUBMIT_CORRECTIONS | REJECT
    reviewer TEXT NOT NULL,
    reason TEXT NOT NULL,
    before_candidate_json TEXT,
    after_candidate_json TEXT,
    validation_passed INTEGER NOT NULL,       -- 0 或 1
    issues_after_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    UNIQUE (job_id, review_version, request_id)
);

CREATE INDEX IF NOT EXISTS idx_jobs_status ON jobs(status);
CREATE INDEX IF NOT EXISTS idx_quote_items_sku ON quote_items(sku);
CREATE INDEX IF NOT EXISTS idx_review_records_job ON review_records(job_id, created_at);
```

---

## 4. 校验规则目录（`QuoteValidator`）

校验方法签名：`List<ValidationIssue> validate(QuoteCandidate candidate, List<ParsedPage> pages)`；返回空列表即通过：

| Rule ID | 级别 | 触发条件 | 人工可否覆盖 |
| --- | --- | --- | --- |
| `V000_NO_TEXT_LAYER` | 整单 | PDF 无可用文字层（有效非空白字符 < 20） | 不可（须驳回） |
| `V001_EMPTY_ITEMS` | 整单 | `candidate == null` 或 `candidate.items()` 为空 | 不可（须人工补充明细） |
| `V002_REQUIRED_FIELD_OR_TYPE` | 行级 | `sku`/`itemName`/`unit`/`evidence`/`evidence.quote` 为空白，或 `quantity == null \|\| <= 0`、`unitPrice == null \|\| <= 0`、`lineSubtotal < 0`，或 `currency` 不在受支持集合，或 `lineNo < 1` 或单内重复 | 不可 |
| `V003_EVIDENCE_NOT_FOUND` | 行级 | `evidence.pageNo` 越界，或归一化后的 `evidence.quote` 不是对应页归一化文本的子串（归一化：全角转半角、竖线 `\|` 转空格、合并连续空白为单空格、转小写） | 不可 |
| `V004_EVIDENCE_PRICE_MISMATCH` | 行级 | 从 `evidence.quote` 提取的 `BigDecimal` 数值集合中，不存在与 `unitPrice` `compareTo(...) == 0` 的项 | 不可 |
| `V005_EVIDENCE_QTY_MISMATCH` | 行级 | 从 `evidence.quote` 提取的 `BigDecimal` 数值集合中，不存在与 `quantity` `compareTo(...) == 0` 的项 | 不可 |
| `V006_EVIDENCE_UNIT_MISMATCH` | 行级 | 1) `unit` 无法映射到 `CanonicalUnit`；或 2) 从 `evidence.quote` 识别的单位集合为空，或不包含 `canonicalUnit(item.unit)` | 不可 |
| `V007_EVIDENCE_CURRENCY_MISMATCH` | 行级 | `evidence.quote` 中显式检测到币种符号/词（`$`/`USD` vs `¥`/`元`/`CNY` 等）且与 `item.currency` 不一致 | 不可 |
| `V008_SUBTOTAL_MISMATCH` | 行级 | `lineSubtotal != null` 且 `quantity.multiply(unitPrice).subtract(lineSubtotal).abs().compareTo(new BigDecimal("0.01")) > 0` | **可条件覆盖**：仅当 `overrideSubtotalMismatch == true` 且 `overrideReason` 去空后长度 `>= 4` 时放行 |
| `V009_EXTRACTION_FAILED` | 整单 | 模型抽取重试耗尽失败 | 人工手工补齐明细后走正常规则二次校验 |

### 数值与单位正则提取细节（防误报与防漏杀）
1. **数字防 SKU 污染**：从 `evidence.quote` 抽取数字前，先剥离形如 `[A-Za-z]{1,10}-\d+[A-Za-z0-9-]*`（如 `SKU-1001`、`DN50`）的编码标记；随后匹配千分位数字与普通小数 `(?<!\d)\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?`，去除逗号后构造 `new BigDecimal(...)`。
2. **中文单位防品名污染**（如品名为“不锈钢箱式外壳”，计价单位为“台”）：
   - 优先从以下结构化位置提取单位词：① 紧跟数字后（`10箱`、`10 箱`）；② 紧跟斜杠后（`80元/箱`、`80/箱`）；③ 位于表格列分隔符之间的独立单位单元格（`| 箱 |` 或 `| 台 |`）。
   - 英文单位（`pcs`、`box`、`ctn`、`kg`、`set`、`doz` 等）必须做独立词边界匹配（`(?<![a-zA-Z])pcs(?![a-zA-Z])`），避免误把单词内部字母判成 `m`/`g`/`t`/`l`。

---

## 5. LLM 抽取接口与 OpenAI 兼容协议规范

### 5.1 接口抽象
```java
public interface QuoteExtractor {
    QuoteCandidate extract(String documentId, String supplierId, List<ParsedPage> pages);
}
```

### 5.2 异常分类（决定 Temporal 重试行为）
- `TransientExtractionException extends RuntimeException`：HTTP 超时、`HttpTimeoutException`、连接异常、HTTP `429`、HTTP `5xx` -> **Temporal 自动按退避策略重试**。
- `PermanentExtractionException extends RuntimeException`：未配置 API Key、HTTP `401`/`403`/`400`、响应 JSON 结构非法且无法反序列化 -> 标记为 `doNotRetry`，快速失败转人工复核。

### 5.3 OpenAI 兼容 HTTP 协议（JDK 21 `HttpClient`）
- 请求端点：`POST {LLM_BASE_URL}/chat/completions`
- Header：`Authorization: Bearer {LLM_API_KEY}`、`Content-Type: application/json`
- Body 使用 `response_format: { "type": "json_schema", "json_schema": { "name": "quote_extraction", "strict": true, "schema": ... } }`（同时支持配置降级为 `json_object` 以兼容部分不支持 `strict` 的中转网关）。
- System Prompt 强制约束：
  1. 金额与数量按原文数字输出为字符串，禁止自行四舍五入或换算单位。
  2. `evidence.quote` 必须**逐字抄录**对应页文本中的原文行（包含数量、单位、单价及小计），严禁改写或翻译。
  3. 遇到跨页表格（第 2 页无表头）时，沿用第 1 页表头语义，但 `evidence.page_no` 必须填写真实所在页码。
  4. 遇到模糊或缺失单位不要猜测，如实返回以便确定性校验拦截转人工。
