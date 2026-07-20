package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.ingestion.model.BaseIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;

import java.util.List;

/**
 * Chunk-level enrichment hook executed after chunking and before persistence/indexing.
 *
 * <p>The required implementation enriches every non-empty Child and fails the entire
 * document attempt if any result is unavailable or invalid.</p>
 */
public interface ChunkEnricher {

    List<ParentChildChunkDraft> enrichParentChild(BaseIngestionContext context,
                                                  List<ParentChildChunkDraft> drafts);
}
