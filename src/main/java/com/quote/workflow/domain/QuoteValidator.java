package com.quote.workflow.domain;

import com.quote.workflow.parsing.PdfQuoteParser;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

        Set<Integer> seenLineNos = new HashSet<>();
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
            validateLineItem(item, seenLineNos, normalizedPageTexts, issues);
        }

        return List.copyOf(issues);
    }

    private void validateLineItem(
            QuoteLineItem item,
            Set<Integer> seenLineNos,
            Map<Integer, String> normalizedPageTexts,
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

        if (item.sku() == null || item.sku().isBlank()) {
            issues.add(ValidationIssue.error(
                    RULE_V002_REQUIRED_FIELD_OR_TYPE,
                    lineNo,
                    "sku",
                    "商品编号(sku)不能为空",
                    "non-blank",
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

        // Layer 2: Evidence existence (V003) & consistency (V004-V007)
        boolean evidenceFoundOnPage = false;
        if (hasEvidenceQuote) {
            int pageNo = item.evidence().pageNo();
            String quote = item.evidence().quote();
            String normalizedPage = normalizedPageTexts.get(pageNo);
            String normalizedQuote = UnitNormalizer.normalizeForEvidenceMatch(quote);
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
            }
        }

        // Unit dictionary validation & V006 evidence unit consistency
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

        if (evidenceFoundOnPage) {
            String quote = item.evidence().quote();
            List<BigDecimal> quoteNumbers = UnitNormalizer.extractNumbersFromEvidence(quote);

            if (unitPriceValid && !containsNumericMatch(quoteNumbers, item.unitPrice())) {
                issues.add(ValidationIssue.error(
                        RULE_V004_EVIDENCE_PRICE_MISMATCH,
                        lineNo,
                        "unit_price",
                        "抽取单价 " + item.unitPrice().toPlainString() + " 未在原文证据片段的数值集合中找到",
                        formatNumbers(quoteNumbers),
                        item.unitPrice().toPlainString()));
            }

            if (quantityValid && !containsNumericMatch(quoteNumbers, item.quantity())) {
                issues.add(ValidationIssue.error(
                        RULE_V005_EVIDENCE_QTY_MISMATCH,
                        lineNo,
                        "quantity",
                        "抽取数量 " + item.quantity().toPlainString() + " 未在原文证据片段的数值集合中找到",
                        formatNumbers(quoteNumbers),
                        item.quantity().toPlainString()));
            }

            if (itemCanonicalUnit.isPresent()) {
                Set<CanonicalUnit> quoteUnits = UnitNormalizer.extractUnitsFromEvidence(quote);
                if (quoteUnits.isEmpty() || !quoteUnits.contains(itemCanonicalUnit.get())) {
                    issues.add(ValidationIssue.error(
                            RULE_V006_EVIDENCE_UNIT_MISMATCH,
                            lineNo,
                            "unit",
                            "抽取单位 '" + item.unit() + "'(" + itemCanonicalUnit.get()
                                    + ") 与原文证据识别出的单位 " + quoteUnits + " 冲突",
                            quoteUnits.isEmpty() ? "NONE" : quoteUnits.toString(),
                            itemCanonicalUnit.get().name()));
                }
            }

            if (itemCurrencyOpt.isPresent()) {
                Set<CurrencyCode> quoteCurrencies = UnitNormalizer.extractCurrenciesFromEvidence(quote);
                if (!quoteCurrencies.isEmpty() && !quoteCurrencies.contains(itemCurrencyOpt.get())) {
                    issues.add(ValidationIssue.error(
                            RULE_V007_EVIDENCE_CURRENCY_MISMATCH,
                            lineNo,
                            "currency",
                            "抽取币种 '" + itemCurrencyOpt.get() + "' 与原文证据识别出的币种 " + quoteCurrencies + " 冲突",
                            quoteCurrencies.toString(),
                            itemCurrencyOpt.get().name()));
                }
            }
        }

        // Layer 3: BigDecimal arithmetic subtotal validation (V008)
        if (quantityValid && unitPriceValid && item.lineSubtotal() != null && subtotalNonNegative) {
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
}
