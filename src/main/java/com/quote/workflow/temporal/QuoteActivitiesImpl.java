package com.quote.workflow.temporal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.domain.ValidationIssue;
import com.quote.workflow.extraction.PermanentExtractionException;
import com.quote.workflow.extraction.QuoteExtractor;
import com.quote.workflow.parsing.PdfQuoteParser;
import com.quote.workflow.storage.BlobStore;
import com.quote.workflow.storage.QuoteRepository;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.MarkTerminalStatusInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfResult;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewInput;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewResult;
import com.quote.workflow.temporal.WorkflowDtos.SyncReviewStateResult;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteResult;
import io.temporal.activity.Activity;
import io.temporal.activity.ActivityInfo;
import io.temporal.failure.ApplicationFailure;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class QuoteActivitiesImpl implements QuoteActivities {

    private static final Logger log = LoggerFactory.getLogger(QuoteActivitiesImpl.class);
    private static final TypeReference<List<ParsedPage>> PAGE_LIST_TYPE = new TypeReference<>() {};

    private final BlobStore blobStore;
    private final PdfQuoteParser pdfQuoteParser;
    private final QuoteExtractor quoteExtractor;
    private final QuoteValidator quoteValidator;
    private final QuoteRepository quoteRepository;

    public QuoteActivitiesImpl(
            BlobStore blobStore,
            PdfQuoteParser pdfQuoteParser,
            QuoteExtractor quoteExtractor,
            QuoteValidator quoteValidator,
            QuoteRepository quoteRepository) {
        this.blobStore = blobStore;
        this.pdfQuoteParser = pdfQuoteParser;
        this.quoteExtractor = quoteExtractor;
        this.quoteValidator = quoteValidator;
        this.quoteRepository = quoteRepository;
    }

    @Override
    public ParsePdfResult parsePdf(ParsePdfInput input) {
        logActivity("parsePdf", input.jobId(), input.documentId(), JobStatus.PARSING.name());
        quoteRepository.updateJobStatus(input.jobId(), JobStatus.PARSING, null);

        byte[] pdfBytes = blobStore.readBytes(input.storagePath());
        PdfQuoteParser.ParseResult parsed = pdfQuoteParser.parse(pdfBytes);
        String artifactPath = blobStore.writeArtifactJson(input.jobId(), "pages.json", parsed.pages());

        if (!parsed.hasTextLayer()) {
            List<ValidationIssue> issues = List.of(QuoteValidator.noTextLayerIssue(parsed.nonWhitespaceCharCount()));
            quoteRepository.updateParseResult(
                    input.jobId(),
                    input.documentId(),
                    parsed.pageCount(),
                    artifactPath,
                    JobStatus.NEEDS_REVIEW,
                    "NO_TEXT_LAYER",
                    issues);
            logActivity("parsePdf", input.jobId(), input.documentId(), JobStatus.NEEDS_REVIEW.name());
            return new ParsePdfResult(
                    false,
                    parsed.pageCount(),
                    parsed.nonWhitespaceCharCount(),
                    artifactPath,
                    parsed.errorMessage(),
                    issues);
        }

        quoteRepository.updateParseResult(
                input.jobId(),
                input.documentId(),
                parsed.pageCount(),
                artifactPath,
                JobStatus.EXTRACTING,
                null,
                List.of());
        logActivity("parsePdf", input.jobId(), input.documentId(), JobStatus.EXTRACTING.name());
        return new ParsePdfResult(
                true,
                parsed.pageCount(),
                parsed.nonWhitespaceCharCount(),
                artifactPath,
                null,
                List.of());
    }

    @Override
    public ExtractQuoteResult extractQuote(ExtractQuoteInput input) {
        logActivity("extractQuote", input.jobId(), input.documentId(), JobStatus.EXTRACTING.name());
        List<ParsedPage> pages = blobStore.readArtifactJson(input.parsedArtifactPath(), PAGE_LIST_TYPE);
        try {
            QuoteCandidate candidate = quoteExtractor.extract(input.documentId(), input.supplierId(), pages);
            String artifactPath = blobStore.writeArtifactJson(input.jobId(), "extraction.json", candidate);
            logActivity("extractQuote", input.jobId(), input.documentId(), JobStatus.VALIDATING.name());
            return new ExtractQuoteResult(artifactPath, candidate);
        } catch (PermanentExtractionException e) {
            throw ApplicationFailure.newNonRetryableFailure(
                    e.getMessage(), PermanentExtractionException.class.getName());
        }
    }

    @Override
    public ValidateQuoteResult validateQuote(ValidateQuoteInput input) {
        logActivity("validateQuote", input.jobId(), null, JobStatus.VALIDATING.name());

        if (input.extractionFailureDetail() != null) {
            List<ValidationIssue> issues = List.of(
                    QuoteValidator.extractionFailedIssue(input.extractionFailureDetail()));
            quoteRepository.updateValidationState(
                    input.jobId(),
                    JobStatus.NEEDS_REVIEW,
                    null,
                    issues,
                    "EXTRACTION_FAILED_AFTER_RETRIES");
            logActivity("validateQuote", input.jobId(), null, JobStatus.NEEDS_REVIEW.name());
            return new ValidateQuoteResult(false, issues);
        }

        List<ParsedPage> pages = (input.parsedArtifactPath() == null || input.parsedArtifactPath().isBlank())
                ? List.of()
                : blobStore.readArtifactJson(input.parsedArtifactPath(), PAGE_LIST_TYPE);
        List<ValidationIssue> issues = quoteValidator.validate(input.candidate(), pages);
        boolean passed = issues.isEmpty();

        if (input.persistStatus()) {
            JobStatus nextStatus = passed ? JobStatus.INGESTING : JobStatus.NEEDS_REVIEW;
            quoteRepository.updateValidationState(input.jobId(), nextStatus, input.candidate(), issues, null);
            logActivity("validateQuote", input.jobId(), null, nextStatus.name());
        }

        return new ValidateQuoteResult(passed, issues);
    }

    @Override
    public RecordReviewResult recordReview(RecordReviewInput input) {
        logActivity("recordReview", input.jobId(), null, input.action().name());
        int nextVersion = quoteRepository.recordReview(
                input.jobId(),
                input.expectedReviewVersion(),
                input.requestId(),
                input.action(),
                input.reviewer(),
                input.reason(),
                input.beforeCandidate(),
                input.afterCandidate(),
                input.validationPassed(),
                input.issuesAfter());
        return new RecordReviewResult(nextVersion);
    }

    @Override
    public IngestQuoteResult ingestQuote(IngestQuoteInput input) {
        logActivity("ingestQuote", input.jobId(), input.documentId(), JobStatus.INGESTING.name());
        QuoteRepository.IngestResult result = quoteRepository.ingestQuote(
                input.jobId(),
                input.documentId(),
                input.supplierId(),
                input.candidate(),
                () -> FaultInjector.afterIngestCommit(input.jobId()));
        logActivity("ingestQuote", input.jobId(), input.documentId(), JobStatus.INGESTED.name());
        return new IngestQuoteResult(result.batchId(), result.alreadyExisted());
    }

    @Override
    public void markTerminalStatus(MarkTerminalStatusInput input) {
        logActivity("markTerminalStatus", input.jobId(), null, input.status().name());
        quoteRepository.updateJobStatus(input.jobId(), input.status(), input.reason());
    }

    @Override
    public SyncReviewStateResult syncReviewState(String jobId) {
        logActivity("syncReviewState", jobId, null, "SYNC");
        QuoteRepository.JobRecord job = quoteRepository.findJobById(jobId)
                .orElseThrow(() -> new IllegalStateException("Job not found in SQLite during sync: " + jobId));
        return new SyncReviewStateResult(job.reviewVersion(), job.status(), job.candidate(), job.issues());
    }

    private static void logActivity(String activityName, String jobId, String documentId, String status) {
        String workflowId = "-";
        int attempt = 1;
        try {
            ActivityInfo info = Activity.getExecutionContext().getInfo();
            if (info != null) {
                workflowId = info.getWorkflowId();
                attempt = info.getAttempt();
            }
        } catch (RuntimeException ignored) {
            // Invoked outside Temporal activity context (e.g. direct unit test)
        }
        log.info(
                "activity={} jobId={} documentId={} workflowId={} attempt={} status={}",
                activityName,
                jobId,
                documentId,
                workflowId,
                attempt,
                status);
    }
}
