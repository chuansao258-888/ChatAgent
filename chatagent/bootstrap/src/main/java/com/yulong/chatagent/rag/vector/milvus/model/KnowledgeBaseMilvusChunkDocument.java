package com.yulong.chatagent.rag.vector.milvus.model;

/**
 * Row payload written to the knowledge-base Milvus collection.
 *
 * <p>Each row represents one Child. The raw Parent content, document context, source
 * locator and ingestion revision are repeated on every Child row so retrieval can expand
 * to answer context and emit citations without a query-time join or document-signal
 * lookup. {@code chunkId} carries the deterministic child identity.</p>
 */
public record KnowledgeBaseMilvusChunkDocument(
        String chunkId,
        String knowledgeBaseId,
        String documentId,
        int chunkIndex,
        String documentName,
        String sectionPath,
        String content,
        String contextText,
        String retrievalText,
        String bm25Text,
        boolean enabled,
        long createdAtEpochMillis,
        float[] embedding,
        String parentId,
        String rawParentContent,
        String documentContext,
        String sourceLocator,
        String ingestionRevision,
        String contextPrefix
) {

    /** Backwards-compatible constructor preserving the original 13-argument shape. */
    public KnowledgeBaseMilvusChunkDocument(
            String chunkId,
            String knowledgeBaseId,
            String documentId,
            int chunkIndex,
            String documentName,
            String sectionPath,
            String content,
            String contextText,
            String retrievalText,
            String bm25Text,
            boolean enabled,
            long createdAtEpochMillis,
            float[] embedding
    ) {
        this(chunkId, knowledgeBaseId, documentId, chunkIndex, documentName, sectionPath,
                content, contextText, retrievalText, bm25Text, enabled, createdAtEpochMillis,
                embedding, null, null, null, null, null, null);
    }
}
