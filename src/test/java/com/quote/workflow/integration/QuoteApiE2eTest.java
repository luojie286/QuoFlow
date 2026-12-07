package com.quote.workflow.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.domain.EvidenceSpan;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.QuoteValidator;
import com.quote.workflow.extraction.FakeQuoteExtractor;
import com.quote.workflow.support.TestPdfFactory;
import com.quote.workflow.temporal.FaultInjector;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * Full-stack Spring Boot MockMvc + Temporal TestWorkflowEnvironment + SQLite WAL E2E API tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class QuoteApiE2eTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("app.data-dir", () -> tempDir.resolve("data").toString());
        registry.add("app.sqlite-path", () -> tempDir.resolve("data/workflow.db").toString());
        registry.add("app.temporal.mode", () -> "test-in-memory");
        registry.add("app.extractor.mode", () -> "fake");
        registry.add("app.max-file-size-bytes", () -> "1048576"); // 1 MB for fast 413 test
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FakeQuoteExtractor fakeExtractor;

    @BeforeEach
    void setUp() {
        FaultInjector.reset();
        fakeExtractor.reset();
    }

    @AfterEach
    void tearDown() {
        FaultInjector.reset();
    }

    @Test
    void healthAndNotFoundEndpointsConformToSpec() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/jobs/job_nonexistent"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("JOB_NOT_FOUND"));

        mockMvc.perform(get("/quotes/batches/batch_nonexistent"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("BATCH_NOT_FOUND"));
    }

    @Test
    void documentUploadValidatesSupplierIdFileTypeAndMaxSize() throws Exception {
        byte[] validPdf = TestPdfFactory.createStandardChineseQuotePdf("Q-VAL-01");

        // Invalid supplier_id -> 400 INVALID_SUPPLIER_ID
        mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "q.pdf", "application/pdf", validPdf))
                        .param("supplier_id", "INVALID SUPPLIER!"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_SUPPLIER_ID"));

        // Non-PDF magic header -> 400 INVALID_FILE_TYPE
        mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile(
                                "file", "fake.pdf", "application/pdf", "NOT A PDF".getBytes(StandardCharsets.UTF_8)))
                        .param("supplier_id", "SUP-VAL-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_FILE_TYPE"));

        // Empty file -> 400 INVALID_FILE_TYPE
        mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "empty.pdf", "application/pdf", new byte[0]))
                        .param("supplier_id", "SUP-VAL-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_FILE_TYPE"));

        // Oversized PDF (> 1 MB configured in test) -> 413 FILE_TOO_LARGE
        byte[] huge = new byte[1048576 + 100];
        System.arraycopy("%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII), 0, huge, 0, 9);
        mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "huge.pdf", "application/pdf", huge))
                        .param("supplier_id", "SUP-VAL-01"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("FILE_TOO_LARGE"));
    }

    @Test
    void uploadDeduplicationAutoIngestAndBatchQuery() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-E2E-01");
        fakeExtractor.onSupplierReturn("SUP-E2E-01", validCandidate("Q-E2E-01"));

        // First upload -> 202 Accepted, deduplicated=false
        MvcResult firstRes = mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "quote_e2e_01.pdf", "application/pdf", pdf))
                        .param("supplier_id", "SUP-E2E-01"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.deduplicated").value(false))
                .andExpect(jsonPath("$.supplier_id").value("SUP-E2E-01"))
                .andExpect(jsonPath("$.job_id").isNotEmpty())
                .andReturn();

        JsonNode firstBody = objectMapper.readTree(firstRes.getResponse().getContentAsString());
        String jobId = firstBody.get("job_id").asText();
        String documentId = firstBody.get("document_id").asText();

        // Duplicate upload -> 200 OK, deduplicated=true, identical job_id & document_id
        mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "quote_e2e_01_dup.pdf", "application/pdf", pdf))
                        .param("supplier_id", "SUP-E2E-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deduplicated").value(true))
                .andExpect(jsonPath("$.job_id").value(jobId))
                .andExpect(jsonPath("$.document_id").value(documentId));

        // Poll GET /jobs/{job_id} until INGESTED
        JsonNode jobDetail = awaitJobStatus(jobId, JobStatus.INGESTED);
        String batchId = jobDetail.get("batch_id").asText();
        assertThat(batchId).startsWith("batch_");
        assertThat(jobDetail.get("issues").isEmpty()).isTrue();

        // Verify GET /quotes/batches/{batch_id} with string BigDecimal formatting and evidence
        mockMvc.perform(get("/quotes/batches/" + batchId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batch_id").value(batchId))
                .andExpect(jsonPath("$.source_document_id").value(documentId))
                .andExpect(jsonPath("$.job_id").value(jobId))
                .andExpect(jsonPath("$.supplier_id").value("SUP-E2E-01"))
                .andExpect(jsonPath("$.item_count").value(1))
                .andExpect(jsonPath("$.items[0].sku").value("SKU-1001"))
                .andExpect(jsonPath("$.items[0].quantity").value("10"))
                .andExpect(jsonPath("$.items[0].unit_price").value("80.00"))
                .andExpect(jsonPath("$.items[0].line_subtotal").value("800.00"))
                .andExpect(jsonPath("$.items[0].canonical_unit").value("BOX"))
                .andExpect(jsonPath("$.items[0].evidence_page_no").value(1))
                .andExpect(jsonPath("$.items[0].evidence_quote").value(TestPdfFactory.STANDARD_QUOTE_LINE));
    }

    @Test
    void humanReviewLifecycleRevalidationOptimisticLockAndAuditHistory() throws Exception {
        byte[] pdf = TestPdfFactory.createStandardChineseQuotePdf("Q-E2E-02");
        fakeExtractor.onSupplierReturn("SUP-E2E-02", candidateWithUnit("Q-E2E-02", "件"));

        MvcResult uploadRes = mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "quote_e2e_02.pdf", "application/pdf", pdf))
                        .param("supplier_id", "SUP-E2E-02"))
                .andExpect(status().isAccepted())
                .andReturn();
        String jobId = objectMapper.readTree(uploadRes.getResponse().getContentAsString()).get("job_id").asText();

        JsonNode needsReview = awaitJobStatus(jobId, JobStatus.NEEDS_REVIEW);
        assertThat(needsReview.get("review_version").asInt()).isEqualTo(0);
        assertThat(needsReview.get("issues").get(0).get("rule_id").asText())
                .isEqualTo(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH);

        // Missing candidate on SUBMIT_CORRECTIONS -> 422 VALIDATION_ERROR
        Map<String, Object> invalidPayload = new LinkedHashMap<>();
        invalidPayload.put("action", "SUBMIT_CORRECTIONS");
        invalidPayload.put("reviewer", "buyer_zhangsan");
        invalidPayload.put("expected_review_version", 0);
        invalidPayload.put("request_id", "req_invalid");
        invalidPayload.put("reason", "缺少明细");
        mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidPayload)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

        // Submit correction that is STILL invalid (unit="包" vs evidence="箱") -> 200 OK, validation_passed=false
        Map<String, Object> badCorrection = new LinkedHashMap<>();
        badCorrection.put("action", "SUBMIT_CORRECTIONS");
        badCorrection.put("reviewer", "buyer_zhangsan");
        badCorrection.put("expected_review_version", 0);
        badCorrection.put("request_id", "req_e2e_bad_1");
        badCorrection.put("reason", "错误修正为包");
        badCorrection.put("candidate", candidateWithUnit("Q-E2E-02", "包"));

        mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(badCorrection)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NEEDS_REVIEW"))
                .andExpect(jsonPath("$.review_version").value(1))
                .andExpect(jsonPath("$.validation_passed").value(false))
                .andExpect(jsonPath("$.batch_id").isEmpty())
                .andExpect(jsonPath("$.issues[0].rule_id").value(QuoteValidator.RULE_V006_EVIDENCE_UNIT_MISMATCH));

        // Submit with stale expected_review_version=0 -> 409 VERSION_CONFLICT
        Map<String, Object> stalePayload = new LinkedHashMap<>();
        stalePayload.put("action", "SUBMIT_CORRECTIONS");
        stalePayload.put("reviewer", "buyer_lisi");
        stalePayload.put("expected_review_version", 0);
        stalePayload.put("request_id", "req_e2e_stale");
        stalePayload.put("reason", "过期版本覆盖尝试");
        stalePayload.put("candidate", validCandidate("Q-E2E-02"));

        mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(stalePayload)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));

        // Submit valid correction at expected_review_version=1 -> 200 OK, INGESTED
        Map<String, Object> validCorrection = new LinkedHashMap<>();
        validCorrection.put("action", "SUBMIT_CORRECTIONS");
        validCorrection.put("reviewer", "buyer_zhangsan");
        validCorrection.put("expected_review_version", 1);
        validCorrection.put("request_id", "req_e2e_ok_2");
        validCorrection.put("reason", "核对原件将单位修正为箱");
        validCorrection.put("candidate", validCandidate("Q-E2E-02"));

        MvcResult okRes = mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(validCorrection)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INGESTED"))
                .andExpect(jsonPath("$.review_version").value(2))
                .andExpect(jsonPath("$.validation_passed").value(true))
                .andExpect(jsonPath("$.batch_id").isNotEmpty())
                .andExpect(jsonPath("$.issues").isEmpty())
                .andReturn();

        String batchId = objectMapper.readTree(okRes.getResponse().getContentAsString()).get("batch_id").asText();

        // Further review after INGESTED -> 409 INVALID_JOB_STATE
        Map<String, Object> afterIngested = new LinkedHashMap<>();
        afterIngested.put("action", "REJECT");
        afterIngested.put("reviewer", "buyer_zhangsan");
        afterIngested.put("expected_review_version", 2);
        afterIngested.put("request_id", "req_e2e_after");
        afterIngested.put("reason", "已入库后尝试驳回");

        mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(afterIngested)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_JOB_STATE"));

        // GET /jobs/{job_id} verifies full audit history (2 reviews)
        mockMvc.perform(get("/jobs/" + jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INGESTED"))
                .andExpect(jsonPath("$.batch_id").value(batchId))
                .andExpect(jsonPath("$.review_version").value(2))
                .andExpect(jsonPath("$.reviews.length()").value(2))
                .andExpect(jsonPath("$.reviews[0].validation_passed").value(false))
                .andExpect(jsonPath("$.reviews[1].validation_passed").value(true));

        // GET /quotes/batches/{batch_id} verifies corrected item persisted
        mockMvc.perform(get("/quotes/batches/" + batchId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].unit").value("箱"))
                .andExpect(jsonPath("$.items[0].canonical_unit").value("BOX"));
    }

    @Test
    void humanRejectEndpointTransitionsToRejectedAndBlocksSubsequentReviews() throws Exception {
        byte[] blankPdf = TestPdfFactory.createScannedBlankPdf("e2e-reject");

        MvcResult uploadRes = mockMvc.perform(multipart("/documents")
                        .file(new MockMultipartFile("file", "scanned.pdf", "application/pdf", blankPdf))
                        .param("supplier_id", "SUP-E2E-03"))
                .andExpect(status().isAccepted())
                .andReturn();
        String jobId = objectMapper.readTree(uploadRes.getResponse().getContentAsString()).get("job_id").asText();

        JsonNode needsReview = awaitJobStatus(jobId, JobStatus.NEEDS_REVIEW);
        assertThat(needsReview.get("issues").get(0).get("rule_id").asText())
                .isEqualTo(QuoteValidator.RULE_V000_NO_TEXT_LAYER);

        Map<String, Object> rejectReq = new LinkedHashMap<>();
        rejectReq.put("action", "REJECT");
        rejectReq.put("reviewer", "buyer_wang");
        rejectReq.put("expected_review_version", 0);
        rejectReq.put("request_id", "req_e2e_reject");
        rejectReq.put("reason", "扫描件无文字层，退回供应商重发电子版");

        mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rejectReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.review_version").value(1))
                .andExpect(jsonPath("$.validation_passed").value(false))
                .andExpect(jsonPath("$.batch_id").isEmpty());

        // Subsequent review returns 409 INVALID_JOB_STATE
        rejectReq.put("expected_review_version", 1);
        rejectReq.put("request_id", "req_e2e_reject_2");
        mockMvc.perform(post("/jobs/" + jobId + "/review")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(rejectReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_JOB_STATE"));
    }

    private JsonNode awaitJobStatus(String jobId, JobStatus expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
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

    private static QuoteCandidate validCandidate(String quoteNo) {
        return candidateWithUnit(quoteNo, "箱");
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
}
