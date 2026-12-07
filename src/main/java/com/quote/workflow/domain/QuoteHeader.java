package com.quote.workflow.domain;

public record QuoteHeader(
        String quoteNumber,
        String quoteDate,
        String defaultCurrency) {}
