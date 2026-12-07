package com.quote.workflow.domain;

import com.quote.workflow.parsing.PdfQuoteParser;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class QuoteValidator {

    public static final String RULE_V000_NO_TEXT_LAYER = "V000_NO_TEXT_LAYER";
    public static final String RULE_V001_EMPTY_ITEMS = "V001_EMPTY_ITEMS";
    public static final String RULE_V002_REQUIRED_FIELD_OR_TYPE = "V002_REQUIRED_FIELD_OR_TYPE";
    public static final String RULE_V003_EVIDENCE_NOT_FOUND = "V003_EVIDENCE_NOT_FOUND";
    public static final String RULE_V004_EVIDENCE_PRICE_MISMATCH = "V004_EVIDENCE_PRICE_MISMATCH";
    public static final String RULE_V005_EVIDENCE_QTY_MISMATCH = "V005_EVIDENCE_QTY_MISMATCH";
    public static final String RULE_V006_EVIDENCE_UNIT_MISMATCH = "V006_EVIDENCE_UNIT_MISMATCH";
    public static final String RULE_V007_EVIDENCE_CURRENCY_MISMATCH = "V007_EVIDENCE_CURRENCY_MISMATCH";
    public static final String RULE_V008_SUBTOTAL_MISMATCH = "V008_SUBTOTAL_MISMATCH";
    public static final String RULE_V009_EXTRACTION_FAILED = "V009_EXTRACTION_FAILED";

    private static final BigDecimal SUBTOTAL_TOLERANCE = new BigDecimal("0.01");
    private static final int MIN_OVERRIDE_REASON_LENGTH = 4;

    private static final Pattern HEADER_CURRENCY_LABEL_PATTERN = Pattern.compile(
            "(?:默认币种|结算币种|报价币种|默认币别|结算货币|币种|币别|货币|currency)\\s*[:：]\\s*([^\\r\\n|]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NOTE_OR_FREIGHT_LINE_PATTERN = Pattern.compile(
            "^(?:备注|说明|注|运费|物流|快递|空运|历史|参考价|terms|notes?|remarks?|freight|shipping|delivery)(?:\\s|[:：/|(（]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUMMARY_OR_NON_ITEM_ROW_PATTERN = Pattern.compile(
            "^(?:合计|总计|小计合计|小计|total|grand\\s*total|subtotal|备注|说明|注|notes?|remarks?|terms|有效期|付款|运费|物流|历史|续页|续表|continued|page\\s*\\d+)(?:\\s|[:：/|(（]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUMMARY_CELL_EXACT_PATTERN = Pattern.compile(
            "^(?:合计|总计|小计|小计合计|本页小计|本页合计|累计|金额合计|总金额|总计金额|total|grand\\s*total|sub\\s*total|subtotal|page\\s*total|total\\s*amount)"
                    + "(?:\\s*[(（][^()（）]{1,20}[)）])?\\s*[:：]?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ALPHANUMERIC_SKU_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_.-]{1,31}$");
    private static final Pattern PURE_NUMERIC_SKU_PATTERN =
            Pattern.compile("^\\d{3,20}(?:[-_]\\d+)*$");
    private static final Pattern ISO_DATE_PATTERN =
            Pattern.compile("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}$");
    private static final Pattern PURE_NUMERIC_CELL_PATTERN = Pattern.compile(
            "^(?:(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)\\s*)?\\(\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*"
                    + "(?<pnum>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)\\s*(?:元|美元|欧元|港币|日元)?\\s*\\)$"
                    + "|^(?:(?<neg1>-)\\s*)?(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*"
                    + "(?:(?<neg2>-)\\s*)?(?<num>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)\\s*"
                    + "(?:元|美元|欧元|港币|日元)?(?:\\s*/\\s*[^\\s|]+|\\s+per\\s+[A-Za-z]+)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PRICE_WITH_DENOMINATOR_PATTERN = Pattern.compile(
            "(?:(?<![\\dA-Za-z])(?<neg>-)(?:\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)\\s*)?)?"
                    + "(?<num>(?<!\\d)\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)\\s*"
                    + "(?:元|美元|欧元|港币|日元)?\\s*(?:/\\s*[^\\s|,;，；]+|per\\s+[A-Za-z]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LABELED_QTY_PATTERN = Pattern.compile(
            "(?:数量|qty|quantity)\\s*[:：]?\\s*(?<neg>-)?(?<num>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LABELED_PRICE_PATTERN = Pattern.compile(
            "(?:单价|unit\\s*price|price)\\s*[:：]?\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*(?<neg>-)?(?<num>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LABELED_SUBTOTAL_PATTERN = Pattern.compile(
            "(?:小计|金额|subtotal|amount)\\s*[:：]?\\s*(?:[¥￥$€]|US\\$|HK\\$|RMB|CNY|USD|EUR|HKD|JPY)?\\s*(?<neg>-)?(?<num>\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE);

    public static ValidationIssue noTextLayerIssue(int nonWhitespaceChars) {
        return ValidationIssue.error(
                RULE_V000_NO_TEXT_LAYER,
                null,
                "document",
                "PDF无可用文字层（有效非空白字符数不足 " + PdfQuoteParser.MIN_NON_WHITESPACE_CHARS + "），需人工核对或驳回",
                ">= " + PdfQuoteParser.MIN_NON_WHITESPACE_CHARS,
                String.valueOf(nonWhitespaceChars));
    }

    public static ValidationIssue extractionFailedIssue(String detail) {
        return ValidationIssue.error(
                RULE_V009_EXTRACTION_FAILED,
                null,
                "candidate",
                "模型抽取重试耗尽失败，请人工补录明细或驳回：" + (detail == null ? "" : detail),
                "SUCCESS",
                "EXTRACTION_FAILED_AFTER_RETRIES");
    }

    public List<ValidationIssue> validate(QuoteCandidate candidate, List<ParsedPage> pages) {
        List<ValidationIssue> issues = new ArrayList<>();

        int totalChars = 0;
        Map<Integer, String> normalizedPageTexts = new HashMap<>();
        if (pages != null) {
            for (ParsedPage page : pages) {
                if (page != null && page.text() != null) {
                    totalChars += PdfQuoteParser.countNonWhitespace(page.text());
                    normalizedPageTexts.put(page.pageNo(), UnitNormalizer.normalizeForEvidenceMatch(page.text()));
                }
            }
        }
        if (totalChars < PdfQuoteParser.MIN_NON_WHITESPACE_CHARS) {
            issues.add(noTextLayerIssue(totalChars));
        }

        if (candidate == null || candidate.items() == null || candidate.items().isEmpty()) {
            issues.add(ValidationIssue.error(
                    RULE_V001_EMPTY_ITEMS,
                    null,
                    "items",
                    "候选报价明细为空，无法自动入库",
                    "items.size >= 1",
                    "0"));
            return List.copyOf(issues);
        }

        DocumentTableContext docContext = analyzePages(pages);

        Set<Integer> seenLineNos = new HashSet<>();
        Map<Integer, List<String>> coveredQuotesByPage = new HashMap<>();
        for (QuoteLineItem item : candidate.items()) {
            if (item == null) {
                issues.add(ValidationIssue.error(
                        RULE_V002_REQUIRED_FIELD_OR_TYPE,
                        null,
                        "item",
                        "存在空的报价明细项",
                        "non-null",
                        "null"));
                continue;
            }
            validateLineItem(item, seenLineNos, normalizedPageTexts, docContext, coveredQuotesByPage, issues);
        }

        // Whole-document table completeness check (1-to-1 consumption so 1 item cannot cover 2 table rows)
        if (!docContext.expectedTableRows().isEmpty()) {
            Map<Integer, List<ExpectedTableRow>> expectedByPage = new HashMap<>();
            for (ExpectedTableRow expectedRow : docContext.expectedTableRows()) {
                expectedByPage.computeIfAbsent(expectedRow.pageNo(), k -> new ArrayList<>()).add(expectedRow);
            }
            for (Map.Entry<Integer, List<ExpectedTableRow>> entry : expectedByPage.entrySet()) {
                int pageNo = entry.getKey();
                List<ExpectedTableRow> pageExpected = entry.getValue();
                List<String> pageQuotes = coveredQuotesByPage.getOrDefault(pageNo, List.of());
                boolean[] rowCovered = new boolean[pageExpected.size()];
                boolean[] quoteUsed = new boolean[pageQuotes.size()];

                // Pass 1: exact 1-to-1 line matches first
                for (int r = 0; r < pageExpected.size(); r++) {
                    String expectedNorm = pageExpected.get(r).normalizedLine();
                    for (int q = 0; q < pageQuotes.size(); q++) {
                        if (!quoteUsed[q] && expectedNorm.equals(pageQuotes.get(q))) {
                            rowCovered[r] = true;
                            quoteUsed[q] = true;
                            break;
                        }
                    }
                }
                // Pass 2: 1-to-1 containment matches for remaining rows
                for (int r = 0; r < pageExpected.size(); r++) {
                    if (rowCovered[r]) {
                        continue;
                    }
                    String expectedNorm = pageExpected.get(r).normalizedLine();
                    for (int q = 0; q < pageQuotes.size(); q++) {
                        String quoteNorm = pageQuotes.get(q);
                        if (!quoteUsed[q] && !quoteNorm.isEmpty()
                                && (expectedNorm.contains(quoteNorm) || quoteNorm.contains(expectedNorm))) {
                            rowCovered[r] = true;
                            quoteUsed[q] = true;
                            break;
                        }
                    }
                }

                for (int r = 0; r < pageExpected.size(); r++) {
                    if (!rowCovered[r]) {
                        ExpectedTableRow missing = pageExpected.get(r);
                        issues.add(ValidationIssue.error(
                                RULE_V003_EVIDENCE_NOT_FOUND,
                                null,
                                "items",
                                "第 " + missing.pageNo() + " 页表格存在未被抽取的报价明细行（SKU="
                                        + missing.skuCell() + "），无法确认抽取完整性",
                                missing.rawLine(),
                                "MISSING_ROW"));
                    }
                }
            }
        }

        return List.copyOf(issues);
    }

    private void validateLineItem(
            QuoteLineItem item,
            Set<Integer> seenLineNos,
            Map<Integer, String> normalizedPageTexts,
            DocumentTableContext docContext,
            Map<Integer, List<String>> coveredQuotesByPage,
            List<ValidationIssue> issues) {
        int lineNo = item.lineNo();

        // Layer 1: Schema & required fields / numeric bounds
        if (lineNo < 1) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "line_no",
                    "行号必须大于等于 1",
                    ">= 1",
                    String.valueOf(lineNo)));
        } else if (!seenLineNos.add(lineNo)) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "line_no",
                    "同一报价单内存在重复行号: " + lineNo,
                    "unique line_no",
                    String.valueOf(lineNo)));
        }

        boolean skuNonBlank = item.sku() != null && !item.sku().isBlank() && containsLetterOrDigit(item.sku());
        if (!skuNonBlank) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "sku",
                    "商品编号(sku)不能为空或纯符号占位符",
                    "non-blank alphanumeric/code",
                    String.valueOf(item.sku())));
        }

        if (item.itemName() == null || item.itemName().isBlank()) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "item_name",
                    "商品名称(item_name)不能为空",
                    "non-blank",
                    String.valueOf(item.itemName())));
        }

        boolean unitNonBlank = item.unit() != null && !item.unit().isBlank();
        if (!unitNonBlank) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "unit",
                    "计价单位(unit)不能为空",
                    "non-blank",
                    String.valueOf(item.unit())));
        }

        boolean quantityValid = item.quantity() != null && item.quantity().compareTo(BigDecimal.ZERO) > 0;
        if (!quantityValid) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "quantity",
                    "数量(quantity)必须大于 0",
                    "> 0",
                    item.quantity() == null ? "null" : item.quantity().toPlainString()));
        }

        boolean unitPriceValid = item.unitPrice() != null && item.unitPrice().compareTo(BigDecimal.ZERO) > 0;
        if (!unitPriceValid) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "unit_price",
                    "单价(unit_price)必须大于 0",
                    "> 0",
                    item.unitPrice() == null ? "null" : item.unitPrice().toPlainString()));
        }

        boolean subtotalNonNegative = item.lineSubtotal() == null
                || item.lineSubtotal().compareTo(BigDecimal.ZERO) >= 0;
        if (!subtotalNonNegative) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "line_subtotal",
                    "小计(line_subtotal)不能小于 0",
                    ">= 0",
                    item.lineSubtotal().toPlainString()));
        }

        Optional<CurrencyCode> itemCurrencyOpt = CurrencyCode.fromIsoCode(item.currency());
        if (itemCurrencyOpt.isEmpty()) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "currency",
                    "币种不在受支持集合内: " + item.currency(),
                    "CNY|USD|EUR|HKD|JPY",
                    String.valueOf(item.currency())));
        }

        boolean hasEvidenceQuote = item.evidence() != null
                && item.evidence().quote() != null
                && !item.evidence().quote().isBlank();
        if (!hasEvidenceQuote) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "evidence.quote",
                    "原文证据片段(evidence.quote)不能为空",
                    "non-blank",
                    item.evidence() == null ? "null" : String.valueOf(item.evidence().quote())));
        }

        // Layer 2: Evidence existence (V003) & field-level consistency (SKU + V004-V007)
        boolean evidenceFoundOnPage = false;
        String normalizedQuote = "";
        if (hasEvidenceQuote) {
            int pageNo = item.evidence().pageNo();
            String quote = item.evidence().quote();
            String normalizedPage = normalizedPageTexts.get(pageNo);
            normalizedQuote = UnitNormalizer.normalizeForEvidenceMatch(quote);
            if (normalizedPage == null) {
                issues.add(ValidationIssue.error(
                        RULE_V003_EVIDENCE_NOT_FOUND,
                        lineNo,
                        "evidence.page_no",
                        "原文证据页码越界或不存在: page_no=" + pageNo,
                        "1.." + normalizedPageTexts.size(),
                        String.valueOf(pageNo)));
            } else if (normalizedQuote.isEmpty() || !normalizedPage.contains(normalizedQuote)) {
                issues.add(ValidationIssue.error(
                        RULE_V003_EVIDENCE_NOT_FOUND,
                        lineNo,
                        "evidence.quote",
                        "原文证据片段在第 " + pageNo + " 页文本中不存在",
                        "page " + pageNo + " substring",
                        quote));
            } else {
                evidenceFoundOnPage = true;
                coveredQuotesByPage.computeIfAbsent(pageNo, k -> new ArrayList<>()).add(normalizedQuote);
            }
        }

        // Unit dictionary validation
        Optional<CanonicalUnit> itemCanonicalUnit = unitNonBlank
                ? UnitNormalizer.normalizeUnit(item.unit())
                : Optional.empty();
        if (unitNonBlank && itemCanonicalUnit.isEmpty()) {
            issues.add(ValidationIssue.error(
                    RULE_V006_EVIDENCE_UNIT_MISMATCH,
                    lineNo,
                    "unit",
                    "计价单位 '" + item.unit() + "' 无法映射到标准单位词典",
                    "CanonicalUnit",
                    item.unit()));
        }

        ParsedEvidenceRow evidenceRow = null;
        List<BigDecimal> quoteNumbers = List.of();
        boolean priceMatchedEvidence = false;
        boolean qtyMatchedEvidence = false;

        if (evidenceFoundOnPage) {
            String quote = item.evidence().quote();
            int pageNo = item.evidence().pageNo();
            PageLineLookup lookup = findMatchingPageLine(docContext, pageNo, normalizedQuote);
            if (lookup.ambiguous()) {
                issues.add(ValidationIssue.error(
                        RULE_V003_EVIDENCE_NOT_FOUND,
                        lineNo,
                        "evidence.quote",
                        "原文证据片段在第 " + pageNo + " 页同时匹配到 " + lookup.ambiguousCount()
                                + " 条不同原文行（疑似截断遗漏小计等字段），无法唯一归属，请提供完整原文行",
                        "unique full source line",
                        quote));
            }
            PageLineInfo matchedPageLine = lookup.matchedLine();
            TableColumns lineCols = matchedPageLine != null ? matchedPageLine.activeColumns() : null;
            // Use the full un-truncated source table line when matched on the page so trailing subtotal / SKU cannot be omitted
            String authoritativeLine = matchedPageLine != null ? matchedPageLine.rawLine() : quote;

            evidenceRow = parseEvidenceRow(authoritativeLine, lineCols, docContext.headerCurrency());
            quoteNumbers = UnitNormalizer.extractNumbersFromEvidence(quote);

            // Detect blank/missing column cells in a structured table row (e.g. blank unit_price causing subtotal shift)
            if (evidenceRow.missingTableColumn()) {
                issues.add(ValidationIssue.error(
                        RULE_V002_REQUIRED_FIELD_OR_TYPE,
                        lineNo,
                        "evidence.quote",
                        "原文表格行缺失列单元格（期望 " + lineCols.columnCount() + " 列，实际 "
                                + evidenceRow.actualColumnCount() + " 列），可能缺失单价/单位等必填项",
                        lineCols.columnCount() + " columns",
                        evidenceRow.actualColumnCount() + " columns"));
            }

            // SKU ownership check against evidence row
            if (skuNonBlank && !skuMatchesEvidence(item.sku(), authoritativeLine, evidenceRow)) {
                issues.add(ValidationIssue.error(
                        RULE_V003_EVIDENCE_NOT_FOUND,
                        lineNo,
                        "sku",
                        "候选商品编号 '" + item.sku() + "' 与原文证据所在行的 SKU 不一致",
                        evidenceRow.expectedSku() != null ? evidenceRow.expectedSku() : "evidence row SKU",
                        item.sku()));
            }

            // V004: Unit price check (bag + column/role-aligned check prevents qty/price swap & sign loss)
            if (unitPriceValid) {
                boolean matchesBag = containsNumericMatch(quoteNumbers, item.unitPrice());
                boolean matchesColumn = evidenceRow.expectedPrice() == null
                        || evidenceRow.expectedPrice().compareTo(item.unitPrice()) == 0;
                if (!matchesBag || !matchesColumn) {
                    String expectedDesc = evidenceRow.expectedPrice() != null
                            ? evidenceRow.expectedPrice().toPlainString()
                            : formatNumbers(quoteNumbers);
                    issues.add(ValidationIssue.error(
                            RULE_V004_EVIDENCE_PRICE_MISMATCH,
                            lineNo,
                            "unit_price",
                            "抽取单价 " + item.unitPrice().toPlainString() + " 与原文证据单价列不一致（期望 " + expectedDesc + "）",
                            expectedDesc,
                            item.unitPrice().toPlainString()));
                } else {
                    priceMatchedEvidence = true;
                }
            }

            // V005: Quantity check (bag + column/role-aligned check prevents qty/price swap)
            if (quantityValid) {
                boolean matchesBag = containsNumericMatch(quoteNumbers, item.quantity());
                boolean matchesColumn = evidenceRow.expectedQty() == null
                        || evidenceRow.expectedQty().compareTo(item.quantity()) == 0;
                if (!matchesBag || !matchesColumn) {
                    String expectedDesc = evidenceRow.expectedQty() != null
                            ? evidenceRow.expectedQty().toPlainString()
                            : formatNumbers(quoteNumbers);
                    issues.add(ValidationIssue.error(
                            RULE_V005_EVIDENCE_QTY_MISMATCH,
                            lineNo,
                            "quantity",
                            "抽取数量 " + item.quantity().toPlainString() + " 与原文证据数量列不一致（期望 " + expectedDesc + "）",
                            expectedDesc,
                            item.quantity().toPlainString()));
                } else {
                    qtyMatchedEvidence = true;
                }
            }

            // V006: Billing unit consistency (from authoritative unit column / price denominator, not item name)
            if (itemCanonicalUnit.isPresent()) {
                Set<CanonicalUnit> quoteUnits = evidenceRow.billingUnits();
                if (quoteUnits.isEmpty() || quoteUnits.size() > 1 || !quoteUnits.contains(itemCanonicalUnit.get())) {
                    issues.add(ValidationIssue.error(
                            RULE_V006_EVIDENCE_UNIT_MISMATCH,
                            lineNo,
                            "unit",
                            "抽取单位 '" + item.unit() + "'(" + itemCanonicalUnit.get()
                                    + ") 与原文证据识别出的计价单位 " + quoteUnits + " 冲突",
                            quoteUnits.isEmpty() ? "NONE" : quoteUnits.toString(),
                            itemCanonicalUnit.get().name()));
                }
            }

            // V007: Currency consistency (line evidence with document JPY hint first, then explicit header currency)
            if (itemCurrencyOpt.isPresent()) {
                Set<CurrencyCode> quoteCurrencies = evidenceRow.lineCurrencies();
                if (!quoteCurrencies.isEmpty()) {
                    if (!quoteCurrencies.contains(itemCurrencyOpt.get())) {
                        issues.add(ValidationIssue.error(
                                RULE_V007_EVIDENCE_CURRENCY_MISMATCH,
                                lineNo,
                                "currency",
                                "抽取币种 '" + itemCurrencyOpt.get() + "' 与原文证据识别出的币种 " + quoteCurrencies + " 冲突",
                                quoteCurrencies.toString(),
                                itemCurrencyOpt.get().name()));
                    }
                } else if (docContext.headerCurrency() != null
                        && docContext.headerCurrency() != itemCurrencyOpt.get()) {
                    issues.add(ValidationIssue.error(
                            RULE_V007_EVIDENCE_CURRENCY_MISMATCH,
                            lineNo,
                            "currency",
                            "抽取币种 '" + itemCurrencyOpt.get() + "' 与报价单头声明的结算币种 "
                                    + docContext.headerCurrency() + " 冲突",
                            docContext.headerCurrency().name(),
                            itemCurrencyOpt.get().name()));
                }
            }
        }

        // Layer 3: BigDecimal subtotal evidence & arithmetic validation (V008)
        BigDecimal evidenceSubtotal = evidenceRow == null ? null : evidenceRow.expectedSubtotal();
        if (item.lineSubtotal() != null && subtotalNonNegative) {
            boolean subtotalMatchesEvidence = true;
            if (evidenceFoundOnPage) {
                if (evidenceSubtotal != null) {
                    subtotalMatchesEvidence = item.lineSubtotal().compareTo(evidenceSubtotal) == 0;
                } else {
                    subtotalMatchesEvidence = containsNumericMatch(quoteNumbers, item.lineSubtotal());
                }
            }
            if (!subtotalMatchesEvidence) {
                String expectedDesc = evidenceSubtotal != null
                        ? evidenceSubtotal.toPlainString()
                        : formatNumbers(quoteNumbers);
                issues.add(ValidationIssue.error(
                        RULE_V008_SUBTOTAL_MISMATCH,
                        lineNo,
                        "line_subtotal",
                        "候选小计 " + item.lineSubtotal().toPlainString()
                                + " 与原文印刷小计 " + expectedDesc + " 不一致（禁止擅自重算覆盖原单小计）",
                        expectedDesc,
                        item.lineSubtotal().toPlainString()));
            } else if (quantityValid && unitPriceValid) {
                BigDecimal computed = item.quantity().multiply(item.unitPrice());
                BigDecimal diff = computed.subtract(item.lineSubtotal()).abs();
                if (diff.compareTo(SUBTOTAL_TOLERANCE) > 0) {
                    boolean validOverride = item.overrideSubtotalMismatch()
                            && item.overrideReason() != null
                            && item.overrideReason().trim().length() >= MIN_OVERRIDE_REASON_LENGTH;
                    if (!validOverride) {
                        issues.add(ValidationIssue.error(
                                RULE_V008_SUBTOTAL_MISMATCH,
                                lineNo,
                                "line_subtotal",
                                "行小计校验失败：" + item.quantity().toPlainString() + " * "
                                        + item.unitPrice().toPlainString() + " = " + computed.toPlainString()
                                        + "，但原单小计为 " + item.lineSubtotal().toPlainString(),
                                computed.toPlainString(),
                                item.lineSubtotal().toPlainString()));
                    }
                }
            }
        } else if (item.lineSubtotal() == null && evidenceFoundOnPage && evidenceSubtotal != null) {
            // Omitting lineSubtotal (or truncating evidence before subtotal) cannot bypass a negative or wrong printed subtotal
            if (evidenceSubtotal.compareTo(BigDecimal.ZERO) < 0) {
                issues.add(ValidationIssue.error(
                        RULE_V002_REQUIRED_FIELD_OR_TYPE,
                        lineNo,
                        "line_subtotal",
                        "原文小计为负数(" + evidenceSubtotal.toPlainString() + ")，不可漏填绕过校验",
                        ">= 0",
                        evidenceSubtotal.toPlainString()));
            } else if (quantityValid && unitPriceValid && qtyMatchedEvidence && priceMatchedEvidence) {
                BigDecimal computed = item.quantity().multiply(item.unitPrice());
                BigDecimal diff = computed.subtract(evidenceSubtotal).abs();
                if (diff.compareTo(SUBTOTAL_TOLERANCE) > 0) {
                    issues.add(ValidationIssue.error(
                            RULE_V008_SUBTOTAL_MISMATCH,
                            lineNo,
                            "line_subtotal",
                            "原文存在算错小计（" + item.quantity().toPlainString() + " * "
                                    + item.unitPrice().toPlainString() + " = " + computed.toPlainString()
                                    + "，但原单小计为 " + evidenceSubtotal.toPlainString()
                                    + "），不可通过漏填小计或截断证据绕过，须保留原单小计并走人工覆盖流程",
                            evidenceSubtotal.toPlainString(),
                            "null"));
                }
            }
        }
    }

    private DocumentTableContext analyzePages(List<ParsedPage> pages) {
        Map<Integer, List<PageLineInfo>> linesByPage = new HashMap<>();
        List<ExpectedTableRow> expectedRows = new ArrayList<>();
        Set<CurrencyCode> explicitHeaderCurrencies = EnumSet.noneOf(CurrencyCode.class);

        if (pages == null || pages.isEmpty()) {
            return new DocumentTableContext(linesByPage, null, expectedRows);
        }

        TableColumns activeColumns = null;
        for (ParsedPage page : pages) {
            if (page == null) {
                continue;
            }
            List<String> lines = page.lines() != null && !page.lines().isEmpty()
                    ? page.lines()
                    : (page.text() == null ? List.of() : List.of(page.text().split("\\R")));
            List<PageLineInfo> pageLineInfos = new ArrayList<>(lines.size());

            for (String rawLine : lines) {
                if (rawLine == null || rawLine.isBlank()) {
                    continue;
                }
                String trimmed = rawLine.trim();
                String normalizedLine = UnitNormalizer.normalizeForEvidenceMatch(trimmed);

                if (!NOTE_OR_FREIGHT_LINE_PATTERN.matcher(trimmed).find()) {
                    Matcher m = HEADER_CURRENCY_LABEL_PATTERN.matcher(trimmed);
                    while (m.find()) {
                        explicitHeaderCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(m.group(1)));
                    }
                }

                String[] rawCells = trimmed.split("\\|");
                if (rawCells.length < 4) {
                    pageLineInfos.add(new PageLineInfo(trimmed, normalizedLine, activeColumns));
                    continue;
                }
                List<String> cells = new ArrayList<>(rawCells.length);
                for (String c : rawCells) {
                    cells.add(c.trim());
                }

                Optional<TableColumns> headerOpt = tryParseTableHeader(cells);
                if (headerOpt.isPresent()) {
                    activeColumns = headerOpt.get();
                    pageLineInfos.add(new PageLineInfo(trimmed, normalizedLine, activeColumns));
                    // Also check table header cells like "单价(USD)" or "Amount (CNY)"
                    for (String cell : cells) {
                        if (cell.contains("(") || cell.contains("（")) {
                            explicitHeaderCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(cell));
                        }
                    }
                    continue;
                }

                pageLineInfos.add(new PageLineInfo(trimmed, normalizedLine, activeColumns));
                if (activeColumns != null && isTableDataRow(trimmed, cells, activeColumns)) {
                    String skuCell = activeColumns.skuIdx() < cells.size()
                            ? cells.get(activeColumns.skuIdx())
                            : cells.getFirst();
                    expectedRows.add(new ExpectedTableRow(
                            page.pageNo(),
                            trimmed,
                            normalizedLine,
                            skuCell));
                }
            }
            linesByPage.put(page.pageNo(), List.copyOf(pageLineInfos));
        }

        CurrencyCode headerCurrency = explicitHeaderCurrencies.size() == 1
                ? explicitHeaderCurrencies.iterator().next()
                : null;
        return new DocumentTableContext(linesByPage, headerCurrency, expectedRows);
    }

    private static PageLineLookup findMatchingPageLine(
            DocumentTableContext docContext, int pageNo, String normalizedQuote) {
        if (normalizedQuote == null || normalizedQuote.isEmpty()) {
            return PageLineLookup.none();
        }
        List<PageLineInfo> lines = docContext.linesByPage().get(pageNo);
        if (lines == null || lines.isEmpty()) {
            return PageLineLookup.none();
        }
        PageLineInfo exactMatch = null;
        List<PageLineInfo> containingMatches = new ArrayList<>();
        for (PageLineInfo info : lines) {
            if (info.normalizedLine().equals(normalizedQuote)) {
                exactMatch = info;
                break;
            }
            if (info.normalizedLine().contains(normalizedQuote)) {
                containingMatches.add(info);
            }
        }
        if (exactMatch != null) {
            return PageLineLookup.unique(exactMatch);
        }
        if (containingMatches.size() == 1) {
            return PageLineLookup.unique(containingMatches.getFirst());
        }
        if (containingMatches.size() > 1) {
            // If all containing lines are identical duplicates, we can still safely expand to that full source line
            String firstNorm = containingMatches.getFirst().normalizedLine();
            boolean allIdentical = containingMatches.stream().allMatch(l -> l.normalizedLine().equals(firstNorm));
            if (allIdentical) {
                return PageLineLookup.unique(containingMatches.getFirst());
            }
            // Truncated snippet ambiguously matches multiple distinct lines (e.g. "... | 850.00" vs "... | 800.00")
            return PageLineLookup.ambiguous(containingMatches.size());
        }
        return PageLineLookup.none();
    }

    private static boolean isTableDataRow(String trimmedLine, List<String> cells, TableColumns cols) {
        if (cells.size() == cols.columnCount()) {
            String skuCell = cells.get(cols.skuIdx());
            if (looksLikeSkuToken(skuCell)
                    && !SUMMARY_OR_NON_ITEM_ROW_PATTERN.matcher(skuCell).find()
                    && !isSummaryCell(skuCell)) {
                BigDecimal qty = extractSingleSignedNumber(cells.get(cols.qtyIdx()));
                BigDecimal price = extractSingleSignedNumber(cells.get(cols.priceIdx()));
                return qty != null || price != null;
            }
            if (SUMMARY_OR_NON_ITEM_ROW_PATTERN.matcher(trimmedLine).find() || containsSummaryCell(cells)) {
                return false;
            }
            if (!containsLetterOrDigit(skuCell)) {
                return false;
            }
            BigDecimal qty = extractSingleSignedNumber(cells.get(cols.qtyIdx()));
            BigDecimal price = extractSingleSignedNumber(cells.get(cols.priceIdx()));
            return qty != null && price != null;
        }
        // Also catch table rows that lost a column due to a blank cell (e.g. blank unit_price)
        if (cells.size() == cols.columnCount() - 1
                && !SUMMARY_OR_NON_ITEM_ROW_PATTERN.matcher(trimmedLine).find()
                && !containsSummaryCell(cells)) {
            String possibleSku = cols.skuIdx() == 0 ? cells.getFirst()
                    : (cols.skuIdx() == cols.columnCount() - 1 ? cells.getLast() : null);
            return possibleSku != null && looksLikeSkuToken(possibleSku);
        }
        return false;
    }

    private static boolean isSummaryCell(String cell) {
        if (cell == null || cell.isBlank()) {
            return false;
        }
        return SUMMARY_CELL_EXACT_PATTERN.matcher(UnitNormalizer.toHalfWidth(cell).trim()).matches();
    }

    private static boolean containsSummaryCell(List<String> cells) {
        for (String cell : cells) {
            if (isSummaryCell(cell)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsLetterOrDigit(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private ParsedEvidenceRow parseEvidenceRow(
            String quote, TableColumns pageCols, CurrencyCode documentCurrencyHint) {
        String half = UnitNormalizer.toHalfWidth(quote);
        String[] rawCells = half.split("\\|");
        List<String> cells = new ArrayList<>(rawCells.length);
        for (String c : rawCells) {
            cells.add(c.trim());
        }

        // Case A: Exact table-header column alignment
        if (pageCols != null && cells.size() == pageCols.columnCount()) {
            String skuCell = cells.get(pageCols.skuIdx());
            String qtyCell = cells.get(pageCols.qtyIdx());
            String priceCell = cells.get(pageCols.priceIdx());
            String unitCell = pageCols.unitIdx() >= 0 ? cells.get(pageCols.unitIdx()) : null;
            String currencyCell = pageCols.currencyIdx() >= 0 ? cells.get(pageCols.currencyIdx()) : null;
            String subtotalCell = pageCols.subtotalIdx() >= 0 ? cells.get(pageCols.subtotalIdx()) : null;

            BigDecimal expectedQty = extractSingleSignedNumber(qtyCell);
            BigDecimal expectedPrice = extractSingleSignedNumber(priceCell);
            BigDecimal expectedSubtotal = subtotalCell == null ? null : extractSingleSignedNumber(subtotalCell);

            EnumSet<CanonicalUnit> billingUnits = EnumSet.noneOf(CanonicalUnit.class);
            if (unitCell != null && !unitCell.isBlank()) {
                UnitNormalizer.normalizeUnit(unitCell).ifPresent(billingUnits::add);
            }
            billingUnits.addAll(UnitNormalizer.extractPriceDenominatorUnits(priceCell));
            if (billingUnits.isEmpty() && qtyCell != null) {
                billingUnits.addAll(UnitNormalizer.extractUnitsFromEvidence(qtyCell));
            }

            EnumSet<CurrencyCode> lineCurrencies = EnumSet.noneOf(CurrencyCode.class);
            if (currencyCell != null && !currencyCell.isBlank()) {
                UnitNormalizer.normalizeCurrency(currencyCell).ifPresent(lineCurrencies::add);
            }
            if (priceCell != null) {
                lineCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(priceCell, documentCurrencyHint));
            }
            if (subtotalCell != null) {
                lineCurrencies.addAll(UnitNormalizer.extractCurrenciesFromEvidence(subtotalCell, documentCurrencyHint));
            }

            return new ParsedEvidenceRow(
                    skuCell,
                    expectedQty,
                    expectedPrice,
                    expectedSubtotal,
                    billingUnits,
                    lineCurrencies,
                    true,
                    false,
                    cells.size());
        }

        boolean missingTableColumn = pageCols != null && cells.size() >= 2 && cells.size() < pageCols.columnCount();

        // Case B: Headerless / free-text evidence row
        String expectedSku = null;
        if (cells.size() >= 2) {
            String first = cells.getFirst();
            String last = cells.getLast();
            boolean firstAlphaSku = isAlphanumericSkuToken(first);
            boolean lastAlphaSku = isAlphanumericSkuToken(last);
            if (firstAlphaSku && !lastAlphaSku) {
                expectedSku = first;
            } else if (!firstAlphaSku && lastAlphaSku) {
                expectedSku = last;
            } else if (looksLikeSkuToken(first) && !looksLikeSkuToken(last)) {
                expectedSku = first;
            } else if (!looksLikeSkuToken(first) && looksLikeSkuToken(last)) {
                expectedSku = last;
            } else if (looksLikeSkuToken(first) && cells.size() >= 4 && !looksLikeSkuToken(cells.get(1))) {
                // Standard left-to-right layout with pure-numeric SKU on left and numeric subtotal on right
                expectedSku = first;
            }
        }

        BigDecimal expectedQty = matchLabeledNumber(LABELED_QTY_PATTERN, half);
        BigDecimal expectedPrice = matchLabeledNumber(LABELED_PRICE_PATTERN, half);
        BigDecimal expectedSubtotal = matchLabeledNumber(LABELED_SUBTOTAL_PATTERN, half);

        // Price with explicit unit denominator (e.g. 80.00元/箱, 1,250.00元/台) is unambiguously unit price
        if (expectedPrice == null) {
            Matcher denomMatcher = PRICE_WITH_DENOMINATOR_PATTERN.matcher(UnitNormalizer.stripAlphanumericCodes(half));
            if (denomMatcher.find()) {
                String digits = denomMatcher.group("num").replace(",", "");
                boolean neg = denomMatcher.group("neg") != null;
                expectedPrice = new BigDecimal(neg ? "-" + digits : digits);
            }
        }

        if (cells.size() >= 4) {
            List<NumericCell> numericCells = new ArrayList<>();
            int unitCellIndex = -1;
            int priceDenomCellIndex = -1;
            for (int i = 0; i < cells.size(); i++) {
                String cell = cells.get(i);
                if (i == 0 && expectedSku != null && expectedSku.equals(cell)) {
                    continue;
                }
                if (i == cells.size() - 1 && expectedSku != null && expectedSku.equals(cell)) {
                    continue;
                }
                if (unitCellIndex < 0 && UnitNormalizer.normalizeUnit(cell).isPresent()) {
                    unitCellIndex = i;
                    continue;
                }
                BigDecimal pureNum = extractPureNumericCell(cell);
                if (pureNum != null) {
                    boolean hasDenom = !UnitNormalizer.extractPriceDenominatorUnits(cell).isEmpty();
                    numericCells.add(new NumericCell(i, pureNum, hasDenom));
                    if (hasDenom && priceDenomCellIndex < 0) {
                        priceDenomCellIndex = i;
                    }
                }
            }

            if (unitCellIndex >= 0) {
                NumericCell beforeUnit = null;
                List<NumericCell> afterUnit = new ArrayList<>();
                for (NumericCell nc : numericCells) {
                    if (nc.index() < unitCellIndex) {
                        beforeUnit = nc;
                    } else if (nc.index() > unitCellIndex) {
                        afterUnit.add(nc);
                    }
                }
                if (expectedQty == null && beforeUnit != null) {
                    expectedQty = beforeUnit.value();
                }
                if (expectedPrice == null && !afterUnit.isEmpty()) {
                    expectedPrice = afterUnit.get(0).value();
                }
                if (expectedSubtotal == null && afterUnit.size() >= 2) {
                    expectedSubtotal = afterUnit.get(1).value();
                }
            } else if (priceDenomCellIndex >= 0) {
                for (NumericCell nc : numericCells) {
                    if (nc.index() < priceDenomCellIndex && expectedQty == null) {
                        expectedQty = nc.value();
                    } else if (nc.index() == priceDenomCellIndex && expectedPrice == null) {
                        expectedPrice = nc.value();
                    } else if (nc.index() > priceDenomCellIndex && expectedSubtotal == null) {
                        expectedSubtotal = nc.value();
                    }
                }
            } else if (numericCells.size() >= 2) {
                if (expectedQty == null) {
                    expectedQty = numericCells.get(0).value();
                }
                if (expectedPrice == null) {
                    expectedPrice = numericCells.get(1).value();
                }
                if (expectedSubtotal == null && numericCells.size() >= 3) {
                    expectedSubtotal = numericCells.get(2).value();
                }
            }
        }

        Set<CanonicalUnit> billingUnits = UnitNormalizer.extractUnitsFromEvidence(quote);
        Set<CurrencyCode> lineCurrencies = UnitNormalizer.extractCurrenciesFromEvidence(quote, documentCurrencyHint);
        return new ParsedEvidenceRow(
                expectedSku,
                expectedQty,
                expectedPrice,
                expectedSubtotal,
                billingUnits,
                lineCurrencies,
                false,
                missingTableColumn,
                cells.size());
    }

    private static boolean skuMatchesEvidence(String candidateSku, String quote, ParsedEvidenceRow row) {
        String normCandidate = normalizeSkuToken(candidateSku);
        if (normCandidate.isEmpty()) {
            return false;
        }
        if (row.exactHeaderMatched() && row.expectedSku() != null && !row.expectedSku().isBlank()) {
            return normCandidate.equals(normalizeSkuToken(row.expectedSku()));
        }
        if (row.expectedSku() != null && !row.expectedSku().isBlank()) {
            return normCandidate.equals(normalizeSkuToken(row.expectedSku()));
        }
        String halfQuote = UnitNormalizer.toHalfWidth(quote);
        if (halfQuote.contains("|")) {
            for (String cell : halfQuote.split("\\|")) {
                if (normCandidate.equals(normalizeSkuToken(cell))) {
                    return true;
                }
            }
            return false;
        }
        // Hyphen/underscore are part of SKU codes, so "101" must NEVER match the suffix of "PN-101"
        Pattern bounded = Pattern.compile(
                "(?<![A-Za-z0-9_-])" + Pattern.quote(normCandidate) + "(?![A-Za-z0-9_-])",
                Pattern.CASE_INSENSITIVE);
        return bounded.matcher(halfQuote).find();
    }

    private static Optional<TableColumns> tryParseTableHeader(List<String> cells) {
        int skuIdx = -1;
        int nameIdx = -1;
        int qtyIdx = -1;
        int unitIdx = -1;
        int priceIdx = -1;
        int currencyIdx = -1;
        int subtotalIdx = -1;

        List<String> normalizedCells = new ArrayList<>(cells.size());
        for (String raw : cells) {
            normalizedCells.add(UnitNormalizer.toHalfWidth(raw).toLowerCase(Locale.ROOT));
        }

        // Pass 1a: Strong SKU / item-code column keywords take strict precedence over spec/model columns
        for (int i = 0; i < normalizedCells.size(); i++) {
            String cell = normalizedCells.get(i);
            if (matchesAny(cell,
                    "sku", "物料编码", "商品编码", "产品编码", "编码", "货号", "料号",
                    "item code", "item no", "item number", "part no", "part number", "part #",
                    "product code", "code")) {
                skuIdx = i;
                break;
            }
        }
        // Pass 1b: Weak fallback ("型号" / "model no") only when no explicit code column exists and cell is not a spec/name column
        if (skuIdx < 0) {
            for (int i = 0; i < normalizedCells.size(); i++) {
                String cell = normalizedCells.get(i);
                if (matchesAny(cell, "型号", "model no")
                        && !matchesAny(cell, "规格", "品名", "名称", "description")) {
                    skuIdx = i;
                    break;
                }
            }
        }

        // Pass 2: Map remaining columns without colliding with the chosen SKU column
        for (int i = 0; i < normalizedCells.size(); i++) {
            if (i == skuIdx) {
                continue;
            }
            String cell = normalizedCells.get(i);
            if (nameIdx < 0 && matchesAny(cell,
                    "品名", "商品名称", "物料名称", "产品名称", "名称", "规格型号", "规格", "description", "item name", "product")) {
                nameIdx = i;
            } else if (qtyIdx < 0 && matchesAny(cell, "数量", "qty", "quantity")) {
                qtyIdx = i;
            } else if (unitIdx < 0 && matchesAny(cell, "单位", "计价单位", "uom", "unit")) {
                if (!cell.contains("price") && !cell.contains("单价")) {
                    unitIdx = i;
                }
            }
            if (priceIdx < 0 && matchesAny(cell, "单价", "unit price", "price")) {
                priceIdx = i;
            } else if (currencyIdx < 0 && matchesAny(cell, "币种", "币别", "货币", "currency", "curr")) {
                currencyIdx = i;
            } else if (subtotalIdx < 0 && matchesAny(cell, "小计", "金额", "amount", "subtotal", "line total", "total")) {
                subtotalIdx = i;
            }
        }

        TableColumns cols = new TableColumns(
                cells.size(), skuIdx, nameIdx, qtyIdx, unitIdx, priceIdx, currencyIdx, subtotalIdx);
        return cols.isValid() ? Optional.of(cols) : Optional.empty();
    }

    private static boolean isAlphanumericSkuToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String half = UnitNormalizer.toHalfWidth(raw).trim();
        if (ISO_DATE_PATTERN.matcher(half).matches()) {
            return false;
        }
        if (ALPHANUMERIC_SKU_PATTERN.matcher(half).matches()) {
            for (int i = 0; i < half.length(); i++) {
                if (Character.isDigit(half.charAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean looksLikeSkuToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String half = UnitNormalizer.toHalfWidth(raw).trim();
        if (ISO_DATE_PATTERN.matcher(half).matches()) {
            return false;
        }
        if (PURE_NUMERIC_SKU_PATTERN.matcher(half).matches()) {
            return true;
        }
        return isAlphanumericSkuToken(half);
    }

    private static String normalizeSkuToken(String sku) {
        if (sku == null) {
            return "";
        }
        return UnitNormalizer.toHalfWidth(sku).trim().toUpperCase(Locale.ROOT);
    }

    private static BigDecimal extractSingleSignedNumber(String cell) {
        if (cell == null || cell.isBlank()) {
            return null;
        }
        BigDecimal pure = extractPureNumericCell(cell);
        if (pure != null) {
            return pure;
        }
        List<BigDecimal> nums = UnitNormalizer.extractNumbersFromEvidence(cell);
        return nums.isEmpty() ? null : nums.getFirst();
    }

    private static BigDecimal extractPureNumericCell(String cell) {
        if (cell == null || cell.isBlank()) {
            return null;
        }
        String half = UnitNormalizer.toHalfWidth(cell).trim();
        Matcher m = PURE_NUMERIC_CELL_PATTERN.matcher(half);
        if (!m.matches()) {
            return null;
        }
        String parenDigits = m.group("pnum");
        if (parenDigits != null) {
            return new BigDecimal("-" + parenDigits.replace(",", ""));
        }
        String digits = m.group("num").replace(",", "");
        boolean negative = m.group("neg1") != null || m.group("neg2") != null;
        return new BigDecimal(negative ? "-" + digits : digits);
    }

    private static BigDecimal matchLabeledNumber(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        if (!m.find()) {
            return null;
        }
        String digits = m.group("num").replace(",", "");
        boolean negative = m.group("neg") != null;
        return new BigDecimal(negative ? "-" + digits : digits);
    }

    private static boolean matchesAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsNumericMatch(List<BigDecimal> numbers, BigDecimal target) {
        for (BigDecimal candidate : numbers) {
            if (candidate.compareTo(target) == 0) {
                return true;
            }
        }
        return false;
    }

    private static String formatNumbers(List<BigDecimal> numbers) {
        if (numbers.isEmpty()) {
            return "[]";
        }
        List<String> strings = new ArrayList<>(numbers.size());
        for (BigDecimal n : numbers) {
            strings.add(n.toPlainString());
        }
        return strings.toString();
    }

    private record TableColumns(
            int columnCount,
            int skuIdx,
            int nameIdx,
            int qtyIdx,
            int unitIdx,
            int priceIdx,
            int currencyIdx,
            int subtotalIdx) {

        boolean isValid() {
            return skuIdx >= 0 && qtyIdx >= 0 && priceIdx >= 0;
        }
    }

    private record PageLineInfo(String rawLine, String normalizedLine, TableColumns activeColumns) {}

    private record PageLineLookup(PageLineInfo matchedLine, boolean ambiguous, int ambiguousCount) {
        static PageLineLookup none() {
            return new PageLineLookup(null, false, 0);
        }

        static PageLineLookup unique(PageLineInfo line) {
            return new PageLineLookup(line, false, 0);
        }

        static PageLineLookup ambiguous(int count) {
            return new PageLineLookup(null, true, count);
        }
    }

    private record ExpectedTableRow(int pageNo, String rawLine, String normalizedLine, String skuCell) {}

    private record DocumentTableContext(
            Map<Integer, List<PageLineInfo>> linesByPage,
            CurrencyCode headerCurrency,
            List<ExpectedTableRow> expectedTableRows) {}

    private record ParsedEvidenceRow(
            String expectedSku,
            BigDecimal expectedQty,
            BigDecimal expectedPrice,
            BigDecimal expectedSubtotal,
            Set<CanonicalUnit> billingUnits,
            Set<CurrencyCode> lineCurrencies,
            boolean exactHeaderMatched,
            boolean missingTableColumn,
            int actualColumnCount) {}

    private record NumericCell(int index, BigDecimal value, boolean hasPriceDenominator) {}
}
