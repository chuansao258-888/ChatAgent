package com.yulong.chatagent.rag.model;

/**
 * Public, user-facing citation source type.
 * <p>
 * Per ADR 0010 this is intentionally separate from the RAG-internal
 * {@link RagSourceType}: KB and session-file citations map from the RAG-internal
 * enum, while Web citations come from the Brave search adapter (ADR 0007). The
 * RAG-internal enum is never extended with Web, and one turn-wide citation
 * sequence is shared across all three source types.
 */
public enum CitationSourceType {
    SESSION_FILE,
    KNOWLEDGE_BASE,
    WEB
}
