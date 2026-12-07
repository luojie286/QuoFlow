package com.quote.workflow.domain;

public record ValidationIssue(
        String ruleId,
        String severity,
        Integer lineNo,
        String field,
        String message,
        String expected,
        String actual) {

    public static final String SEVERITY_ERROR = "ERROR";

    public static ValidationIssue error(
            String ruleId,
            Integer lineNo,
            String field,
            String message,
            String expected,
            String actual) {
        return new ValidationIssue(ruleId, SEVERITY_ERROR, lineNo, field, message, expected, actual);
    }
}
