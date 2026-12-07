package com.quote.workflow.api;

import com.quote.workflow.api.ApiDtos.ApiException;
import com.quote.workflow.api.ApiDtos.DocumentUploadResponse;
import com.quote.workflow.api.ApiDtos.JobDetailResponse;
import com.quote.workflow.api.ApiDtos.QuoteBatchItemResponse;
import com.quote.workflow.api.ApiDtos.QuoteBatchResponse;
import com.quote.workflow.api.ApiDtos.ReviewRecordResponse;
import com.quote.workflow.api.ApiDtos.ReviewRequest;
import com.quote.workflow.api.ApiDtos.ReviewResponse;
import com.quote.workflow.config.AppProperties;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.storage.BlobStore;
import com.quote.workflow.storage.QuoteRepository;
import com.quote.workflow.temporal.QuoteIngestionWorkflow;
import com.quote.workflow.temporal.WorkflowDtos;
import com.quote.workflow.temporal.WorkflowDtos.ReviewCommand;
import com.quote.workflow.temporal.WorkflowDtos.ReviewUpdateResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowInput;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowNotFoundException;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowServiceException;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class QuoteService {

    private static final Logger log = LoggerFactory.getLogger(QuoteService.class);
    private static final Pattern SUPPLIER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII);

    private final AppProperties appProperties;
    private final BlobStore blobStore;
    private final QuoteRepository quoteRepository;
    private final ObjectProvider<WorkflowClient> workflowClientProvider;

    public QuoteService(
            AppProperties appProperties,
            BlobStore blobStore,
            QuoteRepository quoteRepository,
            ObjectProvider<WorkflowClient> workflowClientProvider) {
        this.appProperties = appProperties;
        this.blobStore = blobStore;
        this.quoteRepository = quoteRepository;
        this.workflowClientProvider = workflowClientProvider;
    }

    public DocumentUploadResponse uploadDocument(String supplierId, MultipartFile file) {
        if (supplierId == null || !SUPPLIER_ID_PATTERN.matcher(supplierId).matches()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_SUPPLIER_ID",
                    "supplier_id must match ^[A-Za-z0-9_-]{1,64}$");
        }
        if (file == null || file.isEmpty()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_FILE_TYPE",
                    "Uploaded file must be a non-empty PDF");
        }
        if (file.getSize() > appProperties.getMaxFileSizeBytes()) {
            throw new ApiException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "FILE_TOO_LARGE",
                    "PDF file exceeds maximum size limit of " + appProperties.getMaxFileSizeBytes() + " bytes");
        }

        byte[] pdfBytes;
        try {
            pdfBytes = file.getBytes();
        } catch (IOException e) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_FILE_TYPE",
                    "Failed to read uploaded file bytes");
        }
        if (pdfBytes.length == 0) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_FILE_TYPE",
                    "Uploaded file is empty");
        }
        if (pdfBytes.length > appProperties.getMaxFileSizeBytes()) {
            throw new ApiException(
                    HttpStatus.PAYLOAD_TOO_LARGE,
                    "FILE_TOO_LARGE",
                    "PDF file exceeds maximum size limit of " + appProperties.getMaxFileSizeBytes() + " bytes");
        }
        if (!hasPdfMagicHeader(pdfBytes)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_FILE_TYPE",
                    "File header does not match %PDF- magic bytes");
        }

        // Step 1: Content-addressed atomic blob write
        BlobStore.StoredPdf stored = blobStore.storePdf(pdfBytes);

        // Step 2: BEGIN IMMEDIATE idempotent registration in SQLite
        String filename = sanitizeFilename(file.getOriginalFilename());
        QuoteRepository.RegisterDocumentResult reg = quoteRepository.registerDocumentAndJob(
                supplierId, filename, stored.sha256(), stored.sizeBytes(), stored.relativePath());

        // Step 3: Idempotent Temporal Workflow start when job is PENDING (covers first upload & crash recovery)
        if (reg.job().status() == JobStatus.PENDING) {
            startWorkflowIdempotently(reg.job(), reg.document());
        }

        return new DocumentUploadResponse(
                reg.job().id(),
                reg.document().id(),
                reg.document().supplierId(),
                reg.document().fileSha256(),
                reg.job().status(),
                reg.deduplicated());
    }

    public JobDetailResponse getJobDetail(String jobId) {
        QuoteRepository.JobDetailRecord detail = quoteRepository.findJobDetail(jobId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Job not found: " + jobId));

        QuoteRepository.JobRecord job = detail.job();
        QuoteRepository.DocumentRecord doc = detail.document();
        List<ReviewRecordResponse> reviews = detail.reviews().stream()
                .map(r -> new ReviewRecordResponse(
                        r.id(),
                        r.reviewVersion(),
                        r.requestId(),
                        r.action(),
                        r.reviewer(),
                        r.reason(),
                        r.beforeCandidate(),
                        r.afterCandidate(),
                        r.validationPassed(),
                        r.issuesAfter(),
                        r.createdAt()))
                .toList();

        return new JobDetailResponse(
                job.id(),
                job.documentId(),
                doc.supplierId(),
                doc.filename(),
                doc.fileSha256(),
                job.status(),
                job.reviewVersion(),
                job.failureReason(),
                job.batchId(),
                job.candidate(),
                job.issues(),
                reviews,
                job.createdAt(),
                job.updatedAt());
    }

    public ReviewResponse submitReview(String jobId, ReviewRequest request) {
        validateReviewRequest(request);

        QuoteRepository.JobRecord job = quoteRepository.findJobById(jobId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND, "JOB_NOT_FOUND", "Job not found: " + jobId));

        if (job.status().isTerminal()) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_JOB_STATE",
                    "Job is already in terminal state: " + job.status(),
                    Map.of("current_status", job.status().name()));
        }

        QuoteIngestionWorkflow workflow = workflowClientProvider.getObject().newWorkflowStub(
                QuoteIngestionWorkflow.class, job.workflowId());
        ReviewCommand command = new ReviewCommand(
                request.action(),
                request.reviewer().trim(),
                request.expectedReviewVersion(),
                request.requestId().trim(),
                request.reason().trim(),
                request.candidate());

        try {
            ReviewUpdateResult result = workflow.submitReview(command);
            return new ReviewResponse(
                    result.jobId(),
                    result.status(),
                    result.reviewVersion(),
                    result.validationPassed(),
                    result.batchId(),
                    result.issues());
        } catch (WorkflowUpdateException e) {
            throw translateWorkflowUpdateException(e);
        } catch (WorkflowNotFoundException e) {
            throw handleCompletedWorkflowRace(jobId, e);
        } catch (WorkflowServiceException e) {
            if (isNotFoundOrCompletedStatus(e)) {
                throw handleCompletedWorkflowRace(jobId, e);
            }
            throw e;
        }
    }

    public QuoteBatchResponse getQuoteBatch(String batchId) {
        QuoteRepository.QuoteBatchRecord batch = quoteRepository.findBatchById(batchId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND, "BATCH_NOT_FOUND", "Quote batch not found: " + batchId));

        List<QuoteBatchItemResponse> items = batch.items().stream()
                .map(i -> new QuoteBatchItemResponse(
                        i.id(),
                        i.lineNo(),
                        i.sku(),
                        i.itemName(),
                        i.quantity(),
                        i.unit(),
                        i.canonicalUnit(),
                        i.unitPrice(),
                        i.currency(),
                        i.lineSubtotal(),
                        i.evidencePageNo(),
                        i.evidenceQuote(),
                        i.overrideSubtotalMismatch(),
                        i.overrideReason()))
                .toList();

        return new QuoteBatchResponse(
                batch.id(),
                batch.sourceDocumentId(),
                batch.jobId(),
                batch.supplierId(),
                batch.quoteNumber(),
                batch.quoteDate(),
                batch.defaultCurrency(),
                batch.itemCount(),
                batch.ingestedAt(),
                items);
    }

    private void startWorkflowIdempotently(
            QuoteRepository.JobRecord job, QuoteRepository.DocumentRecord document) {
        WorkflowOptions options = WorkflowOptions.newBuilder()
                .setWorkflowId(job.workflowId())
                .setTaskQueue(appProperties.getTemporal().getTaskQueue())
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                .build();
        QuoteIngestionWorkflow workflow = workflowClientProvider.getObject().newWorkflowStub(
                QuoteIngestionWorkflow.class, options);
        WorkflowInput input = new WorkflowInput(
                job.id(),
                document.id(),
                document.supplierId(),
                document.storagePath(),
                appProperties.getWorkflow().getReviewTimeoutSeconds());
        try {
            WorkflowClient.start(workflow::processQuote, input);
            log.info("Started workflow workflowId={} jobId={} documentId={}",
                    job.workflowId(), job.id(), document.id());
        } catch (WorkflowExecutionAlreadyStarted alreadyStarted) {
            log.info("Workflow already started (idempotent) workflowId={} jobId={}",
                    job.workflowId(), job.id());
        }
    }

    private void validateReviewRequest(ReviewRequest request) {
        if (request == null || request.action() == null) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", "action is required");
        }
        if (isBlank(request.reviewer())) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", "reviewer is required");
        }
        if (isBlank(request.reason())) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", "reason is required");
        }
        if (isBlank(request.requestId())) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", "request_id is required");
        }
        if (request.expectedReviewVersion() == null || request.expectedReviewVersion() < 0) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "VALIDATION_ERROR",
                    "expected_review_version must be a non-negative integer");
        }
        if (request.action() == ReviewAction.SUBMIT_CORRECTIONS && request.candidate() == null) {
            throw new ApiException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "VALIDATION_ERROR",
                    "candidate is required when action is SUBMIT_CORRECTIONS");
        }
    }

    static ApiException translateWorkflowUpdateException(WorkflowUpdateException ex) {
        Throwable curr = ex.getCause();
        while (curr != null) {
            if (curr instanceof ApplicationFailure af) {
                String type = af.getType();
                String msg = af.getOriginalMessage() != null ? af.getOriginalMessage() : af.getMessage();
                if ("VERSION_CONFLICT".equals(type)
                        || WorkflowDtos.VersionConflictException.class.getName().equals(type)) {
                    return new ApiException(HttpStatus.CONFLICT, "VERSION_CONFLICT", msg);
                }
                if ("INVALID_JOB_STATE".equals(type)
                        || WorkflowDtos.InvalidJobStateException.class.getName().equals(type)) {
                    return new ApiException(HttpStatus.CONFLICT, "INVALID_JOB_STATE", msg);
                }
                if ("VALIDATION_ERROR".equals(type)
                        || WorkflowDtos.ReviewValidationException.class.getName().equals(type)) {
                    return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", msg);
                }
            }
            if (curr instanceof ActivityFailure af) {
                String msg = af.getCause() != null && af.getCause().getMessage() != null
                        ? af.getCause().getMessage()
                        : af.getMessage();
                return new ApiException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "REVIEW_PROCESSING_FAILED",
                        msg != null ? msg : "Review activity failed after retries");
            }
            curr = curr.getCause();
        }
        return new ApiException(
                HttpStatus.CONFLICT,
                "INVALID_JOB_STATE",
                ex.getMessage() != null ? ex.getMessage() : "Review update rejected by workflow");
    }

    private ApiException handleCompletedWorkflowRace(String jobId, RuntimeException original) {
        QuoteRepository.JobRecord latest = quoteRepository.findJobById(jobId).orElse(null);
        if (latest != null) {
            return new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_JOB_STATE",
                    "Job is not accepting reviews, current status: " + latest.status(),
                    Map.of("current_status", latest.status().name()));
        }
        throw original;
    }

    private static boolean isNotFoundOrCompletedStatus(WorkflowServiceException e) {
        Throwable cause = e.getCause();
        if (cause instanceof StatusRuntimeException sre) {
            Status.Code code = sre.getStatus().getCode();
            return code == Status.Code.NOT_FOUND || code == Status.Code.FAILED_PRECONDITION;
        }
        return false;
    }

    private static boolean hasPdfMagicHeader(byte[] bytes) {
        if (bytes.length < PDF_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PDF_MAGIC.length; i++) {
            if (bytes[i] != PDF_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static String sanitizeFilename(String originalFilename) {
        if (originalFilename == null || originalFilename.isBlank()) {
            return "quote.pdf";
        }
        String cleaned = originalFilename.replace('\\', '/');
        int lastSlash = cleaned.lastIndexOf('/');
        String base = lastSlash >= 0 ? cleaned.substring(lastSlash + 1) : cleaned;
        return base.isBlank() ? "quote.pdf" : base;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
