package com.quote.workflow.extraction;

/**
 * Non-retryable extraction failure (missing API key, HTTP 400/401/403, malformed non-JSON payload).
 * Temporal skips retries for this failure so the workflow can route quickly to NEEDS_REVIEW.
 */
public class PermanentExtractionException extends RuntimeException {

    public PermanentExtractionException(String message) {
        super(message);
    }

    public PermanentExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
