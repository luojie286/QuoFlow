package com.quote.workflow.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.AppProperties;
import com.quote.workflow.config.JacksonConfig;
import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.CurrencyCode;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.domain.UnitNormalizer;
import com.quote.workflow.domain.ValidationIssue;
import com.quote.workflow.eval.EvalModels.DatasetManifest;
import com.quote.workflow.eval.EvalModels.DocumentEvalResult;
import com.quote.workflow.eval.EvalModels.EvalReport;
import com.quote.workflow.eval.EvalModels.ExtractorEvalSummary;
import com.quote.workflow.eval.EvalModels.FieldAccuracyBreakdown;
import com.quote.workflow.eval.EvalModels.GroundTruthDocument;
import com.quote.workflow.eval.EvalModels.GroundTruthItem;
import com.quote.workflow.eval.EvalModels.ManifestDocument;
import com.quote.workflow.eval.EvalModels.TemplateMetrics;
import com.quote.workflow.extraction.OpenAiCompatibleQuoteExtractor;
import com.quote.workflow.extraction.QuoteExtractor;
import com.quote.workflow.extraction.RuleBasedQuoteExtractor;
import com.quote.workflow.extraction.TransientExtractionException;
import com.quote.workflow.parsing.PdfQuoteParser;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Evaluates RuleBasedQuoteExtractor (baseline) and optionally OpenAiCompatibleQuoteExtractor (LLM)
 * on the holdout (or dev/all) synthetic dataset using the shared deterministic QuoteValidator,
 * outputting JSON and Markdown reports.
 */
public class EvalRunner {

    public static final Path DEFAULT_DATASET_DIR = SyntheticDatasetGenerator.DEFAULT_OUTPUT_DIR;
    public static final Path DEFAULT_OUTPUT_DIR = Path.of("eval", "reports");

    private final ObjectMapper objectMapper;
    private final PdfQuoteParser pdfQuoteParser;
    private final QuoteValidator quoteValidator;

    public EvalRunner() {
        this(JacksonConfig.createObjectMapper(), new PdfQuoteParser(), new QuoteValidator());
    }

    public EvalRunner(ObjectMapper objectMapper, PdfQuoteParser pdfQuoteParser, QuoteValidator quoteValidator) {
        this.objectMapper = objectMapper;
        this.pdfQuoteParser = pdfQuoteParser;
        this.quoteValidator = quoteValidator;
    }

    public record NamedExtractor(String name, String modelInfo, QuoteExtractor extractor, boolean retryTransient) {}

    public static void main(String[] args) throws Exception {
        Path datasetDir = DEFAULT_DATASET_DIR;
        Path outputDir = DEFAULT_OUTPUT_DIR;
        String split = "holdout";
        boolean baselineOnly = false;
        String llmBaseUrl = envOrDefault("LLM_BASE_URL", "https://api.openai.com/v1");
        String llmApiKey = envOrDefault("LLM_API_KEY", "");
        String llmModel = envOrDefault("LLM_MODEL", "gpt-4o-mini");
        int llmTimeoutSeconds = Integer.parseInt(envOrDefault("LLM_TIMEOUT_SECONDS", "60"));
        boolean llmStrictSchema = Boolean.parseBoolean(envOrDefault("LLM_USE_STRICT_JSON_SCHEMA", "true"));

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dataset-dir" -> datasetDir = Path.of(requireArgValue(args, ++i, "--dataset-dir"));
                case "--output-dir" -> outputDir = Path.of(requireArgValue(args, ++i, "--output-dir"));
                case "--split" -> split = requireArgValue(args, ++i, "--split").toLowerCase(Locale.ROOT);
                case "--baseline-only" -> baselineOnly = true;
                case "--llm-base-url" -> llmBaseUrl = requireArgValue(args, ++i, "--llm-base-url");
                case "--llm-model" -> llmModel = requireArgValue(args, ++i, "--llm-model");
                case "--llm-timeout-seconds" ->
                        llmTimeoutSeconds = Integer.parseInt(requireArgValue(args, ++i, "--llm-timeout-seconds"));
                case "--llm-strict-schema" ->
                        llmStrictSchema = Boolean.parseBoolean(requireArgValue(args, ++i, "--llm-strict-schema"));
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }

        EvalRunner runner = new EvalRunner();
        List<NamedExtractor> extractors = new ArrayList<>();
        extractors.add(new NamedExtractor(
                "RuleBasedQuoteExtractor", "rule-baseline (no LLM)", new RuleBasedQuoteExtractor(), false));

        boolean llmEvaluated = false;
        String llmNote;
        if (baselineOnly) {
            llmNote = "Skipped LLM evaluation (--baseline-only specified). Remove --baseline-only with LLM_API_KEY set to run LLM comparison.";
        } else if (llmApiKey == null || llmApiKey.isBlank()) {
            llmNote = "Skipped LLM evaluation (LLM_API_KEY environment variable is not set). Configure LLM_API_KEY/LLM_BASE_URL/LLM_MODEL and re-run without --baseline-only.";
        } else {
            AppProperties.LlmProperties llmProps = new AppProperties.LlmProperties();
            llmProps.setBaseUrl(llmBaseUrl);
            llmProps.setApiKey(llmApiKey);
            llmProps.setModel(llmModel);
            llmProps.setTimeoutSeconds(llmTimeoutSeconds);
            llmProps.setUseStrictJsonSchema(llmStrictSchema);
            OpenAiCompatibleQuoteExtractor llmExtractor =
                    new OpenAiCompatibleQuoteExtractor(llmProps, runner.objectMapper);
            extractors.add(new NamedExtractor(
                    "OpenAiCompatibleQuoteExtractor",
                    llmModel + " @ " + llmBaseUrl,
                    llmExtractor,
                    true));
            llmEvaluated = true;
            llmNote = "Evaluated real LLM (" + llmModel + ") alongside RuleBasedQuoteExtractor on identical split.";
        }

        EvalReport report = runner.runAndWriteReports(datasetDir, outputDir, split, extractors, llmEvaluated, llmNote);
        for (ExtractorEvalSummary summary : report.extractors()) {
            System.out.printf(
                    "[%s] split=%s docs=%d exactDoc=%s fieldAcc=%s falsePassDocs=%d falsePassLines=%d reviewRate=%s autoApprovePrecision=%s%n",
                    summary.extractorName(),
                    summary.split(),
                    summary.totalDocs(),
                    formatPercent(summary.exactDocMatchRate()),
                    formatPercent(summary.fieldAccuracy().overallFieldAccuracy()),
                    summary.falsePassDocCount(),
                    summary.falsePassLineCount(),
                    formatPercent(summary.humanReviewRate()),
                    formatPercent(summary.autoApprovePrecision()));
        }
        System.out.println("Reports written to: " + outputDir.toAbsolutePath().normalize());
    }

    public EvalReport runAndWriteReports(
            Path datasetDir,
            Path outputDir,
            String split,
            List<NamedExtractor> extractors,
            boolean llmEvaluated,
            String llmNote)
            throws IOException {
        EvalReport report = evaluateDataset(datasetDir, split, extractors, llmEvaluated, llmNote);
        Files.createDirectories(outputDir);
        String prefix = split + "_report";
        Path jsonPath = outputDir.resolve(prefix + ".json");
        Path mdPath = outputDir.resolve(prefix + ".md");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(jsonPath.toFile(), report);
        Files.writeString(mdPath, renderMarkdownReport(report), StandardCharsets.UTF_8);
        return report;
    }

    public EvalReport evaluateDataset(
            Path datasetDir,
            String split,
            List<NamedExtractor> extractors,
            boolean llmEvaluated,
            String llmNote)
            throws IOException {
        Path manifestPath = datasetDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath)) {
            throw new IllegalStateException("Dataset manifest not found: " + manifestPath
                    + ". Run SyntheticDatasetGenerator first.");
        }
        DatasetManifest manifest = objectMapper.readValue(manifestPath.toFile(), DatasetManifest.class);

        List<LoadedSample> samples = new ArrayList<>();
        for (ManifestDocument doc : manifest.documents()) {
            if (!"all".equals(split) && !split.equalsIgnoreCase(doc.split())) {
                continue;
            }
            Path pdfPath = datasetDir.resolve(doc.pdfPath());
            Path gtPath = datasetDir.resolve(doc.groundTruthPath());
            GroundTruthDocument gt = objectMapper.readValue(gtPath.toFile(), GroundTruthDocument.class);
            PdfQuoteParser.ParseResult parsed = pdfQuoteParser.parse(pdfPath);
            samples.add(new LoadedSample(gt, parsed));
        }

        if (samples.isEmpty()) {
            throw new IllegalStateException("No documents matched split='" + split + "' in " + manifestPath);
        }

        List<ExtractorEvalSummary> summaries = new ArrayList<>(extractors.size());
        for (NamedExtractor named : extractors) {
            summaries.add(evaluateExtractor(named, split, samples));
        }

        return new EvalReport(
                Instant.now().toString(),
                split,
                datasetDir.toString().replace('\\', '/'),
                manifest.seed(),
                samples.size(),
                llmEvaluated,
                llmNote,
                List.copyOf(summaries));
    }

    public ExtractorEvalSummary evaluateExtractor(
            NamedExtractor named, String split, List<LoadedSample> samples) {
        List<DocumentEvalResult> docResults = new ArrayList<>(samples.size());
        List<String> falsePassReasons = new ArrayList<>();

        int cleanDocs = 0;
        int dirtyDocs = 0;
        int extractionErrorDocs = 0;
        int exactDocMatchCount = 0;
        int autoApprovedDocs = 0;
        int humanReviewDocs = 0;
        int dirtyDocsIntercepted = 0;
        int cleanDocsAutoApproved = 0;
        int falsePassDocCount = 0;
        int falsePassLineCount = 0;
        long totalLatencyMs = 0L;

        int totalGtItems = 0;
        int skuMatched = 0;
        int qtyMatched = 0;
        int unitMatched = 0;
        int priceMatched = 0;
        int currencyMatched = 0;
        int subtotalMatched = 0;

        Map<String, TemplateAccumulator> templateAccs = new LinkedHashMap<>();

        for (LoadedSample sample : samples) {
            GroundTruthDocument gt = sample.groundTruth();
            if (gt.expectAutoApprove()) {
                cleanDocs++;
            } else {
                dirtyDocs++;
            }

            long startNs = System.nanoTime();
            QuoteCandidate candidate = null;
            boolean extractionSucceeded = true;
            String extractionError = null;
            List<ValidationIssue> issues;

            if (!sample.parseResult().hasTextLayer()) {
                extractionSucceeded = false;
                extractionError = sample.parseResult().errorMessage();
                issues = List.of(QuoteValidator.noTextLayerIssue(sample.parseResult().nonWhitespaceCharCount()));
            } else {
                try {
                    candidate = invokeExtractor(named, gt, sample.parseResult().pages());
                    issues = quoteValidator.validate(candidate, sample.parseResult().pages());
                } catch (RuntimeException e) {
                    extractionSucceeded = false;
                    extractionError = e.getClass().getSimpleName() + ": " + sanitizeErrorMessage(e.getMessage());
                    issues = List.of(QuoteValidator.extractionFailedIssue(extractionError));
                }
            }
            long latencyMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            totalLatencyMs += latencyMs;

            boolean validatorPassed = extractionSucceeded && issues.isEmpty();
            if (!extractionSucceeded) {
                extractionErrorDocs++;
            }

            DocComparison comp = compareCandidateToGroundTruth(gt, candidate, validatorPassed);
            DocumentEvalResult docResult = new DocumentEvalResult(
                    gt.docId(),
                    gt.templateId(),
                    gt.split(),
                    gt.expectAutoApprove(),
                    gt.dirtyType(),
                    extractionSucceeded,
                    extractionError,
                    validatorPassed,
                    extractUniqueRuleIds(issues),
                    gt.items().size(),
                    candidate == null || candidate.items() == null ? 0 : candidate.items().size(),
                    comp.matchedFields(),
                    comp.totalFields(),
                    extractionSucceeded && comp.exactDocumentMatch(),
                    comp.falsePass(),
                    comp.falsePassLineCount(),
                    comp.mismatchDetails(),
                    latencyMs);
            docResults.add(docResult);

            totalGtItems += gt.items().size();
            skuMatched += comp.skuMatched();
            qtyMatched += comp.qtyMatched();
            unitMatched += comp.unitMatched();
            priceMatched += comp.priceMatched();
            currencyMatched += comp.currencyMatched();
            subtotalMatched += comp.subtotalMatched();

            if (docResult.exactDocumentMatch()) {
                exactDocMatchCount++;
            }
            if (validatorPassed) {
                autoApprovedDocs++;
                if (gt.expectAutoApprove() && docResult.exactDocumentMatch()) {
                    cleanDocsAutoApproved++;
                }
            } else {
                humanReviewDocs++;
                if (!gt.expectAutoApprove()) {
                    dirtyDocsIntercepted++;
                }
            }
            if (comp.falsePass()) {
                falsePassDocCount++;
                falsePassLineCount += comp.falsePassLineCount();
                falsePassReasons.add(gt.docId() + " (" + gt.templateId()
                        + (gt.dirtyType() != null ? ", dirty=" + gt.dirtyType() : "") + "): "
                        + String.join("; ", comp.mismatchDetails()));
            }

            TemplateAccumulator ta = templateAccs.computeIfAbsent(gt.templateId(), k -> new TemplateAccumulator());
            ta.docCount++;
            if (docResult.exactDocumentMatch()) {
                ta.exactDocMatches++;
            }
            if (validatorPassed) {
                ta.autoApprovedDocs++;
            } else {
                ta.humanReviewDocs++;
            }
            if (comp.falsePass()) {
                ta.falsePassDocs++;
                ta.falsePassLines += comp.falsePassLineCount();
            }
            ta.matchedFields += comp.matchedFields();
            ta.totalFields += comp.totalFields();
        }

        int totalDocs = samples.size();
        int totalFieldSlots = totalGtItems * 6;
        int totalMatchedFields = skuMatched + qtyMatched + unitMatched + priceMatched + currencyMatched + subtotalMatched;

        FieldAccuracyBreakdown fieldAccuracy = new FieldAccuracyBreakdown(
                totalGtItems,
                skuMatched,
                qtyMatched,
                unitMatched,
                priceMatched,
                currencyMatched,
                subtotalMatched,
                ratio(skuMatched, totalGtItems),
                ratio(qtyMatched, totalGtItems),
                ratio(unitMatched, totalGtItems),
                ratio(priceMatched, totalGtItems),
                ratio(currencyMatched, totalGtItems),
                ratio(subtotalMatched, totalGtItems),
                ratio(totalMatchedFields, totalFieldSlots));

        BigDecimal autoApprovePrecision = autoApprovedDocs == 0
                ? null
                : ratio(autoApprovedDocs - falsePassDocCount, autoApprovedDocs);

        Map<String, TemplateMetrics> perTemplate = new LinkedHashMap<>();
        for (Map.Entry<String, TemplateAccumulator> entry : templateAccs.entrySet()) {
            TemplateAccumulator ta = entry.getValue();
            perTemplate.put(
                    entry.getKey(),
                    new TemplateMetrics(
                            entry.getKey(),
                            ta.docCount,
                            ta.exactDocMatches,
                            ta.autoApprovedDocs,
                            ta.humanReviewDocs,
                            ta.falsePassDocs,
                            ta.falsePassLines,
                            ratio(ta.matchedFields, ta.totalFields)));
        }

        return new ExtractorEvalSummary(
                named.name(),
                named.modelInfo(),
                split,
                totalDocs,
                cleanDocs,
                dirtyDocs,
                extractionErrorDocs,
                exactDocMatchCount,
                ratio(exactDocMatchCount, totalDocs),
                fieldAccuracy,
                autoApprovedDocs,
                humanReviewDocs,
                ratio(humanReviewDocs, totalDocs),
                autoApprovePrecision,
                dirtyDocsIntercepted,
                cleanDocsAutoApproved,
                falsePassDocCount,
                falsePassLineCount,
                List.copyOf(falsePassReasons),
                totalDocs == 0 ? 0L : totalLatencyMs / totalDocs,
                perTemplate,
                List.copyOf(docResults));
    }

    public static DocComparison compareCandidateToGroundTruth(
            GroundTruthDocument gt, QuoteCandidate candidate, boolean validatorPassed) {
        List<GroundTruthItem> gtItems = gt.items() == null ? List.of() : gt.items();
        List<QuoteLineItem> predItems = candidate == null || candidate.items() == null
                ? List.of()
                : candidate.items();

        boolean[] predUsed = new boolean[predItems.size()];
        QuoteLineItem[] aligned = new QuoteLineItem[gtItems.size()];

        // Pass 1: align by exact normalized SKU
        for (int i = 0; i < gtItems.size(); i++) {
            String gtSku = normalizeSku(gtItems.get(i).sku());
            for (int j = 0; j < predItems.size(); j++) {
                if (!predUsed[j] && gtSku.equals(normalizeSku(predItems.get(j).sku()))) {
                    aligned[i] = predItems.get(j);
                    predUsed[j] = true;
                    break;
                }
            }
        }

        // Pass 2: align remaining GT items by line_no or positional index
        for (int i = 0; i < gtItems.size(); i++) {
            if (aligned[i] != null) {
                continue;
            }
            int gtLineNo = gtItems.get(i).lineNo();
            for (int j = 0; j < predItems.size(); j++) {
                if (!predUsed[j] && predItems.get(j).lineNo() == gtLineNo) {
                    aligned[i] = predItems.get(j);
                    predUsed[j] = true;
                    break;
                }
            }
            if (aligned[i] == null && i < predItems.size() && !predUsed[i]) {
                aligned[i] = predItems.get(i);
                predUsed[i] = true;
            }
        }

        int skuMatched = 0;
        int qtyMatched = 0;
        int unitMatched = 0;
        int priceMatched = 0;
        int currencyMatched = 0;
        int subtotalMatched = 0;

        boolean allItemsExact = predItems.size() == gtItems.size();
        int falsePassLineCount = 0;
        List<String> mismatchDetails = new ArrayList<>();

        if (predItems.size() != gtItems.size()) {
            mismatchDetails.add("item_count expected=" + gtItems.size() + " actual=" + predItems.size());
        }

        for (int i = 0; i < gtItems.size(); i++) {
            GroundTruthItem gtItem = gtItems.get(i);
            QuoteLineItem pred = aligned[i];
            boolean isDirtyLine = gtItem.hasSubtotalMismatch() || gtItem.missingUnit() || gtItem.missingUnitPrice();

            if (pred == null) {
                allItemsExact = false;
                mismatchDetails.add("line " + gtItem.lineNo() + " (" + gtItem.sku() + "): missing in prediction");
                if (validatorPassed) {
                    falsePassLineCount++;
                }
                continue;
            }

            boolean mSku = normalizeSku(gtItem.sku()).equals(normalizeSku(pred.sku()));
            boolean mQty = decimalsEqual(gtItem.quantity(), pred.quantity());
            boolean mUnit = canonicalUnitEqual(gtItem.canonicalUnit(), pred.unit());
            boolean mPrice = decimalsEqual(gtItem.unitPrice(), pred.unitPrice());
            boolean mCurrency = currencyEqual(gtItem.currency(), pred.currency());
            boolean mSubtotal = decimalsEqual(gtItem.lineSubtotal(), pred.lineSubtotal());

            if (mSku) {
                skuMatched++;
            }
            if (mQty) {
                qtyMatched++;
            }
            if (mUnit) {
                unitMatched++;
            }
            if (mPrice) {
                priceMatched++;
            }
            if (mCurrency) {
                currencyMatched++;
            }
            if (mSubtotal) {
                subtotalMatched++;
            }

            boolean lineExact = mSku && mQty && mUnit && mPrice && mCurrency && mSubtotal;
            if (!lineExact) {
                allItemsExact = false;
                List<String> wrongFields = new ArrayList<>();
                if (!mSku) {
                    wrongFields.add("sku(" + gtItem.sku() + "!=" + pred.sku() + ")");
                }
                if (!mQty) {
                    wrongFields.add("qty(" + gtItem.quantity() + "!=" + pred.quantity() + ")");
                }
                if (!mUnit) {
                    wrongFields.add("unit(" + gtItem.canonicalUnit() + "!=" + pred.unit() + ")");
                }
                if (!mPrice) {
                    wrongFields.add("price(" + gtItem.unitPrice() + "!=" + pred.unitPrice() + ")");
                }
                if (!mCurrency) {
                    wrongFields.add("currency(" + gtItem.currency() + "!=" + pred.currency() + ")");
                }
                if (!mSubtotal) {
                    wrongFields.add("subtotal(" + gtItem.lineSubtotal() + "!=" + pred.lineSubtotal() + ")");
                }
                mismatchDetails.add("line " + gtItem.lineNo() + ": " + String.join(", ", wrongFields));
            }
            if (validatorPassed && (isDirtyLine || !lineExact)) {
                falsePassLineCount++;
            }
        }

        if (validatorPassed && predItems.size() > gtItems.size()) {
            falsePassLineCount += (predItems.size() - gtItems.size());
        }
        if (validatorPassed && !gt.expectAutoApprove() && mismatchDetails.isEmpty()) {
            mismatchDetails.add("dirty document (" + gt.dirtyType() + ") was auto-approved by validator");
        }

        boolean falsePass = validatorPassed && (!gt.expectAutoApprove() || !allItemsExact);
        int matchedFields = skuMatched + qtyMatched + unitMatched + priceMatched + currencyMatched + subtotalMatched;
        int totalFields = gtItems.size() * 6;

        return new DocComparison(
                skuMatched,
                qtyMatched,
                unitMatched,
                priceMatched,
                currencyMatched,
                subtotalMatched,
                matchedFields,
                totalFields,
                allItemsExact,
                falsePass,
                falsePassLineCount,
                List.copyOf(mismatchDetails));
    }

    private QuoteCandidate invokeExtractor(NamedExtractor named, GroundTruthDocument gt, List<ParsedPage> pages) {
        int maxAttempts = named.retryTransient() ? 3 : 1;
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return named.extractor().extract(gt.docId(), gt.supplierId(), pages);
            } catch (TransientExtractionException e) {
                lastError = e;
                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(1000L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw lastError;
    }

    public static String renderMarkdownReport(EvalReport report) {
        StringBuilder md = new StringBuilder();
        md.append("# 供应商报价单抽取评测报告（").append(report.split().toUpperCase(Locale.ROOT)).append(" 集）\n\n");
        md.append("- **生成时间**：`").append(report.generatedAt()).append("`\n");
        md.append("- **评测数据集**：`").append(report.datasetDir()).append("`（Seed: `")
                .append(report.datasetSeed()).append("`，共 `").append(report.evaluatedDocuments()).append("` 份文档）\n");
        md.append("- **LLM 对比状态**：").append(report.llmNote()).append("\n\n");

        md.append("## 1. 方案总体对比（共用同一套 `QuoteValidator`）\n\n");
        md.append("| 指标 | ");
        for (ExtractorEvalSummary s : report.extractors()) {
            md.append(s.extractorName()).append(" (`").append(s.modelInfo()).append("`) | ");
        }
        md.append("\n| --- | ");
        for (int i = 0; i < report.extractors().size(); i++) {
            md.append("--- | ");
        }
        md.append("\n");

        appendComparisonRow(md, "评测文档总数（干净 / 脏单）", report.extractors(),
                s -> s.totalDocs() + "（" + s.cleanDocs() + " / " + s.dirtyDocs() + "）");
        appendComparisonRow(md, "**错误自动放行数（False Pass 文档 / 行）**", report.extractors(),
                s -> "**" + s.falsePassDocCount() + " / " + s.falsePassLineCount() + "**");
        appendComparisonRow(md, "自动放行准确率（Auto-Approve Precision）", report.extractors(),
                s -> s.autoApprovePrecision() == null
                        ? "N/A (0 自动放行)"
                        : formatPercent(s.autoApprovePrecision()) + " ("
                                + (s.autoApprovedDocs() - s.falsePassDocCount()) + "/" + s.autoApprovedDocs() + ")");
        appendComparisonRow(md, "脏单拦截率（Dirty Interception）", report.extractors(),
                s -> s.dirtyDocs() == 0
                        ? "N/A"
                        : formatPercent(ratio(s.dirtyDocsIntercepted(), s.dirtyDocs()))
                                + " (" + s.dirtyDocsIntercepted() + "/" + s.dirtyDocs() + ")");
        appendComparisonRow(md, "人工复核率（Human Review Rate）", report.extractors(),
                s -> formatPercent(s.humanReviewRate()) + " (" + s.humanReviewDocs() + "/" + s.totalDocs() + ")");
        appendComparisonRow(md, "整单完全正确率（Exact Document Match）", report.extractors(),
                s -> formatPercent(s.exactDocMatchRate()) + " (" + s.exactDocMatchCount() + "/" + s.totalDocs() + ")");
        appendComparisonRow(md, "综合字段级准确率（Overall Field Accuracy）", report.extractors(),
                s -> formatPercent(s.fieldAccuracy().overallFieldAccuracy()));
        appendComparisonRow(md, "抽取异常失败文档数", report.extractors(),
                s -> String.valueOf(s.extractionErrorDocs()));
        appendComparisonRow(md, "平均单文档耗时（ms）", report.extractors(),
                s -> s.avgLatencyMs() + " ms");

        md.append("\n## 2. 字段级准确率细分（Field Accuracy）\n\n");
        md.append("| 抽取器 | GT 总行数 | SKU | 数量 (quantity) | 标准单位 (canonical_unit) | 单价 (unit_price) | 币种 (currency) | 小计 (line_subtotal) | 综合准确率 |\n");
        md.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (ExtractorEvalSummary s : report.extractors()) {
            FieldAccuracyBreakdown f = s.fieldAccuracy();
            md.append("| ").append(s.extractorName())
                    .append(" | ").append(f.totalGtItems())
                    .append(" | ").append(formatPercent(f.skuAccuracy()))
                    .append(" | ").append(formatPercent(f.quantityAccuracy()))
                    .append(" | ").append(formatPercent(f.canonicalUnitAccuracy()))
                    .append(" | ").append(formatPercent(f.unitPriceAccuracy()))
                    .append(" | ").append(formatPercent(f.currencyAccuracy()))
                    .append(" | ").append(formatPercent(f.lineSubtotalAccuracy()))
                    .append(" | **").append(formatPercent(f.overallFieldAccuracy())).append("** |\n");
        }

        md.append("\n## 3. 分模板表现明细（Per-Template Breakdown）\n\n");
        for (ExtractorEvalSummary s : report.extractors()) {
            md.append("### ").append(s.extractorName()).append("（`").append(s.modelInfo()).append("`）\n\n");
            md.append("| 模板 | 文档数 | 整单完全正确 | 自动放行 | 转人工复核 | False Pass (文档/行) | 字段准确率 |\n");
            md.append("| --- | --- | --- | --- | --- | --- | --- |\n");
            for (TemplateMetrics tm : s.perTemplate().values()) {
                md.append("| `").append(tm.templateId()).append("`")
                        .append(" | ").append(tm.docCount())
                        .append(" | ").append(tm.exactDocMatches()).append("/").append(tm.docCount())
                        .append(" | ").append(tm.autoApprovedDocs())
                        .append(" | ").append(tm.humanReviewDocs())
                        .append(" | ").append(tm.falsePassDocs()).append(" / ").append(tm.falsePassLines())
                        .append(" | ").append(formatPercent(tm.overallFieldAccuracy())).append(" |\n");
            }
            md.append("\n");
        }

        md.append("## 4. False Pass 安全分析与根因说明\n\n");
        for (ExtractorEvalSummary s : report.extractors()) {
            md.append("### ").append(s.extractorName()).append("\n");
            if (s.falsePassDocCount() == 0) {
                md.append("- **False Pass 文档数 = 0，行级 False Pass = 0**，达到核心安全底线。\n");
                md.append("- 所有脏单（共 ").append(s.dirtyDocs()).append(" 份，拦截 ")
                        .append(s.dirtyDocsIntercepted()).append(" 份）及存在字段/单位/算术/证据偏差的文档均被 `QuoteValidator` 拦截转入 `NEEDS_REVIEW`，无任何错误报价静默入库。\n\n");
            } else {
                md.append("- 检测到 **").append(s.falsePassDocCount()).append("** 份 False Pass 文档（共 **")
                        .append(s.falsePassLineCount()).append("** 行）：\n");
                for (String reason : s.falsePassReasons()) {
                    md.append("  - ").append(reason).append("\n");
                }
                md.append("\n");
            }
        }

        md.append("## 5. 逐文档评测结果\n\n");
        for (ExtractorEvalSummary s : report.extractors()) {
            md.append("### ").append(s.extractorName()).append("\n\n");
            md.append("| 文档 | 模板 | 预期放行 | 脏单类型 | 校验放行 | 拦截规则 | GT/预测行数 | 字段匹配 | 整单正确 | False Pass | 耗时(ms) |\n");
            md.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
            for (DocumentEvalResult d : s.documents()) {
                String rules = d.issueRuleIds().isEmpty() ? "-" : String.join(", ", d.issueRuleIds());
                md.append("| `").append(d.docId()).append("`")
                        .append(" | `").append(d.templateId()).append("`")
                        .append(" | ").append(d.expectAutoApprove() ? "是" : "否")
                        .append(" | ").append(d.dirtyType() == null ? "-" : d.dirtyType())
                        .append(" | ").append(d.validatorPassed() ? "PASS" : "NEEDS_REVIEW")
                        .append(" | ").append(rules)
                        .append(" | ").append(d.gtItemCount()).append("/").append(d.predictedItemCount())
                        .append(" | ").append(d.matchedFields()).append("/").append(d.totalFields())
                        .append(" | ").append(d.exactDocumentMatch() ? "YES" : "NO")
                        .append(" | ").append(d.falsePass() ? "**YES**" : "NO")
                        .append(" | ").append(d.latencyMs()).append(" |\n");
            }
            md.append("\n");
        }

        return md.toString();
    }

    private static void appendComparisonRow(
            StringBuilder md,
            String metricLabel,
            List<ExtractorEvalSummary> summaries,
            java.util.function.Function<ExtractorEvalSummary, String> valueFn) {
        md.append("| ").append(metricLabel).append(" | ");
        for (ExtractorEvalSummary s : summaries) {
            md.append(valueFn.apply(s)).append(" | ");
        }
        md.append("\n");
    }

    private static List<String> extractUniqueRuleIds(List<ValidationIssue> issues) {
        if (issues == null || issues.isEmpty()) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (ValidationIssue issue : issues) {
            if (issue != null && issue.ruleId() != null) {
                ids.add(issue.ruleId());
            }
        }
        return List.copyOf(ids);
    }

    private static boolean decimalsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.compareTo(b) == 0;
    }

    private static boolean canonicalUnitEqual(String expectedCanonical, String actualRawUnit) {
        if (expectedCanonical == null || expectedCanonical.isBlank()) {
            return actualRawUnit == null
                    || actualRawUnit.isBlank()
                    || UnitNormalizer.normalizeUnit(actualRawUnit).isEmpty();
        }
        Optional<CanonicalUnit> actual = UnitNormalizer.normalizeUnit(actualRawUnit);
        return actual.isPresent() && expectedCanonical.equals(actual.get().name());
    }

    private static boolean currencyEqual(String expectedCurrency, String actualCurrency) {
        if (expectedCurrency == null && actualCurrency == null) {
            return true;
        }
        if (expectedCurrency == null || actualCurrency == null) {
            return false;
        }
        String expNorm = UnitNormalizer.normalizeCurrency(expectedCurrency)
                .map(CurrencyCode::name)
                .orElse(expectedCurrency.trim().toUpperCase(Locale.ROOT));
        String actNorm = UnitNormalizer.normalizeCurrency(actualCurrency)
                .map(CurrencyCode::name)
                .orElse(actualCurrency.trim().toUpperCase(Locale.ROOT));
        return expNorm.equals(actNorm);
    }

    private static String normalizeSku(String sku) {
        return sku == null ? "" : UnitNormalizer.toHalfWidth(sku).trim().toUpperCase(Locale.ROOT);
    }

    private static BigDecimal ratio(int numerator, int denominator) {
        if (denominator <= 0) {
            return BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(numerator)
                .divide(BigDecimal.valueOf(denominator), 4, RoundingMode.HALF_UP);
    }

    private static String formatPercent(BigDecimal ratioValue) {
        if (ratioValue == null) {
            return "N/A";
        }
        return ratioValue.multiply(BigDecimal.valueOf(100))
                .setScale(2, RoundingMode.HALF_UP)
                .toPlainString() + "%";
    }

    private static String sanitizeErrorMessage(String message) {
        if (message == null) {
            return "";
        }
        return message.replace('\n', ' ').replace('\r', ' ');
    }

    private static String envOrDefault(String key, String fallback) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? fallback : val.trim();
    }

    private static String requireArgValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for argument " + flag);
        }
        return args[index];
    }

    public record LoadedSample(GroundTruthDocument groundTruth, PdfQuoteParser.ParseResult parseResult) {}

    public record DocComparison(
            int skuMatched,
            int qtyMatched,
            int unitMatched,
            int priceMatched,
            int currencyMatched,
            int subtotalMatched,
            int matchedFields,
            int totalFields,
            boolean exactDocumentMatch,
            boolean falsePass,
            int falsePassLineCount,
            List<String> mismatchDetails) {}

    private static final class TemplateAccumulator {
        int docCount;
        int exactDocMatches;
        int autoApprovedDocs;
        int humanReviewDocs;
        int falsePassDocs;
        int falsePassLines;
        int matchedFields;
        int totalFields;
    }
}
