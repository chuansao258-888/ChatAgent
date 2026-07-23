package com.yulong.chatagent.knowledge.port;

import com.yulong.chatagent.support.dto.KnowledgeEnrichmentDraftDTO;

import java.util.List;

/**
 * Persistence port for revision-scoped, non-queryable knowledge enrichment drafts.
 */
public interface KnowledgeEnrichmentDraftRepository {

    List<KnowledgeEnrichmentDraftDTO> findByDocumentRevisionAndStage(
            String knowledgeDocumentId,
            String ingestionRevision,
            String stage);

    void save(KnowledgeEnrichmentDraftDTO draft);

    void deleteOtherRevisions(String knowledgeDocumentId, String ingestionRevision);

    void deleteRevision(String knowledgeDocumentId, String ingestionRevision);
}
