package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.ingestion.model.KnowledgeChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.parser.ParseSegment;

import java.util.List;

/**
 * Segment-aware chunking contract.
 *
 * <p>The legacy single-layer {@link #chunk(List)} path remains for session-file
 * ingestion until PHASE-02. The Parent/Child {@link #chunkParentChild(List)} path is
 * the authoritative knowledge-base contract from PHASE-01 onward.</p>
 */
public interface DocumentChunker {

    /**
     * Legacy single-layer chunking used by session-file ingestion.
     */
    List<KnowledgeChunkDraft> chunk(List<ParseSegment> segments);

    /**
     * Evidence-preserving Parent/Child formation. Implementations apply the deterministic
     * algorithm from the refactor plan: ordered parser semantic containers form Parents,
     * the existing format chunker rules form Children inside each Parent, and every Child
     * repeats its raw Parent content plus a Child-scoped source locator.
     *
     * <p>Locators, raw content and ordinals are immutable parser output; this method does
     * not invoke an LLM and does not produce generated context prefixes. The Child-level
     * enricher runs after this step.</p>
     *
     * @param ingestionRevision deterministic revision bound to file content and pipeline version
     * @param sourceType        authoritative source type namespace for identities
     * @param sourceId          authoritative source container id (e.g. knowledge base id)
     * @param documentId        authoritative document id
     * @param segments          ordered immutable parser output with source locators
     * @return ordered Parent/Child drafts with deterministic identities and raw content only
     */
    List<ParentChildChunkDraft> chunkParentChild(String ingestionRevision,
                                                 com.yulong.chatagent.rag.model.RagSourceType sourceType,
                                                 String sourceId,
                                                 String documentId,
                                                 List<ParseSegment> segments);
}
