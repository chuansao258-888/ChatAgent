package com.yulong.chatagent.eval.v2.docingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.yulong.chatagent.file.port.ChatSessionFileRepository;
import com.yulong.chatagent.file.port.FileChunkRepository;
import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.embedding.OllamaEmbeddingClient;
import com.yulong.chatagent.rag.ingestion.FileIngestionService;
import com.yulong.chatagent.rag.ingestion.ParentChildIdentity;
import com.yulong.chatagent.rag.vector.milvus.MilvusIndexService;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Explicit PHASE-05 operational harness for rebuilding retained session files into the sole
 * normal-runtime Parent/Child collection. It is excluded from normal builds and fails closed on
 * any missing stored source, ingestion failure or dense/BM25 reconciliation miss.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("eval-real-doc-ingestion")
@Tag("eval-v2")
@Tag("eval-real")
@Tag("phase05-reindex")
@ExtendWith(ProductionDocumentIngestionInfrastructureCondition.class)
@EnabledIfSystemProperty(named = "chatagent.eval.ragCutover.enabled", matches = "true")
class ProductionRagCutoverReindexTest {

    private static final Duration FILE_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration INDEX_SETTLE_TIMEOUT = Duration.ofSeconds(30);
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ChatSessionFileRepository sessionFileRepository;

    @Autowired
    private FileChunkRepository fileChunkRepository;

    @Autowired
    private DocumentStorageService documentStorageService;

    @Autowired
    private FileIngestionService fileIngestionService;

    @Autowired
    private OllamaEmbeddingClient embeddingClient;

    @Autowired
    private MilvusIndexService milvusIndexService;

    @Value("${milvus.collection}")
    private String sessionCollection;

    @Value("${milvus.knowledge-base.collection}")
    private String knowledgeCollection;

    @Value("${milvus.bm25-enabled:false}")
    private boolean bm25Enabled;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    @Test
    void reindexesEveryRetainedStoredFileAndWritesReconciliationManifest() throws Exception {
        assertThat(StandardCharsets.UTF_8.equals(java.nio.charset.Charset.defaultCharset()))
                .as("Milvus BM25 cutover must run in a UTF-8 JVM")
                .isTrue();
        assertThat(sessionCollection).isEqualTo("chat_file_parent_child_v2");
        assertThat(knowledgeCollection).isEqualTo("chat_knowledge_parent_child_v2_eval");
        assertThat(bm25Enabled).isTrue();

        Integer knowledgeDocumentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM knowledge_document WHERE deleted = FALSE", Integer.class);
        assertThat(knowledgeDocumentCount)
                .as("This cutover inventory has no retained knowledge documents; fail instead of silently skipping new rows")
                .isZero();

        List<String> retainedIds = jdbcTemplate.queryForList(
                """
                        SELECT id::text
                        FROM chat_session_file
                        WHERE storage_path IS NOT NULL AND BTRIM(storage_path) <> ''
                        ORDER BY id
                        """,
                String.class
        );
        assertThat(retainedIds).isNotEmpty();

        List<Map<String, Object>> records = new ArrayList<>(retainedIds.size());
        long totalBytes = 0L;
        int completed = 0;
        for (String id : retainedIds) {
            ChatSessionFileDTO sessionFile = sessionFileRepository.findById(id);
            assertThat(sessionFile).isNotNull();
            assertThat(documentStorageService.fileExists(sessionFile.getStoragePath()))
                    .as("Stored source must exist for source-id hash %s", sha256(id))
                    .isTrue();

            long sourceBytes = documentStorageService.getFileSize(sessionFile.getStoragePath());
            totalBytes += sourceBytes;
            String contentHash = sha256StoredFile(sessionFile.getStoragePath());
            String revision = ParentChildIdentity.ingestionRevision(
                    contentHash, ParentChildIdentity.PIPELINE_VERSION);

            List<FileChunkDTO> chunks = fileChunkRepository.findBySessionFileId(id);
            boolean resumed = isCompletedRevision(sessionFile, chunks, revision);
            ChatSessionFileDTO published = sessionFile;
            int attempts = 0;
            if (!resumed) {
                attempts = 1;
                published.setContentHash(contentHash);
                published.setIngestionRevision(revision);
                published.setPipelineVersion(ParentChildIdentity.PIPELINE_VERSION);
                published.setParseStatus("PENDING");
                assertThat(sessionFileRepository.update(published)).isTrue();

                fileIngestionService.ingest(published.getSessionId(), published);
                published = awaitTerminal(id, revision);
                chunks = fileChunkRepository.findBySessionFileId(id);
            }
            assertThat(published.getParseStatus())
                    .as("Retained source %s must complete its single cutover ingestion attempt", sha256(id))
                    .isEqualTo("COMPLETED");

            assertV2Chunks(chunks, revision);
            RetrievalEvidence retrieval = awaitRetrieval(id, chunks);

            records.add(manifestRecord(
                    id, contentHash, revision, sourceBytes, chunks, retrieval, resumed, attempts));
            completed++;
        }

        int sqlChunkCount = jdbcTemplate.queryForObject(
                """
                        SELECT COUNT(*)
                        FROM file_chunk fc
                        JOIN chat_session_file sf ON sf.id = fc.session_file_id
                        WHERE sf.storage_path IS NOT NULL
                          AND BTRIM(sf.storage_path) <> ''
                          AND fc.ingestion_revision IS NOT NULL
                        """,
                Integer.class);
        assertThat(completed).isEqualTo(retainedIds.size());
        assertThat(sqlChunkCount).isEqualTo(records.stream()
                .mapToInt(record -> ((Number) record.get("childCount")).intValue())
                .sum());

        Path manifestPath = writeManifest(retainedIds.size(), completed, totalBytes, sqlChunkCount, records);
        assertThat(manifestPath).isRegularFile();
        var manifest = objectMapper.readTree(manifestPath.toFile());
        assertThat(manifest.path("knowledgeCollection").asText()).isEqualTo(knowledgeCollection);
        assertThat(manifest.path("retainedKnowledgeDocumentCount").asInt()).isZero();
        assertThat(manifest.path("knowledgeCollectionTouched").asBoolean()).isFalse();
        for (var record : manifest.path("records")) {
            int childCount = record.path("childCount").asInt();
            assertThat(record.path("ingestionAttempts").asInt()).isIn(0, 1);
            assertThat(record.has("childIds")).isFalse();
            assertThat(record.has("parentIds")).isFalse();
            assertThat(record.has("sourceLocators")).isFalse();
            assertThat(record.path("childIdHashes")).hasSize(childCount);
            assertThat(record.path("sourceLocatorHashes")).hasSize(childCount);
            assertThat(record.path("parentIdHashes")).isNotEmpty();
            for (var hash : record.path("childIdHashes")) {
                assertThat(hash.asText()).matches("[0-9a-f]{64}");
            }
            for (var hash : record.path("parentIdHashes")) {
                assertThat(hash.asText()).matches("[0-9a-f]{64}");
            }
            for (var hash : record.path("sourceLocatorHashes")) {
                assertThat(hash.asText()).matches("[0-9a-f]{64}");
            }
        }
        System.out.printf("PHASE-05 retained-file reindex complete: submitted=%d, completed=%d, sqlChildren=%d, manifest=%s%n",
                retainedIds.size(), completed, sqlChunkCount, manifestPath.toAbsolutePath().normalize());
    }

    private boolean isCompletedRevision(ChatSessionFileDTO sessionFile,
                                        List<FileChunkDTO> chunks,
                                        String revision) {
        return sessionFile != null
                && "COMPLETED".equals(sessionFile.getParseStatus())
                && ParentChildIdentity.PIPELINE_VERSION.equals(sessionFile.getPipelineVersion())
                && revision.equals(sessionFile.getIngestionRevision())
                && !chunks.isEmpty()
                && chunks.stream().allMatch(chunk -> revision.equals(chunk.getIngestionRevision()));
    }

    private ChatSessionFileDTO awaitTerminal(String id, String revision) throws InterruptedException {
        Instant deadline = Instant.now().plus(FILE_TIMEOUT);
        ChatSessionFileDTO current = null;
        while (Instant.now().isBefore(deadline)) {
            current = sessionFileRepository.findById(id);
            if (current != null && revision.equals(current.getIngestionRevision())) {
                if ("COMPLETED".equals(current.getParseStatus())
                        || "FAILED".equals(current.getParseStatus())
                        || "REJECTED".equals(current.getParseStatus())) {
                    return current;
                }
            }
            Thread.sleep(250L);
        }
        throw new AssertionError("Timed out waiting for retained source " + sha256(id)
                + "; lastStatus=" + (current == null ? "missing" : current.getParseStatus()));
    }

    private void assertV2Chunks(List<FileChunkDTO> chunks, String revision) {
        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(chunk -> {
            assertThat(chunk.getId()).isNotBlank();
            assertThat(chunk.getParentId()).isNotBlank();
            assertThat(chunk.getContent()).isNotBlank();
            assertThat(chunk.getParentContent()).contains(chunk.getContent().trim());
            assertThat(chunk.getDocumentContext()).isNotBlank();
            assertThat(chunk.getContextPrefix()).isNotBlank();
            assertThat(chunk.getSourceLocator()).isNotBlank();
            assertThat(chunk.getIngestionRevision()).isEqualTo(revision);
        });
    }

    private RetrievalEvidence awaitRetrieval(String sessionFileId,
                                             List<FileChunkDTO> chunks) throws InterruptedException {
        Set<String> childIds = new LinkedHashSet<>(chunks.stream().map(FileChunkDTO::getId).toList());
        String query = chunks.get(0).getContent();
        if (query.length() > 500) {
            query = query.substring(0, 500);
        }
        float[] embedding = embeddingClient.embed(query);
        Instant deadline = Instant.now().plus(INDEX_SETTLE_TIMEOUT);
        boolean denseMatched = false;
        boolean bm25Matched = false;
        while (Instant.now().isBefore(deadline)) {
            List<MilvusSearchHit> dense = milvusIndexService.searchBySessionFileIds(
                    List.of(sessionFileId), embedding, 16);
            List<MilvusSearchHit> bm25 = milvusIndexService.searchBySessionFileIdsBm25(
                    List.of(sessionFileId), query, 16);
            denseMatched = containsChild(dense, childIds);
            bm25Matched = containsChild(bm25, childIds);
            if (denseMatched && bm25Matched) {
                break;
            }
            Thread.sleep(250L);
        }
        assertThat(denseMatched).as("Dense reconciliation for source %s", sha256(sessionFileId)).isTrue();
        assertThat(bm25Matched).as("BM25 reconciliation for source %s", sha256(sessionFileId)).isTrue();
        return new RetrievalEvidence(denseMatched, bm25Matched);
    }

    private boolean containsChild(List<MilvusSearchHit> hits, Set<String> childIds) {
        return hits.stream().anyMatch(hit -> childIds.contains(hit.chunkId()));
    }

    private Map<String, Object> manifestRecord(String sourceId,
                                               String contentHash,
                                               String revision,
                                               long sourceBytes,
                                               List<FileChunkDTO> chunks,
                                               RetrievalEvidence retrieval,
                                               boolean resumed,
                                               int ingestionAttempts) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("sourceIdHash", sha256(sourceId));
        record.put("sourceHash", contentHash);
        record.put("revision", revision);
        record.put("sourceBytes", sourceBytes);
        record.put("resumed", resumed);
        record.put("ingestionAttempts", ingestionAttempts);
        record.put("childCount", chunks.size());
        record.put("childIdHashes", chunks.stream().map(FileChunkDTO::getId).map(this::sha256).toList());
        record.put("parentIdHashes", chunks.stream().map(FileChunkDTO::getParentId).distinct().map(this::sha256).toList());
        record.put("sourceLocatorHashes", chunks.stream().map(FileChunkDTO::getSourceLocator).map(this::sha256).toList());
        record.put("denseMatched", retrieval.denseMatched());
        record.put("bm25Matched", retrieval.bm25Matched());
        return record;
    }

    private Path writeManifest(int submitted,
                               int completed,
                               long totalBytes,
                               int sqlChildCount,
                               List<Map<String, Object>> records) throws Exception {
        Path outputRoot = Path.of(System.getProperty(
                "chatagent.eval.ragCutover.outputRoot", "../artifacts/rag-cutover"));
        Files.createDirectories(outputRoot);
        Path manifest = outputRoot.resolve("retained-file-reindex-" + Instant.now().toEpochMilli() + ".json");
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", 1);
        root.put("generatedAt", Instant.now().toString());
        root.put("pipelineVersion", ParentChildIdentity.PIPELINE_VERSION);
        root.put("sessionCollection", sessionCollection);
        root.put("knowledgeCollection", knowledgeCollection);
        root.put("retainedKnowledgeDocumentCount", 0);
        root.put("knowledgeCollectionTouched", false);
        root.put("bm25Enabled", bm25Enabled);
        root.put("submitted", submitted);
        root.put("completed", completed);
        root.put("failed", submitted - completed);
        root.put("totalSourceBytes", totalBytes);
        root.put("sqlChildCount", sqlChildCount);
        root.put("records", records);
        Files.writeString(manifest, objectMapper.writeValueAsString(root), StandardCharsets.UTF_8);
        return manifest;
    }

    private String sha256StoredFile(String storagePath) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = documentStorageService.openInputStream(storagePath)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private record RetrievalEvidence(boolean denseMatched, boolean bm25Matched) {
    }
}
