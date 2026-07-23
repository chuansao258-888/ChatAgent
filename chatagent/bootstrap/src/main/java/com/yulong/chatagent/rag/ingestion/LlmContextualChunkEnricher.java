package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.knowledge.port.KnowledgeEnrichmentDraftRepository;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import com.yulong.chatagent.rag.ingestion.model.BaseIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.SessionIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext;
import com.yulong.chatagent.support.dto.KnowledgeEnrichmentDraftDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HexFormat;
import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Chunk-level contextualizer inspired by Anthropic contextual retrieval.
 *
 * <p>Each qualifying chunk receives a short chunk-specific context string. Retrieval text is
 * assembled later from chunk metadata and content by the index document assembler.</p>
 */
@Component
@Primary
@Slf4j
public class LlmContextualChunkEnricher implements ChunkEnricher {

    private static final String CHILD_STAGE = "CHILD";
    private static final int CHILD_MAX_OUTPUT_TOKENS = 1024;

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final ContextualChunkEnricherProperties properties;
    private final ObjectMapper objectMapper;
    private final KnowledgeEnrichmentDraftRepository enrichmentDraftRepository;

    public LlmContextualChunkEnricher(PromptLoader promptLoader,
                                      ChatModelRouter chatModelRouter,
                                      ContextualChunkEnricherProperties properties,
                                      ObjectMapper objectMapper,
                                      KnowledgeEnrichmentDraftRepository enrichmentDraftRepository) {
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.enrichmentDraftRepository = enrichmentDraftRepository;
    }

    /**
     * Parent/Child contextual enrichment with fail-closed semantics (RAG-DEC-010 / RAG-AC-008).
     *
     * <p>Every non-empty Child receives a bounded, non-empty {@code contextPrefix} derived from
     * the document context, raw Parent and raw Child. Any call error, timeout, blank or invalid
     * response fails the entire ingestion attempt rather than publishing partial enrichment; the
     * knowledge MQ layer then retries the whole document. Raw child/parent content is never
     * overwritten — only {@code contextPrefix} is populated.</p>
     */
    @Override
    public List<ParentChildChunkDraft> enrichParentChild(BaseIngestionContext context,
                                                          List<ParentChildChunkDraft> drafts) {
        if (drafts == null || drafts.isEmpty()) {
            return drafts;
        }

        ChatClient chatClient;
        try {
            chatClient = chatModelRouter.route(properties.getModelId());
        } catch (Exception e) {
            throw new IllegalArgumentException("Configured contextual enrichment model is unavailable", e);
        }
        String systemPrompt;
        try {
            systemPrompt = promptLoader.load(PromptConstants.RAG_CHUNK_CTX_SYSTEM);
        } catch (Exception e) {
            throw new IllegalArgumentException("Configured contextual enrichment prompt is unavailable", e);
        }
        String documentContext = resolveDocumentContext(context);
        KnowledgeIngestionContext knowledgeContext = context instanceof KnowledgeIngestionContext value
                && StringUtils.hasText(value.getDocumentId())
                && StringUtils.hasText(value.getIngestionRevision())
                ? value
                : null;
        Map<String, KnowledgeEnrichmentDraftDTO> savedDrafts = loadSavedDrafts(knowledgeContext);
        List<ParentChildChunkDraft> enriched = new ArrayList<>(drafts.size());
        for (int i = 0; i < drafts.size(); i++) {
            ParentChildChunkDraft draft = drafts.get(i);
            if (draft == null || !StringUtils.hasText(draft.rawChildContent())) {
                // 空白 Child 不调用 LLM（无输入可 enrich）；原样保留。
                enriched.add(draft);
                continue;
            }
            String inputHash = enrichmentInputHash(documentContext, draft);
            KnowledgeEnrichmentDraftDTO saved = savedDrafts.get(draft.childId());
            if (matches(saved, knowledgeContext, draft.childId(), inputHash)) {
                enriched.add(withContextPrefix(context, draft, saved.getResult()));
                log.info("Contextual Parent/Child enrichment resumed: sourceId={}, childOrdinal={}",
                        resolveContextOwnerId(context), draft.childOrdinal());
                continue;
            }
            long chunkStart = System.nanoTime();
            String userPrompt;
            try {
                userPrompt = buildParentChildUserPrompt(documentContext, draft);
            } catch (Exception e) {
                throw new IllegalArgumentException("Configured contextual enrichment prompt is invalid", e);
            }
            String response;
            try {
                response = chatClient.prompt()
                        .system(systemPrompt)
                        .user(userPrompt)
                        .options(ChatOptions.builder()
                                .maxTokens(CHILD_MAX_OUTPUT_TOKENS)
                                .build())
                        .call()
                        .content();
            } catch (Exception e) {
                // fail-closed: 任一 Child 调用异常 → 整文档 attempt 失败，不 publish 部分 Child。
                throw new RetryableKnowledgeDocumentIngestionException(
                        "Contextual Child enrichment failed for sourceId=" + resolveContextOwnerId(context)
                                + ", childOrdinal=" + draft.childOrdinal(),
                        e);
            }
            String contextPrefix = normalizeContext(response, draft.rawChildContent().length());
            if (!StringUtils.hasText(contextPrefix)) {
                throw new RetryableKnowledgeDocumentIngestionException(
                        "Contextual Child enrichment returned blank/invalid response for sourceId="
                                + resolveContextOwnerId(context) + ", childOrdinal=" + draft.childOrdinal());
            }
            if (knowledgeContext != null) {
                LocalDateTime now = LocalDateTime.now();
                try {
                    enrichmentDraftRepository.save(KnowledgeEnrichmentDraftDTO.builder()
                            .knowledgeDocumentId(knowledgeContext.getDocumentId())
                            .ingestionRevision(knowledgeContext.getIngestionRevision())
                            .stage(CHILD_STAGE)
                            .itemKey(draft.childId())
                            .inputHash(inputHash)
                            .result(contextPrefix)
                            .modelId(properties.getModelId())
                            .promptVersion(properties.getPromptVersion())
                            .createdAt(now)
                            .updatedAt(now)
                            .build());
                } catch (Exception e) {
                    throw new RetryableKnowledgeDocumentIngestionException(
                            "Failed to persist contextual Child enrichment draft", e);
                }
            }
            enriched.add(withContextPrefix(context, draft, contextPrefix));
            log.info("Contextual Parent/Child enrichment completed: sourceId={}, childOrdinal={}, contextLength={}, durationMs={}",
                    resolveContextOwnerId(context),
                    draft.childOrdinal(),
                    contextPrefix.length(),
                    (System.nanoTime() - chunkStart) / 1_000_000);
        }
        return enriched;
    }

    private Map<String, KnowledgeEnrichmentDraftDTO> loadSavedDrafts(KnowledgeIngestionContext context) {
        if (context == null) {
            return Map.of();
        }
        try {
            return enrichmentDraftRepository.findByDocumentRevisionAndStage(
                            context.getDocumentId(), context.getIngestionRevision(), CHILD_STAGE)
                    .stream()
                    .collect(Collectors.toMap(
                            KnowledgeEnrichmentDraftDTO::getItemKey,
                            Function.identity(),
                            (left, right) -> right,
                            LinkedHashMap::new));
        } catch (Exception e) {
            throw new RetryableKnowledgeDocumentIngestionException(
                    "Failed to load contextual Child enrichment drafts", e);
        }
    }

    private ParentChildChunkDraft withContextPrefix(BaseIngestionContext context,
                                                     ParentChildChunkDraft draft,
                                                     String contextPrefix) {
        Map<String, Object> metadata = parseMetadata(draft.metadata());
        metadata.put("contextPrefix", contextPrefix);
        metadata.put("chunkEnrichment", "contextual_retrieval");
        metadata.put("contextModelId", properties.getModelId());
        metadata.put("contextPromptVersion", properties.getPromptVersion());
        metadata.put("contextProvenanceKey", draft.childId() + ":" + properties.getPromptVersion());
        metadata.put("documentCacheKey", context.getEnhancerCacheKey());
        Map<String, Object> documentMetadata = context.getEnhancerMetadata();
        if (documentMetadata != null) {
            copyIfPresent(documentMetadata, metadata, "documentModelId");
            copyIfPresent(documentMetadata, metadata, "documentPromptVersion");
        }
        return new ParentChildChunkDraft(
                    draft.childId(),
                    draft.parentId(),
                    draft.parentOrdinal(),
                    draft.childOrdinal(),
                    draft.sourceLocator(),
                    draft.rawChildContent(),
                    draft.rawParentContent(),
                    contextPrefix,
                    writeMetadata(metadata)
            );
    }

    private boolean matches(KnowledgeEnrichmentDraftDTO saved,
                            KnowledgeIngestionContext context,
                            String childId,
                            String inputHash) {
        return saved != null
                && context != null
                && context.getDocumentId().equals(saved.getKnowledgeDocumentId())
                && context.getIngestionRevision().equals(saved.getIngestionRevision())
                && CHILD_STAGE.equals(saved.getStage())
                && childId.equals(saved.getItemKey())
                && inputHash.equals(saved.getInputHash())
                && properties.getModelId().equals(saved.getModelId())
                && properties.getPromptVersion().equals(saved.getPromptVersion())
                && StringUtils.hasText(saved.getResult());
    }

    String enrichmentInputHash(String documentContext, ParentChildChunkDraft draft) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateDigest(digest, documentContext);
            updateDigest(digest, draft.rawParentContent());
            updateDigest(digest, draft.rawChildContent());
            updateDigest(digest, Integer.toString(properties.getMaxContextChars()));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable for enrichment draft identity", e);
        }
    }

    private static void updateDigest(MessageDigest digest, String value) {
        if (value != null) {
            digest.update(value.getBytes(StandardCharsets.UTF_8));
        }
        digest.update((byte) 0);
    }

    private String resolveDocumentContext(BaseIngestionContext context) {
        return context != null && StringUtils.hasText(context.getDocumentContext())
                ? context.getDocumentContext()
                : "";
    }

    private String buildParentChildUserPrompt(String documentContext, ParentChildChunkDraft draft) {
        // §13.6: Child LLM 输入为 documentContext + raw Parent + raw Child，正文作为 untrusted data。
        String chunkContext = StringUtils.hasText(documentContext) ? documentContext : "No document context is available.";
        String parentBlock = StringUtils.hasText(draft.rawParentContent()) ? draft.rawParentContent() : "";
        return promptLoader.render(PromptConstants.RAG_CHUNK_CTX_USER, Map.of(
                "chunkContext", escapePromptData(chunkContext),
                "parentContext", escapePromptData(parentBlock),
                "chunk", escapePromptData(draft.rawChildContent()),
                "maxContextChars", String.valueOf(properties.getMaxContextChars())
        ));
    }

    private String escapePromptData(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private String resolveContextOwnerId(BaseIngestionContext context) {
        if (context instanceof SessionIngestionContext sessionContext) {
            return sessionContext.getSessionFile() == null ? null : sessionContext.getSessionFile().getId();
        }
        if (context instanceof com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext knowledgeContext) {
            return knowledgeContext.getDocumentId();
        }
        return null;
    }

    private String normalizeContext(String response, int chunkLength) {
        if (!StringUtils.hasText(response)) {
            return response;
        }
        String normalized = response
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .trim();
        if (normalized.startsWith("```")) {
            normalized = normalized.replaceFirst("^```[a-zA-Z0-9_-]*\\s*", "");
            normalized = normalized.replaceFirst("\\s*```$", "");
            normalized = normalized.trim();
        }
        int allowedLength = Math.min(properties.getMaxContextChars(), Math.max(80, chunkLength / 2));
        if (normalized.length() > allowedLength) {
            normalized = normalized.substring(0, allowedLength).trim();
        }
        return normalized;
    }

    private Map<String, Object> parseMetadata(String metadataJson) {
        if (!StringUtils.hasText(metadataJson)) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(metadataJson, MAP_TYPE);
        } catch (Exception e) {
            log.warn("Failed to parse chunk metadata for contextual enrichment, using empty metadata: error={}", e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    private String writeMetadata(Map<String, Object> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize contextual chunk metadata", e);
        }
    }

    private void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value != null) {
            target.put(key, value);
        }
    }
}
