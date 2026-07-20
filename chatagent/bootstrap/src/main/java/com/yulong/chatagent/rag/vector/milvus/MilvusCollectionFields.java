package com.yulong.chatagent.rag.vector.milvus;

/**
 * Field names for the session-scoped chunk collection stored in Milvus.
 *
 * <p>The dense and sparse retrieval paths intentionally share {@code retrieval_text}/{@code
 * bm25_text} as their common source text.</p>
 */
final class MilvusCollectionFields {

    static final String CHILD_ID = "child_id";
    static final String PARENT_ID = "parent_id";
    static final String INGESTION_REVISION = "ingestion_revision";
    static final String SOURCE_TYPE = "source_type";
    static final String SOURCE_ID = "source_id";
    static final String DOCUMENT_ID = "document_id";
    static final String DOCUMENT_NAME = "document_name";
    static final String CHUNK_INDEX = "chunk_index";
    static final String SECTION_PATH = "section_path";
    static final String SOURCE_LOCATOR = "source_locator";
    static final String RAW_CHILD_CONTENT = "raw_child_content";
    static final String RAW_PARENT_CONTENT = "raw_parent_content";
    static final String DOCUMENT_CONTEXT = "document_context";
    static final String CONTEXT_PREFIX = "context_prefix";
    static final String RETRIEVAL_TEXT = "retrieval_text";
    static final String BM25_TEXT = "bm25_text";
    static final String BM25_SPARSE = "bm25_sparse";
    static final String ENABLED = "enabled";
    static final String CREATED_AT = "created_at";
    static final String EMBEDDING = "embedding";

    private MilvusCollectionFields() {
    }
}
