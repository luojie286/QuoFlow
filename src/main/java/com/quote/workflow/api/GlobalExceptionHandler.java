package com.quote.workflow.api;

import com.quote.workflow.api.ApiDtos.ApiException;
import com.quote.workflow.api.ApiDtos.ErrorEnvelope;
import io.temporal.client.WorkflowUpdateException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorEnvelope> handleApiException(ApiException ex) {
        return ResponseEntity.status(ex.getHttpStatus())
                .body(ErrorEnvelope.of(ex.getErrorCode(), ex.getMessage(), ex.getDetails()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorEnvelope> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ErrorEnvelope.of("FILE_TOO_LARGE", "Uploaded PDF exceeds maximum allowed size"));
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ErrorEnvelope> handleMultipartException(MultipartException ex) {
        String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase();
        if (msg.contains("size") || msg.contains("limit") || msg.contains("exceed")) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(ErrorEnvelope.of("FILE_TOO_LARGE", "Uploaded PDF exceeds maximum allowed size"));
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorEnvelope.of("INVALID_FILE_TYPE", "Invalid multipart upload request"));
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ErrorEnvelope> handleMissingPart(MissingServletRequestPartException ex) {
        String code = "file".equals(ex.getRequestPartName()) ? "INVALID_FILE_TYPE" : "VALIDATION_ERROR";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorEnvelope.of(code, "Missing required multipart part: " + ex.getRequestPartName()));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorEnvelope> handleMissingParam(MissingServletRequestParameterException ex) {
        String code = "supplier_id".equals(ex.getParameterName()) ? "INVALID_SUPPLIER_ID" : "VALIDATION_ERROR";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ErrorEnvelope.of(code, "Missing required request parameter: " + ex.getParameterName()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    public ResponseEntity<ErrorEnvelope> handleUnreadableOrInvalidBody(Exception ex) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(ErrorEnvelope.of("VALIDATION_ERROR", "Invalid request body: " + ex.getMessage()));
    }

    @ExceptionHandler(WorkflowUpdateException.class)
    public ResponseEntity<ErrorEnvelope> handleWorkflowUpdateException(WorkflowUpdateException ex) {
        ApiException translated = QuoteService.translateWorkflowUpdateException(ex);
        return handleApiException(translated);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorEnvelope> handleUnexpected(Exception ex) {
        log.error("Unhandled exception in REST API", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorEnvelope.of("INTERNAL_ERROR", "Internal server error"));
    }
}
