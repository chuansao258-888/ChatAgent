package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.ingestion.model.BaseIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;

import java.util.List;

/**
 * Chunk-level enrichment hook executed after chunking and before persistence/indexing.
 *
 * <p>Two contracts coexist while the evidence-preserving Parent/Child path rolls out:</p>
 * <ul>
 *   <li>{@link #enrich(BaseIngestionContext, List)} — legacy single-layer path used by
 *       session-file ingestion until PHASE-02.</li>
 *   <li>{@link #enrichParentChild(BaseIngestionContext, List)} — Parent/Child path used by
 *       the knowledge pipeline from PHASE-01. The default implementation is a pass-through
 *       so configurations without a contextual enricher bean still compile and run; the
 *       production LLM implementation overrides it with fail-closed semantics.</li>
 * </ul>
 */
public interface ChunkEnricher {

    /**
     * Returns the chunk drafts to persist. Implementations may rewrite metadata, embedding text,
     * or retrieval-specific context while keeping the original chunk order.
     */
    List<KnowledgeChunkDraft> enrich(BaseIngestionContext context, List<KnowledgeChunkDraft> drafts);

    /**
     * Parent/Child enrichment. The default implementation returns drafts unchanged with a
     * {@code null} contextPrefix so configurations without a contextual enricher (e.g. tests,
     * disabled state) continue to function. Production implementations must override this to
     * produce a bounded non-empty {@code contextPrefix} for every non-empty Child and must
     * fail the entire attempt on any call error, timeout, blank or invalid response
     * (RAG-DEC-010 / RAG-AC-008); raw child/parent content must never be overwritten.
     */
    default List<ParentChildChunkDraft> enrichParentChild(BaseIngestionContext context,
                                                          List<ParentChildChunkDraft> drafts) {
        if (drafts == null || drafts.isEmpty()) {
            return drafts;
        }
        throw new IllegalStateException("Parent/Child ingestion requires the contextual LLM enricher");
    }
}
