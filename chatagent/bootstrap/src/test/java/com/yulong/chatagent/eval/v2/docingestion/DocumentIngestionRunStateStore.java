package com.yulong.chatagent.eval.v2.docingestion;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Durable, eval-local state for resuming the expensive document-ingestion evaluation. */
final class DocumentIngestionRunStateStore {

    static final int SCHEMA_VERSION = 1;
    static final String STATE_FILENAME = "run-state.json";

    private final Path stateFile;
    private final ObjectMapper objectMapper;

    DocumentIngestionRunStateStore(Path artifactsDir, ObjectMapper objectMapper) {
        this.stateFile = artifactsDir.resolve(STATE_FILENAME);
        this.objectMapper = objectMapper;
    }

    Optional<RunState> load(String expectedRunId) throws IOException {
        if (!Files.isRegularFile(stateFile)) {
            return Optional.empty();
        }
        RunState state = objectMapper.readValue(stateFile.toFile(), RunState.class);
        if (state.schemaVersion() != SCHEMA_VERSION) {
            throw new IOException("Unsupported document-ingestion run-state schema: " + state.schemaVersion());
        }
        if (!expectedRunId.equals(state.runId())) {
            throw new IOException("Run-state belongs to a different runId");
        }
        return Optional.of(state);
    }

    Optional<RunState> load(String expectedRunId, String expectedEvaluationIdentity) throws IOException {
        Optional<RunState> stored = load(expectedRunId);
        if (stored.isPresent() && !expectedEvaluationIdentity.equals(stored.orElseThrow().evaluationIdentity())) {
            throw new IOException("Run-state belongs to a different evaluation identity");
        }
        return stored;
    }

    RunState create(String runId, String knowledgeBaseId, String evaluationIdentity) throws IOException {
        RunState state = new RunState(SCHEMA_VERSION, runId, knowledgeBaseId, evaluationIdentity, Map.of());
        save(state);
        return state;
    }

    void save(RunState state) throws IOException {
        Files.createDirectories(stateFile.getParent());
        Path temporary = Files.createTempFile(stateFile.getParent(), "run-state-", ".tmp");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), state);
            try {
                Files.move(temporary, stateFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void delete() throws IOException {
        Files.deleteIfExists(stateFile);
    }

    Path stateFile() {
        return stateFile;
    }

    static String corpusFingerprint(RunState state) {
        StringBuilder canonical = new StringBuilder();
        state.sources().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> canonical.append(entry.getKey()).append('|')
                        .append(entry.getValue().documentId()).append('|')
                        .append(entry.getValue().ingestionRevision()).append('|')
                        .append(entry.getValue().chunkCount()).append('\n'));
        return sha256(canonical.toString());
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    record RunState(int schemaVersion,
                    String runId,
                    String knowledgeBaseId,
                    String evaluationIdentity,
                    Map<String, SourceCheckpoint> sources,
                    int discardedVlmTriggerAttempts) {
        RunState {
            sources = sources == null ? Map.of() : Map.copyOf(sources);
            if (discardedVlmTriggerAttempts < 0) {
                throw new IllegalArgumentException("discardedVlmTriggerAttempts cannot be negative");
            }
        }

        RunState(int schemaVersion,
                 String runId,
                 String knowledgeBaseId,
                 String evaluationIdentity,
                 Map<String, SourceCheckpoint> sources) {
            this(schemaVersion, runId, knowledgeBaseId, evaluationIdentity, sources, 0);
        }

        RunState withSource(String sourceKey, SourceCheckpoint checkpoint) {
            Map<String, SourceCheckpoint> updated = new LinkedHashMap<>(sources);
            updated.put(sourceKey, checkpoint);
            return new RunState(schemaVersion, runId, knowledgeBaseId, evaluationIdentity,
                    updated, discardedVlmTriggerAttempts);
        }

        RunState withoutSource(String sourceKey) {
            Map<String, SourceCheckpoint> updated = new LinkedHashMap<>(sources);
            updated.remove(sourceKey);
            return new RunState(schemaVersion, runId, knowledgeBaseId, evaluationIdentity,
                    updated, discardedVlmTriggerAttempts);
        }

        RunState withDiscardedVlmTriggerAttempt() {
            return new RunState(schemaVersion, runId, knowledgeBaseId, evaluationIdentity,
                    sources, discardedVlmTriggerAttempts + 1);
        }
    }

    record SourceCheckpoint(String sourceKey,
                            String filename,
                            String documentId,
                            String ingestionRevision,
                            String sourceSha256,
                            int sizeBytes,
                            String downloadedAt,
                            int chunkCount,
                            boolean denseProbe,
                            boolean bm25Probe,
                            String parseStatus) {
    }
}
