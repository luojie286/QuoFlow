package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.JacksonConfig;
import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.UnitNormalizer;
import com.quote.workflow.eval.EvalModels.DatasetManifest;
import com.quote.workflow.eval.EvalModels.EvalReport;
import com.quote.workflow.eval.EvalModels.ExtractorEvalSummary;
import com.quote.workflow.eval.EvalModels.GroundTruthDocument;
import com.quote.workflow.eval.EvalModels.GroundTruthItem;
import com.quote.workflow.eval.EvalModels.ManifestDocument;
import com.quote.workflow.eval.EvalRunner;
import com.quote.workflow.eval.SyntheticDatasetGenerator;
import com.quote.workflow.extraction.QuoteExtractor;
import com.quote.workflow.extraction.RuleBasedQuoteExtractor;
import com.quote.workflow.parsing.PdfQuoteParser;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvalPipelineTest {

    private final ObjectMapper objectMapper = JacksonConfig.createObjectMapper();
    private final PdfQuoteParser pdfQuoteParser = new PdfQuoteParser();

    @TempDir
    Path tempDir;

    @Test
    void generates40MultiTemplatePdfsWith100PercentReadableChineseTextAndValidHoldoutBaselineReport() throws Exception {
        Path datasetDir = tempDir.resolve("dataset");
        Path reportDir = tempDir.resolve("reports");

        SyntheticDatasetGenerator generator = new SyntheticDatasetGenerator();
        DatasetManifest manifest = generator.generateAll(datasetDir, SyntheticDatasetGenerator.DEFAULT_SEED, null);

        assertThat(manifest.totalDocuments()).isEqualTo(40);
        assertThat(manifest.devCount()).isEqualTo(24);
        assertThat(manifest.holdoutCount()).isEqualTo(16);
        assertThat(manifest.documents()).hasSize(40);
        assertThat(Files.isRegularFile(datasetDir.resolve("manifest.json"))).isTrue();

        Map<String, Long> countByTemplate = manifest.documents().stream()
                .collect(Collectors.groupingBy(ManifestDocument::templateId, Collectors.counting()));
        assertThat(countByTemplate).hasSize(10);
        assertThat(countByTemplate.values()).allSatisfy(c -> assertThat(c).isEqualTo(4L));

        // Re-parse every single generated PDF via PdfQuoteParser and verify Chinese text & prices have zero mojibake
        for (ManifestDocument doc : manifest.documents()) {
            Path pdfPath = datasetDir.resolve(doc.pdfPath());
            Path gtPath = datasetDir.resolve(doc.groundTruthPath());
            assertThat(Files.isRegularFile(pdfPath)).isTrue();
            assertThat(Files.isRegularFile(gtPath)).isTrue();

            GroundTruthDocument gt = objectMapper.readValue(gtPath.toFile(), GroundTruthDocument.class);
            PdfQuoteParser.ParseResult parsed = pdfQuoteParser.parse(pdfPath);
            assertThat(parsed.hasTextLayer()).as("text layer for %s", doc.docId()).isTrue();
            assertThat(parsed.pageCount()).as("page count for %s", doc.docId()).isEqualTo(gt.expectedPageCount());

            for (ParsedPage page : parsed.pages()) {
                assertThat(page.text()).doesNotContain("\uFFFD");
            }

            for (GroundTruthItem item : gt.items()) {
                String normalizedPage = UnitNormalizer.normalizeForEvidenceMatch(
                        parsed.pages().get(item.pageNo() - 1).text());
                assertThat(normalizedPage)
                        .as("SKU %s in %s page %d", item.sku(), doc.docId(), item.pageNo())
                        .contains(UnitNormalizer.normalizeForEvidenceMatch(item.sku()));
                assertThat(normalizedPage)
                        .as("Chinese/English itemName %s in %s", item.itemName(), doc.docId())
                        .contains(UnitNormalizer.normalizeForEvidenceMatch(item.itemName()));
            }
        }

        // Run EvalRunner on holdout split (16 docs) with RuleBasedQuoteExtractor + flawed unit-swapping extractor
        QuoteExtractor unitSwappingFlawedExtractor = (docId, supplierId, pages) -> {
            QuoteCandidate base = new RuleBasedQuoteExtractor().extract(docId, supplierId, pages);
            List<QuoteLineItem> tampered = base.items().stream()
                    .map(item -> {
                        String wrongUnit = "箱".equals(item.unit()) || "BOX".equalsIgnoreCase(item.unit())
                                ? "件"
                                : ("台".equals(item.unit()) ? "箱" : item.unit());
                        return new QuoteLineItem(
                                item.lineNo(),
                                item.sku(),
                                item.itemName(),
                                item.quantity(),
                                wrongUnit,
                                item.unitPrice(),
                                item.currency(),
                                item.lineSubtotal(),
                                item.evidence(),
                                false,
                                null);
                    })
                    .toList();
            return new QuoteCandidate(base.header(), tampered);
        };

        EvalRunner runner = new EvalRunner();
        EvalReport report = runner.runAndWriteReports(
                datasetDir,
                reportDir,
                "holdout",
                List.of(
                        new EvalRunner.NamedExtractor(
                                "RuleBasedQuoteExtractor", "rule-baseline", new RuleBasedQuoteExtractor(), false),
                        new EvalRunner.NamedExtractor(
                                "UnitTamperedExtractor", "synthetic-fault", unitSwappingFlawedExtractor, false)),
                false,
                "Unit test baseline run");

        assertThat(report.evaluatedDocuments()).isEqualTo(16);
        assertThat(Files.isRegularFile(reportDir.resolve("holdout_report.json"))).isTrue();
        assertThat(Files.isRegularFile(reportDir.resolve("holdout_report.md"))).isTrue();

        ExtractorEvalSummary baseline = report.extractors().get(0);
        assertThat(baseline.totalDocs()).isEqualTo(16);
        assertThat(baseline.dirtyDocs()).isEqualTo(3);
        assertThat(baseline.dirtyDocsIntercepted()).isEqualTo(3);
        assertThat(baseline.falsePassDocCount()).isEqualTo(0);
        assertThat(baseline.falsePassLineCount()).isEqualTo(0);
        assertThat(baseline.perTemplate()).containsKeys("T07", "T08", "T09", "T10");

        // Even when an extractor swaps units (e.g. 箱 -> 件 or 台 -> 箱), QuoteValidator intercepts them so False Pass stays 0
        ExtractorEvalSummary tamperedSummary = report.extractors().get(1);
        assertThat(tamperedSummary.falsePassDocCount()).isEqualTo(0);
        assertThat(tamperedSummary.falsePassLineCount()).isEqualTo(0);
        assertThat(tamperedSummary.humanReviewDocs()).isGreaterThan(baseline.humanReviewDocs());

        String mdContent = Files.readString(reportDir.resolve("holdout_report.md"));
        assertThat(mdContent)
                .contains("RuleBasedQuoteExtractor")
                .contains("False Pass")
                .contains("T07")
                .contains("T10");
    }

    @Test
    void computesFieldAccuracyAndFalsePassMetricsAccuratelyAcrossEdgeCases() {
        GroundTruthDocument cleanGt = new GroundTruthDocument(
                "DOC-CLEAN",
                "T07",
                "holdout",
                "SUP-1",
                true,
                null,
                1,
                new QuoteHeader("QT-1", "2026-12-01", "CNY"),
                List.of(new GroundTruthItem(
                        1,
                        1,
                        "SKU-1001",
                        "不锈钢阀门",
                        new BigDecimal("10"),
                        "箱",
                        "BOX",
                        new BigDecimal("80.00"),
                        "CNY",
                        new BigDecimal("800.00"),
                        false,
                        false,
                        false)));

        // 1. Exact match with different BigDecimal scale (80 vs 80.00) and synonym unit (CTN == BOX)
        QuoteCandidate exactDifferentScale = new QuoteCandidate(
                cleanGt.header(),
                List.of(new QuoteLineItem(
                        1,
                        "SKU-1001",
                        "不锈钢阀门",
                        new BigDecimal("10.0"),
                        "CTN",
                        new BigDecimal("80"),
                        "CNY",
                        new BigDecimal("800"),
                        new EvidenceSpan(1, "SKU-1001 | 10 | 箱 | 80.00 | 800.00"),
                        false,
                        null)));
        EvalRunner.DocComparison exactComp =
                EvalRunner.compareCandidateToGroundTruth(cleanGt, exactDifferentScale, true);
        assertThat(exactComp.exactDocumentMatch()).isTrue();
        assertThat(exactComp.matchedFields()).isEqualTo(6);
        assertThat(exactComp.totalFields()).isEqualTo(6);
        assertThat(exactComp.falsePass()).isFalse();
        assertThat(exactComp.falsePassLineCount()).isEqualTo(0);

        // 2. Clean doc with wrong unit AND validatorPassed=true -> MUST count as False Pass (1 doc, 1 line)
        QuoteCandidate wrongUnitCandidate = new QuoteCandidate(
                cleanGt.header(),
                List.of(new QuoteLineItem(
                        1,
                        "SKU-1001",
                        "不锈钢阀门",
                        new BigDecimal("10"),
                        "件",
                        new BigDecimal("80.00"),
                        "CNY",
                        new BigDecimal("800.00"),
                        new EvidenceSpan(1, "SKU-1001 | 10 | 箱 | 80.00 | 800.00"),
                        false,
                        null)));
        EvalRunner.DocComparison falsePassOnWrongUnit =
                EvalRunner.compareCandidateToGroundTruth(cleanGt, wrongUnitCandidate, true);
        assertThat(falsePassOnWrongUnit.exactDocumentMatch()).isFalse();
        assertThat(falsePassOnWrongUnit.matchedFields()).isEqualTo(5);
        assertThat(falsePassOnWrongUnit.falsePass()).isTrue();
        assertThat(falsePassOnWrongUnit.falsePassLineCount()).isEqualTo(1);

        // 3. Same wrong unit but intercepted by validator (validatorPassed=false) -> NOT a False Pass
        EvalRunner.DocComparison interceptedWrongUnit =
                EvalRunner.compareCandidateToGroundTruth(cleanGt, wrongUnitCandidate, false);
        assertThat(interceptedWrongUnit.falsePass()).isFalse();
        assertThat(interceptedWrongUnit.falsePassLineCount()).isEqualTo(0);

        // 4. Dirty document (expectAutoApprove=false) where fields match printed values,
        //    if validatorPassed=true -> MUST count as False Pass!
        GroundTruthDocument dirtyGt = new GroundTruthDocument(
                "DOC-DIRTY",
                "T10",
                "holdout",
                "SUP-2",
                false,
                "SUBTOTAL_MISMATCH",
                1,
                new QuoteHeader("QT-2", "2026-12-01", "CNY"),
                List.of(new GroundTruthItem(
                        1,
                        1,
                        "SKU-1002",
                        "不锈钢箱式外壳",
                        new BigDecimal("10"),
                        "台",
                        "PIECE",
                        new BigDecimal("80.00"),
                        "CNY",
                        new BigDecimal("850.00"),
                        true,
                        false,
                        false)));
        QuoteCandidate dirtyMatchingPrinted = new QuoteCandidate(
                dirtyGt.header(),
                List.of(new QuoteLineItem(
                        1,
                        "SKU-1002",
                        "不锈钢箱式外壳",
                        new BigDecimal("10"),
                        "台",
                        new BigDecimal("80.00"),
                        "CNY",
                        new BigDecimal("850.00"),
                        new EvidenceSpan(1, "SKU-1002 | 不锈钢箱式外壳 | 10 | 台 | 80.00 | 850.00"),
                        false,
                        null)));
        EvalRunner.DocComparison dirtyFalsePass =
                EvalRunner.compareCandidateToGroundTruth(dirtyGt, dirtyMatchingPrinted, true);
        assertThat(dirtyFalsePass.exactDocumentMatch()).isTrue();
        assertThat(dirtyFalsePass.falsePass()).isTrue();
        assertThat(dirtyFalsePass.falsePassLineCount()).isEqualTo(1);

        // 5. Same dirty doc intercepted by validator (validatorPassed=false) -> NOT False Pass
        EvalRunner.DocComparison dirtyIntercepted =
                EvalRunner.compareCandidateToGroundTruth(dirtyGt, dirtyMatchingPrinted, false);
        assertThat(dirtyIntercepted.falsePass()).isFalse();
        assertThat(dirtyIntercepted.falsePassLineCount()).isEqualTo(0);
    }
}
