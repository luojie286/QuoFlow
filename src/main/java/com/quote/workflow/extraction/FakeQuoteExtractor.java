package com.quote.workflow.extraction;

import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Deterministic, programmable QuoteExtractor for offline integration and fault-injection tests.
 * Supports per-document, per-supplier, and default handlers as well as call counting and transient/permanent failure simulation.
 */
@Component
@ConditionalOnProperty(name = "app.extractor.mode", havingValue = "fake", matchIfMissing = true)
public class FakeQuoteExtractor implements QuoteExtractor {

    @FunctionalInterface
    public interface ExtractionHandler {
        QuoteCandidate handle(String documentId, String supplierId, List<ParsedPage> pages, int attemptForDocument);
    }

    private final Map<String, ExtractionHandler> documentHandlers = new ConcurrentHashMap<>();
    private final Map<String, ExtractionHandler> supplierHandlers = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> documentAttempts = new ConcurrentHashMap<>();
    private final AtomicInteger totalCallCount = new AtomicInteger(0);
    private final RuleBasedQuoteExtractor fallbackExtractor = new RuleBasedQuoteExtractor();

    private volatile ExtractionHandler defaultHandler =
            (docId, supId, pages, attempt) -> fallbackExtractor.extract(docId, supId, pages);

    @Override
    public QuoteCandidate extract(String documentId, String supplierId, List<ParsedPage> pages) {
        totalCallCount.incrementAndGet();
        int attempt = documentAttempts
                .computeIfAbsent(documentId, k -> new AtomicInteger(0))
                .incrementAndGet();

        ExtractionHandler handler = documentHandlers.get(documentId);
        if (handler == null && supplierId != null) {
            handler = supplierHandlers.get(supplierId);
        }
        if (handler == null) {
            handler = defaultHandler;
        }
        return handler.handle(documentId, supplierId, pages, attempt);
    }

    public FakeQuoteExtractor onDocument(String documentId, ExtractionHandler handler) {
        documentHandlers.put(documentId, handler);
        return this;
    }

    public FakeQuoteExtractor onSupplier(String supplierId, ExtractionHandler handler) {
        supplierHandlers.put(supplierId, handler);
        return this;
    }

    public FakeQuoteExtractor onSupplierReturn(String supplierId, QuoteCandidate candidate) {
        supplierHandlers.put(supplierId, (docId, supId, pages, attempt) -> candidate);
        return this;
    }

    public FakeQuoteExtractor onSupplierTransientThenReturn(
            String supplierId, int failCount, String errorMessage, QuoteCandidate candidate) {
        supplierHandlers.put(supplierId, (docId, supId, pages, attempt) -> {
            if (attempt <= failCount) {
                throw new TransientExtractionException(errorMessage + " (attempt " + attempt + ")");
            }
            return candidate;
        });
        return this;
    }

    public FakeQuoteExtractor onSupplierAlwaysTransientFail(String supplierId, String errorMessage) {
        supplierHandlers.put(supplierId, (docId, supId, pages, attempt) -> {
            throw new TransientExtractionException(errorMessage + " (attempt " + attempt + ")");
        });
        return this;
    }

    public FakeQuoteExtractor onSupplierPermanentFail(String supplierId, String errorMessage) {
        supplierHandlers.put(supplierId, (docId, supId, pages, attempt) -> {
            throw new PermanentExtractionException(errorMessage);
        });
        return this;
    }

    public FakeQuoteExtractor withDefaultHandler(ExtractionHandler handler) {
        this.defaultHandler = handler;
        return this;
    }

    public int getTotalCallCount() {
        return totalCallCount.get();
    }

    public int getCallCountForDocument(String documentId) {
        AtomicInteger counter = documentAttempts.get(documentId);
        return counter == null ? 0 : counter.get();
    }

    public void reset() {
        documentHandlers.clear();
        supplierHandlers.clear();
        documentAttempts.clear();
        totalCallCount.set(0);
        defaultHandler = (docId, supId, pages, attempt) -> fallbackExtractor.extract(docId, supId, pages);
    }
}
