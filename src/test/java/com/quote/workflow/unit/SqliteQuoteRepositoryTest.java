package com.quote.workflow.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.JacksonConfig;
import com.quote.workflow.config.SqliteConfig;
import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.ParsedPage;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.ValidationIssue;
import com.quote.workflow.storage.BlobStore;
import com.quote.workflow.storage.LocalBlobStore;
import com.quote.workflow.storage.QuoteRepository;
import com.quote.workflow.storage.SqliteQuoteRepository;
import com.quote.workflow.storage.SqliteTransactionRunner;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteQuoteRepositoryTest {

    @TempDir
    Path tempDir;

    private ObjectMapper objectMapper;
    private SqliteTransactionRunner txRunner;
    private SqliteQuoteRepository repository;
    private LocalBlobStore blobStore;

    @BeforeEach
    void setUp() {
        objectMapper = JacksonConfig.createObjectMapper();
        DataSource dataSource = SqliteConfig.createSqliteDataSource(tempDir.resolve("workflow.db"));
        txRunner = new SqliteTransactionRunner(dataSource);
        txRunner.initializeSchema();
        repository = new SqliteQuoteRepository(txRunner, objectMapper);
        blobStore = new LocalBlobStore(tempDir.resolve("blobs"), objectMapper);
    }

    @Test
    void sqliteEnforcesWalForeignKeysAndBusyTimeout() {
        String journalMode = txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("PRAGMA journal_mode");
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        });
        int foreignKeys = txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("PRAGMA foreign_keys");
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
        int busyTimeout = txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("PRAGMA busy_timeout");
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        });

        assertThat(journalMode.toLowerCase()).isEqualTo("wal");
        assertThat(foreignKeys).isEqualTo(1);
        assertThat(busyTimeout).isEqualTo(5000);
    }

    @Test
    void concurrentRegistrationDeduplicatesSameSupplierAndSha256() throws Exception {
        byte[] samplePdf = "%PDF-1.4\nfake-content".getBytes(StandardCharsets.UTF_8);
        BlobStore.StoredPdf stored = blobStore.storePdf(samplePdf);

        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<QuoteRepository.RegisterDocumentResult>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    start.await();
                    return repository.registerDocumentAndJob(
                            "SUP-001", "quote.pdf", stored.sha256(), stored.sizeBytes(), stored.relativePath());
                });
            }
            List<Future<QuoteRepository.RegisterDocumentResult>> futures = new ArrayList<>();
            for (Callable<QuoteRepository.RegisterDocumentResult> task : tasks) {
                futures.add(pool.submit(task));
            }
            ready.await();
            start.countDown();

            List<QuoteRepository.RegisterDocumentResult> results = new ArrayList<>();
            for (Future<QuoteRepository.RegisterDocumentResult> future : futures) {
                results.add(future.get());
            }

            long createdCount = results.stream().filter(r -> !r.deduplicated()).count();
            long dedupCount = results.stream().filter(QuoteRepository.RegisterDocumentResult::deduplicated).count();
            Set<String> jobIds = results.stream().map(r -> r.job().id()).collect(Collectors.toSet());
            Set<String> docIds = results.stream().map(r -> r.document().id()).collect(Collectors.toSet());

            assertThat(createdCount).isEqualTo(1);
            assertThat(dedupCount).isEqualTo(threads - 1);
            assertThat(jobIds).hasSize(1);
            assertThat(docIds).hasSize(1);
            assertThat(repository.countDocuments()).isEqualTo(1);
            assertThat(repository.countJobs()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // Different supplier with same SHA-256 creates a distinct document & job
        QuoteRepository.RegisterDocumentResult otherSupplier = repository.registerDocumentAndJob(
                "SUP-002", "quote.pdf", stored.sha256(), stored.sizeBytes(), stored.relativePath());
        assertThat(otherSupplier.deduplicated()).isFalse();
        assertThat(repository.countDocuments()).isEqualTo(2);
        assertThat(repository.countJobs()).isEqualTo(2);
    }

    @Test
    void ingestQuoteIsAtomicIdempotentAndStoresBigDecimalAsText() {
        QuoteRepository.RegisterDocumentResult reg = repository.registerDocumentAndJob(
                "SUP-001", "quote.pdf", "abc123", 1024, "uploads/abc123.pdf");

        QuoteCandidate candidate = sampleCandidate();
        AtomicBoolean crashedOnce = new AtomicBoolean(false);

        // Simulate crash immediately after SQLite COMMIT before returning to Temporal
        assertThatThrownBy(() -> repository.ingestQuote(
                reg.job().id(),
                reg.document().id(),
                "SUP-001",
                candidate,
                () -> {
                    if (crashedOnce.compareAndSet(false, true)) {
                        throw new RuntimeException("Simulated crash after SQLite commit");
                    }
                }))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Simulated crash after SQLite commit");

        // Retry ingestQuote must idempotently return the same batchId without duplicating rows
        QuoteRepository.IngestResult retryResult = repository.ingestQuote(
                reg.job().id(), reg.document().id(), "SUP-001", candidate);

        assertThat(retryResult.alreadyExisted()).isTrue();
        assertThat(retryResult.batchId()).startsWith("batch_");
        assertThat(repository.countBatches()).isEqualTo(1);
        assertThat(repository.countItemsByBatchId(retryResult.batchId())).isEqualTo(1);

        // Verify TEXT storage type for BigDecimal columns
        String priceType = txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT typeof(unit_price) FROM quote_items LIMIT 1");
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        });
        assertThat(priceType).isEqualTo("text");

        QuoteRepository.QuoteBatchRecord batch = repository.findBatchById(retryResult.batchId()).orElseThrow();
        assertThat(batch.items()).hasSize(1);
        assertThat(batch.items().getFirst().unitPrice()).isEqualByComparingTo("80.00");
        assertThat(batch.items().getFirst().canonicalUnit()).isEqualTo(CanonicalUnit.BOX);

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(job.batchId()).isEqualTo(retryResult.batchId());
    }

    @Test
    void recordReviewIsIdempotentAndPersistsAuditSnapshots() {
        QuoteRepository.RegisterDocumentResult reg = repository.registerDocumentAndJob(
                "SUP-001", "quote.pdf", "def456", 512, "uploads/def456.pdf");
        QuoteCandidate before = sampleCandidate();
        QuoteCandidate after = sampleCandidate();
        ValidationIssue issue = ValidationIssue.error(
                "V006_EVIDENCE_UNIT_MISMATCH", 1, "unit", "单位冲突", "BOX", "PIECE");

        int v1 = repository.recordReview(
                reg.job().id(), 0, "req_001", ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_zhang", "修正单位", before, after, false, List.of(issue));
        // Exact same retry should not create duplicate review_records row
        int v1Retry = repository.recordReview(
                reg.job().id(), 0, "req_001", ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_zhang", "修正单位", before, after, false, List.of(issue));

        assertThat(v1).isEqualTo(1);
        assertThat(v1Retry).isEqualTo(1);
        assertThat(repository.findReviewsByJobId(reg.job().id())).hasSize(1);
        assertThat(repository.findJobById(reg.job().id()).orElseThrow().reviewVersion()).isEqualTo(1);
    }

    @Test
    void issue08_replayingStaleReviewDoesNotOverwriteLatestIngestedJobSnapshot() {
        QuoteRepository.RegisterDocumentResult reg = repository.registerDocumentAndJob(
                "SUP-001", "quote_replay.pdf", "replay_sha_001", 512, "uploads/replay_sha_001.pdf");
        QuoteCandidate initialWrong = candidateWithUnit("件");
        QuoteCandidate v1StillWrong = candidateWithUnit("包");
        QuoteCandidate v2Fixed = candidateWithUnit("箱");
        ValidationIssue unitIssue = ValidationIssue.error(
                "V006_EVIDENCE_UNIT_MISMATCH", 1, "unit", "单位冲突", "BOX", "PACK");

        // v0 -> v1 (still invalid)
        int v1 = repository.recordReview(
                reg.job().id(), 0, "req_v0", ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_a", "第一次修正", initialWrong, v1StillWrong, false, List.of(unitIssue));
        assertThat(v1).isEqualTo(1);

        // v1 -> v2 (valid) + ingest
        int v2 = repository.recordReview(
                reg.job().id(), 1, "req_v1", ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_a", "第二次修正为箱", v1StillWrong, v2Fixed, true, List.of());
        assertThat(v2).isEqualTo(2);

        QuoteRepository.IngestResult ingest = repository.ingestQuote(
                reg.job().id(), reg.document().id(), "SUP-001", v2Fixed);

        // Replay old v0 review write after job reached v2 INGESTED
        int replayedV0 = repository.recordReview(
                reg.job().id(), 0, "req_v0", ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_a", "第一次修正", initialWrong, v1StillWrong, false, List.of(unitIssue));

        assertThat(replayedV0).isEqualTo(1);
        assertThat(repository.findReviewsByJobId(reg.job().id())).hasSize(2);

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(job.reviewVersion()).isEqualTo(2);
        assertThat(job.batchId()).isEqualTo(ingest.batchId());
        assertThat(job.issues()).isEmpty();
        assertThat(job.candidate().items().getFirst().unit()).isEqualTo("箱");
    }

    @Test
    void crIssue07_lateParseOrValidationActivityWriteCannotRegressIngestedJobStatus() {
        QuoteRepository.RegisterDocumentResult reg = repository.registerDocumentAndJob(
                "SUP-001", "quote_late_parse.pdf", "late_parse_sha_001", 512, "uploads/late_parse_sha_001.pdf");
        QuoteCandidate valid = sampleCandidate();

        // Normal progression through INGESTED
        repository.updateJobStatus(reg.job().id(), JobStatus.PARSING, null);
        repository.updateParseResult(
                reg.job().id(), reg.document().id(), 1, "artifacts/pages.json", JobStatus.EXTRACTING, null, List.of());
        repository.updateValidationState(reg.job().id(), JobStatus.INGESTING, valid, List.of(), null);
        QuoteRepository.IngestResult ingest = repository.ingestQuote(
                reg.job().id(), reg.document().id(), "SUP-001", valid);

        // Simulate late attempt 1 of parsePdf / validateQuote arriving AFTER INGESTED
        repository.updateJobStatus(reg.job().id(), JobStatus.PARSING, null);
        repository.updateParseResult(
                reg.job().id(), reg.document().id(), 1, "artifacts/pages_stale.json",
                JobStatus.EXTRACTING, null, List.of());
        repository.updateValidationState(
                reg.job().id(), JobStatus.NEEDS_REVIEW, candidateWithUnit("件"),
                List.of(ValidationIssue.error("V006_EVIDENCE_UNIT_MISMATCH", 1, "unit", "stale", "BOX", "PIECE")),
                "STALE_ERROR");
        repository.updateJobStatus(reg.job().id(), JobStatus.EXPIRED, "LATE_EXPIRE");

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(job.batchId()).isEqualTo(ingest.batchId());
        assertThat(job.failureReason()).isNull();
        assertThat(job.issues()).isEmpty();
        assertThat(job.candidate().items().getFirst().unit()).isEqualTo("箱");
    }

    @Test
    void localBlobStoreRoundTripsPdfAndArtifacts() {
        byte[] pdf = "%PDF-1.4\nhello".getBytes(StandardCharsets.UTF_8);
        BlobStore.StoredPdf stored = blobStore.storePdf(pdf);
        assertThat(blobStore.readBytes(stored.relativePath())).isEqualTo(pdf);

        List<ParsedPage> pages = List.of(new ParsedPage(1, "SKU-1 | 阀门 | 10 | 箱 | 80.00"));
        String artifactPath = blobStore.writeArtifactJson("job_1234", "pages.json", pages);
        List<ParsedPage> loaded = blobStore.readArtifactJson(artifactPath, new TypeReference<>() {});
        assertThat(loaded).hasSize(1);
        assertThat(loaded.getFirst().text()).contains("80.00");
    }

    private static QuoteCandidate sampleCandidate() {
        return candidateWithUnit("箱");
    }

    private static QuoteCandidate candidateWithUnit(String unit) {
        QuoteHeader header = new QuoteHeader("Q-2026-088", "2026-12-01", "CNY");
        QuoteLineItem item = new QuoteLineItem(
                1,
                "SKU-1001",
                "不锈钢阀门 DN50",
                new BigDecimal("10"),
                unit,
                new BigDecimal("80.00"),
                "CNY",
                new BigDecimal("800.00"),
                new EvidenceSpan(1, "SKU-1001 | 不锈钢阀门 DN50 | 10 | 箱 | 80.00元/箱 | 800.00"),
                false,
                null);
        return new QuoteCandidate(header, List.of(item));
    }
}
