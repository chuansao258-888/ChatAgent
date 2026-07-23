CREATE TABLE knowledge_enrichment_draft (
    knowledge_document_id UUID NOT NULL,
    ingestion_revision VARCHAR(96) NOT NULL,
    stage VARCHAR(16) NOT NULL,
    item_key VARCHAR(64) NOT NULL,
    input_hash VARCHAR(64) NOT NULL,
    result TEXT NOT NULL,
    model_id VARCHAR(100) NOT NULL,
    prompt_version VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (knowledge_document_id, ingestion_revision, stage, item_key),
    CONSTRAINT knowledge_enrichment_draft_document_fkey
        FOREIGN KEY (knowledge_document_id)
        REFERENCES knowledge_document(id)
        ON DELETE CASCADE,
    CONSTRAINT knowledge_enrichment_draft_stage_check
        CHECK (stage IN ('DOCUMENT', 'CHILD'))
);

CREATE INDEX idx_knowledge_enrichment_draft_document_revision
    ON knowledge_enrichment_draft (knowledge_document_id, ingestion_revision);
