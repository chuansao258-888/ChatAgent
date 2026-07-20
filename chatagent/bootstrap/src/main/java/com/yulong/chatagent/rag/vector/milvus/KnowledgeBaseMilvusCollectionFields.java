package com.yulong.chatagent.rag.vector.milvus;

/**
 * Field names for the knowledge-base chunk collection stored in Milvus.
 */
final class KnowledgeBaseMilvusCollectionFields {

    static final String CHUNK_ID = "child_id";
    static final String SOURCE_TYPE = "source_type";
    static final String KNOWLEDGE_BASE_ID = "source_id";
    static final String DOCUMENT_ID = "document_id";
    static final String CHUNK_INDEX = "chunk_index";
    static final String DOCUMENT_NAME = "document_name";
    static final String SECTION_PATH = "section_path";
    static final String CONTENT = "raw_child_content";
    static final String RETRIEVAL_TEXT = "retrieval_text";
    static final String BM25_TEXT = "bm25_text";
    static final String BM25_SPARSE = "bm25_sparse";
    static final String EMBEDDING = "embedding";
    // Evidence-preserving Parent/Child fields (PHASE-01). Populated by the v2 knowledge
    // collection; absent from session rows.
    static final String PARENT_ID = "parent_id";
    static final String PARENT_CONTENT = "raw_parent_content";
    static final String DOCUMENT_CONTEXT = "document_context";
    static final String CONTEXT_PREFIX = "context_prefix";
    static final String SOURCE_LOCATOR = "source_locator";
    static final String INGESTION_REVISION = "ingestion_revision";

    private KnowledgeBaseMilvusCollectionFields() {
    }
}
