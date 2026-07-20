-- PHASE-02: one deterministic Child row per session file revision/index.
-- Legacy rows have NULL ingestion_revision and remain compatible until PHASE-05 reindex.
ALTER TABLE file_chunk
    ADD CONSTRAINT file_chunk_document_revision_index_key
        UNIQUE (session_file_id, ingestion_revision, chunk_index);
