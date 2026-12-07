package com.quote.workflow.extraction;

import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import java.util.List;

public interface QuoteExtractor {

    QuoteCandidate extract(String documentId, String supplierId, List<ParsedPage> pages);
}
