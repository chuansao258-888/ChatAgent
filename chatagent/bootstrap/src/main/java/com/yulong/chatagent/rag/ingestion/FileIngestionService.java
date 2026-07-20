package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.SessionIngestionContext;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.parser.DocumentParser;
import com.yulong.chatagent.rag.parser.DocumentParserSelector;
import com.yulong.chatagent.rag.parser.DetectedFileType;
import com.yulong.chatagent.rag.parser.FileRejectedException;
import com.yulong.chatagent.rag.parser.ParseResult;
import com.yulong.chatagent.rag.parser.PipelineSource;
import com.yulong.chatagent.rag.parser.QualityLevel;
import com.yulong.chatagent.rag.parser.TextCleanupUtil;
import com.yulong.chatagent.rag.vector.milvus.SessionFileMilvusIndexer;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusChunkDocument;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import com.yulong.chatagent.support.dto.FileChunkDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Default session-file ingestion pipeline:
 * fetch -> parse -> enhance -> chunk -> enrich -> persist -> index.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FileIngestionService {

    private static final int DETECTION_PREFIX_BYTES = 8192;

    private final DocumentStorageService documentStorageService;
    private final DocumentParserSelector documentParserSelector;
    private final DocumentChunker documentChunker;
    private final DocumentEnhancer documentEnhancer;
    private final ChunkEnricher chunkEnricher;
    private final SessionFileMilvusIndexer sessionFileMilvusIndexer;
    private final SessionFilePublishLease sessionFilePublishLease;

    @Async
    public void ingest(String sessionId, ChatSessionFileDTO sessionFile) {
        if (sessionFile == null || !StringUtils.hasText(sessionFile.getIngestionRevision())) {
            throw new IllegalArgumentException("Session file ingestion revision is required");
        }
        long ingestionStart = System.nanoTime();
        String ingestionRevision = sessionFile.getIngestionRevision();
        ChatSessionFileDTO current = sessionFilePublishLease.beginAttempt(
                sessionId, sessionFile.getId(), ingestionRevision);
        if (current == null) {
            log.info("Session file ingestion skipped before slow stages: sessionId={}, sessionFileId={}, revision={}, reason=stale-or-deleted",
                    sessionId, sessionFile.getId(), ingestionRevision);
            return;
        }
        SessionIngestionContext context = initializeContext(sessionId, current);
        log.info("File ingestion started: sessionId={}, sessionFileId={}, filename={}, extension={}, mimeType={}",
                sessionId,
                sessionFile.getId(),
                sessionFile.getOriginalFilename(),
                context.getFileExtension(),
                sessionFile.getMimeType());

        try {
            long stageStart = System.nanoTime();
            LoadedDocumentSource loadedSource = fetchSource(context);
            context.setFileExtension(loadedSource.detectedFileType().extension());
            log.info("File ingestion stage completed: sessionFileId={}, stage=fetch, bytes={}, durationMs={}",
                    sessionFile.getId(),
                    loadedSource.fileSizeBytes(),
                    elapsedMs(stageStart));

            stageStart = System.nanoTime();
            ParseResult parseResult = parseDocument(context, loadedSource);
            log.info("File ingestion stage completed: sessionFileId={}, stage=parse, parsedChars={}, durationMs={}",
                    sessionFile.getId(),
                    parseResult.totalChars(),
                    elapsedMs(stageStart));
            if (shouldRejectParseResult(parseResult) || !hasExtractableText(parseResult)) {
                handleRejectedParseResult(context, parseResult);
                return;
            }

            stageStart = System.nanoTime();
            DocumentEnhancementResult enhancement = enhanceDocument(context);
            log.info("File ingestion stage completed: sessionFileId={}, stage=enhance, documentContextChars={}, durationMs={}",
                    sessionFile.getId(),
                    context.getDocumentContext() == null ? 0 : context.getDocumentContext().length(),
                    elapsedMs(stageStart));

            stageStart = System.nanoTime();
            List<ParentChildChunkDraft> drafts = chunkDocument(context, ingestionRevision);
            log.info("File ingestion stage completed: sessionFileId={}, stage=chunk, chunkCount={}, durationMs={}",
                    sessionFile.getId(),
                    drafts.size(),
                    elapsedMs(stageStart));

            stageStart = System.nanoTime();
            List<ParentChildChunkDraft> enrichedDrafts = enrichChunks(context, drafts);
            log.info("File ingestion stage completed: sessionFileId={}, stage=enrich, chunkCount={}, durationMs={}",
                    sessionFile.getId(),
                    enrichedDrafts.size(),
                    elapsedMs(stageStart));

            stageStart = System.nanoTime();
            List<FileChunkDTO> chunks = buildFileChunks(context, ingestionRevision, enrichedDrafts);
            log.info("File ingestion stage completed: sessionFileId={}, stage=build_chunks, chunkCount={}, durationMs={}",
                    sessionFile.getId(),
                    chunks.size(),
                    elapsedMs(stageStart));

            stageStart = System.nanoTime();
            List<MilvusChunkDocument> milvusRows = sessionFileMilvusIndexer.prepareUpsert(
                    sessionId, context.getSessionFile(), chunks);
            ChatSessionFileDTO completed = sessionFilePublishLease.publishCompleted(
                    sessionId,
                    context.getSessionFile().getId(),
                    ingestionRevision,
                    chunks,
                    milvusRows);
            if (completed == null) {
                log.info("Session file publication skipped: sessionId={}, sessionFileId={}, revision={}, reason=stale-or-deleted",
                        sessionId, context.getSessionFile().getId(), ingestionRevision);
                return;
            }
            log.info("File ingestion stage completed: sessionFileId={}, stage=persist, chunkCount={}, durationMs={}",
                    sessionFile.getId(),
                    chunks.size(),
                    elapsedMs(stageStart));
            log.info("File ingestion finished: sessionId={}, sessionFileId={}, parseStatus={}, totalDurationMs={}",
                    sessionId,
                    sessionFile.getId(),
                    completed.getParseStatus(),
                    elapsedMs(ingestionStart));
        } catch (FileRejectedException e) {
            handleRejected(context, e.getMessage());
        } catch (Exception e) {
            handleIngestionFailure(context, e);
        }
    }

    /**
     * Builds the mutable ingestion context once so every downstream stage works on the same
     * session-file state.
     */
    private SessionIngestionContext initializeContext(String sessionId, ChatSessionFileDTO sessionFile) {
        return SessionIngestionContext.builder()
                .sessionId(sessionId)
                .sessionFile(sessionFile)
                .fileExtension(getFileExtension(sessionFile.getOriginalFilename()))
                .build();
    }

    // 旧 Markdown 专用分支判断已停用：当前摄取流程统一由 DocumentParserSelector
    // 根据文件前缀、扩展名、MIME 和 pipeline source 选择 parser。
    // private boolean supportsMarkdownIngestion(SessionIngestionContext context) {
    //     return "md".equals(context.getFileExtension()) || "markdown".equals(context.getFileExtension());
    // }

    private LoadedDocumentSource fetchSource(SessionIngestionContext context) throws Exception {
        String storagePath = context.getSessionFile().getStoragePath();
        long fileSize = documentStorageService.getFileSize(storagePath);
        FileSizeGuard.guardBeforeRead(
                fileSize,
                context.getSessionFile().getOriginalFilename()
        );
        byte[] prefix = documentStorageService.readPrefix(storagePath, DETECTION_PREFIX_BYTES);
        DetectedFileType detectedFileType = documentParserSelector.detectFileType(
                prefix,
                context.getSessionFile().getOriginalFilename(),
                context.getSessionFile().getMimeType(),
                PipelineSource.SESSION
        );
        DocumentParser parser = documentParserSelector.selectParser(detectedFileType);
        return new LoadedDocumentSource(parser, detectedFileType, storagePath, fileSize);
    }

    private ParseResult parseDocument(SessionIngestionContext context, LoadedDocumentSource loadedSource) {
        ParseResult result = loadedSource.parser().parse(
                () -> openStoredStream(loadedSource.storagePath()),
                loadedSource.detectedFileType().mimeType(),
                Map.of(
                        "fileSizeBytes", loadedSource.fileSizeBytes(),
                        "pipelineSource", PipelineSource.SESSION,
                        "sessionId", context.getSessionId(),
                        "fileExtension", context.getFileExtension(),
                        "documentCacheKey", buildDocumentCacheKey(context)
                )
        );
        context.setParseResult(result);
        context.setSegments(result.getSegments());
        return result;
    }

    private DocumentEnhancementResult enhanceDocument(SessionIngestionContext context) {
        DocumentEnhancementResult enhancement = documentEnhancer.enhance(context);
        context.setEnhancerMetadata(enhancement.metadata());
        context.setEnhancerCacheKey(enhancement.cacheKey());
        context.setDocumentContext(enhancement.documentContext());
        if (!StringUtils.hasText(context.getDocumentContext())) {
            throw new IllegalStateException("Document LLM did not produce a valid documentContext");
        }
        return enhancement;
    }

    private List<ParentChildChunkDraft> chunkDocument(SessionIngestionContext context,
                                                       String ingestionRevision) {
        List<ParentChildChunkDraft> drafts = documentChunker.chunkParentChild(
                ingestionRevision,
                RagSourceType.SESSION_FILE,
                context.getSessionId(),
                context.getSessionFile().getId(),
                context.resolveChunkSegments());
        if (drafts == null || drafts.isEmpty()) {
            throw new IllegalStateException("Parent/Child formation produced no Child for non-empty parser text");
        }
        return drafts;
    }

    private List<ParentChildChunkDraft> enrichChunks(SessionIngestionContext context,
                                                      List<ParentChildChunkDraft> drafts) {
        List<ParentChildChunkDraft> enriched = chunkEnricher.enrichParentChild(context, drafts);
        if (enriched == null || enriched.size() != drafts.size()) {
            throw new IllegalStateException("Required Child enrichment returned an incomplete document result");
        }
        for (ParentChildChunkDraft draft : enriched) {
            if (draft == null
                    || !StringUtils.hasText(draft.rawChildContent())
                    || !StringUtils.hasText(draft.rawParentContent())
                    || !StringUtils.hasText(draft.contextPrefix())) {
                throw new IllegalStateException("Required Child enrichment returned an invalid evidence row");
            }
        }
        return enriched;
    }

    /**
     * Materializes transient chunk drafts into persistence DTOs with stable ids and indices.
     */
    private List<FileChunkDTO> buildFileChunks(SessionIngestionContext context,
                                                String ingestionRevision,
                                                List<ParentChildChunkDraft> drafts) {
        List<FileChunkDTO> chunks = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (int i = 0; i < drafts.size(); i++) {
            ParentChildChunkDraft draft = drafts.get(i);
            chunks.add(FileChunkDTO.builder()
                    .id(draft.childId())
                    .sessionFileId(context.getSessionFile().getId())
                    .chunkIndex(i)
                    .content(TextCleanupUtil.stripNullCharacters(draft.rawChildContent()))
                    .tokenCount(null)
                    .metadata(TextCleanupUtil.stripNullCharacters(draft.metadata()))
                    .enabled(true)
                    .createdAt(now)
                    .updatedAt(now)
                    .parentId(draft.parentId())
                    .parentContent(TextCleanupUtil.stripNullCharacters(draft.rawParentContent()))
                    .documentContext(TextCleanupUtil.stripNullCharacters(context.getDocumentContext()))
                    .contextPrefix(TextCleanupUtil.stripNullCharacters(draft.contextPrefix()))
                    .sourceLocator(draft.sourceLocator())
                    .ingestionRevision(ingestionRevision)
                    .build());
        }
        return chunks;
    }

    private boolean shouldRejectParseResult(ParseResult parseResult) {
        return parseResult.getQualityLevel() == QualityLevel.REJECTED;
    }

    private boolean hasExtractableText(ParseResult parseResult) {
        return parseResult != null
                && parseResult.getSegments() != null
                && parseResult.getSegments().stream()
                .anyMatch(segment -> segment != null && StringUtils.hasText(segment.text()));
    }

    private void handleRejectedParseResult(SessionIngestionContext context, ParseResult parseResult) {
        String defaultReason = hasExtractableText(parseResult)
                ? "Session file was rejected by the parser quality gate"
                : "Session file contains no extractable text";
        handleRejected(context, firstWarningOrDefault(parseResult, defaultReason));
    }

    private void handleRejected(SessionIngestionContext context, String reason) {
        log.info("Session file ingestion rejected: sessionFileId={}, reason={}",
                context.getSessionFile().getId(), reason);
        sessionFilePublishLease.markRejected(
                context.getSessionId(),
                context.getSessionFile().getId(),
                context.getSessionFile().getIngestionRevision());
    }

    private void handleIngestionFailure(SessionIngestionContext context, Exception e) {
        log.warn("Failed to parse uploaded file into chunks: sessionFileId={}, error={}",
                context.getSessionFile().getId(), e.getMessage());
        sessionFilePublishLease.markFailed(
                context.getSessionId(),
                context.getSessionFile().getId(),
                context.getSessionFile().getIngestionRevision());
    }

    private long elapsedMs(long startTime) {
        return (System.nanoTime() - startTime) / 1_000_000;
    }

    /**
     * Uses the original filename as the primary type signal because upload MIME types are often
     * too generic for markdown and office documents.
     */
    private String getFileExtension(String filename) {
        if (filename == null || !filename.contains(".")) {
            return "";
        }
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
    }

    private String firstWarningOrDefault(ParseResult parseResult, String defaultMessage) {
        if (parseResult.getWarnings() == null || parseResult.getWarnings().isEmpty()) {
            return defaultMessage;
        }
        String firstWarning = parseResult.getWarnings().get(0);
        return StringUtils.hasText(firstWarning) ? firstWarning : defaultMessage;
    }

    private InputStream openStoredStream(String storagePath) {
        try {
            return documentStorageService.openInputStream(storagePath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open stored session file stream: " + storagePath, e);
        }
    }

    private String buildDocumentCacheKey(SessionIngestionContext context) {
        if (context == null || context.getSessionFile() == null) {
            return null;
        }
        if (StringUtils.hasText(context.getSessionFile().getContentHash())) {
            return "session-content:" + context.getSessionFile().getContentHash().trim();
        }
        if (StringUtils.hasText(context.getSessionFile().getId())) {
            return "session-file:" + context.getSessionFile().getId().trim();
        }
        return StringUtils.hasText(context.getSessionFile().getStoragePath())
                ? "session-storage:" + context.getSessionFile().getStoragePath().trim()
                : null;
    }

    private record LoadedDocumentSource(DocumentParser parser,
                                        DetectedFileType detectedFileType,
                                        String storagePath,
                                        long fileSizeBytes) {
    }
}
