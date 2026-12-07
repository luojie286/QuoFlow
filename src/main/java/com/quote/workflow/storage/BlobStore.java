package com.quote.workflow.storage;

import com.fasterxml.jackson.core.type.TypeReference;
import java.nio.file.Path;

public interface BlobStore {

    record StoredPdf(String sha256, long sizeBytes, String relativePath) {}

    StoredPdf storePdf(byte[] pdfBytes);

    Path resolvePath(String relativePath);

    byte[] readBytes(String relativePath);

    String writeArtifactJson(String jobId, String filename, Object value);

    <T> T readArtifactJson(String relativePath, Class<T> type);

    <T> T readArtifactJson(String relativePath, TypeReference<T> typeRef);

    String computeSha256(byte[] bytes);
}
