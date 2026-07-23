package com.yulong.chatagent.support.persistence.mapper;

import com.yulong.chatagent.support.dto.KnowledgeEnrichmentDraftDTO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** Mapper for revision-scoped knowledge enrichment drafts. */
@Mapper
public interface KnowledgeEnrichmentDraftMapper {

    List<KnowledgeEnrichmentDraftDTO> selectByDocumentRevisionAndStage(
            @Param("knowledgeDocumentId") String knowledgeDocumentId,
            @Param("ingestionRevision") String ingestionRevision,
            @Param("stage") String stage);

    int upsert(KnowledgeEnrichmentDraftDTO draft);

    int deleteOtherRevisions(
            @Param("knowledgeDocumentId") String knowledgeDocumentId,
            @Param("ingestionRevision") String ingestionRevision);

    int deleteRevision(
            @Param("knowledgeDocumentId") String knowledgeDocumentId,
            @Param("ingestionRevision") String ingestionRevision);
}
