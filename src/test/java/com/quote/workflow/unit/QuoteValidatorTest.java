package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.domain.ValidationIssue;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuoteValidatorTest {

    private final QuoteValidator validator = new QuoteValidator();

    private static final String PAGE_1_TEXT = """
            供应商报价单 Q-2026-088 日期: 2026-12-01
            SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00
            SKU-1002 | 不锈钢箱式外壳 | 5 | 台 | 1,250.00元/台 | 6,250.00
            SKU-1003 | Control Valve | 3 | PCS | $33.33 | $100.00
            SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00
            """;

    private static final List<ParsedPage> SAMPLE_PAGES = List.of(new ParsedPage(1, PAGE_1_TEXT));
    private static final QuoteHeader SAMPLE_HEADER = new QuoteHeader("Q-2026-088", "2026-12-01", "CNY");

    @Test
    void passesValidQuoteWithDifferentDecimalScalesAndOptionalSubtotal() {
        QuoteLineItem line1 = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("10.0"), "箱", new BigDecimal("80"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);
        // Optional subtotal = null, thousand-separated price in evidence, product name contains "箱式外壳" but unit is "台"
        QuoteLineItem line2 = new QuoteLineItem(
                2, "SKU-1002", "不锈钢箱式外壳",
                new BigDecimal("5"), "台", new BigDecimal("1250.00"), "CNY", null,
                new EvidenceSpan(1, "SKU-1002 | 不锈钢箱式外壳 | 5 | 台 | 1,250.00元/台 | 6,250.00"),
                false, null);
        // Rounding tolerance <= 0.01: 3 * 33.33 = 99.99 vs 100.00 (diff = 0.01)
        QuoteLineItem line3 = new QuoteLineItem(
                3, "SKU-1003", "Control Valve",
                new BigDecimal("3"), "PCS", new BigDecimal("33.33"), "USD", new BigDecimal("100.00"),
                new EvidenceSpan(1, "SKU-1003 | Control Valve | 3 | PCS | $33.33 | $100.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(line1, line2, line3)), SAMPLE_PAGES);
        assertThat(issues).isEmpty();
    }

    @Test
    void rejectsNoTextLayerAndEmptyItems() {
        List<ValidationIssue> noTextIssues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of()), List.of(new ParsedPage(1, "   ")));
        assertThat(noTextIssues).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V000_NO_TEXT_LAYER, QuoteValidator.RULE_V001_EMPTY_ITEMS);

        List<ValidationIssue> nullCandidateIssues = validator.validate(null, SAMPLE_PAGES);
        assertThat(nullCandidateIssues).extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V001_EMPTY_ITEMS);
    }

    @Test
    void enforcesV002RequiredFieldsPositiveBoundsCurrencyAndUniqueLineNo() {
        QuoteLineItem badItem = new QuoteLineItem(
                0, " ", "", new BigDecimal("0"), "", new BigDecimal("-5"), "GBP", new BigDecimal("-1"),
                new EvidenceSpan(1, ""), false, null);
        QuoteLineItem dupLine1 = validLine1(1);
        QuoteLineItem dupLine2 = validLine1(1);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(badItem, dupLine1, dupLine2)), SAMPLE_PAGES);

        assertThat(issues).extracting(ValidationIssue::ruleId)
                .containsOnly(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);
        assertThat(issues).extracting(ValidationIssue::field)
                .contains("line_no", "sku", "item_name", "unit", "quantity", "unit_price",
                        "line_subtotal", "currency", "evidence.quote");
    }

    @Test
    void enforcesV003EvidenceExistenceAndPageBounds() {
        QuoteLineItem wrongPage = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(2, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);
        QuoteLineItem fabricatedQuote = new QuoteLineItem(
                2, "SKU-9999", "虚构商品",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-9999 | 虚构商品 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(wrongPage, fabricatedQuote)), SAMPLE_PAGES);
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND, QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
    }

    @Test
    void enforcesV004PriceAndV005QuantityAndBlocksSkuCodePollution() {
        // Attempt to match SKU-1001 ("1001") as unitPrice and DN50 ("50") as quantity -> must fail both V004 and V005
        QuoteLineItem polluted = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("50"), "箱", new BigDecimal("1001"), "CNY", null,
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(polluted)), SAMPLE_PAGES);
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .containsExactlyInAnyOrder(
                        QuoteValidator.RULE_V004_EVIDENCE_PRICE_MISMATCH,
                        QuoteValidator.RULE_V005_EVIDENCE_QTY_MISMATCH);
    }

    @Test
    void enforcesV006UnitMismatchIncluding80YuanPerBoxVsPieceAndBoxHousingDistractor() {
        // Classic trap: original is 80.00元/箱 (BOX), extracted as 件 (PIECE)
        QuoteLineItem boxAsPiece = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("10"), "件", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);

        // Adversarial distractor: item name contains "箱式外壳", real unit is "台" (PIECE); extracting "箱" MUST fail
        QuoteLineItem distractorWrongUnit = new QuoteLineItem(
                2, "SKU-1002", "不锈钢箱式外壳",
                new BigDecimal("5"), "箱", new BigDecimal("1250.00"), "CNY", new BigDecimal("6250.00"),
                new EvidenceSpan(1, "SKU-1002 | 不锈钢箱式外壳 | 5 | 台 | 1,250.00元/台 | 6,250.00"),
                false, null);

        // Unknown unit not in CanonicalUnit dictionary
        QuoteLineItem unknownUnit = new QuoteLineItem(
                3, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("10"), "筐", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(boxAsPiece, distractorWrongUnit, unknownUnit)), SAMPLE_PAGES);

        assertThat(issues).hasSize(3);
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .containsOnly(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
        assertThat(issues.get(0).expected()).contains("BOX");
        assertThat(issues.get(0).actual()).isEqualTo("PIECE");
        assertThat(issues.get(1).expected()).contains("PIECE");
        assertThat(issues.get(1).actual()).isEqualTo("BOX");
    }

    @Test
    void enforcesV007CurrencyConsistency() {
        // Evidence has $ (USD), extracted as CNY
        QuoteLineItem wrongCurrency = new QuoteLineItem(
                1, "SKU-1003", "Control Valve",
                new BigDecimal("3"), "PCS", new BigDecimal("33.33"), "CNY", new BigDecimal("100.00"),
                new EvidenceSpan(1, "SKU-1003 | Control Valve | 3 | PCS | $33.33 | $100.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(wrongCurrency)), SAMPLE_PAGES);
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V007_EVIDENCE_CURRENCY_MISMATCH);
    }

    @Test
    void enforcesV008SubtotalMismatchAndStrictOverrideConditions() {
        // Supplier arithmetic error: 10 * 80.00 = 800.00 != 850.00
        QuoteLineItem mismatchNoOverride = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("850.00"),
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(mismatchNoOverride)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);

        // override=true but reason too short (< 4 chars) -> still blocked
        QuoteLineItem shortReasonOverride = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("850.00"),
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                true, "ok");
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(shortReasonOverride)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);

        // override=true with valid reason (>= 4 chars) -> allowed
        QuoteLineItem validOverride = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("850.00"),
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                true, "供应商原单小计算错，已电话确认按原单入库");
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(validOverride)), SAMPLE_PAGES))
                .isEmpty();

        // Override flag MUST NOT bypass V006 unit mismatch
        QuoteLineItem overrideCannotBypassUnit = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "件", new BigDecimal("80.00"), "CNY", new BigDecimal("850.00"),
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                true, "供应商原单小计算错，已电话确认");
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(overrideCannotBypassUnit)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
    }

    private static QuoteLineItem validLine1(int lineNo) {
        return new QuoteLineItem(
                lineNo, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);
    }
}
