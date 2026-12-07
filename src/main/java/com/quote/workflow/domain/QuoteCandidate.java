package com.quote.workflow.domain;

import java.util.List;

public record QuoteCandidate(
        QuoteHeader header,
        List<QuoteLineItem> items) {}
