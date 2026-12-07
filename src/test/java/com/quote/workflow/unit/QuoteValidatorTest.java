package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.domain.ValidationIssue;
import com.quote.workflow.extraction.RuleBasedQuoteExtractor;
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

    @Test
    void issue01_rejectsSwappedQuantityAndUnitPriceBothWithAndWithoutTableHeader() {
        // Without header
        QuoteLineItem swappedHeaderless = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("80"), "箱", new BigDecimal("10"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(swappedHeaderless)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactlyInAnyOrder(
                        QuoteValidator.RULE_V004_EVIDENCE_PRICE_MISMATCH,
                        QuoteValidator.RULE_V005_EVIDENCE_QTY_MISMATCH);

        // With explicit table header and plain numeric price (no "/箱" suffix)
        String tablePage = """
                供应商报价单 Q-SWAP-01 币种：CNY
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00 | 800.00
                """;
        QuoteLineItem swappedWithHeader = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("80"), "箱", new BigDecimal("10.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00 | 800.00"),
                false, null);
        assertThat(validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(swappedWithHeader)),
                List.of(new ParsedPage(1, tablePage))))
                .extracting(ValidationIssue::ruleId)
                .containsExactlyInAnyOrder(
                        QuoteValidator.RULE_V004_EVIDENCE_PRICE_MISMATCH,
                        QuoteValidator.RULE_V005_EVIDENCE_QTY_MISMATCH);
    }

    @Test
    void issue02_preservesNegativeAmountsAndBlocksNegativePriceOrSubtotal() {
        String negativePage = """
                供应商报价单 Q-NEG-01 币种：CNY
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                SKU-1001 | 不锈钢阀门 | 10 | 箱 | -80.00 | -800.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, negativePage));

        // RuleBasedQuoteExtractor must keep negative signs -> QuoteValidator blocks via V002
        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_neg", "SUP-NEG", pages);
        assertThat(extracted.items()).hasSize(1);
        assertThat(extracted.items().getFirst().unitPrice()).isEqualByComparingTo("-80.00");
        assertThat(extracted.items().getFirst().lineSubtotal()).isEqualByComparingTo("-800.00");

        List<ValidationIssue> extractedIssues = validator.validate(extracted, pages);
        assertThat(extractedIssues).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);

        // Even if a candidate flips negative amounts to positive, evidence validation must still block it
        QuoteLineItem flippedPositive = new QuoteLineItem(
                1, "SKU-1001", "不锈钢阀门",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 | 10 | 箱 | -80.00 | -800.00"),
                false, null);
        List<ValidationIssue> flippedIssues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(flippedPositive)), pages);
        assertThat(flippedIssues).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V004_EVIDENCE_PRICE_MISMATCH, QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);
    }

    @Test
    void issue03_rejectsCandidateBoundToDifferentSkuRow() {
        String skuPage = """
                供应商报价单 Q-SKU-01 币种：CNY
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                PN-101 | 工业电磁阀 | 10 | 箱 | 80.00 | 800.00
                """;
        QuoteLineItem wrongSku = new QuoteLineItem(
                1, "PN-222", "工业电磁阀",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "PN-101 | 工业电磁阀 | 10 | 箱 | 80.00 | 800.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(wrongSku)),
                List.of(new ParsedPage(1, skuPage)));
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
        assertThat(issues).extracting(ValidationIssue::field).contains("sku");
    }

    @Test
    void issue04_keepsPureNumericSkuAndInterceptsDroppedTableRows() {
        String twoRowPage = """
                供应商报价单 Q-NUMSKU-01 币种：CNY
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                PN-101 | 工业电磁阀 | 10 | 箱 | 80.00 | 800.00
                850021 | 耐高温密封圈 | 20 | 个 | 15.00 | 300.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, twoRowPage));

        // RuleBasedQuoteExtractor must keep pure-numeric SKU "850021"
        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_numsku", "SUP-1", pages);
        assertThat(extracted.items()).hasSize(2);
        assertThat(extracted.items()).extracting(QuoteLineItem::sku).containsExactly("PN-101", "850021");
        assertThat(validator.validate(extracted, pages)).isEmpty();

        // If any extractor drops the "850021" row, QuoteValidator must intercept the incomplete quote
        QuoteCandidate partialDropped = new QuoteCandidate(extracted.header(), List.of(extracted.items().getFirst()));
        List<ValidationIssue> issues = validator.validate(partialDropped, pages);
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
        assertThat(issues).extracting(ValidationIssue::field).contains("items");
    }

    @Test
    void issue05_freightNoteCurrencyDoesNotOverrideHeaderCurrencyAndUnresolvedCurrencyIsBlocked() {
        String usdWithFreightNote = """
                Commercial Quotation Q-USD-01
                Currency: USD
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                备注：国内运费按人民币结算，另收运费 150 元。
                """;
        List<ParsedPage> usdPages = List.of(new ParsedPage(1, usdWithFreightNote));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_usd", "SUP-USD", usdPages);
        assertThat(extracted.header().defaultCurrency()).isEqualTo("USD");
        assertThat(extracted.items()).hasSize(1);
        assertThat(extracted.items().getFirst().currency()).isEqualTo("USD");
        assertThat(validator.validate(extracted, usdPages)).isEmpty();

        // If a candidate wrongly uses CNY against a USD header, QuoteValidator intercepts via V007
        QuoteLineItem wrongCny = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(extracted.header(), List.of(wrongCny)), usdPages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V007_EVIDENCE_CURRENCY_MISMATCH);

        // If currency cannot be determined anywhere (no header currency, no cell currency), route to NEEDS_REVIEW
        String noCurrencyPage = """
                Quotation Q-NOCURR-01
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                """;
        List<ParsedPage> noCurrPages = List.of(new ParsedPage(1, noCurrencyPage));
        QuoteCandidate noCurrExtracted = extractor.extract("doc_nocurr", "SUP-NC", noCurrPages);
        assertThat(noCurrExtracted.items().getFirst().currency()).isNull();
        assertThat(validator.validate(noCurrExtracted, noCurrPages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);
    }

    @Test
    void issue06_packagingSpecInProductNameDoesNotSatisfyV006BillingUnit() {
        String packSpecPage = """
                供应商报价单 Q-PACK-01 币种：CNY
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                SKU-1001 | 一次性手套 12 件装 | 10 | 箱 | 80.00元/箱 | 800.00
                """;
        QuoteLineItem wrongPieceUnit = new QuoteLineItem(
                1, "SKU-1001", "一次性手套 12 件装",
                new BigDecimal("10"), "件", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 一次性手套 12 件装 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);

        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(SAMPLE_HEADER, List.of(wrongPieceUnit)),
                List.of(new ParsedPage(1, packSpecPage)));
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
    }

    @Test
    void issue07_omittingOrRecalculatingSubtotalCannotBypassSupplierArithmeticError() {
        // Original printed subtotal is 850.00 while 10 * 80.00 = 800.00
        QuoteLineItem omittedSubtotal = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", null,
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(omittedSubtotal)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);

        // Candidate silently recalculating subtotal to 800.00 (not matching printed 850.00) MUST be blocked
        QuoteLineItem recalculatedSubtotal = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(recalculatedSubtotal)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);

        // Even with overrideSubtotalMismatch=true, recalculated 800.00 (mismatching printed 850.00) must NOT pass
        QuoteLineItem recalculatedWithOverride = new QuoteLineItem(
                1, "SKU-1004", "高压法兰",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1004 | 高压法兰 | 10 | 箱 | 80.00元/箱 | 850.00"),
                true, "尝试用重算值覆盖");
        assertThat(validator.validate(new QuoteCandidate(SAMPLE_HEADER, List.of(recalculatedWithOverride)), SAMPLE_PAGES))
                .extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);
    }

    @Test
    void crIssue01_blankUnitPriceCellDoesNotShiftSubtotalIntoUnitPrice() {
        // 6-column table where unit price cell is blank -> PDF text extraction yields 5 cells
        String pageText = """
                Commercial Quotation Q-BLANK-PRICE
                Currency: USD
                SKU | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 800.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_bp", "SUP-BP", pages);
        assertThat(extracted.items()).hasSize(1);
        assertThat(extracted.items().getFirst().unitPrice()).isNull();
        assertThat(validator.validate(extracted, pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);

        // Even if a candidate wrongly puts shifted subtotal 800.00 as unit_price, validator MUST block it
        QuoteLineItem shiftedPrice = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("800.00"), "USD", null,
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 800.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(extracted.header(), List.of(shiftedPrice)), pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);
    }

    @Test
    void crIssue02_itemNameContainingTotalIsExtractedAndValidatedNotSkippedAsSummary() {
        String pageText = """
                Commercial Quotation Q-TOTAL-ITEM
                Currency: USD
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                PN-102 | Total Dissolved Solids Meter | 5 | PCS | 100.00 | 500.00
                Grand Total: $1,300.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_total", "SUP-TOT", pages);
        assertThat(extracted.items()).hasSize(2);
        assertThat(extracted.items()).extracting(QuoteLineItem::sku).containsExactly("PN-101", "PN-102");
        assertThat(validator.validate(extracted, pages)).isEmpty();

        // Dropping PN-102 MUST be caught by table completeness check
        QuoteCandidate droppedSecond = new QuoteCandidate(extracted.header(), List.of(extracted.items().getFirst()));
        assertThat(validator.validate(droppedSecond, pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
    }

    @Test
    void crIssue03_accountingParenthesizedNegativeSubtotalIsBlocked() {
        String pageText = """
                Commercial Quotation Q-PAREN-NEG
                Currency: USD
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80.00 | (800.00)
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_pneg", "SUP-PN", pages);
        assertThat(extracted.items()).hasSize(1);
        assertThat(extracted.items().getFirst().lineSubtotal()).isEqualByComparingTo("-800.00");
        assertThat(validator.validate(extracted, pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);

        // Even if candidate forces positive +800.00, validator blocks it via V008
        QuoteLineItem forcedPositive = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80.00"), "USD", new BigDecimal("800.00"),
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80.00 | (800.00)"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(extracted.header(), List.of(forcedPositive)), pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);
    }

    @Test
    void crIssue04_explicitJpyHeaderMapsYenSymbolToJpyNotCny() {
        String pageText = """
                Quotation Q-JPY-01
                Currency: JPY
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | ￥80 | ￥800
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_jpy", "SUP-JPY", pages);
        assertThat(extracted.header().defaultCurrency()).isEqualTo("JPY");
        assertThat(extracted.items()).hasSize(1);
        assertThat(extracted.items().getFirst().currency()).isEqualTo("JPY");
        assertThat(validator.validate(extracted, pages)).isEmpty();

        // Candidate claiming CNY on an explicit JPY quotation must be rejected by V007
        QuoteLineItem wrongCny = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80"), "CNY", new BigDecimal("800"),
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | ￥80 | ￥800"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(extracted.header(), List.of(wrongCny)), pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V007_EVIDENCE_CURRENCY_MISMATCH);
    }

    @Test
    void crIssue05_truncatedEvidenceOmittingTrailingSubtotalStillCatchesArithmeticError() {
        String pageText = """
                Commercial Quotation Q-TRUNC-01
                Currency: USD
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80.00 | 850.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        // Truncated evidence omits "| 850.00" and candidate sets lineSubtotal=null -> MUST still trigger V008
        QuoteLineItem truncated = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80.00"), "USD", null,
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80.00"),
                false, null);
        assertThat(validator.validate(new QuoteCandidate(new QuoteHeader("Q-TRUNC-01", "2026-12-01", "USD"), List.of(truncated)), pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);
    }

    @Test
    void crIssue06_numericSuffixOfHyphenatedSkuCannotMatchFullSku() {
        // With "Part Number" header
        String withPartNumberHeader = """
                Commercial Quotation Q-PN-01
                Currency: USD
                Part Number | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80 | 800
                """;
        QuoteLineItem suffixOnly = new QuoteLineItem(
                1, "101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80"), "USD", new BigDecimal("800"),
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80 | 800"),
                false, null);
        List<ValidationIssue> issuesWithHeader = validator.validate(
                new QuoteCandidate(new QuoteHeader("Q-PN-01", "2026-12-01", "USD"), List.of(suffixOnly)),
                List.of(new ParsedPage(1, withPartNumberHeader)));
        assertThat(issuesWithHeader).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
        assertThat(issuesWithHeader).extracting(ValidationIssue::field).contains("sku");

        // Even without any table header, "101" must NOT match inside "PN-101"
        String headerless = "Quotation Q-PN-02 USD\nPN-101 | Control Valve | 10 | PCS | 80 | 800\n";
        List<ValidationIssue> issuesHeaderless = validator.validate(
                new QuoteCandidate(new QuoteHeader("Q-PN-02", "2026-12-01", "USD"), List.of(suffixOnly)),
                List.of(new ParsedPage(1, headerless)));
        assertThat(issuesHeaderless).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
        assertThat(issuesHeaderless).extracting(ValidationIssue::field).contains("sku");
    }

    @Test
    void crIssue09_twoTablesWithDifferentColumnOrdersOnSamePageEachUseOwnHeader() {
        String twoTablesSamePage = """
                Commercial Quotation Q-MULTITAB-01
                Currency: USD
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                Section B
                Item Code | Description | Price | UOM | Qty | Amount
                PN-102 | Control Switch | 100.00 | PCS | 5 | 500.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, twoTablesSamePage));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_mt", "SUP-MT", pages);
        assertThat(extracted.items()).hasSize(2);
        assertThat(extracted.items().get(0).quantity()).isEqualByComparingTo("10");
        assertThat(extracted.items().get(0).unitPrice()).isEqualByComparingTo("80.00");
        assertThat(extracted.items().get(1).quantity()).isEqualByComparingTo("5");
        assertThat(extracted.items().get(1).unitPrice()).isEqualByComparingTo("100.00");

        assertThat(validator.validate(extracted, pages)).isEmpty();
    }

    @Test
    void crRound3_specModelColumnDoesNotStealSkuFromMaterialCodeColumn() {
        String pageText = """
                币种: CNY
                规格型号 | 物料编码 | 数量 | 单位 | 单价 | 小计
                不锈钢截止阀 | M-100 | 10 | 个 | 80.00 | 800.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_spec", "SUP-SPEC", pages);
        assertThat(extracted.items()).hasSize(1);
        assertThat(extracted.items().getFirst().sku()).isEqualTo("M-100");
        assertThat(extracted.items().getFirst().itemName()).isEqualTo("不锈钢截止阀");
        assertThat(validator.validate(extracted, pages)).isEmpty();

        // Putting the item name "不锈钢截止阀" into sku must be rejected with expected="M-100"
        QuoteLineItem wrongNameAsSku = new QuoteLineItem(
                1, "不锈钢截止阀", "不锈钢截止阀",
                new BigDecimal("10"), "个", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "不锈钢截止阀 | M-100 | 10 | 个 | 80.00 | 800.00"),
                false, null);
        List<ValidationIssue> wrongSkuIssues = validator.validate(
                new QuoteCandidate(extracted.header(), List.of(wrongNameAsSku)), pages);
        assertThat(wrongSkuIssues).extracting(ValidationIssue::ruleId)
                .containsExactly(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
        assertThat(wrongSkuIssues.getFirst().expected()).isEqualTo("M-100");

        // Standalone "型号" before "物料编码" must still let "物料编码" win as SKU
        String modelBeforeCode = """
                币种: CNY
                型号 | 物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                DN50 | M-200 | 球阀 | 5 | 个 | 60.00 | 300.00
                """;
        List<ParsedPage> modelBeforeCodePages = List.of(new ParsedPage(1, modelBeforeCode));
        QuoteCandidate modelBeforeExtracted = extractor.extract("doc_mbc", "SUP-MBC", modelBeforeCodePages);
        assertThat(modelBeforeExtracted.items()).hasSize(1);
        assertThat(modelBeforeExtracted.items().getFirst().sku()).isEqualTo("M-200");
        assertThat(validator.validate(modelBeforeExtracted, modelBeforeCodePages)).isEmpty();

        // When "型号" is the only code column (no "物料编码"), it still works as SKU fallback
        String modelOnly = """
                币种: CNY
                品名 | 型号 | 数量 | 单位 | 单价 | 小计
                球阀 | DN-50 | 5 | 个 | 60.00 | 300.00
                """;
        List<ParsedPage> modelOnlyPages = List.of(new ParsedPage(1, modelOnly));
        QuoteCandidate modelOnlyExtracted = extractor.extract("doc_mo", "SUP-MO", modelOnlyPages);
        assertThat(modelOnlyExtracted.items()).hasSize(1);
        assertThat(modelOnlyExtracted.items().getFirst().sku()).isEqualTo("DN-50");
        assertThat(validator.validate(modelOnlyExtracted, modelOnlyPages)).isEmpty();
    }

    @Test
    void crRound4_ambiguousTruncatedEvidenceMatchingMultipleRowsIsBlockedAndOneToOneCoverageEnforced() {
        String twoSimilarRows = """
                Currency: USD
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80.00 | 850.00
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, twoSimilarRows));
        QuoteHeader usdHeader = new QuoteHeader("Q-AMBIG-01", "2026-12-01", "USD");

        // 1 item with truncated evidence matching BOTH rows -> blocked for ambiguous evidence AND missing 2nd row
        QuoteLineItem truncatedSingle = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80.00"), "USD", null,
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80.00"),
                false, null);
        List<ValidationIssue> issues = validator.validate(
                new QuoteCandidate(usdHeader, List.of(truncatedSingle)), pages);
        assertThat(issues).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V003_EVIDENCE_NOT_FOUND);
        assertThat(issues).extracting(ValidationIssue::field)
                .contains("evidence.quote", "items");

        // Duplicate identical rows: 1 item must NOT satisfy 2 table rows, while 2 full items pass
        String twoIdenticalRows = """
                Currency: USD
                Item Code | Description | Qty | UOM | Unit Price | Amount
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00
                """;
        List<ParsedPage> dupPages = List.of(new ParsedPage(1, twoIdenticalRows));
        QuoteLineItem fullRow1 = new QuoteLineItem(
                1, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80.00"), "USD", new BigDecimal("800.00"),
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00"),
                false, null);
        QuoteLineItem fullRow2 = new QuoteLineItem(
                2, "PN-101", "Control Valve",
                new BigDecimal("10"), "PCS", new BigDecimal("80.00"), "USD", new BigDecimal("800.00"),
                new EvidenceSpan(1, "PN-101 | Control Valve | 10 | PCS | 80.00 | 800.00"),
                false, null);

        assertThat(validator.validate(new QuoteCandidate(usdHeader, List.of(fullRow1)), dupPages))
                .extracting(ValidationIssue::field)
                .contains("items");
        assertThat(validator.validate(new QuoteCandidate(usdHeader, List.of(fullRow1, fullRow2)), dupPages))
                .isEmpty();
    }

    @Test
    void crRound4_nonLeadingSummaryRowWithDashPlaceholderIsSkippedNotIngested() {
        String pageText = """
                币种: CNY
                物料编码 | 品名 | 数量 | 单位 | 单价 | 小计
                A-1 | 螺栓 | 10 | 个 | 8.00 | 80.00
                A-2 | 螺母 | 5 | 个 | 2.00 | 10.00
                — | 合计 | 15 | 个 | 6.00 | 90.00
                """;
        List<ParsedPage> pages = List.of(new ParsedPage(1, pageText));

        RuleBasedQuoteExtractor extractor = new RuleBasedQuoteExtractor();
        QuoteCandidate extracted = extractor.extract("doc_sum", "SUP-SUM", pages);
        assertThat(extracted.items()).hasSize(2);
        assertThat(extracted.items()).extracting(QuoteLineItem::sku).containsExactly("A-1", "A-2");
        assertThat(validator.validate(extracted, pages)).isEmpty();

        // Even if an extractor mistakenly emits the "— | 合计" row, QuoteValidator rejects placeholder SKU "—"
        QuoteLineItem bogusSummaryItem = new QuoteLineItem(
                3, "—", "合计",
                new BigDecimal("15"), "个", new BigDecimal("6.00"), "CNY", new BigDecimal("90.00"),
                new EvidenceSpan(1, "— | 合计 | 15 | 个 | 6.00 | 90.00"),
                false, null);
        List<QuoteLineItem> withBogus = List.of(extracted.items().get(0), extracted.items().get(1), bogusSummaryItem);
        assertThat(validator.validate(new QuoteCandidate(extracted.header(), withBogus), pages))
                .extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V002_REQUIRED_FIELD_OR_TYPE);
    }

    private static QuoteLineItem validLine1(int lineNo) {
        return new QuoteLineItem(
                lineNo, "SKU-1001", "不锈钢阀门 DN50",
                new BigDecimal("10"), "箱", new BigDecimal("80.00"), "CNY", new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false, null);
    }
}
