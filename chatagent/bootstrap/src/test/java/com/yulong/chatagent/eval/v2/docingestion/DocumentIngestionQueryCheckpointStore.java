package com.yulong.chatagent.eval.v2.docingestion;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Append-only query checkpoint with recovery from a process-truncated final JSONL row. */
final class DocumentIngestionQueryCheckpointStore {

    private final Path path;
    private final ObjectMapper objectMapper;

    DocumentIngestionQueryCheckpointStore(Path path, ObjectMapper objectMapper) {
        this.path = path;
        this.objectMapper = objectMapper;
    }

    Map<String, ProductionDocumentIngestionEvalTest.QueryResult> loadCompatible(
            String runId,
            String knowledgeBaseId,
            String corpusFingerprint) throws IOException {
        if (!Files.isRegularFile(path)) {
            return Map.of();
        }
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<Entry> validEntries = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line.isBlank()) {
                continue;
            }
            try {
                validEntries.add(objectMapper.readValue(line, Entry.class));
            } catch (Exception malformed) {
                if (hasNonBlankLineAfter(lines, index)) {
                    throw new IOException("Malformed interior query checkpoint row at line " + (index + 1), malformed);
                }
                rewrite(validEntries);
                break;
            }
        }
        boolean compatible = validEntries.stream().allMatch(entry ->
                runId.equals(entry.runId())
                        && knowledgeBaseId.equals(entry.knowledgeBaseId())
                        && corpusFingerprint.equals(entry.corpusFingerprint()));
        if (!compatible) {
            Files.deleteIfExists(path);
            return Map.of();
        }
        Map<String, ProductionDocumentIngestionEvalTest.QueryResult> results = new LinkedHashMap<>();
        validEntries.forEach(entry -> results.put(entry.queryKey(), entry.result()));
        return results;
    }

    void append(String runId,
                String knowledgeBaseId,
                String corpusFingerprint,
                String queryKey,
                ProductionDocumentIngestionEvalTest.QueryResult result) throws IOException {
        Files.createDirectories(path.getParent());
        String line = objectMapper.writeValueAsString(
                new Entry(runId, knowledgeBaseId, corpusFingerprint, queryKey, result));
        Files.writeString(path, line + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    void delete() throws IOException {
        Files.deleteIfExists(path);
    }

    Path path() {
        return path;
    }

    private void rewrite(List<Entry> entries) throws IOException {
        if (entries.isEmpty()) {
            Files.deleteIfExists(path);
            return;
        }
        StringBuilder valid = new StringBuilder();
        for (Entry entry : entries) {
            valid.append(objectMapper.writeValueAsString(entry)).append(System.lineSeparator());
        }
        Path temporary = Files.createTempFile(path.getParent(), "query-checkpoint-", ".tmp");
        try {
            Files.writeString(temporary, valid, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temporary, path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static boolean hasNonBlankLineAfter(List<String> lines, int index) {
        for (int following = index + 1; following < lines.size(); following++) {
            if (!lines.get(following).isBlank()) {
                return true;
            }
        }
        return false;
    }

    record Entry(String runId,
                 String knowledgeBaseId,
                 String corpusFingerprint,
                 String queryKey,
                 ProductionDocumentIngestionEvalTest.QueryResult result) {
    }
}
