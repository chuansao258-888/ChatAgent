package com.yulong.chatagent.rag.vector.milvus.model;

/**
 * Row payload written to the session-scoped Milvus collection.
 *
 * @param retrievalText text used for dense embedding generation
 * @param bm25Text text mirrored into the BM25 sparse function input field
 */
public record MilvusChunkDocument(
        String chunkId,
        String sessionId,
        String sessionFileId,
        int chunkIndex,
        String fileName,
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
        String contextPrefix,
        String sectionPath
) {

    public MilvusChunkDocument(
            String chunkId,
            String sessionId,
            String sessionFileId,
            int chunkIndex,
            String fileName,
            String content,
            String contextText,
            String retrievalText,
            String bm25Text,
            boolean enabled,
            long createdAtEpochMillis,
            float[] embedding
    ) {
        this(chunkId, sessionId, sessionFileId, chunkIndex, fileName, content, contextText,
                retrievalText, bm25Text, enabled, createdAtEpochMillis, embedding,
                null, null, null, null, null, null, null);
    }
}
