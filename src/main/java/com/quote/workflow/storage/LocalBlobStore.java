package com.quote.workflow.storage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quote.workflow.config.AppProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class LocalBlobStore implements BlobStore {

    private final Path dataDir;
    private final ObjectMapper objectMapper;

    @Autowired
    public LocalBlobStore(AppProperties appProperties, ObjectMapper objectMapper) {
        this(appProperties.resolveDataDir(), objectMapper);
    }

    public LocalBlobStore(Path dataDir, ObjectMapper objectMapper) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.objectMapper = objectMapper;
        try {
            Files.createDirectories(this.dataDir.resolve("uploads"));
            Files.createDirectories(this.dataDir.resolve("artifacts"));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to initialize local blob directories", e);
        }
    }

    @Override
    public StoredPdf storePdf(byte[] pdfBytes) {
        String sha256 = computeSha256(pdfBytes);
        String relativePath = "uploads/" + sha256 + ".pdf";
        Path target = resolvePath(relativePath);
        if (!Files.exists(target)) {
            writeAtomically(target, pdfBytes, true);
        }
        return new StoredPdf(sha256, pdfBytes.length, relativePath);
    }

    @Override
    public Path resolvePath(String relativePath) {
        Path resolved = dataDir.resolve(relativePath).normalize();
        if (!resolved.startsWith(dataDir)) {
            throw new IllegalArgumentException("Path escapes data directory: " + relativePath);
        }
        return resolved;
    }

    @Override
    public byte[] readBytes(String relativePath) {
        try {
            return Files.readAllBytes(resolvePath(relativePath));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read blob: " + relativePath, e);
        }
    }

    @Override
    public String writeArtifactJson(String jobId, String filename, Object value) {
        String relativePath = "artifacts/" + jobId + "/" + filename;
        Path target = resolvePath(relativePath);
        try {
            byte[] jsonBytes = objectMapper.writeValueAsBytes(value);
            writeAtomically(target, jsonBytes, false);
            return relativePath;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to serialize artifact JSON: " + relativePath, e);
        }
    }

    @Override
    public <T> T readArtifactJson(String relativePath, Class<T> type) {
        try {
            return objectMapper.readValue(resolvePath(relativePath).toFile(), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read artifact JSON: " + relativePath, e);
        }
    }

    @Override
    public <T> T readArtifactJson(String relativePath, TypeReference<T> typeRef) {
        try {
            return objectMapper.readValue(resolvePath(relativePath).toFile(), typeRef);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read artifact JSON: " + relativePath, e);
        }
    }

    @Override
    public String computeSha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private void writeAtomically(Path target, byte[] content, boolean immutableContentAddressed) {
        Path parent = target.getParent();
        Path tempFile = null;
        try {
            Files.createDirectories(parent);
            tempFile = parent.resolve(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
            Files.write(tempFile, content);
            try {
                Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (FileAlreadyExistsException e) {
                if (!immutableContentAddressed) {
                    throw e;
                }
            } catch (IOException e) {
                // On Windows, concurrent move onto an already-existing identical content-addressed file can throw AccessDenied
                if (immutableContentAddressed && Files.exists(target)) {
                    return;
                }
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed atomic write to " + target, e);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // Best-effort temp file cleanup
                }
            }
        }
    }
}
