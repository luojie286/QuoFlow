package com.quote.workflow.domain;

public enum JobStatus {
    PENDING(false),
    PARSING(false),
    EXTRACTING(false),
    VALIDATING(false),
    NEEDS_REVIEW(false),
    INGESTING(false),
    INGESTED(true),
    REJECTED(true),
    EXPIRED(true);

    private final boolean terminal;

    JobStatus(boolean terminal) {
        this.terminal = terminal;
    }

    public boolean isTerminal() {
        return terminal;
    }
}
