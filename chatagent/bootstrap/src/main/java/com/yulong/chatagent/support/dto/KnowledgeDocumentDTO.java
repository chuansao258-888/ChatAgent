package com.yulong.chatagent.support.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * DTO describing one stored document inside a knowledge base.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeDocumentDTO {
    private String id;
    private String knowledgeBaseId;
    private String filename;
    private String originalFilename;
    private String mimeType;
    private Long sizeBytes;
    private String storagePath;
    private String parseStatus;
    private String contentHash;
    private String failedReason;
    private LocalDateTime indexedAt;
    private Integer retryCount;
    private String metadata;
    private Boolean deleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    // PHASE-01 (ADR 0009): document-level ingestion revision and pipeline version, used by
    // the MQ consumer to SKIP stale-revision tasks (RAG-DEC-024 / RAG-AC-024). Additive.
    private String ingestionRevision;
    private String pipelineVersion;
}
