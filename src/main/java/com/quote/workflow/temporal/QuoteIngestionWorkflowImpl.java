package com.quote.workflow.temporal;

import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.ValidationIssue;
import com.quote.workflow.extraction.PermanentExtractionException;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.InvalidJobStateException;
import com.quote.workflow.temporal.WorkflowDtos.MarkTerminalStatusInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfResult;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewInput;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewResult;
import com.quote.workflow.temporal.WorkflowDtos.ReviewCommand;
import com.quote.workflow.temporal.WorkflowDtos.ReviewUpdateResult;
import com.quote.workflow.temporal.WorkflowDtos.ReviewValidationException;
import com.quote.workflow.temporal.WorkflowDtos.SyncReviewStateResult;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.VersionConflictException;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowInput;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowStateSnapshot;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;

/**
 * Deterministic Temporal workflow orchestrating PDF parsing, quote extraction,
 * three-layer deterministic validation, synchronous human-in-the-loop review via @UpdateMethod,
 * review timeout SLA expiration, and idempotent transactional ingestion.
 */
public class QuoteIngestionWorkflowImpl implements QuoteIngestionWorkflow {

    private static final Logger log = Workflow.getLogger(QuoteIngestionWorkflowImpl.class);

    private final QuoteActivities activities;

    private WorkflowInput input;
    private JobStatus status = JobStatus.PENDING;
    private int reviewVersion = 0;
    private Integer uncertainReviewVersion = null;
    private String parsedArtifactPath;
    private QuoteCandidate currentCandidate;
    private List<ValidationIssue> issues = List.of();
    private String batchId;
    private String failureReason;
    private boolean processingReview = false;
    private boolean finished = false;

    public QuoteIngestionWorkflowImpl() {
        ActivityOptions defaultOptions = ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofSeconds(20))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                .build();

        Map<String, ActivityOptions> perMethodOptions = Map.of(
                "ParsePdf", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(30))
                        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
                        .build(),
                "ExtractQuote", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(60))
                        .setRetryOptions(RetryOptions.newBuilder()
                                .setInitialInterval(Duration.ofSeconds(1))
                                .setBackoffCoefficient(2.0)
                                .setMaximumAttempts(3)
                                .setDoNotRetry(PermanentExtractionException.class.getName())
                                .build())
                        .build(),
                "ValidateQuote", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(15))
                        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                        .build(),
                "RecordReview", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(15))
                        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                        .build(),
                "IngestQuote", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(20))
                        .setRetryOptions(RetryOptions.newBuilder()
                                .setInitialInterval(Duration.ofMillis(200))
                                .setBackoffCoefficient(2.0)
                                .setMaximumAttempts(5)
                                .build())
                        .build(),
                "MarkTerminalStatus", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(15))
                        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(5).build())
                        .build(),
                "SyncReviewState", ActivityOptions.newBuilder()
                        .setStartToCloseTimeout(Duration.ofSeconds(15))
                        .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                        .build());

        this.activities = Workflow.newActivityStub(QuoteActivities.class, defaultOptions, perMethodOptions);
    }

    @Override
    public WorkflowResult processQuote(WorkflowInput workflowInput) {
        this.input = workflowInput;
        String jobId = workflowInput.jobId();
        String documentId = workflowInput.documentId();
        String supplierId = workflowInput.supplierId();

        // Step 1: Parse PDF
        this.status = JobStatus.PARSING;
        ParsePdfResult parseResult = activities.parsePdf(
                new ParsePdfInput(jobId, documentId, workflowInput.storagePath()));
        this.parsedArtifactPath = parseResult.parsedArtifactPath();

        if (!parseResult.hasTextLayer()) {
            this.status = JobStatus.NEEDS_REVIEW;
            this.failureReason = "NO_TEXT_LAYER";
            this.issues = parseResult.issues() == null ? List.of() : List.copyOf(parseResult.issues());
            log.info("Workflow entering NEEDS_REVIEW due to NO_TEXT_LAYER jobId={}", jobId);
            waitForHumanReviewOrExpire(workflowInput);
            return buildResult();
        }

        // Step 2: Extract Quote
        this.status = JobStatus.EXTRACTING;
        try {
            ExtractQuoteResult extractResult = activities.extractQuote(
                    new ExtractQuoteInput(jobId, documentId, supplierId, this.parsedArtifactPath));
            this.currentCandidate = extractResult.candidate();
        } catch (ActivityFailure failure) {
            String detail = extractFailureMessage(failure);
            log.warn("Extraction failed after retries, routing to NEEDS_REVIEW jobId={} detail={}", jobId, detail);
            ValidateQuoteResult failureRecorded = activities.validateQuote(
                    new ValidateQuoteInput(jobId, this.parsedArtifactPath, null, true, detail));
            this.status = JobStatus.NEEDS_REVIEW;
            this.failureReason = "EXTRACTION_FAILED_AFTER_RETRIES";
            this.issues = failureRecorded.issues() == null ? List.of() : List.copyOf(failureRecorded.issues());
            waitForHumanReviewOrExpire(workflowInput);
            return buildResult();
        }

        // Step 3: Validate Quote
        this.status = JobStatus.VALIDATING;
        ValidateQuoteResult validation = activities.validateQuote(
                new ValidateQuoteInput(jobId, this.parsedArtifactPath, this.currentCandidate, true, null));
        this.issues = validation.issues() == null ? List.of() : List.copyOf(validation.issues());

        if (validation.passed()) {
            this.status = JobStatus.INGESTING;
            IngestQuoteResult ingestResult = activities.ingestQuote(
                    new IngestQuoteInput(jobId, documentId, supplierId, this.currentCandidate));
            this.batchId = ingestResult.batchId();
            this.status = JobStatus.INGESTED;
            this.finished = true;
            return buildResult();
        }

        // Step 4: Wait for Human-in-the-Loop Review or SLA Expiration
        this.status = JobStatus.NEEDS_REVIEW;
        waitForHumanReviewOrExpire(workflowInput);
        return buildResult();
    }

    @Override
    public void validateSubmitReview(ReviewCommand command) {
        if (command == null || command.action() == null) {
            throw new ReviewValidationException("Review action is required");
        }
        if (isBlank(command.reviewer()) || isBlank(command.reason()) || isBlank(command.requestId())) {
            throw new ReviewValidationException("reviewer, reason, and request_id must be non-blank");
        }
        if (command.action() == ReviewAction.SUBMIT_CORRECTIONS && command.candidate() == null) {
            throw new ReviewValidationException("candidate is required for SUBMIT_CORRECTIONS");
        }
        if (this.finished || this.status.isTerminal()) {
            throw new InvalidJobStateException(
                    "Job is not in NEEDS_REVIEW state, current status: " + this.status);
        }
        if (this.processingReview) {
            throw new VersionConflictException(
                    "Another review request is currently being processed for review_version " + this.reviewVersion);
        }
        if (this.status != JobStatus.NEEDS_REVIEW) {
            throw new InvalidJobStateException(
                    "Job is not in NEEDS_REVIEW state, current status: " + this.status);
        }
        boolean matchesCurrent = command.expectedReviewVersion() == this.reviewVersion;
        boolean matchesUncertain = this.uncertainReviewVersion != null
                && command.expectedReviewVersion() == this.uncertainReviewVersion;
        if (!matchesCurrent && !matchesUncertain) {
            throw new VersionConflictException(
                    "Expected review_version " + command.expectedReviewVersion()
                            + " does not match current version " + this.reviewVersion);
        }
    }

    @Override
    public ReviewUpdateResult submitReview(ReviewCommand command) {
        this.processingReview = true;
        try {
            String jobId = this.input.jobId();

            // Reconcile persisted review_version from SQLite if a prior recordReview exhausted retries with unknown commit state
            if (this.uncertainReviewVersion != null) {
                SyncReviewStateResult persisted = activities.syncReviewState(jobId);
                this.reviewVersion = persisted.reviewVersion();
                if (persisted.candidate() != null) {
                    this.currentCandidate = persisted.candidate();
                }
                if (persisted.issues() != null) {
                    this.issues = List.copyOf(persisted.issues());
                }
                this.uncertainReviewVersion = null;

                if (persisted.status() != null && persisted.status().isTerminal()) {
                    this.status = persisted.status();
                    this.finished = true;
                    throw ApplicationFailure.newNonRetryableFailure(
                            "Job is already in terminal state: " + persisted.status(), "INVALID_JOB_STATE");
                }
                if (command.expectedReviewVersion() != this.reviewVersion) {
                    throw ApplicationFailure.newNonRetryableFailure(
                            "Expected review_version " + command.expectedReviewVersion()
                                    + " does not match current version " + this.reviewVersion,
                            "VERSION_CONFLICT");
                }
            }

            QuoteCandidate beforeSnapshot = this.currentCandidate;

            if (command.action() == ReviewAction.REJECT) {
                RecordReviewResult rec = recordReviewWithSyncTracking(new RecordReviewInput(
                        jobId,
                        command.expectedReviewVersion(),
                        command.requestId(),
                        ReviewAction.REJECT,
                        command.reviewer(),
                        command.reason(),
                        beforeSnapshot,
                        null,
                        false,
                        List.of()));
                this.reviewVersion = rec.nextReviewVersion();

                activities.markTerminalStatus(new MarkTerminalStatusInput(
                        jobId, JobStatus.REJECTED, command.reason()));
                this.status = JobStatus.REJECTED;
                this.failureReason = command.reason();
                this.issues = List.of();
                this.finished = true;

                return new ReviewUpdateResult(
                        jobId, JobStatus.REJECTED, this.reviewVersion, false, null, List.of());
            }

            // SUBMIT_CORRECTIONS: always re-run identical QuoteValidator rules via validateQuote activity
            this.status = JobStatus.VALIDATING;
            ValidateQuoteResult validation = activities.validateQuote(new ValidateQuoteInput(
                    jobId, this.parsedArtifactPath, command.candidate(), false, null));
            List<ValidationIssue> latestIssues = validation.issues() == null
                    ? List.of()
                    : List.copyOf(validation.issues());

            RecordReviewResult rec = recordReviewWithSyncTracking(new RecordReviewInput(
                    jobId,
                    command.expectedReviewVersion(),
                    command.requestId(),
                    ReviewAction.SUBMIT_CORRECTIONS,
                    command.reviewer(),
                    command.reason(),
                    beforeSnapshot,
                    command.candidate(),
                    validation.passed(),
                    latestIssues));
            this.reviewVersion = rec.nextReviewVersion();
            this.currentCandidate = command.candidate();
            this.issues = latestIssues;

            if (!validation.passed()) {
                this.status = JobStatus.NEEDS_REVIEW;
                return new ReviewUpdateResult(
                        jobId, JobStatus.NEEDS_REVIEW, this.reviewVersion, false, null, latestIssues);
            }

            this.status = JobStatus.INGESTING;
            this.failureReason = null;
            IngestQuoteResult ingestResult = activities.ingestQuote(new IngestQuoteInput(
                    jobId, this.input.documentId(), this.input.supplierId(), command.candidate()));
            this.batchId = ingestResult.batchId();
            this.status = JobStatus.INGESTED;
            this.finished = true;

            return new ReviewUpdateResult(
                    jobId, JobStatus.INGESTED, this.reviewVersion, true, this.batchId, List.of());
        } finally {
            if (!this.finished) {
                this.status = JobStatus.NEEDS_REVIEW;
            }
            this.processingReview = false;
        }
    }

    private RecordReviewResult recordReviewWithSyncTracking(RecordReviewInput input) {
        try {
            RecordReviewResult rec = activities.recordReview(input);
            this.uncertainReviewVersion = null;
            return rec;
        } catch (ActivityFailure failure) {
            // SQLite may have committed expectedReviewVersion + 1 before the activity failed to return
            this.uncertainReviewVersion = input.expectedReviewVersion() + 1;
            throw failure;
        }
    }

    @Override
    public WorkflowStateSnapshot getState() {
        return new WorkflowStateSnapshot(
                this.input == null ? null : this.input.jobId(),
                this.status,
                this.reviewVersion,
                this.batchId,
                this.failureReason,
                this.currentCandidate,
                this.issues);
    }

    private void waitForHumanReviewOrExpire(WorkflowInput workflowInput) {
        long timeoutSeconds = workflowInput.reviewTimeoutSeconds() > 0
                ? workflowInput.reviewTimeoutSeconds()
                : 604800L;
        Duration reviewTimeout = Duration.ofSeconds(timeoutSeconds);

        Workflow.await(reviewTimeout, () -> this.finished && !this.processingReview);
        // If an update happened to be mid-flight right when timeout elapsed, let it finish cleanly
        Workflow.await(() -> !this.processingReview);

        if (!this.finished) {
            this.status = JobStatus.EXPIRED;
            this.failureReason = "REVIEW_TIMEOUT_EXPIRED";
            this.finished = true;
            activities.markTerminalStatus(new MarkTerminalStatusInput(
                    workflowInput.jobId(), JobStatus.EXPIRED, this.failureReason));
            log.info("Workflow expired waiting for human review jobId={}", workflowInput.jobId());
        }
    }

    private WorkflowResult buildResult() {
        return new WorkflowResult(
                this.input.jobId(),
                this.status,
                this.batchId,
                this.reviewVersion,
                this.failureReason);
    }

    private static String extractFailureMessage(ActivityFailure failure) {
        Throwable cause = failure.getCause();
        if (cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()) {
            return cause.getMessage();
        }
        return failure.getMessage() != null ? failure.getMessage() : "Extraction activity failed";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
