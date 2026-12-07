package com.quote.workflow.eval;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.quote.workflow.domain.QuoteHeader;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Shared DTO records for synthetic dataset generation, ground truth serialization, and holdout evaluation reports.
 */
public final class EvalModels {

    private EvalModels() {}

    public record DatasetManifest(
            long seed,
            String generatedAt,
            String fontUsed,
            int totalDocuments,
            int devCount,
            int holdoutCount,
            List<ManifestDocument> documents) {}

    public record ManifestDocument(
            String docId,
            String templateId,
            String split,
            String supplierId,
            String pdfPath,
            String groundTruthPath,
            int pageCount,
            int itemCount,
            boolean expectAutoApprove,
            String dirtyType,
            String description) {}

    public record GroundTruthDocument(
            String docId,
            String templateId,
            String split,
            String supplierId,
            boolean expectAutoApprove,
            String dirtyType,
            int expectedPageCount,
            QuoteHeader header,
            List<GroundTruthItem> items) {}

    public record GroundTruthItem(
            int lineNo,
            int pageNo,
            String sku,
            String itemName,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal quantity,
            String unit,
            String canonicalUnit,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal unitPrice,
            String currency,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal lineSubtotal,
            boolean hasSubtotalMismatch,
            boolean missingUnit,
            boolean missingUnitPrice) {}

    public record FieldAccuracyBreakdown(
            int totalGtItems,
            int skuMatched,
            int quantityMatched,
            int canonicalUnitMatched,
            int unitPriceMatched,
            int currencyMatched,
            int lineSubtotalMatched,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal skuAccuracy,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal quantityAccuracy,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal canonicalUnitAccuracy,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal unitPriceAccuracy,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal currencyAccuracy,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal lineSubtotalAccuracy,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal overallFieldAccuracy) {}

    public record TemplateMetrics(
            String templateId,
            int docCount,
            int exactDocMatches,
            int autoApprovedDocs,
            int humanReviewDocs,
            int falsePassDocs,
            int falsePassLines,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal overallFieldAccuracy) {}

    public record DocumentEvalResult(
            String docId,
            String templateId,
            String split,
            boolean expectAutoApprove,
            String dirtyType,
            boolean extractionSucceeded,
            String extractionError,
            boolean validatorPassed,
            List<String> issueRuleIds,
            int gtItemCount,
            int predictedItemCount,
            int matchedFields,
            int totalFields,
            boolean exactDocumentMatch,
            boolean falsePass,
            int falsePassLineCount,
            List<String> mismatchDetails,
            long latencyMs) {}

    public record ExtractorEvalSummary(
            String extractorName,
            String modelInfo,
            String split,
            int totalDocs,
            int cleanDocs,
            int dirtyDocs,
            int extractionErrorDocs,
            int exactDocMatchCount,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal exactDocMatchRate,
            FieldAccuracyBreakdown fieldAccuracy,
            int autoApprovedDocs,
            int humanReviewDocs,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal humanReviewRate,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal autoApprovePrecision,
            int dirtyDocsIntercepted,
            int cleanDocsAutoApproved,
            int falsePassDocCount,
            int falsePassLineCount,
            List<String> falsePassReasons,
            long avgLatencyMs,
            Map<String, TemplateMetrics> perTemplate,
            List<DocumentEvalResult> documents) {}

    public record EvalReport(
            String generatedAt,
            String split,
            String datasetDir,
            long datasetSeed,
            int evaluatedDocuments,
            boolean llmEvaluated,
            String llmNote,
            List<ExtractorEvalSummary> extractors) {}
}
