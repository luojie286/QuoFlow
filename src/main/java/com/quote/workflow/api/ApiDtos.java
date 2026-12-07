package com.quote.workflow.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.ValidationIssue;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

public final class ApiDtos {

    private ApiDtos() {}

    public record ErrorBody(
            String code,
            String message,
            Map<String, Object> details) {}

    public record ErrorEnvelope(ErrorBody error) {
        public static ErrorEnvelope of(String code, String message) {
            return new ErrorEnvelope(new ErrorBody(code, message, Map.of()));
        }

        public static ErrorEnvelope of(String code, String message, Map<String, Object> details) {
            return new ErrorEnvelope(new ErrorBody(code, message, details == null ? Map.of() : details));
        }
    }

    public record DocumentUploadResponse(
            String jobId,
            String documentId,
            String supplierId,
            String fileSha256,
            JobStatus status,
            boolean deduplicated) {}

    public record ReviewRecordResponse(
            long id,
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

    public record JobDetailResponse(
            String jobId,
            String documentId,
            String supplierId,
            String filename,
            String fileSha256,
            JobStatus status,
            int reviewVersion,
            String failureReason,
            String batchId,
            QuoteCandidate candidate,
            List<ValidationIssue> issues,
            List<ReviewRecordResponse> reviews,
            String createdAt,
            String updatedAt) {}

    public record ReviewRequest(
            ReviewAction action,
            String reviewer,
            Integer expectedReviewVersion,
            String requestId,
            String reason,
            QuoteCandidate candidate) {}

    public record ReviewResponse(
            String jobId,
            JobStatus status,
            int reviewVersion,
            boolean validationPassed,
            String batchId,
            List<ValidationIssue> issues) {}

    public record QuoteBatchItemResponse(
            long id,
            int lineNo,
            String sku,
            String itemName,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal quantity,
            String unit,
            CanonicalUnit canonicalUnit,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal unitPrice,
            String currency,
            @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal lineSubtotal,
            int evidencePageNo,
            String evidenceQuote,
            boolean overrideSubtotalMismatch,
            String overrideReason) {}

    public record QuoteBatchResponse(
            String batchId,
            String sourceDocumentId,
            String jobId,
            String supplierId,
            String quoteNumber,
            String quoteDate,
            String defaultCurrency,
            int itemCount,
            String ingestedAt,
            List<QuoteBatchItemResponse> items) {}

    public record HealthResponse(String status) {}

    public static final class ApiException extends RuntimeException {
        private final HttpStatus httpStatus;
        private final String errorCode;
        private final Map<String, Object> details;

        public ApiException(HttpStatus httpStatus, String errorCode, String message) {
            this(httpStatus, errorCode, message, Map.of());
        }

        public ApiException(
                HttpStatus httpStatus, String errorCode, String message, Map<String, Object> details) {
            super(message);
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.details = details == null ? Map.of() : details;
        }

        public HttpStatus getHttpStatus() {
            return httpStatus;
        }

        public String getErrorCode() {
            return errorCode;
        }

        public Map<String, Object> getDetails() {
            return details;
        }
    }
}
