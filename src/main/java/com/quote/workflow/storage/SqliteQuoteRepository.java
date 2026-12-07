package com.quote.workflow.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.domain.CanonicalUnit;
import com.quote.workflow.domain.JobStatus;
import com.quote.workflow.domain.QuoteCandidate;
import com.quote.workflow.domain.QuoteHeader;
import com.quote.workflow.domain.QuoteLineItem;
import com.quote.workflow.domain.ReviewAction;
import com.quote.workflow.domain.UnitNormalizer;
import com.quote.workflow.domain.ValidationIssue;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Repository;

@Repository
public class SqliteQuoteRepository implements QuoteRepository {

    private static final TypeReference<List<ValidationIssue>> ISSUE_LIST_TYPE = new TypeReference<>() {};

    private final SqliteTransactionRunner txRunner;
    private final ObjectMapper objectMapper;

    public SqliteQuoteRepository(SqliteTransactionRunner txRunner, ObjectMapper objectMapper) {
        this.txRunner = txRunner;
        this.objectMapper = objectMapper;
    }

    @Override
    public RegisterDocumentResult registerDocumentAndJob(
            String supplierId,
            String filename,
            String fileSha256,
            long fileSizeBytes,
            String storagePath) {
        return txRunner.inWriteTransaction(conn -> {
            Optional<DocumentRecord> existingDoc = findDocumentBySupplierAndSha(conn, supplierId, fileSha256);
            if (existingDoc.isPresent()) {
                JobRecord existingJob = findJobByDocumentId(conn, existingDoc.get().id())
                        .orElseThrow(() -> new IllegalStateException(
                                "Inconsistent DB state: document exists without job: " + existingDoc.get().id()));
                return new RegisterDocumentResult(existingDoc.get(), existingJob, true);
            }

            String now = Instant.now().toString();
            String docId = "doc_" + randomHex16();
            String jobId = "job_" + randomHex16();
            String workflowId = "quote-" + jobId;

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO documents (
                        id, supplier_id, filename, file_sha256, file_size_bytes, storage_path, page_count, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, NULL, ?)
                    """)) {
                ps.setString(1, docId);
                ps.setString(2, supplierId);
                ps.setString(3, filename);
                ps.setString(4, fileSha256);
                ps.setLong(5, fileSizeBytes);
                ps.setString(6, storagePath);
                ps.setString(7, now);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO jobs (
                        id, document_id, workflow_id, status, review_version, failure_reason,
                        parsed_artifact_path, candidate_json, issues_json, batch_id, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 0, NULL, NULL, NULL, '[]', NULL, ?, ?)
                    """)) {
                ps.setString(1, jobId);
                ps.setString(2, docId);
                ps.setString(3, workflowId);
                ps.setString(4, JobStatus.PENDING.name());
                ps.setString(5, now);
                ps.setString(6, now);
                ps.executeUpdate();
            }

            DocumentRecord doc = new DocumentRecord(
                    docId, supplierId, filename, fileSha256, fileSizeBytes, storagePath, null, now);
            JobRecord job = new JobRecord(
                    jobId, docId, workflowId, JobStatus.PENDING, 0, null, null, null, List.of(), null, now, now);
            return new RegisterDocumentResult(doc, job, false);
        });
    }

    @Override
    public Optional<JobRecord> findJobById(String jobId) {
        return txRunner.inReadOnly(conn -> findJobByIdInternal(conn, jobId));
    }

    @Override
    public Optional<DocumentRecord> findDocumentById(String documentId) {
        return txRunner.inReadOnly(conn -> findDocumentByIdInternal(conn, documentId));
    }

    @Override
    public Optional<JobDetailRecord> findJobDetail(String jobId) {
        return txRunner.inReadOnly(conn -> {
            Optional<JobRecord> jobOpt = findJobByIdInternal(conn, jobId);
            if (jobOpt.isEmpty()) {
                return Optional.empty();
            }
            JobRecord job = jobOpt.get();
            DocumentRecord doc = findDocumentByIdInternal(conn, job.documentId())
                    .orElseThrow(() -> new IllegalStateException("Document missing for job " + jobId));
            List<ReviewRecord> reviews = findReviewsByJobIdInternal(conn, jobId);
            return Optional.of(new JobDetailRecord(job, doc, reviews));
        });
    }

    @Override
    public void updateJobStatus(String jobId, JobStatus status, String failureReason) {
        txRunner.inWriteTransaction(conn -> {
            String now = Instant.now().toString();
            String sql;
            if (status == JobStatus.PARSING) {
                // Only advance PENDING/PARSING jobs; never regress jobs already past PARSING or terminal
                sql = """
                        UPDATE jobs SET status = ?, failure_reason = ?, updated_at = ?
                        WHERE id = ? AND status IN ('PENDING', 'PARSING')
                        """;
            } else {
                // Never overwrite an already terminal job (INGESTED / REJECTED / EXPIRED)
                sql = """
                        UPDATE jobs SET status = ?, failure_reason = ?, updated_at = ?
                        WHERE id = ? AND status NOT IN ('INGESTED', 'REJECTED', 'EXPIRED')
                        """;
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, status.name());
                setNullableString(ps, 2, failureReason);
                ps.setString(3, now);
                ps.setString(4, jobId);
                ps.executeUpdate();
            }
        });
    }

    @Override
    public void updateParseResult(
            String jobId,
            String documentId,
            int pageCount,
            String parsedArtifactPath,
            JobStatus status,
            String failureReason,
            List<ValidationIssue> issues) {
        txRunner.inWriteTransaction(conn -> {
            String now = Instant.now().toString();
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE documents SET page_count = ? WHERE id = ? AND page_count IS NULL")) {
                ps.setInt(1, pageCount);
                ps.setString(2, documentId);
                ps.executeUpdate();
            }
            // Late/timed-out parsePdf retries must NEVER regress jobs that already moved past PARSING or terminated
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE jobs
                    SET parsed_artifact_path = ?, status = ?, failure_reason = ?, issues_json = ?, updated_at = ?
                    WHERE id = ? AND status IN ('PENDING', 'PARSING')
                    """)) {
                setNullableString(ps, 1, parsedArtifactPath);
                ps.setString(2, status.name());
                setNullableString(ps, 3, failureReason);
                ps.setString(4, toJson(issues == null ? List.of() : issues));
                ps.setString(5, now);
                ps.setString(6, jobId);
                ps.executeUpdate();
            }
        });
    }

    @Override
    public void updateValidationState(
            String jobId,
            JobStatus status,
            QuoteCandidate candidate,
            List<ValidationIssue> issues,
            String failureReason) {
        txRunner.inWriteTransaction(conn -> {
            String now = Instant.now().toString();
            // Initial automated validation must NEVER overwrite terminal jobs or jobs that already received human reviews
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE jobs
                    SET status = ?, candidate_json = ?, issues_json = ?, failure_reason = ?, updated_at = ?
                    WHERE id = ?
                      AND review_version = 0
                      AND status NOT IN ('INGESTED', 'REJECTED', 'EXPIRED')
                    """)) {
                ps.setString(1, status.name());
                setNullableString(ps, 2, candidate == null ? null : toJson(candidate));
                ps.setString(3, toJson(issues == null ? List.of() : issues));
                setNullableString(ps, 4, failureReason);
                ps.setString(5, now);
                ps.setString(6, jobId);
                ps.executeUpdate();
            }
        });
    }

    @Override
    public int recordReview(
            String jobId,
            int expectedReviewVersion,
            String requestId,
            ReviewAction action,
            String reviewer,
            String reason,
            QuoteCandidate beforeCandidate,
            QuoteCandidate afterCandidate,
            boolean validationPassed,
            List<ValidationIssue> issuesAfter) {
        return txRunner.inWriteTransaction(conn -> {
            int nextVersion = expectedReviewVersion + 1;
            String now = Instant.now().toString();

            Optional<JobRecord> currentJobOpt = findJobByIdInternal(conn, jobId);
            boolean jobTerminal = currentJobOpt.map(j -> j.status().isTerminal()).orElse(false);
            int currentVersion = currentJobOpt.map(JobRecord::reviewVersion).orElse(0);

            boolean exists;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT 1 FROM review_records
                    WHERE job_id = ? AND review_version = ? AND request_id = ?
                    """)) {
                ps.setString(1, jobId);
                ps.setInt(2, expectedReviewVersion);
                ps.setString(3, requestId);
                try (ResultSet rs = ps.executeQuery()) {
                    exists = rs.next();
                }
            }

            if (!exists) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        INSERT INTO review_records (
                            job_id, review_version, request_id, action, reviewer, reason,
                            before_candidate_json, after_candidate_json, validation_passed,
                            issues_after_json, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)) {
                    ps.setString(1, jobId);
                    ps.setInt(2, expectedReviewVersion);
                    ps.setString(3, requestId);
                    ps.setString(4, action.name());
                    ps.setString(5, reviewer);
                    ps.setString(6, reason);
                    setNullableString(ps, 7, beforeCandidate == null ? null : toJson(beforeCandidate));
                    setNullableString(ps, 8, afterCandidate == null ? null : toJson(afterCandidate));
                    ps.setInt(9, validationPassed ? 1 : 0);
                    ps.setString(10, toJson(issuesAfter == null ? List.of() : issuesAfter));
                    ps.setString(11, now);
                    ps.executeUpdate();
                }
            }

            // Never overwrite latest job snapshot when replaying an older review or after job reached a terminal state
            if (!jobTerminal && currentVersion < nextVersion) {
                if (afterCandidate != null) {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE jobs
                            SET review_version = ?,
                                candidate_json = ?,
                                issues_json = ?,
                                updated_at = ?
                            WHERE id = ?
                              AND review_version < ?
                              AND status NOT IN ('INGESTED', 'REJECTED', 'EXPIRED')
                            """)) {
                        ps.setInt(1, nextVersion);
                        ps.setString(2, toJson(afterCandidate));
                        ps.setString(3, toJson(issuesAfter == null ? List.of() : issuesAfter));
                        ps.setString(4, now);
                        ps.setString(5, jobId);
                        ps.setInt(6, nextVersion);
                        ps.executeUpdate();
                    }
                } else {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            UPDATE jobs
                            SET review_version = ?,
                                issues_json = ?,
                                updated_at = ?
                            WHERE id = ?
                              AND review_version < ?
                              AND status NOT IN ('INGESTED', 'REJECTED', 'EXPIRED')
                            """)) {
                        ps.setInt(1, nextVersion);
                        ps.setString(2, toJson(issuesAfter == null ? List.of() : issuesAfter));
                        ps.setString(3, now);
                        ps.setString(4, jobId);
                        ps.setInt(5, nextVersion);
                        ps.executeUpdate();
                    }
                }
            }

            return nextVersion;
        });
    }

    @Override
    public IngestResult ingestQuote(
            String jobId,
            String documentId,
            String supplierId,
            QuoteCandidate candidate,
            Runnable afterCommitHook) {
        AtomicBoolean newlyInserted = new AtomicBoolean(false);
        Runnable wrappedAfterCommit = afterCommitHook == null ? null : () -> {
            if (newlyInserted.get()) {
                afterCommitHook.run();
            }
        };

        return txRunner.inWriteTransaction(conn -> {
            String now = Instant.now().toString();
            Optional<String> existingBatchId = findBatchIdBySourceDocumentId(conn, documentId);
            if (existingBatchId.isPresent()) {
                String batchId = existingBatchId.get();
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE jobs
                        SET status = ?, batch_id = ?, failure_reason = NULL, issues_json = '[]', updated_at = ?
                        WHERE id = ?
                        """)) {
                    ps.setString(1, JobStatus.INGESTED.name());
                    ps.setString(2, batchId);
                    ps.setString(3, now);
                    ps.setString(4, jobId);
                    ps.executeUpdate();
                }
                return new IngestResult(batchId, true);
            }

            List<QuoteLineItem> items = candidate == null || candidate.items() == null
                    ? List.of()
                    : candidate.items();
            QuoteHeader header = candidate == null ? null : candidate.header();
            String batchId = "batch_" + randomHex16();

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO quote_batches (
                        id, source_document_id, job_id, supplier_id, quote_number, quote_date,
                        default_currency, item_count, ingested_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                ps.setString(1, batchId);
                ps.setString(2, documentId);
                ps.setString(3, jobId);
                ps.setString(4, supplierId);
                setNullableString(ps, 5, header == null ? null : header.quoteNumber());
                setNullableString(ps, 6, header == null ? null : header.quoteDate());
                setNullableString(ps, 7, header == null ? null : header.defaultCurrency());
                ps.setInt(8, items.size());
                ps.setString(9, now);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO quote_items (
                        batch_id, line_no, sku, item_name, quantity, unit, canonical_unit,
                        unit_price, currency, line_subtotal, evidence_page_no, evidence_quote,
                        override_subtotal_mismatch, override_reason
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                for (QuoteLineItem item : items) {
                    CanonicalUnit canonicalUnit = UnitNormalizer.normalizeUnit(item.unit())
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Unrecognized unit during ingestion: " + item.unit()));
                    ps.setString(1, batchId);
                    ps.setInt(2, item.lineNo());
                    ps.setString(3, item.sku().trim());
                    ps.setString(4, item.itemName().trim());
                    ps.setString(5, item.quantity().toPlainString());
                    ps.setString(6, item.unit().trim());
                    ps.setString(7, canonicalUnit.name());
                    ps.setString(8, item.unitPrice().toPlainString());
                    ps.setString(9, item.currency().trim());
                    setNullableString(ps, 10, item.lineSubtotal() == null ? null : item.lineSubtotal().toPlainString());
                    ps.setInt(11, item.evidence().pageNo());
                    ps.setString(12, item.evidence().quote());
                    ps.setInt(13, item.overrideSubtotalMismatch() ? 1 : 0);
                    setNullableString(ps, 14, item.overrideReason());
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE jobs
                    SET status = ?, batch_id = ?, candidate_json = ?, failure_reason = NULL,
                        issues_json = '[]', updated_at = ?
                    WHERE id = ?
                    """)) {
                ps.setString(1, JobStatus.INGESTED.name());
                ps.setString(2, batchId);
                setNullableString(ps, 3, candidate == null ? null : toJson(candidate));
                ps.setString(4, now);
                ps.setString(5, jobId);
                ps.executeUpdate();
            }

            newlyInserted.set(true);
            return new IngestResult(batchId, false);
        }, wrappedAfterCommit);
    }

    @Override
    public Optional<QuoteBatchRecord> findBatchById(String batchId) {
        return txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, source_document_id, job_id, supplier_id, quote_number, quote_date,
                           default_currency, item_count, ingested_at
                    FROM quote_batches WHERE id = ?
                    """)) {
                ps.setString(1, batchId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    List<QuoteBatchItemRecord> items = findBatchItemsInternal(conn, batchId);
                    return Optional.of(new QuoteBatchRecord(
                            rs.getString("id"),
                            rs.getString("source_document_id"),
                            rs.getString("job_id"),
                            rs.getString("supplier_id"),
                            rs.getString("quote_number"),
                            rs.getString("quote_date"),
                            rs.getString("default_currency"),
                            rs.getInt("item_count"),
                            rs.getString("ingested_at"),
                            items));
                }
            }
        });
    }

    @Override
    public List<ReviewRecord> findReviewsByJobId(String jobId) {
        return txRunner.inReadOnly(conn -> findReviewsByJobIdInternal(conn, jobId));
    }

    @Override
    public long countDocuments() {
        return countTable("documents");
    }

    @Override
    public long countJobs() {
        return countTable("jobs");
    }

    @Override
    public long countBatches() {
        return countTable("quote_batches");
    }

    @Override
    public long countItemsByBatchId(String batchId) {
        return txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM quote_items WHERE batch_id = ?")) {
                ps.setString(1, batchId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
    }

    private long countTable(String tableName) {
        return txRunner.inReadOnly(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + tableName);
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        });
    }

    private Optional<DocumentRecord> findDocumentBySupplierAndSha(
            Connection conn, String supplierId, String sha256) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, supplier_id, filename, file_sha256, file_size_bytes, storage_path, page_count, created_at
                FROM documents WHERE supplier_id = ? AND file_sha256 = ?
                """)) {
            ps.setString(1, supplierId);
            ps.setString(2, sha256);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapDocument(rs)) : Optional.empty();
            }
        }
    }

    private Optional<DocumentRecord> findDocumentByIdInternal(Connection conn, String documentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, supplier_id, filename, file_sha256, file_size_bytes, storage_path, page_count, created_at
                FROM documents WHERE id = ?
                """)) {
            ps.setString(1, documentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapDocument(rs)) : Optional.empty();
            }
        }
    }

    private Optional<JobRecord> findJobByDocumentId(Connection conn, String documentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, document_id, workflow_id, status, review_version, failure_reason,
                       parsed_artifact_path, candidate_json, issues_json, batch_id, created_at, updated_at
                FROM jobs WHERE document_id = ?
                """)) {
            ps.setString(1, documentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapJob(rs)) : Optional.empty();
            }
        }
    }

    private Optional<JobRecord> findJobByIdInternal(Connection conn, String jobId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, document_id, workflow_id, status, review_version, failure_reason,
                       parsed_artifact_path, candidate_json, issues_json, batch_id, created_at, updated_at
                FROM jobs WHERE id = ?
                """)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapJob(rs)) : Optional.empty();
            }
        }
    }

    private Optional<String> findBatchIdBySourceDocumentId(Connection conn, String documentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM quote_batches WHERE source_document_id = ?")) {
            ps.setString(1, documentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString("id")) : Optional.empty();
            }
        }
    }

    private List<QuoteBatchItemRecord> findBatchItemsInternal(Connection conn, String batchId) throws SQLException {
        List<QuoteBatchItemRecord> items = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, batch_id, line_no, sku, item_name, quantity, unit, canonical_unit,
                       unit_price, currency, line_subtotal, evidence_page_no, evidence_quote,
                       override_subtotal_mismatch, override_reason
                FROM quote_items WHERE batch_id = ? ORDER BY line_no ASC
                """)) {
            ps.setString(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String subtotalStr = rs.getString("line_subtotal");
                    items.add(new QuoteBatchItemRecord(
                            rs.getLong("id"),
                            rs.getString("batch_id"),
                            rs.getInt("line_no"),
                            rs.getString("sku"),
                            rs.getString("item_name"),
                            new BigDecimal(rs.getString("quantity")),
                            rs.getString("unit"),
                            CanonicalUnit.valueOf(rs.getString("canonical_unit")),
                            new BigDecimal(rs.getString("unit_price")),
                            rs.getString("currency"),
                            subtotalStr == null ? null : new BigDecimal(subtotalStr),
                            rs.getInt("evidence_page_no"),
                            rs.getString("evidence_quote"),
                            rs.getInt("override_subtotal_mismatch") == 1,
                            rs.getString("override_reason")));
                }
            }
        }
        return items;
    }

    private List<ReviewRecord> findReviewsByJobIdInternal(Connection conn, String jobId) throws SQLException {
        List<ReviewRecord> reviews = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, job_id, review_version, request_id, action, reviewer, reason,
                       before_candidate_json, after_candidate_json, validation_passed,
                       issues_after_json, created_at
                FROM review_records WHERE job_id = ? ORDER BY created_at ASC, id ASC
                """)) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    reviews.add(new ReviewRecord(
                            rs.getLong("id"),
                            rs.getString("job_id"),
                            rs.getInt("review_version"),
                            rs.getString("request_id"),
                            ReviewAction.valueOf(rs.getString("action")),
                            rs.getString("reviewer"),
                            rs.getString("reason"),
                            fromJsonNullable(rs.getString("before_candidate_json"), QuoteCandidate.class),
                            fromJsonNullable(rs.getString("after_candidate_json"), QuoteCandidate.class),
                            rs.getInt("validation_passed") == 1,
                            fromJsonIssues(rs.getString("issues_after_json")),
                            rs.getString("created_at")));
                }
            }
        }
        return reviews;
    }

    private DocumentRecord mapDocument(ResultSet rs) throws SQLException {
        int pageCountRaw = rs.getInt("page_count");
        Integer pageCount = rs.wasNull() ? null : pageCountRaw;
        return new DocumentRecord(
                rs.getString("id"),
                rs.getString("supplier_id"),
                rs.getString("filename"),
                rs.getString("file_sha256"),
                rs.getLong("file_size_bytes"),
                rs.getString("storage_path"),
                pageCount,
                rs.getString("created_at"));
    }

    private JobRecord mapJob(ResultSet rs) throws SQLException {
        return new JobRecord(
                rs.getString("id"),
                rs.getString("document_id"),
                rs.getString("workflow_id"),
                JobStatus.valueOf(rs.getString("status")),
                rs.getInt("review_version"),
                rs.getString("failure_reason"),
                rs.getString("parsed_artifact_path"),
                fromJsonNullable(rs.getString("candidate_json"), QuoteCandidate.class),
                fromJsonIssues(rs.getString("issues_json")),
                rs.getString("batch_id"),
                rs.getString("created_at"),
                rs.getString("updated_at"));
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize JSON for SQLite", e);
        }
    }

    private <T> T fromJsonNullable(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize JSON from SQLite", e);
        }
    }

    private List<ValidationIssue> fromJsonIssues(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, ISSUE_LIST_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize ValidationIssue list from SQLite", e);
        }
    }

    private static String randomHex16() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }
}
