package com.yulong.chatagent.eval.v2.docingestion;

import com.yulong.chatagent.knowledge.application.KnowledgeDocumentFacadeService;
import com.yulong.chatagent.knowledge.port.KnowledgeChunkRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import org.junit.jupiter.api.Test;
import org.opentest4j.TestAbortedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ProductionDocumentIngestionResumeContractTest {

    @Test
    void acceptsFixedSafeRunIdAndRejectsPathTraversal() {
        assertThat(ProductionDocumentIngestionEvalTest.normalizeRunId(" accepted-20260721 "))
                .isEqualTo("accepted-20260721");
        assertThatThrownBy(() -> ProductionDocumentIngestionEvalTest.normalizeRunId("../escape"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void skipsOnlyWhenRevisionHashAndEveryChildAgree() {
        var source = source("sha-1");
        var document = document("COMPLETED", "rev-1", "sha-1");
        var checkpoint = checkpoint("rev-1", 2);
        List<KnowledgeChunkDTO> chunks = List.of(chunk("child-1", "rev-1"), chunk("child-2", "rev-1"));

        assertThat(ProductionDocumentIngestionEvalTest.isDatabaseStateCompatible(
                "kb-1", source, checkpoint, document, chunks)).isTrue();
        assertThat(ProductionDocumentIngestionEvalTest.isDatabaseStateCompatible(
                "kb-1", source, checkpoint, document("FAILED", "rev-1", "sha-1"), chunks)).isFalse();
        assertThat(ProductionDocumentIngestionEvalTest.isDatabaseStateCompatible(
                "kb-1", source, checkpoint("rev-2", 2), document, chunks)).isFalse();
        assertThat(ProductionDocumentIngestionEvalTest.isDatabaseStateCompatible(
                "kb-1", source, checkpoint("rev-1", 2, "sha-2"), document, chunks)).isFalse();
        assertThat(ProductionDocumentIngestionEvalTest.isDatabaseStateCompatible(
                "kb-1", source("sha-2"), checkpoint, document, chunks)).isFalse();
        assertThat(ProductionDocumentIngestionEvalTest.isDatabaseStateCompatible(
                "kb-1", source, checkpoint, document,
                List.of(chunk("child-1", "rev-1"), chunk("child-2", "stale")))).isFalse();
    }

    @Test
    void sameFilenameDoesNotMatchADifferentFrozenSource() {
        var source = source("sha-1");
        var sameSource = document("doc-1", "source.txt", "COMPLETED", "rev-1", "sha-1");
        var differentSource = document("doc-2", "source.txt", "COMPLETED", "rev-2", "sha-2");

        assertThat(ProductionDocumentIngestionEvalTest.matchesSourceDocument(source, null, sameSource)).isTrue();
        assertThat(ProductionDocumentIngestionEvalTest.matchesSourceDocument(source, null, differentSource)).isFalse();
        assertThat(ProductionDocumentIngestionEvalTest.matchesSourceDocument(
                source, checkpoint("doc-2", "rev-2", 1, "sha-2"), differentSource)).isTrue();
    }

    @Test
    void acceptedCoverageRejectsARecordedFailureEvenWhenSuccessTargetsAreMet() {
        var failedSource = source("sha-1");

        assertThatThrownBy(() -> ProductionDocumentIngestionEvalTest.assertAcceptedSourceCoverage(
                Map.of("WEB_MD", 200),
                Map.of("WEB_MD", 200),
                List.of(new ProductionDocumentIngestionEvalTest.DocumentFailure(
                        failedSource, "provider rate limited"))))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("must not proceed to query gates with an unresolved source failure");
    }

    @Test
    void externalSourceManifestMqMetadataHashesDatabaseIdentifiers() {
        var trace = new ProductionDocumentIngestionEvalTest.MqTrace(
                "event-1", "doc-1:rev-1", "SENT", true, "COMPLETED", LocalDateTime.parse("2026-07-21T00:00:00"));

        Map<String, Object> metadata = ProductionDocumentIngestionEvalTest.sanitizedMqMetadata(trace, 2, true);

        assertThat(metadata)
                .doesNotContainKeys("outboxEventId", "idempotencyKey")
                .containsEntry("outboxStatus", "SENT")
                .containsEntry("parseStatus", "COMPLETED")
                .containsEntry("chunkCount", 2)
                .containsEntry("milvusRetrievalProbeMatched", true);
        assertThat(metadata.get("outboxEventIdHash").toString()).matches("[0-9a-f]{64}");
        assertThat(metadata.get("idempotencyKeyHash").toString()).matches("[0-9a-f]{64}");
    }

    @Test
    void pdfFallbackAggregateAcceptsOnlyPresentConsistentZeroEvidence() {
        var zero = ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(true, List.of(
                Map.of("pageLlmFallbackCount", 0),
                Map.of("pageLlmFallbackCount", 0)));
        var nonzero = ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(true, List.of(
                Map.of("pageLlmFallbackCount", 1)));
        var missing = ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(true, List.of(Map.of()));
        var conflicting = ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(true, List.of(
                Map.of("pageLlmFallbackCount", 0),
                Map.of("pageLlmFallbackCount", 1)));

        assertThat(zero.valid()).isTrue();
        assertThat(zero.count()).isZero();
        assertThat(gate(zero)).isEqualTo(ProductionDocumentIngestionEvalTest.PdfVlmGate.ACCEPT);
        assertThat(gate(nonzero)).isEqualTo(ProductionDocumentIngestionEvalTest.PdfVlmGate.VLM_TRIGGERED);
        assertThat(gate(missing)).isEqualTo(ProductionDocumentIngestionEvalTest.PdfVlmGate.INVALID_EVIDENCE);
        assertThat(gate(conflicting)).isEqualTo(ProductionDocumentIngestionEvalTest.PdfVlmGate.INVALID_EVIDENCE);
    }

    @Test
    void nonPdfDoesNotRequirePdfFallbackEvidence() {
        var aggregate = ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(false, List.of(Map.of()));

        assertThat(aggregate.valid()).isTrue();
        assertThat(aggregate.count()).isNull();
        assertThat(gate(aggregate, false)).isEqualTo(ProductionDocumentIngestionEvalTest.PdfVlmGate.ACCEPT);
    }

    @Test
    void vlmTriggerDeletesThroughFacadeThenRetriesOnlyThatSourceAndCheckpointsZeroRetry() throws Exception {
        List<ProductionDocumentIngestionEvalTest.EvaluatedSource<String>> attempts = new ArrayList<>(List.of(
                evaluated("first", ProductionDocumentIngestionEvalTest.PdfVlmGate.VLM_TRIGGERED),
                evaluated("retry", ProductionDocumentIngestionEvalTest.PdfVlmGate.ACCEPT)));
        List<String> events = new ArrayList<>();

        String exported = ProductionDocumentIngestionEvalTest.executePdfSourceAttempts(
                "source.pdf",
                Optional.empty(),
                () -> {
                    var attempt = attempts.remove(0);
                    events.add("ingest:" + attempt.value());
                    return attempt;
                },
                (value, gate) -> events.add("facade-delete:" + value + ":" + gate),
                value -> events.add("checkpoint:" + value));

        assertThat(exported).isEqualTo("retry");
        assertThat(attempts).isEmpty();
        assertThat(events).containsExactly(
                "ingest:first",
                "facade-delete:first:VLM_TRIGGERED",
                "ingest:retry",
                "checkpoint:retry");
    }

    @Test
    void authoritativeRejectedSourcePathUsesFacadeBeforeRetryAndNeverDeletesDependenciesDirectly() throws Exception {
        var evaluator = new ProductionDocumentIngestionEvalTest();
        KnowledgeDocumentRepository documentRepository = mock(KnowledgeDocumentRepository.class);
        KnowledgeDocumentFacadeService facade = mock(KnowledgeDocumentFacadeService.class);
        KnowledgeChunkRepository chunkRepository = mock(KnowledgeChunkRepository.class);
        KnowledgeBaseMilvusIndexer milvusIndexer = mock(KnowledgeBaseMilvusIndexer.class);
        DocumentStorageService storageService = mock(DocumentStorageService.class);
        ReflectionTestUtils.setField(evaluator, "knowledgeDocumentRepository", documentRepository);
        ReflectionTestUtils.setField(evaluator, "knowledgeDocumentFacadeService", facade);
        ReflectionTestUtils.setField(evaluator, "knowledgeChunkRepository", chunkRepository);
        ReflectionTestUtils.setField(evaluator, "milvusIndexer", milvusIndexer);
        ReflectionTestUtils.setField(evaluator, "documentStorageService", storageService);
        ReflectionTestUtils.setField(evaluator, "evalUserId", "eval-user");

        var rejectedDocument = document("doc-rejected", "source.pdf", "COMPLETED", "rev-1", "sha-1");
        when(documentRepository.findById("doc-rejected")).thenReturn(rejectedDocument);
        List<String> events = new ArrayList<>();
        doAnswer(invocation -> {
            events.add("facade-delete:doc-rejected");
            return null;
        }).when(facade).deleteKnowledgeDocument("kb-1", "doc-rejected");
        List<ProductionDocumentIngestionEvalTest.EvaluatedSource<String>> attempts = new ArrayList<>(List.of(
                evaluated("doc-rejected", ProductionDocumentIngestionEvalTest.PdfVlmGate.VLM_TRIGGERED),
                evaluated("doc-accepted", ProductionDocumentIngestionEvalTest.PdfVlmGate.ACCEPT)));
        var pdfSource = new ProductionDocumentIngestionEvalTest.SourceFile(
                "https://example.test/source.pdf", null, "source.pdf", "application/pdf",
                "group", "PDF", "license", "holdout", "sha-1");

        String exported = ProductionDocumentIngestionEvalTest.executePdfSourceAttempts(
                "source.pdf",
                Optional.empty(),
                () -> {
                    var attempt = attempts.remove(0);
                    events.add("ingest:" + attempt.value());
                    return attempt;
                },
                (documentId, gate) -> evaluator.discardRejectedPdfSource(
                        "kb-1", pdfSource, documentId, gate),
                documentId -> events.add("checkpoint:" + documentId));

        assertThat(exported).isEqualTo("doc-accepted");
        assertThat(events).containsExactly(
                "ingest:doc-rejected",
                "facade-delete:doc-rejected",
                "ingest:doc-accepted",
                "checkpoint:doc-accepted");
        verify(documentRepository).findById("doc-rejected");
        verify(facade).deleteKnowledgeDocument("kb-1", "doc-rejected");
        verifyNoMoreInteractions(documentRepository, facade);
        verifyNoInteractions(chunkRepository, milvusIndexer, storageService);
    }

    @Test
    void repeatedVlmTriggerKeepsOtherCheckpointAndNextResumeHandlesOnlyMissingSource() throws Exception {
        List<ProductionDocumentIngestionEvalTest.EvaluatedSource<String>> attempts = new ArrayList<>(List.of(
                evaluated("target-first", ProductionDocumentIngestionEvalTest.PdfVlmGate.VLM_TRIGGERED),
                evaluated("target-retry", ProductionDocumentIngestionEvalTest.PdfVlmGate.VLM_TRIGGERED)));
        List<String> events = new ArrayList<>();
        Set<String> checkpoints = new LinkedHashSet<>(Set.of("completed", "target"));

        assertThatThrownBy(() -> ProductionDocumentIngestionEvalTest.executePdfSourceAttempts(
                "target.pdf",
                Optional.empty(),
                () -> {
                    var attempt = attempts.remove(0);
                    events.add("ingest:" + attempt.value());
                    return attempt;
                },
                (value, gate) -> {
                    events.add("facade-delete:" + value + ":" + gate);
                    checkpoints.remove("target");
                },
                value -> events.add("checkpoint:" + value)))
                .isInstanceOf(TestAbortedException.class)
                .hasMessageContaining("after one immediate retry");

        assertThat(events).containsExactly(
                "ingest:target-first",
                "facade-delete:target-first:VLM_TRIGGERED",
                "ingest:target-retry",
                "facade-delete:target-retry:VLM_TRIGGERED");
        assertThat(checkpoints).containsExactly("completed");

        String completed = ProductionDocumentIngestionEvalTest.executePdfSourceAttempts(
                "completed.pdf",
                Optional.of(evaluated("completed", ProductionDocumentIngestionEvalTest.PdfVlmGate.ACCEPT)),
                () -> {
                    throw new AssertionError("completed source must not be ingested again");
                },
                (value, gate) -> events.add("facade-delete:" + value + ":" + gate),
                checkpoints::add);
        String repaired = ProductionDocumentIngestionEvalTest.executePdfSourceAttempts(
                "target.pdf",
                Optional.empty(),
                () -> {
                    events.add("resume-ingest:target");
                    return evaluated("target", ProductionDocumentIngestionEvalTest.PdfVlmGate.ACCEPT);
                },
                (value, gate) -> events.add("facade-delete:" + value + ":" + gate),
                checkpoints::add);

        assertThat(completed).isEqualTo("completed");
        assertThat(repaired).isEqualTo("target");
        assertThat(events).containsOnlyOnce("resume-ingest:target");
        assertThat(checkpoints).containsExactlyInAnyOrder("completed", "target");
    }

    @Test
    void invalidPdfEvidenceDeletesAndPausesWithoutImmediateRetry() {
        List<ProductionDocumentIngestionEvalTest.PdfFallbackAggregate> invalidEvidence = List.of(
                ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(true, List.of(Map.of())),
                ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(
                        true, List.of(Map.of("pageLlmFallbackCount", "zero"))),
                ProductionDocumentIngestionEvalTest.pdfFallbackAggregate(true, List.of(
                        Map.of("pageLlmFallbackCount", 0), Map.of("pageLlmFallbackCount", 1))));

        for (int index = 0; index < invalidEvidence.size(); index++) {
            var aggregate = invalidEvidence.get(index);
            int caseIndex = index;
            int[] ingestionCount = {0};
            List<String> events = new ArrayList<>();

            assertThatThrownBy(() -> ProductionDocumentIngestionEvalTest.executePdfSourceAttempts(
                    "invalid-" + caseIndex + ".pdf",
                    Optional.empty(),
                    () -> {
                        ingestionCount[0]++;
                        events.add("ingest");
                        return evaluated("invalid", gate(aggregate));
                    },
                    (value, reason) -> events.add("facade-delete:" + reason),
                    value -> events.add("checkpoint")))
                    .isInstanceOf(TestAbortedException.class)
                    .hasMessageContaining("invalid fallback evidence");

            assertThat(ingestionCount[0]).isOne();
            assertThat(events).containsExactly("ingest", "facade-delete:INVALID_EVIDENCE");
        }
    }

    private static <T> ProductionDocumentIngestionEvalTest.EvaluatedSource<T> evaluated(
            T value, ProductionDocumentIngestionEvalTest.PdfVlmGate gate) {
        return new ProductionDocumentIngestionEvalTest.EvaluatedSource<>(value, gate);
    }

    private static ProductionDocumentIngestionEvalTest.PdfVlmGate gate(
            ProductionDocumentIngestionEvalTest.PdfFallbackAggregate aggregate) {
        return gate(aggregate, true);
    }

    private static ProductionDocumentIngestionEvalTest.PdfVlmGate gate(
            ProductionDocumentIngestionEvalTest.PdfFallbackAggregate aggregate,
            boolean pdf) {
        return ProductionDocumentIngestionEvalTest.pdfVlmGate(
                new ProductionDocumentIngestionEvalTest.MineruTrace(
                        pdf, pdf, pdf ? "mineru" : null, pdf ? 1 : 0, List.of(),
                        aggregate.count(), aggregate.valid(), aggregate.error()));
    }

    private static ProductionDocumentIngestionEvalTest.SourceFile source(String hash) {
        return new ProductionDocumentIngestionEvalTest.SourceFile(
                "https://example.test/source", null, "source.txt", "text/plain",
                "group", "WEB_MD", "license", "holdout", hash);
    }

    private static KnowledgeDocumentDTO document(String status, String revision, String hash) {
        return document("doc-1", "source.txt", status, revision, hash);
    }

    private static KnowledgeDocumentDTO document(
            String id, String filename, String status, String revision, String hash) {
        return KnowledgeDocumentDTO.builder()
                .id(id)
                .knowledgeBaseId("kb-1")
                .originalFilename(filename)
                .parseStatus(status)
                .contentHash(hash)
                .ingestionRevision(revision)
                .build();
    }

    private static KnowledgeChunkDTO chunk(String id, String revision) {
        return KnowledgeChunkDTO.builder()
                .id(id)
                .knowledgeDocumentId("doc-1")
                .content("content")
                .ingestionRevision(revision)
                .build();
    }

    private static DocumentIngestionRunStateStore.SourceCheckpoint checkpoint(String revision, int chunks) {
        return checkpoint(revision, chunks, "sha-1");
    }

    private static DocumentIngestionRunStateStore.SourceCheckpoint checkpoint(
            String revision, int chunks, String sourceSha256) {
        return checkpoint("doc-1", revision, chunks, sourceSha256);
    }

    private static DocumentIngestionRunStateStore.SourceCheckpoint checkpoint(
            String documentId, String revision, int chunks, String sourceSha256) {
        return new DocumentIngestionRunStateStore.SourceCheckpoint(
                "source-key", "source.txt", documentId, revision, sourceSha256, 10,
                "2026-07-21T00:00:00Z", chunks, true, true, "COMPLETED");
    }
}
