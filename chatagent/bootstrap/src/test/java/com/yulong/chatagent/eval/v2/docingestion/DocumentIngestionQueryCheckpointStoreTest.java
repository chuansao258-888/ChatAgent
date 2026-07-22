package com.yulong.chatagent.eval.v2.docingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.model.RetrievalHit;
import com.yulong.chatagent.rag.retrieve.KnowledgeBaseSimilaritySearcher.RankedCandidateHit;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentIngestionQueryCheckpointStoreTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void resumesCompletedQueriesAndRepairsTruncatedTail() throws Exception {
        Path path = tempDir.resolve("queries.jsonl");
        DocumentIngestionQueryCheckpointStore store =
                new DocumentIngestionQueryCheckpointStore(path, objectMapper);
        var result = queryResult();
        store.append("run-1", "kb-1", "corpus-1", "query-1", result);
        Files.writeString(path, "{\"partial\":", StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        var loaded = store.loadCompatible("run-1", "kb-1", "corpus-1");

        assertThat(loaded).containsKey("query-1");
        assertThat(loaded.get("query-1")).isEqualTo(result);
        assertThat(Files.readString(path)).doesNotContain("partial");
    }

    @Test
    void discardsCheckpointWhenCorpusChanges() throws Exception {
        Path path = tempDir.resolve("queries.jsonl");
        DocumentIngestionQueryCheckpointStore store =
                new DocumentIngestionQueryCheckpointStore(path, objectMapper);
        store.append("run-1", "kb-1", "corpus-1", "query-1",
                new ProductionDocumentIngestionEvalTest.QueryResult(null, List.of(), List.of(), 1, 1));

        assertThat(store.loadCompatible("run-1", "kb-1", "corpus-2")).isEmpty();
        assertThat(path).doesNotExist();
    }

    @Test
    void rejectsMalformedInteriorRows() throws Exception {
        Path path = tempDir.resolve("queries.jsonl");
        DocumentIngestionQueryCheckpointStore store =
                new DocumentIngestionQueryCheckpointStore(path, objectMapper);
        store.append("run-1", "kb-1", "corpus-1", "query-1",
                new ProductionDocumentIngestionEvalTest.QueryResult(null, List.of(), List.of(), 1, 1));
        Files.writeString(path, "not-json\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        store.append("run-1", "kb-1", "corpus-1", "query-2",
                new ProductionDocumentIngestionEvalTest.QueryResult(null, List.of(), List.of(), 2, 2));

        assertThatThrownBy(() -> store.loadCompatible("run-1", "kb-1", "corpus-1"))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("interior");
    }

    private static ProductionDocumentIngestionEvalTest.QueryResult queryResult() {
        var query = new ProductionDocumentIngestionEvalTest.GroundedQuery(
                "question", "child-1", "doc-1", "source.txt", "WEB_MD", "reference",
                "baseline-v1", "reviewed", null, "holdout", "hint", "q-1", "v1",
                "answer", "sample-1", "group-1", "file-1", "https://example.test/source",
                "sha", "source-group", "license");
        var candidateHit = new MilvusSearchHit(
                "child-1", "kb-1", "doc-1", 0, "source.txt", "Section", "content",
                "context", "retrieval", 0.9, "hybrid", "parent-1", "parent", "document",
                "Page 1", "rev-1", "prefix");
        var candidate = new RankedCandidateHit(candidateHit, 1, 1, 0.9, 1.0, 0.8);
        var finalHit = new RetrievalHit(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "source.txt", 0,
                "Section", "content", "context", 0.95, "rerank", false,
                "child-1", "parent-1", "Page 1", "parent", "retrieval");
        return new ProductionDocumentIngestionEvalTest.QueryResult(
                query, List.of(candidate), List.of(finalHit), 3, 4);
    }
}
