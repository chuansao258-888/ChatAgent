package com.yulong.chatagent.rag.model;

/**
 * Source-aware chunk document prepared for indexing before it is adapted to a concrete vector
 * store schema.
 *
 * <p>The Parent/Child fields ({@code parentId}, {@code rawParentContent}, {@code documentContext},
 * {@code sourceLocator}, {@code ingestionRevision}) are populated by the evidence-preserving
 * knowledge pipeline; session-file rows leave them blank and continue to populate the legacy
 * {@code contextText}/{@code sectionPath}/{@code chunkIndex} fields.</p>
 */
public record IndexedChunkDocument(
        String chunkId,
        RagSourceType sourceType,
        String scopeId,
        String sourceId,
        String documentId,
        String documentName,
        Integer chunkIndex,
        String sectionPath,
        String content,
        String contextText,
        String retrievalText,
        boolean enabled,
        long createdAtEpochMillis,
        String parentId,
        String rawParentContent,
        String documentContext,
        String sourceLocator,
        String ingestionRevision,
        String contextPrefix
) {

    /** Backwards-compatible constructor preserving the original 13-argument shape. */
    public IndexedChunkDocument(
            String chunkId,
            RagSourceType sourceType,
            String scopeId,
            String sourceId,
            String documentId,
            String documentName,
            Integer chunkIndex,
            String sectionPath,
            String content,
            String contextText,
            String retrievalText,
            boolean enabled,
            long createdAtEpochMillis
    ) {
        this(chunkId, sourceType, scopeId, sourceId, documentId, documentName,
                chunkIndex, sectionPath, content, contextText, retrievalText, enabled,
                createdAtEpochMillis, null, null, null, null, null, null);
    }

    public int resolvedChunkIndex() {
        return chunkIndex == null ? 0 : chunkIndex;
    }

    public String resolvedContent() {
        return content == null ? "" : content;
    }

    public String resolvedRetrievalText() {
        if (retrievalText != null && !retrievalText.isBlank()) {
            return retrievalText;
        }
        return resolvedContent();
    }

    public String resolvedDocumentName() {
        if (documentName != null && !documentName.isBlank()) {
            return documentName;
        }
        if (documentId != null && !documentId.isBlank()) {
            return documentId;
        }
        return sourceId;
    }
}
