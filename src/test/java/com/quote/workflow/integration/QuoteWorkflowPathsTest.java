package com.quote.workflow.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.api.ApiDtos;
import com.quote.workflow.api.QuoteService;
import com.quote.workflow.config.AppProperties;
import com.quote.workflow.config.JacksonConfig;
import com.quote.workflow.config.SqliteConfig;
import com.quote.workflow.config.TemporalConfig;
import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.ValidationIssue;
import com.quote.workflow.extraction.FakeQuoteExtractor;
import com.quote.workflow.parsing.PdfQuoteParser;
import com.quote.workflow.storage.BlobStore;
import com.quote.workflow.storage.LocalBlobStore;
import com.quote.workflow.storage.QuoteRepository;
import com.quote.workflow.storage.SqliteQuoteRepository;
import com.quote.workflow.storage.SqliteTransactionRunner;
import com.quote.workflow.support.TestPdfFactory;
import com.quote.workflow.temporal.FaultInjector;
import com.quote.workflow.temporal.QuoteActivities;
import com.quote.workflow.temporal.QuoteActivitiesImpl;
import com.quote.workflow.temporal.QuoteIngestionWorkflow;
import com.quote.workflow.temporal.QuoteIngestionWorkflowImpl;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.MarkTerminalStatusInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfResult;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewInput;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewResult;
import com.quote.workflow.temporal.WorkflowDtos.ReviewCommand;
import com.quote.workflow.temporal.WorkflowDtos.ReviewUpdateResult;
import com.quote.workflow.temporal.WorkflowDtos.SyncReviewStateResult;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowInput;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowStateSnapshot;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.WorkflowUpdateException;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;

/**
 * Integration tests covering all 10 core workflow paths (FUNC-01 ~ FUNC-10)
 * using Temporal TestWorkflowEnvironment, real SQLite WAL, LocalBlobStore, PDFBox 3, and FakeQuoteExtractor.
 */
class QuoteWorkflowPathsTest {

    private static final String TASK_QUEUE = "quote-ingestion-test-queue";

    @TempDir
    Path tempDir;

    private TestWorkflowEnvironment testEnv;
    private WorkflowClient workflowClient;
    private SqliteQuoteRepository repository;
    private LocalBlobStore blobStore;
    private FakeQuoteExtractor fakeExtractor;
    private volatile Function<ValidateQuoteInput, ValidateQuoteResult> validateInterceptor;
    private volatile Function<RecordReviewInput, RecordReviewResult> recordReviewInterceptor;
    private volatile Function<IngestQuoteInput, IngestQuoteResult> ingestInterceptor;

    @BeforeEach
    void setUp() {
        FaultInjector.reset();
        validateInterceptor = null;
        recordReviewInterceptor = null;
        ingestInterceptor = null;
        ObjectMapper objectMapper = JacksonConfig.createObjectMapper();
        DataSource dataSource = SqliteConfig.createSqliteDataSource(tempDir.resolve("workflow.db"));
        SqliteTransactionRunner txRunner = new SqliteTransactionRunner(dataSource);
        txRunner.initializeSchema();
        repository = new SqliteQuoteRepository(txRunner, objectMapper);
        blobStore = new LocalBlobStore(tempDir.resolve("blobs"), objectMapper);
        fakeExtractor = new FakeQuoteExtractor();

        QuoteActivitiesImpl baseActivities = new QuoteActivitiesImpl(
                blobStore, new PdfQuoteParser(), fakeExtractor, new QuoteValidator(), repository);
        QuoteActivities activities = new InterceptableQuoteActivities(baseActivities);

        TestEnvironmentOptions envOptions = TestEnvironmentOptions.newBuilder()
                .setWorkflowClientOptions(WorkflowClientOptions.newBuilder()
                        .setDataConverter(TemporalConfig.createDataConverter())
                        .build())
                .build();
        testEnv = TestWorkflowEnvironment.newInstance(envOptions);
        Worker worker = testEnv.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
        worker.registerActivitiesImplementations(activities);
        testEnv.start();
        workflowClient = testEnv.getWorkflowClient();
    }

    @AfterEach
    void tearDown() {
        FaultInjector.reset();
        if (testEnv != null) {
            testEnv.close();
        }
    }

    @Test
    void func01_normalQuoteAutoIngestsAtomically() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-01");
        fakeExtractor.onSupplierReturn("SUP-01", validCandidate("Q-FUNC-01"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-01", "func01.pdf", pdf);
        QuoteIngestionWorkflow workflow = newWorkflowStub(reg.job().workflowId());
        WorkflowResult result = workflow.processQuote(workflowInput(reg, 604800));

        assertThat(result.finalStatus()).isEqualTo(JobStatus.INGESTED);
        assertThat(result.batchId()).startsWith("batch_");
        assertThat(repository.countBatches()).isEqualTo(1);

        QuoteRepository.QuoteBatchRecord batch = repository.findBatchById(result.batchId()).orElseThrow();
        assertThat(batch.items()).hasSize(1);
        QuoteRepository.QuoteBatchItemRecord item = batch.items().getFirst();
        assertThat(item.sku()).isEqualTo("SKU-1001");
        assertThat(item.quantity()).isEqualByComparingTo("10");
        assertThat(item.unitPrice()).isEqualByComparingTo("80.00");
        assertThat(item.lineSubtotal()).isEqualByComparingTo("800.00");
        assertThat(item.canonicalUnit()).isEqualTo(CanonicalUnit.BOX);
        assertThat(item.evidencePageNo()).isEqualTo(1);
        assertThat(item.evidenceQuote()).isEqualTo(TestPdfFactory.STANDARD_QUOTE_LINE);

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(job.batchId()).isEqualTo(result.batchId());
    }

    @Test
    void func02_unitMismatchRoutesToNeedsReviewWithoutIngesting() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-02");
        fakeExtractor.onSupplierReturn("SUP-02", unitConflictCandidate("Q-FUNC-02"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-02", "func02.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);

        WorkflowStateSnapshot snapshot = awaitStatus(workflow, JobStatus.NEEDS_REVIEW);
        assertThat(snapshot.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(snapshot.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
        assertThat(repository.countBatches()).isZero();

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(job.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
    }

    @Test
    void func03_subtotalArithmeticMismatchRoutesToNeedsReview() throws Exception {
        byte[] pdf = TestPdfFactory.createSubtotalMismatchChineseQuotePdf("Q-FUNC-03");
        fakeExtractor.onSupplierReturn("SUP-03", subtotalMismatchCandidate("Q-FUNC-03", false, null));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-03", "func03.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);

        WorkflowStateSnapshot snapshot = awaitStatus(workflow, JobStatus.NEEDS_REVIEW);
        assertThat(snapshot.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(snapshot.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);
        assertThat(repository.countBatches()).isZero();
    }

    @Test
    void func04_humanCorrectionStillInvalidRemainsInNeedsReviewAndAudits() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-04");
        fakeExtractor.onSupplierReturn("SUP-04", unitConflictCandidate("Q-FUNC-04"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-04", "func04.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        // Reviewer mistakenly changes unit from "件" to "包" (PACK), still conflicting with "箱" (BOX)
        QuoteCandidate stillBad = candidateWithUnit("Q-FUNC-04", "包");
        ReviewUpdateResult updateResult = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_alice",
                0,
                "req_func04_1",
                "误将单位改为包",
                stillBad));

        assertThat(updateResult.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(updateResult.validationPassed()).isFalse();
        assertThat(updateResult.reviewVersion()).isEqualTo(1);
        assertThat(updateResult.batchId()).isNull();
        assertThat(updateResult.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
        assertThat(repository.countBatches()).isZero();

        List<QuoteRepository.ReviewRecord> reviews = repository.findReviewsByJobId(reg.job().id());
        assertThat(reviews).hasSize(1);
        assertThat(reviews.getFirst().validationPassed()).isFalse();
        assertThat(reviews.getFirst().beforeCandidate().items().getFirst().unit()).isEqualTo("件");
        assertThat(reviews.getFirst().afterCandidate().items().getFirst().unit()).isEqualTo("包");
    }

    @Test
    void func05_validHumanCorrectionPassesRevalidationAndIngests() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-05");
        fakeExtractor.onSupplierReturn("SUP-05", unitConflictCandidate("Q-FUNC-05"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-05", "func05.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        ReviewUpdateResult updateResult = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_zhang",
                0,
                "req_func05_1",
                "核对原件后将单位修正为箱",
                validCandidate("Q-FUNC-05")));

        assertThat(updateResult.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(updateResult.validationPassed()).isTrue();
        assertThat(updateResult.reviewVersion()).isEqualTo(1);
        assertThat(updateResult.batchId()).startsWith("batch_");
        assertThat(updateResult.issues()).isEmpty();

        WorkflowResult finalResult = WorkflowStub.fromTyped(workflow).getResult(5, TimeUnit.SECONDS, WorkflowResult.class);
        assertThat(finalResult.finalStatus()).isEqualTo(JobStatus.INGESTED);
        assertThat(finalResult.batchId()).isEqualTo(updateResult.batchId());

        QuoteRepository.QuoteBatchRecord batch = repository.findBatchById(updateResult.batchId()).orElseThrow();
        assertThat(batch.items().getFirst().unit()).isEqualTo("箱");
        assertThat(batch.items().getFirst().canonicalUnit()).isEqualTo(CanonicalUnit.BOX);

        List<QuoteRepository.ReviewRecord> reviews = repository.findReviewsByJobId(reg.job().id());
        assertThat(reviews).hasSize(1);
        assertThat(reviews.getFirst().validationPassed()).isTrue();
    }

    @Test
    void func06_subtotalMismatchAllowedOnlyWithExplicitOverrideAndReasonMinLength4() throws Exception {
        byte[] pdf = TestPdfFactory.createSubtotalMismatchChineseQuotePdf("Q-FUNC-06");
        fakeExtractor.onSupplierReturn("SUP-06", subtotalMismatchCandidate("Q-FUNC-06", false, null));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-06", "func06.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        // Short reason (< 4 chars) must be rejected by QuoteValidator
        ReviewUpdateResult shortReasonResult = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_li",
                0,
                "req_func06_short",
                "尝试覆盖",
                subtotalMismatchCandidate("Q-FUNC-06", true, "ok")));
        assertThat(shortReasonResult.validationPassed()).isFalse();
        assertThat(shortReasonResult.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(shortReasonResult.reviewVersion()).isEqualTo(1);
        assertThat(shortReasonResult.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V008_SUBTOTAL_MISMATCH);
        assertThat(repository.countBatches()).isZero();

        // Explicit override with reason >= 4 chars passes and persists override_reason
        String validReason = "已电话确认供应商含50元包装附加费";
        ReviewUpdateResult overrideResult = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_li",
                1,
                "req_func06_ok",
                "供应商确认原单小计有效",
                subtotalMismatchCandidate("Q-FUNC-06", true, validReason)));

        assertThat(overrideResult.validationPassed()).isTrue();
        assertThat(overrideResult.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(overrideResult.reviewVersion()).isEqualTo(2);
        assertThat(overrideResult.batchId()).startsWith("batch_");

        QuoteRepository.QuoteBatchRecord batch = repository.findBatchById(overrideResult.batchId()).orElseThrow();
        assertThat(batch.items().getFirst().overrideSubtotalMismatch()).isTrue();
        assertThat(batch.items().getFirst().overrideReason()).isEqualTo(validReason);
    }

    @Test
    void func07_humanRejectMarksTerminalRejectedAndBlocksFurtherReviews() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-07");
        fakeExtractor.onSupplierReturn("SUP-07", unitConflictCandidate("Q-FUNC-07"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-07", "func07.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        ReviewUpdateResult rejectResult = workflow.submitReview(new ReviewCommand(
                ReviewAction.REJECT,
                "buyer_wang",
                0,
                "req_func07_reject",
                "报价单位与合同口径不一致，退回供应商重发",
                null));

        assertThat(rejectResult.status()).isEqualTo(JobStatus.REJECTED);
        assertThat(rejectResult.validationPassed()).isFalse();
        assertThat(rejectResult.batchId()).isNull();
        assertThat(repository.countBatches()).isZero();

        WorkflowResult finalResult = WorkflowStub.fromTyped(workflow).getResult(5, TimeUnit.SECONDS, WorkflowResult.class);
        assertThat(finalResult.finalStatus()).isEqualTo(JobStatus.REJECTED);

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.REJECTED);
        assertThat(repository.findReviewsByJobId(reg.job().id())).hasSize(1);

        // Further review attempts on a completed workflow must fail
        assertThatThrownBy(() -> workflow.submitReview(new ReviewCommand(
                ReviewAction.REJECT, "buyer_wang", 1, "req_func07_again", "重复驳回", null)))
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    void func08_staleReviewVersionRejectedWithVersionConflict() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-08");
        fakeExtractor.onSupplierReturn("SUP-08", unitConflictCandidate("Q-FUNC-08"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-08", "func08.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        // First submission at expected_review_version=0 advances version to 1 (stays NEEDS_REVIEW)
        ReviewUpdateResult first = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_a",
                0,
                "req_func08_1",
                "第一次尝试修正",
                candidateWithUnit("Q-FUNC-08", "包")));
        assertThat(first.reviewVersion()).isEqualTo(1);

        // Second submission with stale expected_review_version=0 must fail with VERSION_CONFLICT
        assertThatThrownBy(() -> workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_b",
                0,
                "req_func08_2",
                "并发提交覆盖",
                validCandidate("Q-FUNC-08"))))
                .isInstanceOf(WorkflowUpdateException.class)
                .hasCauseInstanceOf(ApplicationFailure.class)
                .satisfies(ex -> {
                    ApplicationFailure af = (ApplicationFailure) ex.getCause();
                    assertThat(af.getType())
                            .isEqualTo(com.quote.workflow.temporal.WorkflowDtos.VersionConflictException.class.getName());
                });
    }

    @Test
    void func09_scannedPdfWithoutTextLayerSkipsExtractorAndRoutesToNeedsReview() throws Exception {
        byte[] blankPdf = TestPdfFactory.createScannedBlankPdf("func09");
        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-09", "scanned.pdf", blankPdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);

        WorkflowStateSnapshot snapshot = awaitStatus(workflow, JobStatus.NEEDS_REVIEW);
        assertThat(snapshot.failureReason()).isEqualTo("NO_TEXT_LAYER");
        assertThat(snapshot.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V000_NO_TEXT_LAYER);
        assertThat(fakeExtractor.getTotalCallCount()).isZero();
        assertThat(repository.countBatches()).isZero();

        // Attempting to bypass NO_TEXT_LAYER via SUBMIT_CORRECTIONS must still be blocked by V000
        ReviewUpdateResult bypassAttempt = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_chen",
                0,
                "req_func09_bypass",
                "尝试手工补录无文字层扫描件",
                validCandidate("Q-FUNC-09")));
        assertThat(bypassAttempt.validationPassed()).isFalse();
        assertThat(bypassAttempt.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(bypassAttempt.issues()).extracting(ValidationIssue::ruleId)
                .contains(QuoteValidator.RULE_V000_NO_TEXT_LAYER);
    }

    @Test
    void func10_reviewTimeoutExpiresWorkflowWithoutIngesting() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FUNC-10");
        fakeExtractor.onSupplierReturn("SUP-10", unitConflictCandidate("Q-FUNC-10"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-10", "func10.pdf", pdf);
        long sevenDaysSeconds = Duration.ofDays(7).toSeconds();
        QuoteIngestionWorkflow workflow = startAsync(reg, sevenDaysSeconds);

        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        // Fast-forward virtual clock in TestWorkflowEnvironment past 7-day SLA
        testEnv.sleep(Duration.ofDays(7).plusMinutes(1));

        WorkflowResult finalResult = WorkflowStub.fromTyped(workflow).getResult(5, TimeUnit.SECONDS, WorkflowResult.class);
        assertThat(finalResult.finalStatus()).isEqualTo(JobStatus.EXPIRED);
        assertThat(finalResult.batchId()).isNull();
        assertThat(repository.countBatches()).isZero();

        QuoteRepository.JobRecord job = repository.findJobById(reg.job().id()).orElseThrow();
        assertThat(job.status()).isEqualTo(JobStatus.EXPIRED);
    }

    @Test
    void issue09_revalidationRetryExhaustionRestoresNeedsReviewAndAllowsSubsequentReview() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-ISSUE-09");
        fakeExtractor.onSupplierReturn("SUP-ISS09", unitConflictCandidate("Q-ISSUE-09"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-ISS09", "issue09.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        // Simulate 3 consecutive storage read failures during re-validation (exhausting maxAttempts=3)
        AtomicInteger failedAttempts = new AtomicInteger(0);
        validateInterceptor = input -> {
            if (!input.persistStatus()) {
                failedAttempts.incrementAndGet();
                throw new RuntimeException("Simulated transient blob store read failure");
            }
            return null;
        };

        assertThatThrownBy(() -> workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_recovery",
                0,
                "req_issue09_fail",
                "初次修正遭遇临时存储故障",
                validCandidate("Q-ISSUE-09"))))
                .isInstanceOf(WorkflowUpdateException.class);

        assertThat(failedAttempts.get()).isEqualTo(3);

        // Workflow MUST have rolled back to NEEDS_REVIEW with reviewVersion still 0 and 0 audit records
        WorkflowStateSnapshot recoveredState = workflow.getState();
        assertThat(recoveredState.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(recoveredState.reviewVersion()).isEqualTo(0);
        assertThat(repository.findReviewsByJobId(reg.job().id())).isEmpty();

        // Storage recovers: clear interceptor and submit review again at version 0 -> succeeds and ingests!
        validateInterceptor = null;
        ReviewUpdateResult retryOk = workflow.submitReview(new ReviewCommand(
                ReviewAction.SUBMIT_CORRECTIONS,
                "buyer_recovery",
                0,
                "req_issue09_ok",
                "存储恢复后重新提交合法修正",
                validCandidate("Q-ISSUE-09")));

        assertThat(retryOk.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(retryOk.validationPassed()).isTrue();
        assertThat(retryOk.reviewVersion()).isEqualTo(1);
        assertThat(retryOk.batchId()).startsWith("batch_");
        assertThat(repository.findReviewsByJobId(reg.job().id())).hasSize(1);
        assertThat(repository.findJobById(reg.job().id()).orElseThrow().status()).isEqualTo(JobStatus.INGESTED);
    }

    @Test
    void issue10_concurrentSameVersionReviewDuringRevalidationReturnsVersionConflict() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-ISSUE-10");
        fakeExtractor.onSupplierReturn("SUP-ISS10", unitConflictCandidate("Q-ISSUE-10"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-ISS10", "issue10.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        CountDownLatch enteredRevalidation = new CountDownLatch(1);
        CountDownLatch releaseRevalidation = new CountDownLatch(1);
        validateInterceptor = input -> {
            if (!input.persistStatus()) {
                enteredRevalidation.countDown();
                try {
                    releaseRevalidation.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return null;
        };

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ReviewUpdateResult> firstCall = pool.submit(() -> workflow.submitReview(new ReviewCommand(
                    ReviewAction.SUBMIT_CORRECTIONS,
                    "buyer_first",
                    0,
                    "req_issue10_first",
                    "第一笔修正正在二次校验",
                    validCandidate("Q-ISSUE-10"))));

            assertThat(enteredRevalidation.await(5, TimeUnit.SECONDS)).isTrue();
            // Confirm workflow status is VALIDATING while first submission is in flight
            assertThat(workflow.getState().status()).isEqualTo(JobStatus.VALIDATING);

            // Second concurrent submission at same version=0 via QuoteService MUST return 409 VERSION_CONFLICT
            ObjectProvider<WorkflowClient> provider = new ObjectProvider<>() {
                @Override
                public WorkflowClient getObject(Object... args) {
                    return workflowClient;
                }

                @Override
                public WorkflowClient getIfAvailable() {
                    return workflowClient;
                }

                @Override
                public WorkflowClient getIfUnique() {
                    return workflowClient;
                }

                @Override
                public WorkflowClient getObject() {
                    return workflowClient;
                }
            };
            QuoteService quoteService = new QuoteService(new AppProperties(), blobStore, repository, provider);

            assertThatThrownBy(() -> quoteService.submitReview(
                    reg.job().id(),
                    new ApiDtos.ReviewRequest(
                            ReviewAction.SUBMIT_CORRECTIONS,
                            "buyer_second",
                            0,
                            "req_issue10_second",
                            "并发同版本提交",
                            validCandidate("Q-ISSUE-10"))))
                    .isInstanceOf(ApiDtos.ApiException.class)
                    .satisfies(ex -> {
                        ApiDtos.ApiException apiEx = (ApiDtos.ApiException) ex;
                        assertThat(apiEx.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(apiEx.getErrorCode()).isEqualTo("VERSION_CONFLICT");
                    });

            releaseRevalidation.countDown();
            ReviewUpdateResult firstResult = firstCall.get(10, TimeUnit.SECONDS);
            assertThat(firstResult.status()).isEqualTo(JobStatus.INGESTED);
            assertThat(firstResult.reviewVersion()).isEqualTo(1);
        } finally {
            releaseRevalidation.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void crIssue08_recordReviewFailureAfterSqliteCommitReconcilesVersionWithoutSplitBrain() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-CR-08");
        fakeExtractor.onSupplierReturn("SUP-CR08", unitConflictCandidate("Q-CR-08"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-CR08", "cr08.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        QuoteActivitiesImpl realActivities = new QuoteActivitiesImpl(
                blobStore, new PdfQuoteParser(), fakeExtractor, new QuoteValidator(), repository);
        AtomicInteger commitThenFailCount = new AtomicInteger(0);
        recordReviewInterceptor = input -> {
            // Actually commit to SQLite first, then simulate crash before returning to Temporal on all 3 attempts
            realActivities.recordReview(input);
            commitThenFailCount.incrementAndGet();
            throw new RuntimeException("Simulated failure after SQLite review commit");
        };

        QuoteService quoteService = newQuoteService();

        // First submission exhausts 3 retries -> HTTP 503 REVIEW_PROCESSING_FAILED, SQLite already at version 1
        assertThatThrownBy(() -> quoteService.submitReview(
                reg.job().id(),
                new ApiDtos.ReviewRequest(
                        ReviewAction.SUBMIT_CORRECTIONS,
                        "buyer_cr08",
                        0,
                        "req_cr08_1",
                        "初次提交后模拟返回失败",
                        validCandidate("Q-CR-08"))))
                .isInstanceOf(ApiDtos.ApiException.class)
                .satisfies(ex -> {
                    ApiDtos.ApiException apiEx = (ApiDtos.ApiException) ex;
                    assertThat(apiEx.getHttpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(apiEx.getErrorCode()).isEqualTo("REVIEW_PROCESSING_FAILED");
                });
        assertThat(commitThenFailCount.get()).isEqualTo(3);

        // Clear fault; GET /jobs/{id} reports persisted review_version=1 with 1 audit record
        recordReviewInterceptor = null;
        ApiDtos.JobDetailResponse detail = quoteService.getJobDetail(reg.job().id());
        assertThat(detail.status()).isEqualTo(JobStatus.NEEDS_REVIEW);
        assertThat(detail.reviewVersion()).isEqualTo(1);
        assertThat(detail.reviews()).hasSize(1);

        // Submitting stale version 0 after SQLite committed version 1 must return 409 VERSION_CONFLICT
        assertThatThrownBy(() -> quoteService.submitReview(
                reg.job().id(),
                new ApiDtos.ReviewRequest(
                        ReviewAction.SUBMIT_CORRECTIONS,
                        "buyer_cr08",
                        0,
                        "req_cr08_stale",
                        "使用旧版本0重试",
                        validCandidate("Q-CR-08"))))
                .isInstanceOf(ApiDtos.ApiException.class)
                .satisfies(ex -> {
                    ApiDtos.ApiException apiEx = (ApiDtos.ApiException) ex;
                    assertThat(apiEx.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(apiEx.getErrorCode()).isEqualTo("VERSION_CONFLICT");
                });

        // Submitting with version=1 (matching GET /jobs/{id}) reconciles and succeeds cleanly -> INGESTED at version 2
        ApiDtos.ReviewResponse ok = quoteService.submitReview(
                reg.job().id(),
                new ApiDtos.ReviewRequest(
                        ReviewAction.SUBMIT_CORRECTIONS,
                        "buyer_cr08",
                        1,
                        "req_cr08_2",
                        "按查询返回的当前版本1继续提交",
                        validCandidate("Q-CR-08")));
        assertThat(ok.status()).isEqualTo(JobStatus.INGESTED);
        assertThat(ok.validationPassed()).isTrue();
        assertThat(ok.reviewVersion()).isEqualTo(2);
        assertThat(ok.batchId()).startsWith("batch_");
        assertThat(repository.findReviewsByJobId(reg.job().id())).hasSize(2);
    }

    @Test
    void crIssue10_concurrentSameVersionReviewAfterSqliteIngestCommitStillReturnsVersionConflict() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-CR-10");
        fakeExtractor.onSupplierReturn("SUP-CR10", unitConflictCandidate("Q-CR-10"));

        QuoteRepository.RegisterDocumentResult reg = registerPdf("SUP-CR10", "cr10.pdf", pdf);
        QuoteIngestionWorkflow workflow = startAsync(reg, 604800);
        awaitStatus(workflow, JobStatus.NEEDS_REVIEW);

        QuoteActivitiesImpl realActivities = new QuoteActivitiesImpl(
                blobStore, new PdfQuoteParser(), fakeExtractor, new QuoteValidator(), repository);
        CountDownLatch committedInSqlite = new CountDownLatch(1);
        CountDownLatch allowIngestReturn = new CountDownLatch(1);
        ingestInterceptor = input -> {
            // Commit INGESTED to SQLite first, then pause BEFORE returning to Temporal Workflow
            IngestQuoteResult committed = realActivities.ingestQuote(input);
            committedInSqlite.countDown();
            try {
                allowIngestReturn.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return committed;
        };

        QuoteService quoteService = newQuoteService();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ApiDtos.ReviewResponse> firstCall = pool.submit(() -> quoteService.submitReview(
                    reg.job().id(),
                    new ApiDtos.ReviewRequest(
                            ReviewAction.SUBMIT_CORRECTIONS,
                            "buyer_first",
                            0,
                            "req_cr10_first",
                            "首笔合法修正正在入库返回前",
                            validCandidate("Q-CR-10"))));

            assertThat(committedInSqlite.await(5, TimeUnit.SECONDS)).isTrue();
            // SQLite already shows INGESTED while first HTTP request is still in-flight!
            assertThat(repository.findJobById(reg.job().id()).orElseThrow().status()).isEqualTo(JobStatus.INGESTED);

            // Second concurrent same-version submission MUST return 409 VERSION_CONFLICT (NOT INVALID_JOB_STATE)
            assertThatThrownBy(() -> quoteService.submitReview(
                    reg.job().id(),
                    new ApiDtos.ReviewRequest(
                            ReviewAction.SUBMIT_CORRECTIONS,
                            "buyer_second",
                            0,
                            "req_cr10_second",
                            "并发同版本提交",
                            validCandidate("Q-CR-10"))))
                    .isInstanceOf(ApiDtos.ApiException.class)
                    .satisfies(ex -> {
                        ApiDtos.ApiException apiEx = (ApiDtos.ApiException) ex;
                        assertThat(apiEx.getHttpStatus()).isEqualTo(HttpStatus.CONFLICT);
                        assertThat(apiEx.getErrorCode()).isEqualTo("VERSION_CONFLICT");
                    });

            allowIngestReturn.countDown();
            ApiDtos.ReviewResponse firstResult = firstCall.get(10, TimeUnit.SECONDS);
            assertThat(firstResult.status()).isEqualTo(JobStatus.INGESTED);
            assertThat(firstResult.reviewVersion()).isEqualTo(1);
            assertThat(firstResult.batchId()).startsWith("batch_");
        } finally {
            allowIngestReturn.countDown();
            pool.shutdownNow();
        }
    }

    private QuoteService newQuoteService() {
        ObjectProvider<WorkflowClient> provider = new ObjectProvider<>() {
            @Override
            public WorkflowClient getObject(Object... args) {
                return workflowClient;
            }

            @Override
            public WorkflowClient getIfAvailable() {
                return workflowClient;
            }

            @Override
            public WorkflowClient getIfUnique() {
                return workflowClient;
            }

            @Override
            public WorkflowClient getObject() {
                return workflowClient;
            }
        };
        return new QuoteService(new AppProperties(), blobStore, repository, provider);
    }

    private final class InterceptableQuoteActivities implements QuoteActivities {
        private final QuoteActivities delegate;

        private InterceptableQuoteActivities(QuoteActivities delegate) {
            this.delegate = delegate;
        }

        @Override
        public ParsePdfResult parsePdf(ParsePdfInput input) {
            return delegate.parsePdf(input);
        }

        @Override
        public ExtractQuoteResult extractQuote(ExtractQuoteInput input) {
            return delegate.extractQuote(input);
        }

        @Override
        public ValidateQuoteResult validateQuote(ValidateQuoteInput input) {
            Function<ValidateQuoteInput, ValidateQuoteResult> interceptor = validateInterceptor;
            if (interceptor != null) {
                ValidateQuoteResult override = interceptor.apply(input);
                if (override != null) {
                    return override;
                }
            }
            return delegate.validateQuote(input);
        }

        @Override
        public RecordReviewResult recordReview(RecordReviewInput input) {
            Function<RecordReviewInput, RecordReviewResult> interceptor = recordReviewInterceptor;
            if (interceptor != null) {
                RecordReviewResult override = interceptor.apply(input);
                if (override != null) {
                    return override;
                }
            }
            return delegate.recordReview(input);
        }

        @Override
        public IngestQuoteResult ingestQuote(IngestQuoteInput input) {
            Function<IngestQuoteInput, IngestQuoteResult> interceptor = ingestInterceptor;
            if (interceptor != null) {
                IngestQuoteResult override = interceptor.apply(input);
                if (override != null) {
                    return override;
                }
            }
            return delegate.ingestQuote(input);
        }

        @Override
        public void markTerminalStatus(MarkTerminalStatusInput input) {
            delegate.markTerminalStatus(input);
        }

        @Override
        public SyncReviewStateResult syncReviewState(String jobId) {
            return delegate.syncReviewState(jobId);
        }
    }

    private QuoteRepository.RegisterDocumentResult registerPdf(String supplierId, String filename, byte[] pdf) {
        BlobStore.StoredPdf stored = blobStore.storePdf(pdf);
        return repository.registerDocumentAndJob(
                supplierId, filename, stored.sha256(), stored.sizeBytes(), stored.relativePath());
    }

    private QuoteIngestionWorkflow newWorkflowStub(String workflowId) {
        return workflowClient.newWorkflowStub(
                QuoteIngestionWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(workflowId)
                        .setTaskQueue(TASK_QUEUE)
                        .build());
    }

    private QuoteIngestionWorkflow startAsync(QuoteRepository.RegisterDocumentResult reg, long timeoutSeconds) {
        QuoteIngestionWorkflow workflow = newWorkflowStub(reg.job().workflowId());
        WorkflowClient.start(workflow::processQuote, workflowInput(reg, timeoutSeconds));
        return workflow;
    }

    private static WorkflowInput workflowInput(QuoteRepository.RegisterDocumentResult reg, long timeoutSeconds) {
        return new WorkflowInput(
                reg.job().id(),
                reg.document().id(),
                reg.document().supplierId(),
                reg.document().storagePath(),
                timeoutSeconds);
    }

    private static WorkflowStateSnapshot awaitStatus(QuoteIngestionWorkflow workflow, JobStatus target)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        WorkflowStateSnapshot snapshot = null;
        while (System.nanoTime() < deadline) {
            try {
                snapshot = workflow.getState();
                if (snapshot != null && snapshot.status() == target) {
                    return snapshot;
                }
            } catch (RuntimeException ignored) {
                // Workflow may still be initializing its first workflow task
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Timed out waiting for status " + target + ", last snapshot=" + snapshot);
    }

    private static QuoteCandidate validCandidate(String quoteNo) {
        return candidateWithUnit(quoteNo, "箱");
    }

    private static QuoteCandidate unitConflictCandidate(String quoteNo) {
        return candidateWithUnit(quoteNo, "件");
    }

    private static QuoteCandidate candidateWithUnit(String quoteNo, String unit) {
        QuoteHeader header = new QuoteHeader(quoteNo, "2026-12-01", "CNY");
        QuoteLineItem item = new QuoteLineItem(
                1,
                "SKU-1001",
                "不锈钢阀门 DN50",
                new BigDecimal("10"),
                unit,
                new BigDecimal("80.00"),
                "CNY",
                new BigDecimal("800.00"),
                new EvidenceSpan(1, TestPdfFactory.STANDARD_QUOTE_LINE),
                false,
                null);
        return new QuoteCandidate(header, List.of(item));
    }

    private static QuoteCandidate subtotalMismatchCandidate(
            String quoteNo, boolean override, String overrideReason) {
        QuoteHeader header = new QuoteHeader(quoteNo, "2026-12-01", "CNY");
        QuoteLineItem item = new QuoteLineItem(
                1,
                "SKU-1001",
                "不锈钢阀门 DN50",
                new BigDecimal("10"),
                "箱",
                new BigDecimal("80.00"),
                "CNY",
                new BigDecimal("850.00"),
                new EvidenceSpan(1, TestPdfFactory.BAD_SUBTOTAL_QUOTE_LINE),
                override,
                overrideReason);
        return new QuoteCandidate(header, List.of(item));
    }
}
