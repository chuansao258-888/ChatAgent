package com.yulong.chatagent.rag.vector.milvus.model;

import lombok.Builder;
import lombok.With;

/**
 * One Milvus similarity hit returned from a vector-store collection.
 *
 * <p>The Parent/Child fields ({@code parentId}, {@code rawParentContent},
 * {@code documentContext}, {@code sourceLocator}, {@code ingestionRevision}) are populated
 * by the v2 knowledge collection; legacy rows leave them {@code null}. {@code chunkId} now
 * carries the deterministic child identity on Parent/Child rows.</p>
 *
 * <p>PHASE-01 removed the legacy {@code documentKeywords}/{@code documentQuestions} signal
 * fields: documentContext is now persisted on each Child row and reaches the reranker through
 * {@code retrievalText}, so no runtime Redis/PG signal attach is needed.</p>
 *
 * @param score dense similarity score or BM25 sparse score, depending on the retrieval path
 */
@Builder
@With
public record MilvusSearchHit(
        String chunkId,
        String sourceId,
        String documentId,
        Integer chunkIndex,
        String documentName,
        String sectionPath,
        String content,
        String contextText,
        String retrievalText,
        Double score,
        String scoreType,
        String parentId,
        String rawParentContent,
        String documentContext,
        String sourceLocator,
        String ingestionRevision,
        String contextPrefix
) {
    public MilvusSearchHit {
        if (scoreType == null || scoreType.isBlank()) {
            scoreType = score == null ? "fallback" : "retrieval";
        }
    }

    public MilvusSearchHit(
            String chunkId,
            String sourceId,
            String documentId,
            Integer chunkIndex,
            String documentName,
            String sectionPath,
            String content,
            String contextText,
            String retrievalText,
            Double score
    ) {
        this(chunkId, sourceId, documentId, chunkIndex, documentName, sectionPath, content,
                contextText, retrievalText, score, null, null, null, null, null, null, null);
    }
}
