package com.yulong.chatagent.support.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Durable, non-queryable output from one successful knowledge-ingestion enrichment item.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeEnrichmentDraftDTO {
    private String knowledgeDocumentId;
    private String ingestionRevision;
    private String stage;
    private String itemKey;
    private String inputHash;
    private String result;
    private String modelId;
    private String promptVersion;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
