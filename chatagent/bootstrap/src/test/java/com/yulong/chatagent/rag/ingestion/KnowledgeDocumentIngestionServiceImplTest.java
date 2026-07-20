package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.knowledge.application.KnowledgeDocumentStatusSseService;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.parser.DocumentParser;
import com.yulong.chatagent.rag.parser.DocumentParserSelector;
import com.yulong.chatagent.rag.parser.FileRejectedException;
import com.yulong.chatagent.rag.parser.ParseResult;
import com.yulong.chatagent.rag.parser.ParseSegment;
import com.yulong.chatagent.rag.parser.PipelineSource;
import com.yulong.chatagent.rag.parser.QualityLevel;
import com.yulong.chatagent.rag.parser.SegmentType;
import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.security.MessageDigest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KnowledgeDocumentIngestionServiceImplTest {

    @Mock
    private KnowledgeDocumentRepository knowledgeDocumentRepository;

    @Mock
    private DocumentStorageService documentStorageService;

    @Mock
    private DocumentParserSelector documentParserSelector;

    @Mock
    private DocumentChunker documentChunker;

    @Mock
    private DocumentEnhancer documentEnhancer;

    @Mock
    private ChunkEnricher chunkEnricher;

    @Mock
    private KnowledgeBaseMilvusIndexer knowledgeBaseMilvusIndexer;

    @Mock
    private KnowledgeDocumentPublishLease knowledgeDocumentPublishLease;

    @Mock
    private KnowledgeDocumentStatusSseService knowledgeDocumentStatusSseService;

    @Mock
    private DocumentParser documentParser;

    @TempDir
    Path tempDir;

    private KnowledgeDocumentIngestionServiceImpl ingestionService;

    @BeforeEach
    void setUp() {
        ingestionService = new KnowledgeDocumentIngestionServiceImpl(
                knowledgeDocumentRepository,
                documentStorageService,
                documentParserSelector,
                documentChunker,
                documentEnhancer,
                chunkEnricher,
                knowledgeBaseMilvusIndexer,
                knowledgeDocumentPublishLease,
                knowledgeDocumentStatusSseService
        );
        lenient().when(knowledgeDocumentPublishLease.beginAttempt(anyString(), anyString(), anyString()))
                .thenReturn(KnowledgeDocumentDTO.builder().parseStatus("PENDING").build());
    }

    @Test
    void shouldPublishRequiredParentChildArtifactsAfterSuccessfulIngestion() throws Exception {
        Path storedFile = tempDir.resolve("doc.md");
        Files.writeString(storedFile, "leave policy");

        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-1")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-1")
                .originalFilename("doc.md")
                .mimeType("text/markdown")
                .contentHash("hash-1")
                .ingestionRevision("rev:rag-parent-child-v1:hash-1")
                .pipelineVersion(ParentChildIdentity.PIPELINE_VERSION)
                .retryCount(0)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("leave policy", 0, SegmentType.FULL, Map.of())))
                .qualityLevel(QualityLevel.HIGH)
                .extractionMode("NATIVE_TEXT")
                .build();
        DocumentEnhancementResult enhancementResult = new DocumentEnhancementResult(
                null,
                List.of("leave policy"),
                List.of("How many leave days can be carried over?"),
                Map.of("doc_type", "policy", "contains_pii", false),
                "cache-1"
        );

        when(documentStorageService.fileExists("knowledge/doc-1")).thenReturn(true);
        when(documentStorageService.getFileSize("knowledge/doc-1")).thenReturn((long) Files.size(storedFile));
        when(documentStorageService.readPrefix(eq("knowledge/doc-1"), anyInt())).thenReturn("leave policy".getBytes());
        when(documentParserSelector.selectParser(any(), eq("doc.md"), eq("text/markdown"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<java.io.InputStream>>any(),
                eq("text/markdown"),
                any())).thenReturn(parseResult);
        when(documentEnhancer.enhance(any())).thenReturn(enhancementResult);
        // PHASE-01 tracer: ingestion now forms Parent/Child drafts through chunkParentChild.
        // The Child-level enricher is wired in sub-slice 2; this test stubs the Parent/Child
        // formation directly and asserts the legacy single-layer contract is no longer the
        // authoritative path.
        List<ParentChildChunkDraft> parentChildDrafts = List.of(new ParentChildChunkDraft(
                "11111111-1111-5111-8111-111111111111", "parent-1", 0, 0, "Text > block 1",
                "carry over rules", "leave policy", "Leave carry-over rule in the policy.",
                "{\"raw\":\"meta\"}"
        ));
        when(documentChunker.chunkParentChild(anyString(), any(), eq("kb-1"), eq("doc-1"), any())).thenReturn(parentChildDrafts);
        // PHASE-01: Child-level enricher is invoked on the Parent/Child path. These tests use
        when(chunkEnricher.enrichParentChild(any(), eq(parentChildDrafts))).thenReturn(parentChildDrafts);
        when(knowledgeDocumentRepository.findById("doc-1")).thenReturn(document);
        when(knowledgeBaseMilvusIndexer.prepareUpsert(eq("kb-1"), eq(document), anyList())).thenReturn(List.of());
        when(knowledgeDocumentPublishLease.publishCompleted(eq("kb-1"), eq("doc-1"),
                eq(document.getIngestionRevision()), anyList(), anyList())).thenReturn(document);

        ingestionService.ingestSync("kb-1", document);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkDTO>> chunkCaptor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeDocumentPublishLease).publishCompleted(eq("kb-1"), eq("doc-1"),
                eq(document.getIngestionRevision()), chunkCaptor.capture(), anyList());
        assertThat(chunkCaptor.getValue()).singleElement().satisfies(chunk -> {
            assertThat(chunk.getId()).isEqualTo("11111111-1111-5111-8111-111111111111");
            assertThat(chunk.getContent()).isEqualTo("carry over rules");
            assertThat(chunk.getParentContent()).isEqualTo("leave policy");
            assertThat(chunk.getDocumentContext()).contains("Document type: policy", "leave policy");
            assertThat(chunk.getContextPrefix()).isEqualTo("Leave carry-over rule in the policy.");
            assertThat(chunk.getIngestionRevision()).isEqualTo(document.getIngestionRevision());
        });
    }

    @Test
    void shouldStripNullCharactersBeforePersistingKnowledgeChunks() throws Exception {
        Path storedFile = tempDir.resolve("doc-null.pdf");
        Files.writeString(storedFile, "pdf payload");

        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-null")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-null")
                .originalFilename("doc.txt")
                .mimeType("text/plain")
                .contentHash("hash-null")
                .ingestionRevision("rev:rag-parent-child-v1:hash-null")
                .retryCount(0)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        // PHASE-01 owns TXT/Markdown FULL-segment Parent/Child formation; a PAGE/PDF input
        // is out of scope until PHASE-04, so this contract test uses a FULL text segment.
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("parsed\u0000content", 0, SegmentType.FULL, Map.of())))
                .qualityLevel(QualityLevel.HIGH)
                .extractionMode("NATIVE_TEXT")
                .build();
        List<ParentChildChunkDraft> drafts = List.of(new ParentChildChunkDraft(
                "22222222-2222-5222-8222-222222222222",
                "parent-1",
                0,
                0,
                "Text > block 1",
                "chunk\u0000-body",
                "raw\u0000parent",
                "context -prefix",
                "{\"raw\":\"meta\u0000data\"}"
        ));

        when(documentStorageService.fileExists("knowledge/doc-null")).thenReturn(true);
        when(documentStorageService.getFileSize("knowledge/doc-null")).thenReturn((long) Files.size(storedFile));
        when(documentStorageService.readPrefix(eq("knowledge/doc-null"), anyInt())).thenReturn("pdf".getBytes());
        when(documentParserSelector.selectParser(any(), eq("doc.txt"), eq("text/plain"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<InputStream>>any(),
                eq("text/plain"),
                any())).thenReturn(parseResult);
        when(documentEnhancer.enhance(any())).thenReturn(new DocumentEnhancementResult(
                null, List.of("null cleanup"), List.of(), Map.of("doc_type", "other"), "cache-null"));
        when(documentChunker.chunkParentChild(anyString(), any(), eq("kb-1"), eq("doc-null"), any())).thenReturn(drafts);
        when(chunkEnricher.enrichParentChild(any(), eq(drafts))).thenReturn(drafts);
        when(knowledgeDocumentRepository.findById("doc-null")).thenReturn(document);
        when(knowledgeBaseMilvusIndexer.prepareUpsert(eq("kb-1"), eq(document), anyList())).thenReturn(List.of());
        when(knowledgeDocumentPublishLease.publishCompleted(eq("kb-1"), eq("doc-null"),
                eq(document.getIngestionRevision()), anyList(), anyList())).thenReturn(document);

        ingestionService.ingestSync("kb-1", document);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<KnowledgeChunkDTO>> chunkCaptor = ArgumentCaptor.forClass(List.class);
        verify(knowledgeDocumentPublishLease).publishCompleted(eq("kb-1"), eq("doc-null"),
                eq(document.getIngestionRevision()), chunkCaptor.capture(), anyList());
        assertThat(chunkCaptor.getValue()).singleElement().satisfies(chunk -> {
            assertThat(chunk.getContent()).isEqualTo("chunk-body").doesNotContain("\u0000");
            assertThat(chunk.getParentContent()).isEqualTo("rawparent").doesNotContain("\u0000");
            assertThat(chunk.getMetadata()).isEqualTo("{\"raw\":\"metadata\"}").doesNotContain("\u0000");
            assertThat(chunk.getContextPrefix()).isEqualTo("context-prefix").doesNotContain("\u0000");
        });
    }

    @Test
    void shouldClearIndexedContentWhenParserRejectsDocument() throws Exception {
        Path storedFile = tempDir.resolve("doc.pdf");
        Files.write(storedFile, "bad pdf".getBytes());

        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-1")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-1")
                .originalFilename("doc.pdf")
                .mimeType("application/pdf")
                .contentHash("hash-rejected")
                .ingestionRevision("rev:rag-parent-child-v1:hash-rejected")
                .retryCount(0)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("garbled", 0, SegmentType.PAGE, Map.of("pageNumber", 1))))
                .qualityLevel(QualityLevel.REJECTED)
                .warnings(List.of("Parser quality gate rejected this PDF"))
                .extractionMode("NATIVE_TEXT")
                .build();

        when(documentStorageService.fileExists("knowledge/doc-1")).thenReturn(true);
        when(documentStorageService.getFileSize("knowledge/doc-1")).thenReturn((long) Files.size(storedFile));
        when(documentStorageService.readPrefix(eq("knowledge/doc-1"), anyInt())).thenReturn("bad pdf".getBytes());
        when(documentParserSelector.selectParser(any(), eq("doc.pdf"), eq("application/pdf"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<java.io.InputStream>>any(),
                eq("application/pdf"),
                any())).thenReturn(parseResult);
        when(knowledgeDocumentRepository.findById("doc-1")).thenReturn(document);
        when(knowledgeDocumentPublishLease.markRejected(eq("kb-1"), eq("doc-1"),
                eq(document.getIngestionRevision()), anyString())).thenReturn(document);

        ingestionService.ingestSync("kb-1", document);

        verify(knowledgeDocumentPublishLease).markRejected(eq("kb-1"), eq("doc-1"),
                eq(document.getIngestionRevision()), eq("Parser quality gate rejected this PDF"));
        verify(documentEnhancer, never()).enhance(any());
    }

    @Test
    void shouldUseStoredContentDigestWhenKnowledgeDocumentContentHashMissing() throws Exception {
        Path storedFile = tempDir.resolve("doc-no-hash.pdf");
        Files.writeString(storedFile, "pdf payload for digest fallback");
        String expectedDigest = sha256Hex(Files.readAllBytes(storedFile));

        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-no-hash")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-no-hash")
                .originalFilename("doc.pdf")
                .mimeType("application/pdf")
                .ingestionRevision("rev:rag-parent-child-v1:no-hash")
                .retryCount(0)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("parsed content", 0, SegmentType.FULL, Map.of())))
                .qualityLevel(QualityLevel.HIGH)
                .extractionMode("NATIVE_TEXT")
                .build();
        DocumentEnhancementResult enhancementResult = new DocumentEnhancementResult(
                null,
                List.of(),
                List.of(),
                Map.of("doc_type", "other"),
                null
        );

        when(documentStorageService.fileExists("knowledge/doc-no-hash")).thenReturn(true);
        when(documentStorageService.getFileSize("knowledge/doc-no-hash")).thenReturn((long) Files.size(storedFile));
        when(documentStorageService.readPrefix(eq("knowledge/doc-no-hash"), anyInt())).thenReturn("pdf".getBytes());
        when(documentStorageService.openInputStream("knowledge/doc-no-hash")).thenAnswer(invocation -> Files.newInputStream(storedFile));
        when(documentParserSelector.selectParser(any(), eq("doc.pdf"), eq("application/pdf"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<InputStream>>any(),
                eq("application/pdf"),
                any())).thenReturn(parseResult);
        when(documentEnhancer.enhance(any())).thenReturn(enhancementResult);
        List<ParentChildChunkDraft> digestDrafts = List.of(new ParentChildChunkDraft(
                "33333333-3333-5333-8333-333333333333", "parent-1", 0, 0,
                "Text > block 1", "parsed content", "parsed content", "digest context", "{}"));
        when(documentChunker.chunkParentChild(anyString(), any(), eq("kb-1"), eq("doc-no-hash"), any()))
                .thenReturn(digestDrafts);
        when(chunkEnricher.enrichParentChild(any(), any())).thenAnswer(invocation -> invocation.getArgument(1));
        when(knowledgeDocumentRepository.findById("doc-no-hash")).thenReturn(document);
        when(knowledgeBaseMilvusIndexer.prepareUpsert(eq("kb-1"), eq(document), anyList())).thenReturn(List.of());
        when(knowledgeDocumentPublishLease.publishCompleted(eq("kb-1"), eq("doc-no-hash"),
                eq(document.getIngestionRevision()), anyList(), anyList())).thenReturn(document);

        ingestionService.ingestSync("kb-1", document);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> optionsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(documentParser).parse(
                org.mockito.ArgumentMatchers.<java.util.function.Supplier<InputStream>>any(),
                eq("application/pdf"),
                optionsCaptor.capture()
        );
        assertThat(optionsCaptor.getValue())
                .containsEntry("documentCacheKey", "knowledge-content:" + expectedDigest);
    }

    @Test
    void shouldRejectBlankParserProjectionBeforeEitherLlmStage() throws Exception {
        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-empty")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-empty")
                .originalFilename("empty.txt")
                .mimeType("text/plain")
                .contentHash("empty-hash")
                .ingestionRevision("rev:rag-parent-child-v1:empty")
                .build();
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("  \n", 0, SegmentType.FULL, Map.of())))
                .qualityLevel(QualityLevel.HIGH)
                .build();
        when(knowledgeDocumentRepository.findById("doc-empty")).thenReturn(document);
        when(documentStorageService.fileExists("knowledge/doc-empty")).thenReturn(true);
        when(documentStorageService.getFileSize("knowledge/doc-empty")).thenReturn(2L);
        when(documentStorageService.readPrefix(eq("knowledge/doc-empty"), anyInt())).thenReturn(new byte[]{' ', '\n'});
        when(documentParserSelector.selectParser(any(), eq("empty.txt"), eq("text/plain"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<InputStream>>any(),
                eq("text/plain"), any())).thenReturn(parseResult);
        when(knowledgeDocumentPublishLease.markRejected(
                "kb-1", "doc-empty", document.getIngestionRevision(),
                "Knowledge document contains no extractable text")).thenReturn(document);

        ingestionService.ingestSync("kb-1", document);

        verify(knowledgeDocumentPublishLease).markRejected(
                "kb-1", "doc-empty", document.getIngestionRevision(),
                "Knowledge document contains no extractable text");
        verify(documentEnhancer, never()).enhance(any());
        verify(chunkEnricher, never()).enrichParentChild(any(), any());
    }

    @Test
    void shouldNotRetryUnsupportedProgrammingPath() throws Exception {
        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-unsupported")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-unsupported")
                .originalFilename("doc.md")
                .mimeType("text/markdown")
                .contentHash("unsupported-hash")
                .ingestionRevision("rev:rag-parent-child-v1:unsupported")
                .build();
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("content", 0, SegmentType.FULL, Map.of())))
                .qualityLevel(QualityLevel.HIGH)
                .build();
        when(knowledgeDocumentRepository.findById("doc-unsupported")).thenReturn(document);
        when(documentStorageService.fileExists("knowledge/doc-unsupported")).thenReturn(true);
        when(documentStorageService.getFileSize("knowledge/doc-unsupported")).thenReturn(7L);
        when(documentStorageService.readPrefix(eq("knowledge/doc-unsupported"), anyInt())).thenReturn("content".getBytes());
        when(documentParserSelector.selectParser(any(), eq("doc.md"), eq("text/markdown"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<InputStream>>any(),
                eq("text/markdown"), any())).thenReturn(parseResult);
        when(documentEnhancer.enhance(any())).thenReturn(new DocumentEnhancementResult(
                null, List.of("content"), List.of(), Map.of("doc_type", "other"), "cache"));
        when(documentChunker.chunkParentChild(anyString(), any(), eq("kb-1"), eq("doc-unsupported"), any()))
                .thenThrow(new UnsupportedOperationException("unsupported contract"));
        when(knowledgeDocumentPublishLease.markFailed(
                eq("kb-1"), eq("doc-unsupported"), eq(document.getIngestionRevision()), anyString()))
                .thenReturn(document);

        assertThatThrownBy(() -> ingestionService.ingestSync("kb-1", document))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("unsupported contract");
    }

    @Test
    void shouldSkipSlowWorkWhenAttemptBecomesStaleUnderLease() {
        KnowledgeDocumentDTO document = KnowledgeDocumentDTO.builder()
                .id("doc-stale")
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/doc-stale")
                .originalFilename("doc.txt")
                .mimeType("text/plain")
                .ingestionRevision("rev:rag-parent-child-v1:stale")
                .build();
        when(knowledgeDocumentRepository.findById("doc-stale")).thenReturn(document);
        when(knowledgeDocumentPublishLease.beginAttempt(
                "kb-1", "doc-stale", document.getIngestionRevision())).thenReturn(null);

        ingestionService.ingestSync("kb-1", document);

        verify(documentStorageService, never()).fileExists(anyString());
        verify(documentEnhancer, never()).enhance(any());
        verify(knowledgeDocumentPublishLease, never()).markFailed(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void shouldKeepFailureStatePersistenceFailureRetryable() throws Exception {
        KnowledgeDocumentDTO document = minimalCurrentDocument("doc-state-failure");
        when(knowledgeDocumentRepository.findById(document.getId())).thenReturn(document);
        when(documentStorageService.fileExists(document.getStoragePath())).thenReturn(false);
        when(knowledgeDocumentPublishLease.markFailed(
                eq("kb-1"), eq(document.getId()), eq(document.getIngestionRevision()), anyString()))
                .thenThrow(new IllegalStateException("database temporarily unavailable"));

        assertThatThrownBy(() -> ingestionService.ingestSync("kb-1", document))
                .isInstanceOf(RetryableKnowledgeDocumentIngestionException.class)
                .hasMessage("Knowledge document failure state could not be persisted for documentId=" + document.getId())
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldKeepRejectionStatePersistenceFailureRetryable() throws Exception {
        KnowledgeDocumentDTO document = minimalCurrentDocument("doc-rejection-state-failure");
        when(knowledgeDocumentRepository.findById(document.getId())).thenReturn(document);
        when(documentStorageService.fileExists(document.getStoragePath())).thenReturn(true);
        when(documentStorageService.getFileSize(document.getStoragePath())).thenReturn(7L);
        when(documentStorageService.readPrefix(eq(document.getStoragePath()), anyInt())).thenReturn("content".getBytes());
        when(documentParserSelector.selectParser(any(), eq("doc.txt"), eq("text/plain"), eq(PipelineSource.KNOWLEDGE)))
                .thenThrow(new FileRejectedException("unsupported source"));
        when(knowledgeDocumentPublishLease.markRejected(
                "kb-1", document.getId(), document.getIngestionRevision(), "unsupported source"))
                .thenThrow(new IllegalStateException("database temporarily unavailable"));

        assertThatThrownBy(() -> ingestionService.ingestSync("kb-1", document))
                .isInstanceOf(RetryableKnowledgeDocumentIngestionException.class)
                .hasMessage("Knowledge document rejection state could not be persisted for documentId=" + document.getId())
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldKeepConfiguredModelFailureTerminal() throws Exception {
        KnowledgeDocumentDTO document = minimalCurrentDocument("doc-config-failure");
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment("content", 0, SegmentType.FULL, "Text", Map.of())))
                .qualityLevel(QualityLevel.HIGH)
                .build();
        when(knowledgeDocumentRepository.findById(document.getId())).thenReturn(document);
        when(documentStorageService.fileExists(document.getStoragePath())).thenReturn(true);
        when(documentStorageService.getFileSize(document.getStoragePath())).thenReturn(7L);
        when(documentStorageService.readPrefix(eq(document.getStoragePath()), anyInt())).thenReturn("content".getBytes());
        when(documentParserSelector.selectParser(any(), eq("doc.txt"), eq("text/plain"), eq(PipelineSource.KNOWLEDGE)))
                .thenReturn(documentParser);
        when(documentParser.parse(org.mockito.ArgumentMatchers.<java.util.function.Supplier<InputStream>>any(),
                eq("text/plain"), any())).thenReturn(parseResult);
        when(documentEnhancer.enhance(any()))
                .thenThrow(new IllegalArgumentException("Configured document enrichment model is unavailable"));
        when(knowledgeDocumentPublishLease.markFailed(
                eq("kb-1"), eq(document.getId()), eq(document.getIngestionRevision()), anyString()))
                .thenReturn(document);

        assertThatThrownBy(() -> ingestionService.ingestSync("kb-1", document))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Configured document enrichment model is unavailable");
    }

    private KnowledgeDocumentDTO minimalCurrentDocument(String id) {
        return KnowledgeDocumentDTO.builder()
                .id(id)
                .knowledgeBaseId("kb-1")
                .storagePath("knowledge/" + id)
                .originalFilename("doc.txt")
                .mimeType("text/plain")
                .contentHash(id + "-hash")
                .ingestionRevision("rev:rag-parent-child-v1:" + id)
                .build();
    }

    private String sha256Hex(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }
}
