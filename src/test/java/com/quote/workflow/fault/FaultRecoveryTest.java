package com.quote.workflow.fault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.api.GlobalExceptionHandler;
import com.quote.workflow.api.QuoteController;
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
import com.quote.workflow.extraction.FakeQuoteExtractor;
import com.quote.workflow.extraction.TransientExtractionException;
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
import com.quote.workflow.temporal.WorkflowDtos.SyncReviewStateResult;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowInput;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowStateSnapshot;
import io.temporal.activity.Activity;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerOptions;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Milestone 5 fault-injection verification suite covering all 4 mandatory distributed failure modes:
 * 1. LLM transient timeout retry success (attempt 3) & retry exhaustion -> NEEDS_REVIEW -> human recovery.
 * 2. Forced WorkerFactory.shutdownNow() while parked in NEEDS_REVIEW -> new WorkerFactory takeover
 *    without re-running extraction (extractCallCount == 1) + WorkflowReplayer determinism verification.
 * 3. 10-thread concurrent + 1 serial duplicate POST /documents uploads -> strictly 1x 202, 10x 200, 1 batch.
 * 4. Simulated crash immediately after real SQLite COMMIT before Activity return -> Temporal retry hits
 *    UNIQUE(source_document_id) idempotent path and returns identical batchId with zero duplicate items.
 */
class FaultRecoveryTest {

    private static final String TASK_QUEUE = "quote-ingestion-fault-queue";
    private static final String SECOND_QUOTE_LINE =
            "SKU-1002 | 碳钢法兰 DN80 | 5 | 套 | 120.00元/套 | 600.00";

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        FaultInjector.reset();
    }

    @AfterEach
    void tearDown() {
        FaultInjector.reset();
    }

    /**
     * Fault 1 (1A + 1B): LLM transient timeout retries and succeeds on attempt 3;
     * 3 consecutive transient failures exhaust retries without crashing the workflow,
     * routing to NEEDS_REVIEW with EXTRACTION_FAILED_AFTER_RETRIES + V009_EXTRACTION_FAILED,
     * then human manual submission via POST /jobs/{job_id}/review passes validation and ingests.
     */
    @Test
    void testLlmTimeoutRetrySuccessAndExhaustionToReview() throws Exception {
        // --- Sub-case 1A: Transient failures on attempts 1 & 2, succeeds on attempt 3 ---
        try (FaultHarness harness1A = new FaultHarness(tempDir.resolve("fault1a"), true)) {
            byte[] pdf1A = TestPdfFactory.createStandardChineseQuotePdf("Q-FAULT-1A");
            List<Integer> observedAttempts1A = Collections.synchronizedList(new ArrayList<>());

            harness1A.fakeExtractor.onSupplier("SUP-FAULT-1A", (docId, supId, pages, callNo) -> {
                observedAttempts1A.add(Activity.getExecutionContext().getInfo().getAttempt());
                if (callNo <= 2) {
                    throw new TransientExtractionException("LLM read timeout");
                }
                return validSingleLineCandidate("Q-FAULT-1A");
            });

            MvcResult upload1A = harness1A.mockMvc.perform(multipart("/documents")
                            .file(new MockMultipartFile("file", "fault1a.pdf", "application/pdf", pdf1A))
                            .param("supplier_id", "SUP-FAULT-1A"))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.deduplicated").value(false))
                    .andReturn();

            JsonNode uploadBody1A = harness1A.objectMapper.readTree(upload1A.getResponse().getContentAsString());
            String jobId1A = uploadBody1A.get("job_id").asText();
            String docId1A = uploadBody1A.get("document_id").asText();

            JsonNode ingested1A = harness1A.awaitJobStatus(jobId1A, JobStatus.INGESTED, 15);
            String batchId1A = ingested1A.get("batch_id").asText();

            assertThat(observedAttempts1A).containsExactly(1, 2, 3);
            assertThat(harness1A.fakeExtractor.getCallCountForDocument(docId1A)).isEqualTo(3);
            assertThat(batchId1A).startsWith("batch_");
            assertThat(harness1A.repository.countBatches()).isEqualTo(1);
            assertThat(harness1A.repository.countItemsByBatchId(batchId1A)).isEqualTo(1);

            QuoteRepository.QuoteBatchRecord batch1A = harness1A.repository.findBatchById(batchId1A).orElseThrow();
            assertThat(batch1A.items().getFirst().unitPrice()).isEqualByComparingTo("80.00");
            assertThat(batch1A.items().getFirst().lineSubtotal()).isEqualByComparingTo("800.00");
        }

        // --- Sub-case 1B: 3 consecutive transient failures -> NEEDS_REVIEW -> human correction -> INGESTED ---
        try (FaultHarness harness1B = new FaultHarness(tempDir.resolve("fault1b"), true)) {
            byte[] pdf1B = TestPdfFactory.createStandardChineseQuotePdf("Q-FAULT-1B");
            List<Integer> observedAttempts1B = Collections.synchronizedList(new ArrayList<>());

            harness1B.fakeExtractor.onSupplier("SUP-FAULT-1B", (docId, supId, pages, callNo) -> {
                observedAttempts1B.add(Activity.getExecutionContext().getInfo().getAttempt());
                throw new TransientExtractionException("LLM read timeout");
            });

            MvcResult upload1B = harness1B.mockMvc.perform(multipart("/documents")
                            .file(new MockMultipartFile("file", "fault1b.pdf", "application/pdf", pdf1B))
                            .param("supplier_id", "SUP-FAULT-1B"))
                    .andExpect(status().isAccepted())
                    .andReturn();

            JsonNode uploadBody1B = harness1B.objectMapper.readTree(upload1B.getResponse().getContentAsString());
            String jobId1B = uploadBody1B.get("job_id").asText();
            String docId1B = uploadBody1B.get("document_id").asText();

            JsonNode needsReview = harness1B.awaitJobStatus(jobId1B, JobStatus.NEEDS_REVIEW, 15);
            assertThat(observedAttempts1B).containsExactly(1, 2, 3);
            assertThat(harness1B.fakeExtractor.getCallCountForDocument(docId1B)).isEqualTo(3);
            assertThat(needsReview.get("failure_reason").asText()).isEqualTo("EXTRACTION_FAILED_AFTER_RETRIES");
            assertThat(needsReview.get("issues")).isNotEmpty();
            assertThat(needsReview.get("issues").get(0).get("rule_id").asText())
                    .isEqualTo(QuoteValidator.RULE_V009_EXTRACTION_FAILED);
            assertThat(harness1B.repository.countBatches()).isZero();

            // Human manually enters valid line items via POST /jobs/{job_id}/review
            Map<String, Object> manualSubmission = new LinkedHashMap<>();
            manualSubmission.put("action", "SUBMIT_CORRECTIONS");
            manualSubmission.put("reviewer", "buyer_ops_01");
            manualSubmission.put("expected_review_version", needsReview.get("review_version").asInt());
            manualSubmission.put("request_id", "req_fault1b_manual_1");
            manualSubmission.put("reason", "模型超时重试耗尽后，人工对照原件补录明细");
            manualSubmission.put("candidate", validSingleLineCandidate("Q-FAULT-1B"));

            MvcResult reviewRes = harness1B.mockMvc.perform(post("/jobs/" + jobId1B + "/review")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(harness1B.objectMapper.writeValueAsString(manualSubmission)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("INGESTED"))
                    .andExpect(jsonPath("$.validation_passed").value(true))
                    .andExpect(jsonPath("$.review_version").value(1))
                    .andExpect(jsonPath("$.batch_id").isNotEmpty())
                    .andExpect(jsonPath("$.issues").isEmpty())
                    .andReturn();

            String batchId1B = harness1B.objectMapper.readTree(reviewRes.getResponse().getContentAsString())
                    .get("batch_id").asText();
            assertThat(batchId1B).startsWith("batch_");
            assertThat(harness1B.repository.countBatches()).isEqualTo(1);
            assertThat(harness1B.repository.countItemsByBatchId(batchId1B)).isEqualTo(1);
            assertThat(harness1B.repository.findReviewsByJobId(jobId1B)).hasSize(1);
            assertThat(harness1B.repository.findReviewsByJobId(jobId1B).getFirst().validationPassed()).isTrue();
        }
    }

    /**
     * Fault 2: Force-terminate WorkerFactory A while Workflow is parked in NEEDS_REVIEW,
     * launch brand-new WorkerFactory B against the same Temporal Event History and SQLite DB,
     * submit human correction, assert extractCallCount == 1 (never re-executed),
     * and verify complete WorkflowExecutionHistory with WorkflowReplayer for zero NonDeterministicException.
     */
    @Test
    void testWorkerRestartDuringReviewWithDeterministicReplay() throws Exception {
        try (FaultHarness harness = new FaultHarness(tempDir.resolve("fault2"), false)) {
            byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FAULT-2");
            AtomicInteger parseCallCount = new AtomicInteger(0);
            AtomicInteger extractCallCount = new AtomicInteger(0);

            harness.fakeExtractor.onSupplier("SUP-FAULT-2", (docId, supId, pages, attempt) -> {
                extractCallCount.incrementAndGet();
                return unitConflictCandidate("Q-FAULT-2");
            });

            QuoteActivitiesImpl delegateActivities = harness.createActivities();
            CountingQuoteActivities activitiesA =
                    new CountingQuoteActivities(delegateActivities, parseCallCount, new AtomicInteger(0));

            // Step 1: Start Worker A on dedicated WorkerFactory A.
            // Note: Temporal's in-memory TestWorkflowService does not time out abandoned sticky queues after a crash,
            // so we set stickyQueueScheduleToStartTimeout=Duration.ZERO on Worker A (which omits StickyAttributes on
            // RespondWorkflowTaskCompleted) so Worker B receives the full Event History on the shared task queue
            // immediately after WorkerFactory A is forcefully terminated.
            WorkerFactory workerFactoryA = WorkerFactory.newInstance(harness.workflowClient);
            Worker workerA = workerFactoryA.newWorker(
                    TASK_QUEUE,
                    WorkerOptions.newBuilder()
                            .setStickyQueueScheduleToStartTimeout(Duration.ZERO)
                            .build());
            workerA.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
            workerA.registerActivitiesImplementations(activitiesA);
            workerFactoryA.start();

            WorkerFactory workerFactoryB = null;
            TestWorkflowEnvironment replayEnv = null;
            try {
                // Step 2: Upload quote triggering V006_EVIDENCE_UNIT_MISMATCH and wait until parked in NEEDS_REVIEW
                MvcResult uploadRes = harness.mockMvc.perform(multipart("/documents")
                                .file(new MockMultipartFile("file", "fault2.pdf", "application/pdf", pdf))
                                .param("supplier_id", "SUP-FAULT-2"))
                        .andExpect(status().isAccepted())
                        .andReturn();
                String jobId = harness.objectMapper.readTree(uploadRes.getResponse().getContentAsString())
                        .get("job_id").asText();
                String workflowId = "quote-" + jobId;

                JsonNode needsReview = harness.awaitJobStatus(jobId, JobStatus.NEEDS_REVIEW, 10);
                QuoteIngestionWorkflow typedStub = harness.workflowClient.newWorkflowStub(
                        QuoteIngestionWorkflow.class, workflowId);
                awaitWorkflowStatus(typedStub, JobStatus.NEEDS_REVIEW, 10);

                assertThat(needsReview.get("issues").get(0).get("rule_id").asText())
                        .isEqualTo(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);
                assertThat(parseCallCount.get()).isEqualTo(1);
                assertThat(extractCallCount.get()).isEqualTo(1);
                assertThat(harness.repository.countBatches()).isZero();

                // Step 3: Force-terminate Worker A (destroys Worker A completely)
                workerFactoryA.shutdownNow();
                workerFactoryA.awaitTermination(10, TimeUnit.SECONDS);

                // Step 4: Spin up completely new WorkerFactory B + Worker B on same WorkflowClient & SQLite DB
                CountingQuoteActivities activitiesB =
                        new CountingQuoteActivities(harness.createActivities(), parseCallCount, new AtomicInteger(0));
                workerFactoryB = WorkerFactory.newInstance(harness.workflowClient);
                Worker workerB = workerFactoryB.newWorker(TASK_QUEUE);
                workerB.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
                workerB.registerActivitiesImplementations(activitiesB);
                workerFactoryB.start();

                // Step 5: Submit human correction ("件" -> "箱") via HTTP API; Worker B replays & handles Update
                Map<String, Object> fixReq = new LinkedHashMap<>();
                fixReq.put("action", "SUBMIT_CORRECTIONS");
                fixReq.put("reviewer", "buyer_replay_check");
                fixReq.put("expected_review_version", needsReview.get("review_version").asInt());
                fixReq.put("request_id", "req_fault2_fix");
                fixReq.put("reason", "Worker 重启接管后修正单位为箱");
                fixReq.put("candidate", validSingleLineCandidate("Q-FAULT-2"));

                MvcResult reviewRes = harness.mockMvc.perform(post("/jobs/" + jobId + "/review")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(harness.objectMapper.writeValueAsString(fixReq)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.status").value("INGESTED"))
                        .andExpect(jsonPath("$.validation_passed").value(true))
                        .andExpect(jsonPath("$.batch_id").isNotEmpty())
                        .andExpect(jsonPath("$.issues").isEmpty())
                        .andReturn();

                String batchId = harness.objectMapper.readTree(reviewRes.getResponse().getContentAsString())
                        .get("batch_id").asText();

                // Wait for workflow execution to reach terminal completion before exporting history
                WorkflowStub untypedStub = harness.workflowClient.newUntypedWorkflowStub(workflowId);
                WorkflowResult finalResult = untypedStub.getResult(10, TimeUnit.SECONDS, WorkflowResult.class);
                assertThat(finalResult.finalStatus()).isEqualTo(JobStatus.INGESTED);
                assertThat(finalResult.batchId()).isEqualTo(batchId);

                // Assert parsePdf and extractQuote were NEVER re-run during Worker B replay
                assertThat(parseCallCount.get()).isEqualTo(1);
                assertThat(extractCallCount.get()).isEqualTo(1);
                assertThat(harness.repository.countBatches()).isEqualTo(1);

                QuoteRepository.QuoteBatchRecord batch = harness.repository.findBatchById(batchId).orElseThrow();
                assertThat(batch.items()).hasSize(1);
                assertThat(batch.items().getFirst().unit()).isEqualTo("箱");
                assertThat(batch.items().getFirst().canonicalUnit()).isEqualTo(CanonicalUnit.BOX);

                // Step 6: Export full WorkflowExecutionHistory and verify determinism with WorkflowReplayer
                WorkflowExecutionHistory history = harness.workflowClient.fetchHistory(workflowId);
                assertThat(history.getEvents()).isNotEmpty();

                replayEnv = TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder()
                        .setWorkflowClientOptions(WorkflowClientOptions.newBuilder()
                                .setDataConverter(TemporalConfig.createDataConverter())
                                .build())
                        .build());
                Worker replayWorker = replayEnv.newWorker(TASK_QUEUE + "-replay");
                replayWorker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
                WorkflowReplayer.replayWorkflowExecution(history, replayWorker);
            } finally {
                if (!workerFactoryA.isTerminated()) {
                    workerFactoryA.shutdownNow();
                    workerFactoryA.awaitTermination(5, TimeUnit.SECONDS);
                }
                if (workerFactoryB != null) {
                    workerFactoryB.shutdownNow();
                    workerFactoryB.awaitTermination(5, TimeUnit.SECONDS);
                }
                if (replayEnv != null) {
                    replayEnv.close();
                }
            }
        }
    }

    /**
     * Fault 3: 10 concurrent threads + 1 serial duplicate upload for identical (supplier_id, file_sha256).
     * Strictly 1 HTTP 202 (deduplicated=false), 10 HTTP 200 (deduplicated=true), identical job_id & document_id,
     * and exactly 1 row each in documents, jobs, and quote_batches.
     */
    @Test
    void testConcurrentAndSerialDuplicateUploads() throws Exception {
        try (FaultHarness harness = new FaultHarness(tempDir.resolve("fault3"), true)) {
            byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-FAULT-3");
            harness.fakeExtractor.onSupplierReturn("SUP-FAULT-3", validSingleLineCandidate("Q-FAULT-3"));

            int concurrentThreads = 10;
            ExecutorService executor = Executors.newFixedThreadPool(concurrentThreads);
            CountDownLatch readyLatch = new CountDownLatch(concurrentThreads);
            CountDownLatch startLatch = new CountDownLatch(1);
            List<Future<UploadOutcome>> futures = new ArrayList<>();

            try {
                for (int i = 0; i < concurrentThreads; i++) {
                    final int idx = i;
                    futures.add(executor.submit(() -> {
                        readyLatch.countDown();
                        if (!startLatch.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Start latch timed out");
                        }
                        MvcResult res = harness.mockMvc.perform(multipart("/documents")
                                        .file(new MockMultipartFile(
                                                "file", "dup_" + idx + ".pdf", "application/pdf", pdf))
                                        .param("supplier_id", "SUP-FAULT-3"))
                                .andReturn();
                        int httpStatus = res.getResponse().getStatus();
                        JsonNode body = harness.objectMapper.readTree(res.getResponse().getContentAsString());
                        return new UploadOutcome(
                                httpStatus,
                                body.get("job_id").asText(),
                                body.get("document_id").asText(),
                                body.get("deduplicated").asBoolean(),
                                body.get("status").asText());
                    }));
                }

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                List<UploadOutcome> allOutcomes = new ArrayList<>(concurrentThreads + 1);
                for (Future<UploadOutcome> future : futures) {
                    allOutcomes.add(future.get(15, TimeUnit.SECONDS));
                }

                // Wait until the single workflow completes ingestion
                String jobId = allOutcomes.getFirst().jobId();
                harness.awaitJobStatus(jobId, JobStatus.INGESTED, 15);

                // 11th serial duplicate upload after workflow completion
                MvcResult serialRes = harness.mockMvc.perform(multipart("/documents")
                                .file(new MockMultipartFile("file", "dup_serial_11.pdf", "application/pdf", pdf))
                                .param("supplier_id", "SUP-FAULT-3"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.deduplicated").value(true))
                        .andExpect(jsonPath("$.status").value("INGESTED"))
                        .andReturn();
                JsonNode serialBody = harness.objectMapper.readTree(serialRes.getResponse().getContentAsString());
                allOutcomes.add(new UploadOutcome(
                        serialRes.getResponse().getStatus(),
                        serialBody.get("job_id").asText(),
                        serialBody.get("document_id").asText(),
                        serialBody.get("deduplicated").asBoolean(),
                        serialBody.get("status").asText()));

                assertThat(allOutcomes).hasSize(11);

                Set<String> uniqueJobIds = allOutcomes.stream()
                        .map(UploadOutcome::jobId)
                        .collect(Collectors.toSet());
                Set<String> uniqueDocIds = allOutcomes.stream()
                        .map(UploadOutcome::documentId)
                        .collect(Collectors.toSet());
                assertThat(uniqueJobIds).hasSize(1);
                assertThat(uniqueDocIds).hasSize(1);

                long count202 = allOutcomes.stream().filter(o -> o.httpStatus() == 202).count();
                long count200 = allOutcomes.stream().filter(o -> o.httpStatus() == 200).count();
                long countFresh = allOutcomes.stream().filter(o -> !o.deduplicated()).count();
                long countDedup = allOutcomes.stream().filter(UploadOutcome::deduplicated).count();

                assertThat(count202).isEqualTo(1);
                assertThat(count200).isEqualTo(10);
                assertThat(countFresh).isEqualTo(1);
                assertThat(countDedup).isEqualTo(10);

                // Verify SQLite has strictly 1 document, 1 job, 1 batch, and extractor ran once
                assertThat(harness.repository.countDocuments()).isEqualTo(1);
                assertThat(harness.repository.countJobs()).isEqualTo(1);
                assertThat(harness.repository.countBatches()).isEqualTo(1);
                assertThat(harness.fakeExtractor.getTotalCallCount()).isEqualTo(1);
            } finally {
                executor.shutdownNow();
                executor.awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * Fault 4: Real SQLite COMMIT completes inside ingestQuote, then FaultInjector throws before Activity returns.
     * Temporal automatically retries ingestQuote; retry hits UNIQUE(source_document_id) idempotent path,
     * returns the exact same batchId with zero duplicate rows in quote_batches or quote_items.
     */
    @Test
    void testCrashAfterSqliteCommitBeforeActivityReturn() throws Exception {
        try (FaultHarness harness = new FaultHarness(tempDir.resolve("fault4"), false)) {
            byte[] twoLinePdf = TestPdfFactory.createTableQuotePdf(
                    "供应商报价单 Q-FAULT-4",
                    new String[] {"物料编码", "品名规格", "数量", "单位", "单价", "小计"},
                    List.of(
                            new String[] {"SKU-1001", "不锈钢阀门 DN50", "10", "箱", "80.00元/箱", "800.00"},
                            new String[] {"SKU-1002", "碳钢法兰 DN80", "5", "套", "120.00元/套", "600.00"}));

            QuoteCandidate twoLineCandidate = validTwoLineCandidate("Q-FAULT-4");
            harness.fakeExtractor.onSupplierReturn("SUP-FAULT-4", twoLineCandidate);

            BlobStore.StoredPdf stored = harness.blobStore.storePdf(twoLinePdf);
            QuoteRepository.RegisterDocumentResult reg = harness.repository.registerDocumentAndJob(
                    "SUP-FAULT-4", "fault4.pdf", stored.sha256(), stored.sizeBytes(), stored.relativePath());
            String jobId = reg.job().id();

            // Arm deterministic post-commit crash hook for this exact jobId
            FaultInjector.armCrashAfterIngestCommitOnce(jobId);

            AtomicInteger ingestAttemptCount = new AtomicInteger(0);
            AtomicReference<String> batchIdCommittedOnAttempt1 = new AtomicReference<>();
            List<IngestQuoteResult> successfulIngestResults = Collections.synchronizedList(new ArrayList<>());

            QuoteActivitiesImpl delegate = harness.createActivities();
            QuoteActivities spyingActivities = new IngestSpyingQuoteActivities(
                    delegate,
                    harness.repository,
                    ingestAttemptCount,
                    batchIdCommittedOnAttempt1,
                    successfulIngestResults);

            WorkerFactory workerFactory = WorkerFactory.newInstance(harness.workflowClient);
            Worker worker = workerFactory.newWorker(TASK_QUEUE);
            worker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
            worker.registerActivitiesImplementations(spyingActivities);
            workerFactory.start();

            try {
                QuoteIngestionWorkflow workflow = harness.workflowClient.newWorkflowStub(
                        QuoteIngestionWorkflow.class,
                        WorkflowOptions.newBuilder()
                                .setWorkflowId(reg.job().workflowId())
                                .setTaskQueue(TASK_QUEUE)
                                .build());

                WorkflowClient.start(
                        workflow::processQuote,
                        new WorkflowInput(
                                jobId,
                                reg.document().id(),
                                reg.document().supplierId(),
                                reg.document().storagePath(),
                                604800L));

                WorkflowResult finalResult = WorkflowStub.fromTyped(workflow)
                        .getResult(15, TimeUnit.SECONDS, WorkflowResult.class);

                // Attempt 1 committed to SQLite and crashed via FaultInjector
                assertThat(FaultInjector.getCrashTriggeredCount()).isEqualTo(1);
                assertThat(ingestAttemptCount.get()).isEqualTo(2);
                assertThat(batchIdCommittedOnAttempt1.get()).isNotNull().startsWith("batch_");

                // Attempt 2 hit the UNIQUE(source_document_id) idempotent path and returned the same batchId
                assertThat(successfulIngestResults).hasSize(1);
                IngestQuoteResult retryResult = successfulIngestResults.getFirst();
                assertThat(retryResult.alreadyExisted()).isTrue();
                assertThat(retryResult.batchId()).isEqualTo(batchIdCommittedOnAttempt1.get());

                // Final workflow state & SQLite integrity
                assertThat(finalResult.finalStatus()).isEqualTo(JobStatus.INGESTED);
                assertThat(finalResult.batchId()).isEqualTo(batchIdCommittedOnAttempt1.get());
                assertThat(harness.repository.countBatches()).isEqualTo(1);
                assertThat(harness.repository.countItemsByBatchId(finalResult.batchId())).isEqualTo(2);

                QuoteRepository.JobRecord job = harness.repository.findJobById(jobId).orElseThrow();
                assertThat(job.status()).isEqualTo(JobStatus.INGESTED);
                assertThat(job.batchId()).isEqualTo(finalResult.batchId());

                QuoteRepository.QuoteBatchRecord batch =
                        harness.repository.findBatchById(finalResult.batchId()).orElseThrow();
                assertThat(batch.itemCount()).isEqualTo(2);
                assertThat(batch.items()).hasSize(2);
                assertThat(batch.items().get(0).sku()).isEqualTo("SKU-1001");
                assertThat(batch.items().get(0).lineSubtotal()).isEqualByComparingTo("800.00");
                assertThat(batch.items().get(1).sku()).isEqualTo("SKU-1002");
                assertThat(batch.items().get(1).lineSubtotal()).isEqualByComparingTo("600.00");
            } finally {
                workerFactory.shutdownNow();
                workerFactory.awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void awaitWorkflowStatus(
            QuoteIngestionWorkflow workflow, JobStatus target, int timeoutSeconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        WorkflowStateSnapshot last = null;
        while (System.nanoTime() < deadline) {
            try {
                last = workflow.getState();
                if (last != null && last.status() == target) {
                    return;
                }
            } catch (RuntimeException ignored) {
                // Workflow may still be processing the preceding workflow task
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Timed out waiting for workflow status " + target + ", last=" + last);
    }

    private static QuoteCandidate validSingleLineCandidate(String quoteNo) {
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

    private static QuoteCandidate validTwoLineCandidate(String quoteNo) {
        QuoteHeader header = new QuoteHeader(quoteNo, "2026-12-01", "CNY");
        QuoteLineItem item1 = new QuoteLineItem(
                1,
                "SKU-1001",
                "不锈钢阀门 DN50",
                new BigDecimal("10"),
                "箱",
                new BigDecimal("80.00"),
                "CNY",
                new BigDecimal("800.00"),
                new EvidenceSpan(1, TestPdfFactory.STANDARD_QUOTE_LINE),
                false,
                null);
        QuoteLineItem item2 = new QuoteLineItem(
                2,
                "SKU-1002",
                "碳钢法兰 DN80",
                new BigDecimal("5"),
                "套",
                new BigDecimal("120.00"),
                "CNY",
                new BigDecimal("600.00"),
                new EvidenceSpan(1, SECOND_QUOTE_LINE),
                false,
                null);
        return new QuoteCandidate(header, List.of(item1, item2));
    }

    private record UploadOutcome(
            int httpStatus, String jobId, String documentId, boolean deduplicated, String status) {}

    /**
     * Isolated per-test harness wiring real SQLite WAL, LocalBlobStore, PDFBox 3, QuoteValidator,
     * Temporal TestWorkflowEnvironment, QuoteService, QuoteController, and standalone MockMvc.
     */
    private static final class FaultHarness implements AutoCloseable {
        final ObjectMapper objectMapper;
        final SqliteQuoteRepository repository;
        final LocalBlobStore blobStore;
        final FakeQuoteExtractor fakeExtractor;
        final TestWorkflowEnvironment testEnv;
        final WorkflowClient workflowClient;
        final MockMvc mockMvc;

        FaultHarness(Path rootDir, boolean startDefaultWorker) {
            this.objectMapper = JacksonConfig.createObjectMapper();
            Path dbPath = rootDir.resolve("workflow.db");
            Path dataDir = rootDir.resolve("data");

            DataSource dataSource = SqliteConfig.createSqliteDataSource(dbPath);
            SqliteTransactionRunner txRunner = new SqliteTransactionRunner(dataSource);
            txRunner.initializeSchema();
            this.repository = new SqliteQuoteRepository(txRunner, objectMapper);
            this.blobStore = new LocalBlobStore(dataDir, objectMapper);
            this.fakeExtractor = new FakeQuoteExtractor();

            this.testEnv = TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder()
                    .setWorkflowClientOptions(WorkflowClientOptions.newBuilder()
                            .setDataConverter(TemporalConfig.createDataConverter())
                            .build())
                    .build());
            this.workflowClient = testEnv.getWorkflowClient();

            if (startDefaultWorker) {
                Worker worker = testEnv.newWorker(TASK_QUEUE);
                worker.registerWorkflowImplementationTypes(QuoteIngestionWorkflowImpl.class);
                worker.registerActivitiesImplementations(createActivities());
                testEnv.start();
            }

            AppProperties props = new AppProperties();
            props.setDataDir(dataDir.toString());
            props.setSqlitePath(dbPath.toString());
            props.getTemporal().setTaskQueue(TASK_QUEUE);
            props.getWorkflow().setReviewTimeoutSeconds(604800L);

            ObjectProvider<WorkflowClient> clientProvider = new ObjectProvider<>() {
                @Override
                public WorkflowClient getObject() {
                    return workflowClient;
                }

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
            };
            QuoteService quoteService = new QuoteService(props, blobStore, repository, clientProvider);

            this.mockMvc = MockMvcBuilders.standaloneSetup(new QuoteController(quoteService))
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                    .build();
        }

        QuoteActivitiesImpl createActivities() {
            return new QuoteActivitiesImpl(
                    blobStore, new PdfQuoteParser(), fakeExtractor, new QuoteValidator(), repository);
        }

        JsonNode awaitJobStatus(String jobId, JobStatus expectedStatus, int timeoutSeconds) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            JsonNode lastBody = null;
            while (System.nanoTime() < deadline) {
                MvcResult res = mockMvc.perform(get("/jobs/" + jobId))
                        .andExpect(status().isOk())
                        .andReturn();
                lastBody = objectMapper.readTree(res.getResponse().getContentAsString());
                if (expectedStatus.name().equals(lastBody.get("status").asText())) {
                    return lastBody;
                }
                Thread.sleep(30);
            }
            throw new AssertionError("Timed out waiting for job " + jobId + " to reach "
                    + expectedStatus + ", last body=" + lastBody);
        }

        @Override
        public void close() {
            testEnv.close();
        }
    }

    private static final class CountingQuoteActivities implements QuoteActivities {
        private final QuoteActivities delegate;
        private final AtomicInteger parseCount;
        private final AtomicInteger ingestCount;

        CountingQuoteActivities(
                QuoteActivities delegate, AtomicInteger parseCount, AtomicInteger ingestCount) {
            this.delegate = delegate;
            this.parseCount = parseCount;
            this.ingestCount = ingestCount;
        }

        @Override
        public ParsePdfResult parsePdf(ParsePdfInput input) {
            parseCount.incrementAndGet();
            return delegate.parsePdf(input);
        }

        @Override
        public ExtractQuoteResult extractQuote(ExtractQuoteInput input) {
            return delegate.extractQuote(input);
        }

        @Override
        public ValidateQuoteResult validateQuote(ValidateQuoteInput input) {
            return delegate.validateQuote(input);
        }

        @Override
        public RecordReviewResult recordReview(RecordReviewInput input) {
            return delegate.recordReview(input);
        }

        @Override
        public IngestQuoteResult ingestQuote(IngestQuoteInput input) {
            ingestCount.incrementAndGet();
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

    private static final class IngestSpyingQuoteActivities implements QuoteActivities {
        private final QuoteActivities delegate;
        private final QuoteRepository repository;
        private final AtomicInteger ingestAttemptCount;
        private final AtomicReference<String> batchIdCommittedOnAttempt1;
        private final List<IngestQuoteResult> successfulIngestResults;

        IngestSpyingQuoteActivities(
                QuoteActivities delegate,
                QuoteRepository repository,
                AtomicInteger ingestAttemptCount,
                AtomicReference<String> batchIdCommittedOnAttempt1,
                List<IngestQuoteResult> successfulIngestResults) {
            this.delegate = delegate;
            this.repository = repository;
            this.ingestAttemptCount = ingestAttemptCount;
            this.batchIdCommittedOnAttempt1 = batchIdCommittedOnAttempt1;
            this.successfulIngestResults = successfulIngestResults;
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
            return delegate.validateQuote(input);
        }

        @Override
        public RecordReviewResult recordReview(RecordReviewInput input) {
            return delegate.recordReview(input);
        }

        @Override
        public IngestQuoteResult ingestQuote(IngestQuoteInput input) {
            int callNo = ingestAttemptCount.incrementAndGet();
            try {
                IngestQuoteResult result = delegate.ingestQuote(input);
                successfulIngestResults.add(result);
                return result;
            } catch (RuntimeException ex) {
                if (callNo == 1) {
                    // Verify real SQLite COMMIT already persisted the batch before the crash exception
                    repository.findJobById(input.jobId())
                            .map(QuoteRepository.JobRecord::batchId)
                            .ifPresent(batchIdCommittedOnAttempt1::set);
                }
                throw ex;
            }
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
}
