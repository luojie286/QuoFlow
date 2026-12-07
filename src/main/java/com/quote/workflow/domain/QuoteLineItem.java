package com.quote.workflow.domain;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.math.BigDecimal;

public record QuoteLineItem(
        int lineNo,
        String sku,
        String itemName,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal quantity,
        String unit,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal unitPrice,
        String currency,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal lineSubtotal,
        EvidenceSpan evidence,
        boolean overrideSubtotalMismatch,
        String overrideReason) {}
