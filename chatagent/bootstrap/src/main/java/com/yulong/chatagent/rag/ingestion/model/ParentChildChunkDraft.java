package com.yulong.chatagent.rag.ingestion.model;

/**
 * Immutable Parent/Child chunk draft produced by the evidence-preserving chunker.
 *
 * <p>This is the authoritative chunking output for the knowledge-base vertical slice.
 * It separates the four text roles that the previous single-layer
 * {@link KnowledgeChunkDraft} collapsed:</p>
 * <ul>
 *   <li>{@code rawChildContent} — the immutable raw Child text used for Dense/BM25
 *       retrieval, rerank input and citation snippets. LLM output never overwrites it.</li>
 *   <li>{@code rawParentContent} — the immutable raw Parent text repeated on every
 *       Child row so retrieval can expand to answer context without a query-time join.</li>
 *   <li>{@code contextPrefix} — the Child-level LLM-generated retrieval prefix. It is
 *       generated content, never source evidence.</li>
 *   <li>{@code metadata} — serialized JSON carrying deterministic identity inputs and
 *       two-stage LLM provenance (modelId, promptVersion, cache/provenance key).</li>
 * </ul>
 *
 * <p>{@code childId}/{@code parentId} are deterministic and derived from source
 * identity, revision, ordinals, locators and content hashes so retries do not create
 * new SQL/Milvus identities. {@code sourceLocator} is the parser-derived display
 * location, no broader than the Parent locator.</p>
 */
public record ParentChildChunkDraft(
        String childId,
        String parentId,
        int parentOrdinal,
        int childOrdinal,
        String sourceLocator,
        String rawChildContent,
        String rawParentContent,
        String contextPrefix,
        String metadata
) {
}
