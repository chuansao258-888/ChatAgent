package com.yulong.chatagent.support.persistence.adapter.knowledge;

import com.yulong.chatagent.knowledge.port.KnowledgeEnrichmentDraftRepository;
import com.yulong.chatagent.support.dto.KnowledgeEnrichmentDraftDTO;
import com.yulong.chatagent.support.persistence.mapper.KnowledgeEnrichmentDraftMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;

/** MyBatis-backed knowledge enrichment draft persistence. */
@Repository
public class MyBatisKnowledgeEnrichmentDraftRepository implements KnowledgeEnrichmentDraftRepository {

    private final KnowledgeEnrichmentDraftMapper mapper;

    public MyBatisKnowledgeEnrichmentDraftRepository(KnowledgeEnrichmentDraftMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public List<KnowledgeEnrichmentDraftDTO> findByDocumentRevisionAndStage(
            String knowledgeDocumentId,
            String ingestionRevision,
            String stage) {
        return new ArrayList<>(mapper.selectByDocumentRevisionAndStage(
                knowledgeDocumentId, ingestionRevision, stage));
    }

    @Override
    public void save(KnowledgeEnrichmentDraftDTO draft) {
        if (mapper.upsert(draft) != 1) {
            throw new IllegalStateException("Failed to persist knowledge enrichment draft");
        }
    }

    @Override
    public void deleteOtherRevisions(String knowledgeDocumentId, String ingestionRevision) {
        mapper.deleteOtherRevisions(knowledgeDocumentId, ingestionRevision);
    }

    @Override
    public void deleteRevision(String knowledgeDocumentId, String ingestionRevision) {
        mapper.deleteRevision(knowledgeDocumentId, ingestionRevision);
    }
}
