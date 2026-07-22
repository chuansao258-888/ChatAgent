package com.yulong.chatagent.eval.v2.docingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentIngestionRunStateStoreTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void atomicallyPersistsAndReloadsSourceProgress() throws Exception {
        DocumentIngestionRunStateStore store = new DocumentIngestionRunStateStore(tempDir, objectMapper);
        DocumentIngestionRunStateStore.RunState state = store.create("run-1", "kb-1", "identity-1")
                .withSource("source-1", checkpoint("source-1", "doc-1", "rev-1"))
                .withDiscardedVlmTriggerAttempt();

        store.save(state);

        assertThat(store.load("run-1", "identity-1")).contains(state);
        assertThat(store.load("run-1", "identity-1").orElseThrow().discardedVlmTriggerAttempts())
                .isEqualTo(1);
        assertThat(Files.list(tempDir).map(path -> path.getFileName().toString()))
                .containsExactly(DocumentIngestionRunStateStore.STATE_FILENAME);
    }

    @Test
    void rejectsStateOwnedByAnotherRun() throws Exception {
        DocumentIngestionRunStateStore store = new DocumentIngestionRunStateStore(tempDir, objectMapper);
        store.create("run-1", "kb-1", "identity-1");

        assertThatThrownBy(() -> store.load("run-2"))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("different runId");
    }

    @Test
    void rejectsResumeWhenTheIngestionEvaluationIdentityChanges() throws Exception {
        DocumentIngestionRunStateStore store = new DocumentIngestionRunStateStore(tempDir, objectMapper);
        store.create("run-1", "kb-1", "glm-ingestion-and-retrieval-v1");

        assertThatThrownBy(() -> store.load("run-1", "different-model-or-prompt"))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("different evaluation identity");
        assertThat(store.load("run-1"))
                .as("explicit cleanup can still load the owned state")
                .isPresent();
    }

    @Test
    void loadsExistingSchemaOneStateWithoutTheAdditiveDiagnosticCount() throws Exception {
        Files.writeString(tempDir.resolve(DocumentIngestionRunStateStore.STATE_FILENAME), """
                {
                  "schemaVersion": 1,
                  "runId": "run-1",
                  "knowledgeBaseId": "kb-1",
                  "evaluationIdentity": "identity-1",
                  "sources": {}
                }
                """);
        DocumentIngestionRunStateStore store = new DocumentIngestionRunStateStore(tempDir, objectMapper);

        DocumentIngestionRunStateStore.RunState state = store.load("run-1", "identity-1").orElseThrow();

        assertThat(state.discardedVlmTriggerAttempts()).isZero();
    }

    @Test
    void corpusFingerprintChangesWhenARevisionChanges() {
        var first = new DocumentIngestionRunStateStore.RunState(1, "run-1", "kb-1", "identity-1",
                Map.of("source-1", checkpoint("source-1", "doc-1", "rev-1")));
        var second = new DocumentIngestionRunStateStore.RunState(1, "run-1", "kb-1", "identity-1",
                Map.of("source-1", checkpoint("source-1", "doc-1", "rev-2")));

        assertThat(DocumentIngestionRunStateStore.corpusFingerprint(first))
                .isNotEqualTo(DocumentIngestionRunStateStore.corpusFingerprint(second));
    }

    @Test
    void rejectingOnePdfAttemptPreservesOtherSourceCheckpoints() {
        var state = new DocumentIngestionRunStateStore.RunState(
                1, "run-1", "kb-1", "identity-1",
                Map.of(
                        "pdf-source", checkpoint("pdf-source", "doc-pdf", "rev-pdf"),
                        "other-source", checkpoint("other-source", "doc-other", "rev-other")))
                .withoutSource("pdf-source")
                .withDiscardedVlmTriggerAttempt();

        assertThat(state.sources()).containsOnlyKeys("other-source");
        assertThat(state.discardedVlmTriggerAttempts()).isEqualTo(1);
    }

    private static DocumentIngestionRunStateStore.SourceCheckpoint checkpoint(
            String sourceKey, String documentId, String revision) {
        return new DocumentIngestionRunStateStore.SourceCheckpoint(
                sourceKey, "source.txt", documentId, revision, "sha", 10,
                "2026-07-21T00:00:00Z", 2, true, true, "COMPLETED");
    }
}
