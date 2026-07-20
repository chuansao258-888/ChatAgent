package com.yulong.chatagent.support.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * DTO for one parsed retrieval chunk derived from a knowledge-base document.
 *
 * <p>The Parent/Child fields ({@code parentId}, {@code parentContent},
 * {@code documentContext}, {@code contextPrefix}, {@code sourceLocator},
 * {@code ingestionRevision}) are populated by the evidence-preserving knowledge pipeline
 * (ADR 0009 / PHASE-01). Legacy single-layer rows and the session-file path leave them
 * {@code null} and continue to populate {@code content}/{@code metadata} only.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeChunkDTO {
    private String id;
    private String knowledgeDocumentId;
    private Integer chunkIndex;
    private String content;
    private Integer tokenCount;
    private String metadata;
    private Boolean enabled;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String parentId;
    private String parentContent;
    private String documentContext;
    private String contextPrefix;
    private String sourceLocator;
    private String ingestionRevision;
}
