package com.quote.workflow.storage;

import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.ValidationIssue;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface QuoteRepository {

    record DocumentRecord(
            String id,
            String supplierId,
            String filename,
            String fileSha256,
            long fileSizeBytes,
            String storagePath,
            Integer pageCount,
            String createdAt) {}

    record JobRecord(
            String id,
            String documentId,
            String workflowId,
            JobStatus status,
            int reviewVersion,
            String failureReason,
            String parsedArtifactPath,
            QuoteCandidate candidate,
            List<ValidationIssue> issues,
            String batchId,
            String createdAt,
            String updatedAt) {}

    record ReviewRecord(
            long id,
            String jobId,
            int reviewVersion,
            String requestId,
            ReviewAction action,
            String reviewer,
            String reason,
            QuoteCandidate beforeCandidate,
            QuoteCandidate afterCandidate,
            boolean validationPassed,
            List<ValidationIssue> issuesAfter,
            String createdAt) {}

    record QuoteBatchItemRecord(
            long id,
            String batchId,
            int lineNo,
            String sku,
            String itemName,
            BigDecimal quantity,
            String unit,
            CanonicalUnit canonicalUnit,
            BigDecimal unitPrice,
            String currency,
            BigDecimal lineSubtotal,
            int evidencePageNo,
            String evidenceQuote,
            boolean overrideSubtotalMismatch,
            String overrideReason) {}

    record QuoteBatchRecord(
            String id,
            String sourceDocumentId,
            String jobId,
            String supplierId,
            String quoteNumber,
            String quoteDate,
            String defaultCurrency,
            int itemCount,
            String ingestedAt,
            List<QuoteBatchItemRecord> items) {}

    record RegisterDocumentResult(DocumentRecord document, JobRecord job, boolean deduplicated) {}

    record JobDetailRecord(JobRecord job, DocumentRecord document, List<ReviewRecord> reviews) {}

    record IngestResult(String batchId, boolean alreadyExisted) {}

    RegisterDocumentResult registerDocumentAndJob(
            String supplierId,
            String filename,
            String fileSha256,
            long fileSizeBytes,
            String storagePath);

    Optional<JobRecord> findJobById(String jobId);

    Optional<DocumentRecord> findDocumentById(String documentId);

    Optional<JobDetailRecord> findJobDetail(String jobId);

    void updateJobStatus(String jobId, JobStatus status, String failureReason);

    void updateParseResult(
            String jobId,
            String documentId,
            int pageCount,
            String parsedArtifactPath,
            JobStatus status,
            String failureReason,
            List<ValidationIssue> issues);

    void updateValidationState(
            String jobId,
            JobStatus status,
            QuoteCandidate candidate,
            List<ValidationIssue> issues,
            String failureReason);

    int recordReview(
            String jobId,
            int expectedReviewVersion,
            String requestId,
            ReviewAction action,
            String reviewer,
            String reason,
            QuoteCandidate beforeCandidate,
            QuoteCandidate afterCandidate,
            boolean validationPassed,
            List<ValidationIssue> issuesAfter);

    default IngestResult ingestQuote(
            String jobId,
            String documentId,
            String supplierId,
            QuoteCandidate candidate) {
        return ingestQuote(jobId, documentId, supplierId, candidate, null);
    }

    IngestResult ingestQuote(
            String jobId,
            String documentId,
            String supplierId,
            QuoteCandidate candidate,
            Runnable afterCommitHook);

    Optional<QuoteBatchRecord> findBatchById(String batchId);

    List<ReviewRecord> findReviewsByJobId(String jobId);

    long countDocuments();

    long countJobs();

    long countBatches();

    long countItemsByBatchId(String batchId);
}
