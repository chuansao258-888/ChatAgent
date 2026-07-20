package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.parser.DocumentParser;
import com.yulong.chatagent.rag.parser.DocumentParserSelector;
import com.yulong.chatagent.rag.parser.DetectedFileType;
import com.yulong.chatagent.rag.parser.ParseResult;
import com.yulong.chatagent.rag.parser.ParseSegment;
import com.yulong.chatagent.rag.parser.ParserType;
import com.yulong.chatagent.rag.parser.PipelineSource;
import com.yulong.chatagent.rag.parser.QualityLevel;
import com.yulong.chatagent.rag.parser.SegmentType;
import com.yulong.chatagent.rag.vector.milvus.SessionFileMilvusIndexer;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileIngestionServiceTest {

    @Mock private DocumentStorageService documentStorageService;
    @Mock private DocumentParserSelector documentParserSelector;
    @Mock private DocumentChunker documentChunker;
    @Mock private DocumentEnhancer documentEnhancer;
    @Mock private ChunkEnricher chunkEnricher;
    @Mock private SessionFileMilvusIndexer sessionFileMilvusIndexer;
    @Mock private SessionFilePublishLease sessionFilePublishLease;
    @Mock private DocumentParser documentParser;

    private FileIngestionService ingestionService;

    @BeforeEach
    void setUp() {
        ingestionService = new FileIngestionService(
                documentStorageService,
                documentParserSelector,
                documentChunker,
                documentEnhancer,
                chunkEnricher,
                sessionFileMilvusIndexer,
                sessionFilePublishLease);
    }

    @Test
    void shouldRejectImageWithNoExtractableTextBeforeEitherTextLlm() throws Exception {
        ChatSessionFileDTO sessionFile = sessionFile("file-1", "scan.png", "image/png");
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment(
                        "", 0, SegmentType.FIGURE, "Image",
                        Map.of("contentOrigin", "VDP_TRANSCRIBED", "degraded", true))))
                .parserType(ParserType.IMAGE.getType())
                .qualityLevel(QualityLevel.MEDIUM)
                .extractionMode("VLM_IMAGE")
                .build();
        when(sessionFilePublishLease.beginAttempt("session-1", "file-1", "rev-1"))
                .thenReturn(sessionFile);
        stubParse(sessionFile, parseResult);

        ingestionService.ingest("session-1", sessionFile);

        verify(sessionFilePublishLease).markRejected("session-1", "file-1", "rev-1");
        verify(documentEnhancer, never()).enhance(any());
        verify(documentChunker, never()).chunkParentChild(any(), any(), any(), any(), any());
        verify(sessionFileMilvusIndexer, never()).prepareUpsert(any(), any(), any());
    }

    @Test
    void shouldPublishRevisionBoundParentChildRowsWithoutMutatingRawText() throws Exception {
        ChatSessionFileDTO sessionFile = sessionFile("file-null", "notes.md", "text/markdown");
        ParseResult parseResult = ParseResult.builder()
                .segments(List.of(new ParseSegment(
                        "note\u0000s", 0, SegmentType.FULL, "Notes", Map.of("contentFormat", "MARKDOWN"))))
                .parserType(ParserType.MARKDOWN.getType())
                .qualityLevel(QualityLevel.HIGH)
                .extractionMode("NATIVE_TEXT")
                .build();
        ParentChildChunkDraft rawDraft = new ParentChildChunkDraft(
                "11111111-1111-5111-8111-111111111111",
                "parent-1", 0, 0, "Notes > block 1",
                "hello\u0000world", "# Notes\nhello\u0000world", null,
                "{\"trace\":\"ab\u0000cd\"}");
        ParentChildChunkDraft enriched = new ParentChildChunkDraft(
                rawDraft.childId(), rawDraft.parentId(), 0, 0, rawDraft.sourceLocator(),
                rawDraft.rawChildContent(), rawDraft.rawParentContent(), "Useful context", rawDraft.metadata());
        DocumentEnhancementResult enhancement = new DocumentEnhancementResult(
                List.of("notes"), List.of("What do the notes say?"),
                Map.of("doc_type", "manual", "documentModelId", "model"), "cache-1");

        when(sessionFilePublishLease.beginAttempt("session-1", "file-null", "rev-1"))
                .thenReturn(sessionFile);
        stubParse(sessionFile, parseResult);
        when(documentEnhancer.enhance(any())).thenReturn(enhancement);
        when(documentChunker.chunkParentChild(
                eq("rev-1"), eq(RagSourceType.SESSION_FILE), eq("session-1"), eq("file-null"), any()))
                .thenReturn(List.of(rawDraft));
        when(chunkEnricher.enrichParentChild(any(), eq(List.of(rawDraft))))
                .thenReturn(List.of(enriched));
        when(sessionFileMilvusIndexer.prepareUpsert(eq("session-1"), eq(sessionFile), any()))
                .thenReturn(List.of());
        when(sessionFilePublishLease.publishCompleted(
                eq("session-1"), eq("file-null"), eq("rev-1"), any(), eq(List.of())))
                .thenAnswer(invocation -> {
                    sessionFile.setParseStatus("COMPLETED");
                    return sessionFile;
                });

        ingestionService.ingest("session-1", sessionFile);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<FileChunkDTO>> chunkCaptor = ArgumentCaptor.forClass(List.class);
        verify(sessionFilePublishLease).publishCompleted(
                eq("session-1"), eq("file-null"), eq("rev-1"), chunkCaptor.capture(), eq(List.of()));
        assertThat(chunkCaptor.getValue()).singleElement().satisfies(chunk -> {
            assertThat(chunk.getId()).isEqualTo(rawDraft.childId());
            assertThat(chunk.getContent()).isEqualTo("helloworld");
            assertThat(chunk.getParentContent()).isEqualTo("# Notes\nhelloworld");
            assertThat(chunk.getDocumentContext()).contains("Document type: manual", "Keywords: notes");
            assertThat(chunk.getContextPrefix()).isEqualTo("Useful context");
            assertThat(chunk.getSourceLocator()).isEqualTo("Notes > block 1");
            assertThat(chunk.getIngestionRevision()).isEqualTo("rev-1");
            assertThat(chunk.getMetadata()).isEqualTo("{\"trace\":\"abcd\"}");
        });
        assertThat(parseResult.getSegments().get(0).text()).isEqualTo("note\u0000s");
    }

    @Test
    void shouldPassStrongDetectedTypeToParserOptions() throws Exception {
        ChatSessionFileDTO sessionFile = sessionFile("file-doc", "upload.bin", "application/octet-stream");
        DetectedFileType detected = DetectedFileType.accepted("doc", "application/msword");
        ParseResult parseResult = ParseResult.ofText("");
        when(sessionFilePublishLease.beginAttempt("session-1", "file-doc", "rev-1"))
                .thenReturn(sessionFile);
        when(documentStorageService.getFileSize(sessionFile.getStoragePath())).thenReturn(128L);
        when(documentStorageService.readPrefix(eq(sessionFile.getStoragePath()), anyInt()))
                .thenReturn(new byte[]{1, 2, 3});
        when(documentParserSelector.detectFileType(
                any(), eq("upload.bin"), eq("application/octet-stream"), eq(PipelineSource.SESSION)))
                .thenReturn(detected);
        when(documentParserSelector.selectParser(detected)).thenReturn(documentParser);
        when(documentParser.parse(
                org.mockito.ArgumentMatchers.<Supplier<InputStream>>any(),
                eq("application/msword"), any())).thenReturn(parseResult);

        ingestionService.ingest("session-1", sessionFile);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> optionsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(documentParser).parse(
                org.mockito.ArgumentMatchers.<Supplier<InputStream>>any(),
                eq("application/msword"), optionsCaptor.capture());
        assertThat(optionsCaptor.getValue()).containsEntry("fileExtension", "doc");
        verify(sessionFilePublishLease).markRejected("session-1", "file-doc", "rev-1");
    }

    private ChatSessionFileDTO sessionFile(String id, String name, String mimeType) {
        return ChatSessionFileDTO.builder()
                .id(id)
                .sessionId("session-1")
                .originalFilename(name)
                .mimeType(mimeType)
                .storagePath("sessions/session-1/" + id + "/" + name)
                .contentHash("hash-1")
                .ingestionRevision("rev-1")
                .pipelineVersion(ParentChildIdentity.PIPELINE_VERSION)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
    }

    private void stubParse(ChatSessionFileDTO sessionFile, ParseResult parseResult) throws Exception {
        when(documentStorageService.getFileSize(sessionFile.getStoragePath())).thenReturn(128L);
        when(documentStorageService.readPrefix(eq(sessionFile.getStoragePath()), anyInt()))
                .thenReturn(new byte[]{1, 2, 3});
        DetectedFileType detected = DetectedFileType.accepted(
                sessionFile.getOriginalFilename().substring(sessionFile.getOriginalFilename().lastIndexOf('.') + 1),
                sessionFile.getMimeType());
        when(documentParserSelector.detectFileType(
                any(), eq(sessionFile.getOriginalFilename()), eq(sessionFile.getMimeType()), eq(PipelineSource.SESSION)))
                .thenReturn(detected);
        when(documentParserSelector.selectParser(detected)).thenReturn(documentParser);
        when(documentParser.parse(
                org.mockito.ArgumentMatchers.<Supplier<InputStream>>any(), eq(sessionFile.getMimeType()), any()))
                .thenReturn(parseResult);
    }
}
