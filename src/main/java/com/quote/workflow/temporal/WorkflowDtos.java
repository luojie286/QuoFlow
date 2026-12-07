package com.quote.workflow.temporal;

import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.ValidationIssue;
import java.util.List;

public final class WorkflowDtos {

    private WorkflowDtos() {}

    public record WorkflowInput(
            String jobId,
            String documentId,
            String supplierId,
            String storagePath,
            long reviewTimeoutSeconds) {}

    public record WorkflowResult(
            String jobId,
            JobStatus finalStatus,
            String batchId,
            int reviewVersion,
            String failureReason) {}

    public record WorkflowStateSnapshot(
            String jobId,
            JobStatus status,
            int reviewVersion,
            String batchId,
            String failureReason,
            QuoteCandidate candidate,
            List<ValidationIssue> issues) {}

    public record ParsePdfInput(
            String jobId,
            String documentId,
            String storagePath) {}

    public record ParsePdfResult(
            boolean hasTextLayer,
            int pageCount,
            int nonWhitespaceCharCount,
            String parsedArtifactPath,
            String errorMessage,
            List<ValidationIssue> issues) {}

    public record ExtractQuoteInput(
            String jobId,
            String documentId,
            String supplierId,
            String parsedArtifactPath) {}

    public record ExtractQuoteResult(
            String extractionArtifactPath,
            QuoteCandidate candidate) {}

    public record ValidateQuoteInput(
            String jobId,
            String parsedArtifactPath,
            QuoteCandidate candidate,
            boolean persistStatus,
            String extractionFailureDetail) {}

    public record ValidateQuoteResult(
            boolean passed,
            List<ValidationIssue> issues) {}

    public record ReviewCommand(
            ReviewAction action,
            String reviewer,
            int expectedReviewVersion,
            String requestId,
            String reason,
            QuoteCandidate candidate) {}

    public record ReviewUpdateResult(
            String jobId,
            JobStatus status,
            int reviewVersion,
            boolean validationPassed,
            String batchId,
            List<ValidationIssue> issues) {}

    public record RecordReviewInput(
            String jobId,
            int expectedReviewVersion,
            String requestId,
            ReviewAction action,
            String reviewer,
            String reason,
            QuoteCandidate beforeCandidate,
            QuoteCandidate afterCandidate,
            boolean validationPassed,
            List<ValidationIssue> issuesAfter) {}

    public record RecordReviewResult(int nextReviewVersion) {}

    public record SyncReviewStateResult(
            int reviewVersion,
            JobStatus status,
            QuoteCandidate candidate,
            List<ValidationIssue> issues) {}

    public record IngestQuoteInput(
            String jobId,
            String documentId,
            String supplierId,
            QuoteCandidate candidate) {}

    public record IngestQuoteResult(
            String batchId,
            boolean alreadyExisted) {}

    public record MarkTerminalStatusInput(
            String jobId,
            JobStatus status,
            String reason) {}

    public static final class InvalidJobStateException extends RuntimeException {
        public InvalidJobStateException(String message) {
            super(message);
        }
    }

    public static final class VersionConflictException extends RuntimeException {
        public VersionConflictException(String message) {
            super(message);
        }
    }

    public static final class ReviewValidationException extends RuntimeException {
        public ReviewValidationException(String message) {
            super(message);
        }
    }
}
