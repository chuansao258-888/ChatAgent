package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.knowledge.port.KnowledgeChunkRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeDocumentRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeEnrichmentDraftRepository;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexer;
import com.yulong.chatagent.rag.vector.milvus.model.KnowledgeBaseMilvusChunkDocument;
import com.yulong.chatagent.support.dto.KnowledgeChunkDTO;
import com.yulong.chatagent.support.dto.KnowledgeDocumentDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Document-scoped publish lease implemented with the existing PostgreSQL document row lock.
 * Replace/delete transactions and final ingestion publication lock the same row identity.
 * The lock has no TTL or renewal window: commit/rollback releases it, and a fresh revision
 * check under the lock prevents an old worker from mutating a newer or deleted document.
 */
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentPublishLease {

    private final KnowledgeDocumentRepository knowledgeDocumentRepository;
    private final KnowledgeChunkRepository knowledgeChunkRepository;
    private final KnowledgeBaseMilvusIndexer knowledgeBaseMilvusIndexer;
    private final KnowledgeEnrichmentDraftRepository enrichmentDraftRepository;

    /**
     * Starts one revision-scoped attempt without holding the document lock across slow work.
     * A retry therefore leaves {@code FAILED} as soon as processing actually resumes, while a
     * stale worker cannot move a newer revision back to {@code PENDING}.
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentDTO beginAttempt(String knowledgeBaseId,
                                             String documentId,
                                             String expectedRevision) {
        KnowledgeDocumentDTO current = lockCurrent(knowledgeBaseId, documentId, expectedRevision);
        if (current == null) {
            return null;
        }
        current.setParseStatus("PENDING");
        current.setFailedReason(null);
        current.setUpdatedAt(LocalDateTime.now());
        requireUpdate(current);
        enrichmentDraftRepository.deleteOtherRevisions(documentId, expectedRevision);
        return current;
    }

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentDTO publishCompleted(String knowledgeBaseId,
                                                  String documentId,
                                                  String expectedRevision,
                                                  List<KnowledgeChunkDTO> chunks,
                                                  List<KnowledgeBaseMilvusChunkDocument> milvusRows) {
        KnowledgeDocumentDTO current = lockCurrent(knowledgeBaseId, documentId, expectedRevision);
        if (current == null) {
            return null;
        }
        knowledgeChunkRepository.deleteByKnowledgeDocumentId(documentId);
        knowledgeChunkRepository.saveAll(chunks);
        knowledgeBaseMilvusIndexer.replacePrepared(documentId, milvusRows);
        current.setParseStatus("COMPLETED");
        current.setFailedReason(null);
        current.setIndexedAt(LocalDateTime.now());
        current.setUpdatedAt(LocalDateTime.now());
        requireUpdate(current);
        enrichmentDraftRepository.deleteRevision(documentId, expectedRevision);
        return current;
    }

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentDTO markRejected(String knowledgeBaseId,
                                              String documentId,
                                              String expectedRevision,
                                              String reason) {
        KnowledgeDocumentDTO current = lockCurrent(knowledgeBaseId, documentId, expectedRevision);
        if (current == null) {
            return null;
        }
        clearIndexedContent(documentId);
        current.setParseStatus("REJECTED");
        current.setFailedReason(reason);
        current.setIndexedAt(null);
        current.setUpdatedAt(LocalDateTime.now());
        requireUpdate(current);
        return current;
    }

    @Transactional(rollbackFor = Exception.class)
    public KnowledgeDocumentDTO markFailed(String knowledgeBaseId,
                                            String documentId,
                                            String expectedRevision,
                                            String reason) {
        KnowledgeDocumentDTO current = lockCurrent(knowledgeBaseId, documentId, expectedRevision);
        if (current == null) {
            return null;
        }
        clearIndexedContent(documentId);
        current.setParseStatus("FAILED");
        current.setFailedReason(reason);
        current.setIndexedAt(null);
        current.setRetryCount((current.getRetryCount() == null ? 0 : current.getRetryCount()) + 1);
        current.setUpdatedAt(LocalDateTime.now());
        requireUpdate(current);
        return current;
    }

    private KnowledgeDocumentDTO lockCurrent(String knowledgeBaseId,
                                             String documentId,
                                             String expectedRevision) {
        if (!StringUtils.hasText(documentId) || !StringUtils.hasText(expectedRevision)) {
            throw new IllegalArgumentException("Document id and ingestion revision are required for publish");
        }
        KnowledgeDocumentDTO current = knowledgeDocumentRepository.findByIdForUpdate(documentId);
        if (current == null
                || Boolean.TRUE.equals(current.getDeleted())
                || !expectedRevision.equals(current.getIngestionRevision())
                || !knowledgeBaseId.equals(current.getKnowledgeBaseId())) {
            return null;
        }
        return current;
    }

    private void clearIndexedContent(String documentId) {
        knowledgeChunkRepository.deleteByKnowledgeDocumentId(documentId);
        knowledgeBaseMilvusIndexer.deleteByKnowledgeDocumentId(documentId);
    }

    private void requireUpdate(KnowledgeDocumentDTO document) {
        if (!knowledgeDocumentRepository.update(document)) {
            throw new IllegalStateException("Failed to update knowledge document under publish lease: " + document.getId());
        }
    }
}
