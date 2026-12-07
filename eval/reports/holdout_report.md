# 供应商报价单抽取评测报告（HOLDOUT 集）

- **生成时间**：`2026-12-07T06:49:56.197717300Z`
- **评测数据集**：`eval/dataset`（Seed: `20261207`，共 `16` 份文档）
- **LLM 对比状态**：Evaluated real LLM (deepseek-chat) alongside RuleBasedQuoteExtractor on identical split.

## 1. 方案总体对比（共用同一套 `QuoteValidator`）

| 指标 | RuleBasedQuoteExtractor (`rule-baseline (no LLM)`) | OpenAiCompatibleQuoteExtractor (`deepseek-chat @ https://api.deepseek.com`) | 
| --- | --- | --- | 
| 评测文档总数（干净 / 脏单） | 16（13 / 3） | 16（13 / 3） | 
| **错误自动放行数（False Pass 文档 / 行）** | **0 / 0** | **0 / 0** | 
| 自动放行准确率（Auto-Approve Precision） | 100.00% (13/13) | 100.00% (13/13) | 
| 脏单拦截率（Dirty Interception） | 100.00% (3/3) | 100.00% (3/3) | 
| 人工复核率（Human Review Rate） | 18.75% (3/16) | 18.75% (3/16) | 
| 整单完全正确率（Exact Document Match） | 100.00% (16/16) | 100.00% (16/16) | 
| 综合字段级准确率（Overall Field Accuracy） | 100.00% | 100.00% | 
| 抽取异常失败文档数 | 0 | 0 | 
| 平均单文档耗时（ms） | 3 ms | 3180 ms | 

## 2. 字段级准确率细分（Field Accuracy）

| 抽取器 | GT 总行数 | SKU | 数量 (quantity) | 标准单位 (canonical_unit) | 单价 (unit_price) | 币种 (currency) | 小计 (line_subtotal) | 综合准确率 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| RuleBasedQuoteExtractor | 134 | 100.00% | 100.00% | 100.00% | 100.00% | 100.00% | 100.00% | **100.00%** |
| OpenAiCompatibleQuoteExtractor | 134 | 100.00% | 100.00% | 100.00% | 100.00% | 100.00% | 100.00% | **100.00%** |

## 3. 分模板表现明细（Per-Template Breakdown）

### RuleBasedQuoteExtractor（`rule-baseline (no LLM)`）

| 模板 | 文档数 | 整单完全正确 | 自动放行 | 转人工复核 | False Pass (文档/行) | 字段准确率 |
| --- | --- | --- | --- | --- | --- | --- |
| `T07` | 4 | 4/4 | 4 | 0 | 0 / 0 | 100.00% |
| `T08` | 4 | 4/4 | 4 | 0 | 0 / 0 | 100.00% |
| `T09` | 4 | 4/4 | 4 | 0 | 0 / 0 | 100.00% |
| `T10` | 4 | 4/4 | 1 | 3 | 0 / 0 | 100.00% |

### OpenAiCompatibleQuoteExtractor（`deepseek-chat @ https://api.deepseek.com`）

| 模板 | 文档数 | 整单完全正确 | 自动放行 | 转人工复核 | False Pass (文档/行) | 字段准确率 |
| --- | --- | --- | --- | --- | --- | --- |
| `T07` | 4 | 4/4 | 4 | 0 | 0 / 0 | 100.00% |
| `T08` | 4 | 4/4 | 4 | 0 | 0 / 0 | 100.00% |
| `T09` | 4 | 4/4 | 4 | 0 | 0 / 0 | 100.00% |
| `T10` | 4 | 4/4 | 1 | 3 | 0 / 0 | 100.00% |

## 4. False Pass 安全分析与根因说明

### RuleBasedQuoteExtractor
- **False Pass 文档数 = 0，行级 False Pass = 0**，达到核心安全底线。
- 所有脏单（共 3 份，拦截 3 份）及存在字段/单位/算术/证据偏差的文档均被 `QuoteValidator` 拦截转入 `NEEDS_REVIEW`，无任何错误报价静默入库。

### OpenAiCompatibleQuoteExtractor
- **False Pass 文档数 = 0，行级 False Pass = 0**，达到核心安全底线。
- 所有脏单（共 3 份，拦截 3 份）及存在字段/单位/算术/证据偏差的文档均被 `QuoteValidator` 拦截转入 `NEEDS_REVIEW`，无任何错误报价静默入库。

## 5. 逐文档评测结果

### RuleBasedQuoteExtractor

| 文档 | 模板 | 预期放行 | 脏单类型 | 校验放行 | 拦截规则 | GT/预测行数 | 字段匹配 | 整单正确 | False Pass | 耗时(ms) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `T07_01` | `T07` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 28 |
| `T07_02` | `T07` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 1 |
| `T07_03` | `T07` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 0 |
| `T07_04` | `T07` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 1 |
| `T08_01` | `T08` | 是 | - | PASS | - | 16/16 | 96/96 | YES | NO | 2 |
| `T08_02` | `T08` | 是 | - | PASS | - | 17/17 | 102/102 | YES | NO | 2 |
| `T08_03` | `T08` | 是 | - | PASS | - | 18/18 | 108/108 | YES | NO | 1 |
| `T08_04` | `T08` | 是 | - | PASS | - | 19/19 | 114/114 | YES | NO | 4 |
| `T09_01` | `T09` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 1 |
| `T09_02` | `T09` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 1 |
| `T09_03` | `T09` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 1 |
| `T09_04` | `T09` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 1 |
| `T10_01` | `T10` | 否 | SUBTOTAL_MISMATCH | NEEDS_REVIEW | V008_SUBTOTAL_MISMATCH | 5/5 | 30/30 | YES | NO | 5 |
| `T10_02` | `T10` | 否 | MISSING_UNIT | NEEDS_REVIEW | V006_EVIDENCE_UNIT_MISMATCH | 5/5 | 30/30 | YES | NO | 1 |
| `T10_03` | `T10` | 否 | MISSING_UNIT_PRICE | NEEDS_REVIEW | V002_REQUIRED_FIELD_OR_TYPE | 5/5 | 30/30 | YES | NO | 1 |
| `T10_04` | `T10` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 0 |

### OpenAiCompatibleQuoteExtractor

| 文档 | 模板 | 预期放行 | 脏单类型 | 校验放行 | 拦截规则 | GT/预测行数 | 字段匹配 | 整单正确 | False Pass | 耗时(ms) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `T07_01` | `T07` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 4601 |
| `T07_02` | `T07` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 2069 |
| `T07_03` | `T07` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 3685 |
| `T07_04` | `T07` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 2104 |
| `T08_01` | `T08` | 是 | - | PASS | - | 16/16 | 96/96 | YES | NO | 5413 |
| `T08_02` | `T08` | 是 | - | PASS | - | 17/17 | 102/102 | YES | NO | 5091 |
| `T08_03` | `T08` | 是 | - | PASS | - | 18/18 | 108/108 | YES | NO | 5104 |
| `T08_04` | `T08` | 是 | - | PASS | - | 19/19 | 114/114 | YES | NO | 5995 |
| `T09_01` | `T09` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 2390 |
| `T09_02` | `T09` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 2064 |
| `T09_03` | `T09` | 是 | - | PASS | - | 6/6 | 36/36 | YES | NO | 1958 |
| `T09_04` | `T09` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 2365 |
| `T10_01` | `T10` | 否 | SUBTOTAL_MISMATCH | NEEDS_REVIEW | V008_SUBTOTAL_MISMATCH | 5/5 | 30/30 | YES | NO | 2317 |
| `T10_02` | `T10` | 否 | MISSING_UNIT | NEEDS_REVIEW | V002_REQUIRED_FIELD_OR_TYPE | 5/5 | 30/30 | YES | NO | 2125 |
| `T10_03` | `T10` | 否 | MISSING_UNIT_PRICE | NEEDS_REVIEW | V002_REQUIRED_FIELD_OR_TYPE | 5/5 | 30/30 | YES | NO | 1923 |
| `T10_04` | `T10` | 是 | - | PASS | - | 5/5 | 30/30 | YES | NO | 1676 |

