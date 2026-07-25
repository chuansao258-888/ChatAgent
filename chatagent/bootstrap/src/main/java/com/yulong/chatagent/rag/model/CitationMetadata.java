package com.yulong.chatagent.rag.model;

/**
 * Structured citation metadata attached to assistant messages and SSE payloads.
 * <p>
 * 它和 RetrievalHit 的字段高度相似，但语义不同：
 * RetrievalHit 是检索内部结果，CitationMetadata 是最终 assistant 消息 metadata 里给前端展示的引用来源。
 *
 * <p>Per ADR 0010, {@code sourceType} uses the public {@link CitationSourceType}
 * (SESSION_FILE / KNOWLEDGE_BASE / WEB) instead of the RAG-internal
 * {@link RagSourceType}; KB and session-file citations map from the RAG-internal
 * enum at the citation boundary, and Web citations come from the Brave search
 * adapter (ADR 0007). Web citations add the additive, nullable {@code url},
 * {@code publishedAt} and {@code provider} fields; existing RAG fields
 * ({@code childId}, {@code parentId}, {@code sourceLocator}) are unchanged.
 *
 * @param sourceType 来源类型，前端可用来显示“会话文件/知识库/Web”
 * @param sourceId 来源容器 ID
 * @param documentId 文档 ID
 * @param documentName 文档名称
 * @param sectionPath 章节路径或 chunk 位置
 * @param chunkIndex chunk 序号
 * @param snippet 给引用面板展示的短摘录
 * @param score 检索/rerank 分数
 * @param scoreType 分数类型或过滤状态
 * @param isFallback 是否为兜底结果
 * @param url Web 引用的已验证公开 HTTP(S) 地址；仅 WEB 来源使用
 * @param publishedAt Web 引用的发布时间；仅 WEB 来源可填充
 * @param provider Web 搜索提供方；仅 WEB 来源使用
 */
public record CitationMetadata(
        CitationSourceType sourceType,
        String sourceId,
        String documentId,
        String documentName,
        String sectionPath,
        Integer chunkIndex,
        String snippet,
        Double score,
        String scoreType,
        boolean isFallback,
        String childId,
        String parentId,
        String sourceLocator,
        String url,
        java.time.Instant publishedAt,
        String provider
) {

    /**
     * Backwards-compatible constructor for the original RAG 13-argument shape.
     * Maps the RAG-internal source type to the public citation source type and
     * leaves the Web-only fields null.
     */
    public CitationMetadata(
            RagSourceType sourceType,
            String sourceId,
            String documentId,
            String documentName,
            String sectionPath,
            Integer chunkIndex,
            String snippet,
            Double score,
            String scoreType,
            boolean isFallback,
            String childId,
            String parentId,
            String sourceLocator
    ) {
        this(CitationSourceType.valueOf(sourceType.name()),
                sourceId, documentId, documentName, sectionPath, chunkIndex,
                snippet, score, scoreType, isFallback,
                childId, parentId, sourceLocator, null, null, null);
    }

    /** Backwards-compatible constructor preserving the original 10-argument shape. */
    public CitationMetadata(
            RagSourceType sourceType,
            String sourceId,
            String documentId,
            String documentName,
            String sectionPath,
            Integer chunkIndex,
            String snippet,
            Double score,
            String scoreType,
            boolean isFallback
    ) {
        this(sourceType, sourceId, documentId, documentName, sectionPath, chunkIndex,
                snippet, score, scoreType, isFallback, null, null, null);
    }
}
