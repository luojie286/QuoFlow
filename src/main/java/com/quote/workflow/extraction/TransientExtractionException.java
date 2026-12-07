package com.quote.workflow.extraction;

/**
 * Retryable extraction failure (HTTP timeouts, connection issues, HTTP 429, HTTP 5xx).
 * Temporal automatically retries activities throwing this exception according to RetryOptions.
 */
public class TransientExtractionException extends RuntimeException {

    public TransientExtractionException(String message) {
        super(message);
    }

    public TransientExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
