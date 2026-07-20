-- V36: Evidence-preserving Parent/Child RAG ingestion (ADR 0009 / PHASE-01).
--
-- Each knowledge_chunk / file_chunk row now represents one Child. The raw Parent
-- content, document context, source locator and deterministic ingestion revision are
-- repeated on every Child row so retrieval can expand to answer context and emit
-- citations without a query-time join or document-signal lookup.
--
-- knowledge_document / chat_session_file carry the document-level ingestion revision
-- and pipeline version so the MQ consumer can detect and SKIP stale-revision tasks
-- (RAG-DEC-024 / RAG-DEC-025 / RAG-AC-024) without reading chunk rows.
--
-- Additive only: existing columns are unchanged so legacy rows and the session-file
-- path continue to work until their respective phases.

ALTER TABLE knowledge_document
    ADD COLUMN IF NOT EXISTS ingestion_revision VARCHAR(96),
    ADD COLUMN IF NOT EXISTS pipeline_version   VARCHAR(64);

ALTER TABLE knowledge_chunk
    ADD COLUMN IF NOT EXISTS parent_id          VARCHAR(64),
    ADD COLUMN IF NOT EXISTS parent_content     TEXT,
    ADD COLUMN IF NOT EXISTS document_context   TEXT,
    ADD COLUMN IF NOT EXISTS context_prefix     TEXT,
    ADD COLUMN IF NOT EXISTS source_locator     TEXT,
    ADD COLUMN IF NOT EXISTS ingestion_revision VARCHAR(96);

-- content权威语义固定为 raw Child；generated text 不写入 content。
-- (document_context / context_prefix 是独立显式字段，不隐藏在 metadata 中。)
-- 为重试幂等保护 (source document id, ingestion_revision, chunk_index) 唯一约束。
ALTER TABLE knowledge_chunk
    ADD CONSTRAINT knowledge_chunk_document_revision_index_key
        UNIQUE (knowledge_document_id, ingestion_revision, chunk_index);

-- chat_session_file 同样增加 content_hash / ingestion_revision / pipeline_version，
-- 供后续会话文件阶段使用；本迁移只是 schema 对齐，会话文件 Parent/Child 行为由 PHASE-02 写入。
ALTER TABLE chat_session_file
    ADD COLUMN IF NOT EXISTS content_hash       VARCHAR(128),
    ADD COLUMN IF NOT EXISTS ingestion_revision VARCHAR(96),
    ADD COLUMN IF NOT EXISTS pipeline_version   VARCHAR(64);

-- 同样的证据保留字段加到 file_chunk，供后续会话文件阶段使用；本迁移只是schema对齐，
-- 会话文件 Parent/Child 行为由 PHASE-02 写入。
ALTER TABLE file_chunk
    ADD COLUMN IF NOT EXISTS parent_id          VARCHAR(64),
    ADD COLUMN IF NOT EXISTS parent_content     TEXT,
    ADD COLUMN IF NOT EXISTS document_context   TEXT,
    ADD COLUMN IF NOT EXISTS context_prefix     TEXT,
    ADD COLUMN IF NOT EXISTS source_locator     TEXT,
    ADD COLUMN IF NOT EXISTS ingestion_revision VARCHAR(96);
