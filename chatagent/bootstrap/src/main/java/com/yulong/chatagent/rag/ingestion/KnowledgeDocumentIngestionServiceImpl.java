package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.knowledge.application.KnowledgeDocumentStatusSseService;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.parser.DocumentParser;
import com.yulong.chatagent.rag.parser.DocumentParserSelector;
import com.yulong.chatagent.rag.parser.FileRejectedException;
import com.yulong.chatagent.rag.parser.ParseResult;
import com.yulong.chatagent.rag.parser.PipelineSource;
import com.yulong.chatagent.rag.parser.QualityLevel;
import com.yulong.chatagent.rag.parser.TextCleanupUtil;
import com.yulong.chatagent.rag.application.DocumentStorageService;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.rag.vector.milvus.model.KnowledgeBaseMilvusChunkDocument;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.dao.NonTransientDataAccessException;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.io.IOException;
import java.security.MessageDigest;

/**
 * Knowledge-base document ingestion pipeline: fetch -> parse -> enhance -> chunk -> enrich -> persist -> index.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KnowledgeDocumentIngestionServiceImpl implements KnowledgeDocumentIngestionService {

    private static final int DETECTION_PREFIX_BYTES = 8192;

    private final KnowledgeDocumentRepository knowledgeDocumentRepository;
    private final DocumentStorageService documentStorageService;
    private final DocumentParserSelector documentParserSelector;
    private final DocumentChunker documentChunker;
    private final DocumentEnhancer documentEnhancer;
    private final ChunkEnricher chunkEnricher;
    private final KnowledgeBaseMilvusIndexer knowledgeBaseMilvusIndexer;
    private final KnowledgeDocumentPublishLease knowledgeDocumentPublishLease;
    private final KnowledgeDocumentStatusSseService knowledgeDocumentStatusSseService;

    @Override
    @Async
    public void ingest(String knowledgeBaseId, KnowledgeDocumentDTO knowledgeDocument) {
        ingestSync(knowledgeBaseId, knowledgeDocument);
    }

    @Override
    public void ingestSync(String knowledgeBaseId, KnowledgeDocumentDTO knowledgeDocument) {
        long ingestionStart = System.nanoTime();
        String documentId = knowledgeDocument == null ? null : knowledgeDocument.getId();
        if (knowledgeDocument == null) {
            return;
        }
        String ingestionRevision = knowledgeDocument.getIngestionRevision();
        if (!StringUtils.hasText(ingestionRevision)) {
            throw new IllegalArgumentException("Knowledge document ingestion revision is required");
        }
        KnowledgeDocumentDTO currentDocument = knowledgeDocumentRepository.findById(documentId);
        if (!isCurrentRevision(currentDocument, knowledgeBaseId, ingestionRevision)) {
            log.info("Knowledge document ingestion skipped before slow stages: knowledgeBaseId={}, documentId={}, revision={}, reason=stale-or-deleted",
                    knowledgeBaseId, documentId, ingestionRevision);
            return;
        }

        String fileExtension = getFileExtension(knowledgeDocument.getOriginalFilename());
        log.info("Knowledge document ingestion started: knowledgeBaseId={}, documentId={}, filename={}, extension={}, mimeType={}",
                knowledgeBaseId,
                documentId,
                knowledgeDocument.getOriginalFilename(),
                fileExtension,
                knowledgeDocument.getMimeType());

        try {
            KnowledgeDocumentDTO started = knowledgeDocumentPublishLease.beginAttempt(
                    knowledgeBaseId, documentId, ingestionRevision);
            if (started == null) {
                log.info("Knowledge document ingestion skipped before slow stages under lease: knowledgeBaseId={}, documentId={}, revision={}, reason=stale-or-deleted",
                        knowledgeBaseId, documentId, ingestionRevision);
                return;
            }
            publishStatus(started);
            if (!documentStorageService.fileExists(knowledgeDocument.getStoragePath())) {
                throw new IllegalStateException("Stored knowledge document is missing");
            }
            LoadedDocumentSource loadedSource = loadSource(knowledgeDocument);
            ParseResult parseResult = parseDocument(loadedSource, knowledgeDocument);
            log.info("Knowledge document parse result: knowledgeBaseId={}, documentId={}, parserType={}, extractionMode={}, qualityLevel={}, diagnostics={}, warnings={}",
                    knowledgeBaseId,
                    documentId,
                    parseResult.getParserType(),
                    parseResult.getExtractionMode(),
                    parseResult.getQualityLevel(),
                    parseResult.getDiagnostics(),
                    parseResult.getWarnings());
            if (parseResult.getQualityLevel() == QualityLevel.REJECTED) {
                publishStatus(knowledgeDocumentPublishLease.markRejected(
                        knowledgeBaseId,
                        documentId,
                        ingestionRevision,
                        firstWarningOrDefault(parseResult, "Knowledge document was rejected by the parser quality gate")));
                return;
            }
            if (!hasExtractableText(parseResult)) {
                publishStatus(knowledgeDocumentPublishLease.markRejected(
                        knowledgeBaseId,
                        documentId,
                        ingestionRevision,
                        "Knowledge document contains no extractable text"));
                return;
            }

            KnowledgeIngestionContext context = buildIngestionContext(knowledgeBaseId, knowledgeDocument, fileExtension, parseResult);
            DocumentEnhancementResult enhancement = documentEnhancer.enhance(context);
            // PHASE-01 knowledge-scope cleanup: the knowledge path must not consume
            // enhancedSegments-as-source. It chunks immutable parser segments directly via
            // context.resolveChunkSegments() (which now never sees a non-null enhancedSegments
            // on the knowledge path), and only the metadata fields (keywords/questions/
            // metadata/cacheKey) flow into documentContext. The enhancedSegments field and
            // DocumentEnhancementResult component remain in tree as scoped PHASE-02 legacy
            // surfaces for the session path; the knowledge path simply stops setting them.
            context.setKeywords(enhancement.keywords());
            context.setQuestions(enhancement.questions());
            context.setEnhancerMetadata(enhancement.metadata());
            context.setEnhancerCacheKey(enhancement.cacheKey());
            String documentContext = buildDocumentContext(enhancement, knowledgeDocument);
            if (!StringUtils.hasText(documentContext)) {
                throw new IllegalStateException("Document LLM did not produce a valid documentContext");
            }
            context.setDocumentContext(documentContext);
            // Evidence-preserving Parent/Child formation. The chunker consumes immutable
            // parser segments and produces deterministic child/parent identities scoped to
            // this ingestion revision. Raw child/parent content is never overwritten by
            // LLM output; the Child-level contextPrefix enricher runs fail-closed below
            // (RAG-DEC-010 / RAG-AC-008).
            List<ParentChildChunkDraft> parentChildDrafts = documentChunker.chunkParentChild(
                    ingestionRevision,
                    RagSourceType.KNOWLEDGE_BASE,
                    knowledgeBaseId,
                    documentId,
                    context.resolveChunkSegments());
            if (parentChildDrafts == null || parentChildDrafts.isEmpty()) {
                throw new IllegalStateException("Parent/Child formation produced no Child for non-empty parser text");
            }
            List<ParentChildChunkDraft> enrichedDrafts = chunkEnricher.enrichParentChild(context, parentChildDrafts);
            if (enrichedDrafts == null || enrichedDrafts.size() != parentChildDrafts.size()) {
                throw new IllegalStateException("Required Child enrichment returned an incomplete document result");
            }
            for (ParentChildChunkDraft enrichedDraft : enrichedDrafts) {
                if (enrichedDraft == null
                        || !StringUtils.hasText(enrichedDraft.rawChildContent())
                        || !StringUtils.hasText(enrichedDraft.rawParentContent())
                        || !StringUtils.hasText(enrichedDraft.contextPrefix())) {
                    throw new IllegalStateException("Required Child enrichment returned an invalid evidence row");
                }
            }
            List<KnowledgeChunkDTO> chunks = buildKnowledgeChunks(documentId, ingestionRevision, documentContext, enrichedDrafts);
            List<KnowledgeBaseMilvusChunkDocument> milvusRows = knowledgeBaseMilvusIndexer.prepareUpsert(
                    knowledgeBaseId, knowledgeDocument, chunks);

            KnowledgeDocumentDTO completed = knowledgeDocumentPublishLease.publishCompleted(
                    knowledgeBaseId, documentId, ingestionRevision, chunks, milvusRows);
            if (completed == null) {
                log.info("Knowledge document publication skipped under lease: knowledgeBaseId={}, documentId={}, revision={}, reason=stale-or-deleted",
                        knowledgeBaseId, documentId, ingestionRevision);
                return;
            }
            publishStatus(completed);
            log.info("Knowledge document ingestion finished: knowledgeBaseId={}, documentId={}, chunkCount={}, totalDurationMs={}",
                    knowledgeBaseId,
                    documentId,
                    chunks.size(),
                    (System.nanoTime() - ingestionStart) / 1_000_000);
        } catch (FileRejectedException e) {
            log.info("Knowledge document ingestion rejected before parse: knowledgeBaseId={}, documentId={}, reason={}",
                    knowledgeBaseId, documentId, e.getMessage());
            try {
                publishStatus(knowledgeDocumentPublishLease.markRejected(
                        knowledgeBaseId, documentId, ingestionRevision, e.getMessage()));
            } catch (Exception stateFailure) {
                throw new RetryableKnowledgeDocumentIngestionException(
                        "Knowledge document rejection state could not be persisted for documentId=" + documentId,
                        stateFailure);
            }
        } catch (Exception e) {
            log.warn("Knowledge document ingestion failed: knowledgeBaseId={}, documentId={}, error={}",
                    knowledgeBaseId, documentId, e.getMessage());
            KnowledgeDocumentDTO failed;
            try {
                failed = knowledgeDocumentPublishLease.markFailed(
                        knowledgeBaseId, documentId, ingestionRevision, e.getMessage());
            } catch (Exception stateFailure) {
                throw new RetryableKnowledgeDocumentIngestionException(
                        "Knowledge document failure state could not be persisted for documentId=" + documentId,
                        stateFailure);
            }
            if (failed == null) {
                log.info("Knowledge document failure ignored under lease: knowledgeBaseId={}, documentId={}, revision={}, reason=stale-or-deleted",
                        knowledgeBaseId, documentId, ingestionRevision);
                return;
            }
            publishStatus(failed);
            if (e instanceof RetryableKnowledgeDocumentIngestionException retryable) {
                throw retryable;
            }
            if (e instanceof IllegalArgumentException
                    || e instanceof UnsupportedOperationException
                    || e instanceof NonTransientDataAccessException) {
                throw (RuntimeException) e;
            }
            throw new RetryableKnowledgeDocumentIngestionException(
                    "Knowledge document ingestion failed for documentId=" + documentId,
                    e
            );
        }
    }

    private boolean hasExtractableText(ParseResult parseResult) {
        return parseResult != null
                && parseResult.getSegments() != null
                && parseResult.getSegments().stream()
                .anyMatch(segment -> segment != null && StringUtils.hasText(segment.text()));
    }

    private LoadedDocumentSource loadSource(KnowledgeDocumentDTO knowledgeDocument) throws Exception {
        String storagePath = knowledgeDocument.getStoragePath();
        long fileSize = documentStorageService.getFileSize(storagePath);
        FileSizeGuard.guardBeforeRead(
                fileSize,
                knowledgeDocument.getOriginalFilename()
        );
        byte[] prefix = documentStorageService.readPrefix(storagePath, DETECTION_PREFIX_BYTES);
        DocumentParser parser = documentParserSelector.selectParser(
                prefix,
                knowledgeDocument.getOriginalFilename(),
                knowledgeDocument.getMimeType(),
                PipelineSource.KNOWLEDGE
        );
        return new LoadedDocumentSource(parser, storagePath, fileSize);
    }

    private ParseResult parseDocument(LoadedDocumentSource loadedSource, KnowledgeDocumentDTO knowledgeDocument) {
        String mimeType = knowledgeDocument.getMimeType();
        if (!StringUtils.hasText(mimeType)) {
            mimeType = "application/octet-stream";
        }
        return loadedSource.parser().parse(
                () -> openStoredStream(loadedSource.storagePath()),
                mimeType,
                Map.of(
                        "fileSizeBytes", loadedSource.fileSizeBytes(),
                        "pipelineSource", PipelineSource.KNOWLEDGE,
                        "fileExtension", getFileExtension(knowledgeDocument.getOriginalFilename()),
                        "documentCacheKey", buildDocumentCacheKey(knowledgeDocument, loadedSource.storagePath())
                )
        );
    }

    private KnowledgeIngestionContext buildIngestionContext(String knowledgeBaseId,
                                                            KnowledgeDocumentDTO knowledgeDocument,
                                                            String fileExtension,
                                                            ParseResult parseResult) {
        return KnowledgeIngestionContext.builder()
                .knowledgeBaseId(knowledgeBaseId)
                .documentId(knowledgeDocument.getId())
                .fileExtension(fileExtension)
                .segments(parseResult.getSegments())
                .parseResult(parseResult)
                .build();
    }

    private List<KnowledgeChunkDTO> buildKnowledgeChunks(String documentId,
                                                          String ingestionRevision,
                                                          String documentContext,
                                                          List<ParentChildChunkDraft> drafts) {
        List<KnowledgeChunkDTO> chunks = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (int i = 0; i < drafts.size(); i++) {
            ParentChildChunkDraft draft = drafts.get(i);
            chunks.add(KnowledgeChunkDTO.builder()
                    .id(draft.childId())
                    .knowledgeDocumentId(documentId)
                    .chunkIndex(i)
                    .content(TextCleanupUtil.stripNullCharacters(draft.rawChildContent()))
                    .tokenCount(null)
                    .metadata(TextCleanupUtil.stripNullCharacters(draft.metadata()))
                    .enabled(true)
                    .createdAt(now)
                    .updatedAt(now)
                    .parentId(draft.parentId())
                    .parentContent(TextCleanupUtil.stripNullCharacters(draft.rawParentContent()))
                    .documentContext(TextCleanupUtil.stripNullCharacters(documentContext))
                    .contextPrefix(TextCleanupUtil.stripNullCharacters(draft.contextPrefix()))
                    .sourceLocator(draft.sourceLocator())
                    .ingestionRevision(ingestionRevision)
                    .build());
        }
        return chunks;
    }

    /**
     * Builds the document-level context string repeated on every Child row. Per plan §13.5 it
     * is derived from the document type, keywords and candidate questions produced by the
     * document LLM; it is generated metadata, never a rewritten document body, and never enters
     * citation evidence.
     */
    private String buildDocumentContext(DocumentEnhancementResult enhancement, KnowledgeDocumentDTO document) {
        if (enhancement == null) {
            return null;
        }
        List<String> keywords = enhancement.keywords();
        List<String> questions = enhancement.questions();
        Map<String, Object> metadata = enhancement.metadata();
        StringBuilder builder = new StringBuilder();
        if (metadata != null) {
            Object docType = metadata.get("doc_type");
            if (docType instanceof String value && StringUtils.hasText(value)) {
                builder.append("Document type: ").append(value).append('\n');
            }
        }
        if (keywords != null && !keywords.isEmpty()) {
            builder.append("Keywords: ").append(String.join(", ", keywords)).append('\n');
        }
        if (questions != null && !questions.isEmpty()) {
            builder.append("Candidate questions:");
            for (String question : questions) {
                builder.append("\n- ").append(question);
            }
        }
        String result = builder.toString().trim();
        return result.isEmpty() ? null : result;
    }

    private boolean isCurrentRevision(KnowledgeDocumentDTO document,
                                      String knowledgeBaseId,
                                      String ingestionRevision) {
        return document != null
                && !Boolean.TRUE.equals(document.getDeleted())
                && knowledgeBaseId.equals(document.getKnowledgeBaseId())
                && ingestionRevision.equals(document.getIngestionRevision());
    }

    private void publishStatus(KnowledgeDocumentDTO document) {
        if (document != null) {
            knowledgeDocumentStatusSseService.publishStatusUpdated(document);
        }
    }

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
            throw new UncheckedIOException("Failed to open stored knowledge document stream: " + storagePath, e);
        }
    }

    private String buildDocumentCacheKey(KnowledgeDocumentDTO knowledgeDocument, String storagePath) {
        if (knowledgeDocument == null) {
            return null;
        }
        if (StringUtils.hasText(knowledgeDocument.getContentHash())) {
            return "knowledge-content:" + knowledgeDocument.getContentHash().trim();
        }
        String contentDigest = computeStoredContentDigest(storagePath);
        return StringUtils.hasText(contentDigest) ? "knowledge-content:" + contentDigest : null;
    }

    private String computeStoredContentDigest(String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return null;
        }
        try (InputStream stream = openStoredStream(storagePath)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to compute knowledge document digest: " + storagePath, e);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute knowledge document digest: " + storagePath, e);
        }
    }

    private record LoadedDocumentSource(DocumentParser parser, String storagePath, long fileSizeBytes) {
    }
}
