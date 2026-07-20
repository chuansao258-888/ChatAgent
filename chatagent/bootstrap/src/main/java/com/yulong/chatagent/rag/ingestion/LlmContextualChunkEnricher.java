package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import com.yulong.chatagent.rag.ingestion.model.BaseIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import com.yulong.chatagent.rag.ingestion.model.SessionIngestionContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final ContextualChunkEnricherProperties properties;
    private final ObjectMapper objectMapper;

    public LlmContextualChunkEnricher(PromptLoader promptLoader,
                                      ChatModelRouter chatModelRouter,
                                      ContextualChunkEnricherProperties properties,
                                      ObjectMapper objectMapper) {
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<KnowledgeChunkDraft> enrich(BaseIngestionContext context, List<KnowledgeChunkDraft> drafts) {
        if (drafts == null || drafts.isEmpty()) {
            return drafts;
        }

        ChatClient chatClient = chatModelRouter.route(properties.getModelId());
        List<KnowledgeChunkDraft> enriched = new ArrayList<>(drafts.size());
        int contextualizedCount = 0;

        for (int i = 0; i < drafts.size(); i++) {
            KnowledgeChunkDraft draft = drafts.get(i);
            if (!shouldContextualize(draft, contextualizedCount)) {
                enriched.add(draft);
                continue;
            }

            long chunkStart = System.nanoTime();
            try {
                log.info("Contextual chunk enrichment started: sourceId={}, chunkIndex={}, contentLength={}, modelId={}",
                        resolveContextOwnerId(context),
                        i,
                        draft.content() == null ? 0 : draft.content().length(),
                        properties.getModelId());

                Map<String, Object> metadata = parseMetadata(draft.metadata());
                String chunkContext = buildChunkContext(metadata);
                String response = chatClient.prompt()
                        .system(promptLoader.load(PromptConstants.RAG_CHUNK_CTX_SYSTEM))
                        .user(buildUserPrompt(chunkContext, draft.content()))
                        .call()
                        .content();

                String contextText = normalizeContext(response, draft.content().length());
                if (!StringUtils.hasText(contextText)) {
                    enriched.add(draft);
                    continue;
                }

                metadata.put("contextText", contextText);
                metadata.put("chunkEnrichment", "contextual_retrieval");
                metadata.put("contextModelId", properties.getModelId());

                enriched.add(new KnowledgeChunkDraft(
                        draft.content(),
                        writeMetadata(metadata)
                ));
                contextualizedCount++;
                log.info("Contextual chunk enrichment completed: sourceId={}, chunkIndex={}, contextLength={}, durationMs={}",
                        resolveContextOwnerId(context),
                        i,
                        contextText.length(),
                        (System.nanoTime() - chunkStart) / 1_000_000);
            } catch (Exception e) {
                log.warn("Contextual chunk enrichment skipped: sourceId={}, chunkIndex={}, error={}",
                        resolveContextOwnerId(context),
                        i,
                        e.getMessage());
                enriched.add(draft);
            }
        }

        return enriched;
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
        List<ParentChildChunkDraft> enriched = new ArrayList<>(drafts.size());
        for (int i = 0; i < drafts.size(); i++) {
            ParentChildChunkDraft draft = drafts.get(i);
            if (draft == null || !StringUtils.hasText(draft.rawChildContent())) {
                // 空白 Child 不调用 LLM（无输入可 enrich）；原样保留。
                enriched.add(draft);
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
            Map<String, Object> metadata = parseMetadata(draft.metadata());
            metadata.put("contextPrefix", contextPrefix);
            metadata.put("chunkEnrichment", "contextual_retrieval");
            metadata.put("contextModelId", properties.getModelId());
            metadata.put("contextPromptVersion", properties.getPromptVersion());
            metadata.put("contextProvenanceKey", draft.childId() + ":" + properties.getPromptVersion());
            if (context instanceof KnowledgeIngestionContext knowledgeContext) {
                metadata.put("documentCacheKey", knowledgeContext.getEnhancerCacheKey());
                Map<String, Object> documentMetadata = knowledgeContext.getEnhancerMetadata();
                if (documentMetadata != null) {
                    copyIfPresent(documentMetadata, metadata, "documentModelId");
                    copyIfPresent(documentMetadata, metadata, "documentPromptVersion");
                }
            }
            enriched.add(new ParentChildChunkDraft(
                    draft.childId(),
                    draft.parentId(),
                    draft.parentOrdinal(),
                    draft.childOrdinal(),
                    draft.sourceLocator(),
                    draft.rawChildContent(),
                    draft.rawParentContent(),
                    contextPrefix,
                    writeMetadata(metadata)
            ));
            log.info("Contextual Parent/Child enrichment completed: sourceId={}, childOrdinal={}, contextLength={}, durationMs={}",
                    resolveContextOwnerId(context),
                    draft.childOrdinal(),
                    contextPrefix.length(),
                    (System.nanoTime() - chunkStart) / 1_000_000);
        }
        return enriched;
    }

    private String resolveDocumentContext(BaseIngestionContext context) {
        if (context instanceof KnowledgeIngestionContext knowledgeContext
                && StringUtils.hasText(knowledgeContext.getDocumentContext())) {
            return knowledgeContext.getDocumentContext();
        }
        return "";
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

    /**
     * Limits contextualization to sufficiently large chunks and to a bounded number of chunks per
     * file so that enrichment cost stays predictable.
     */
    private boolean shouldContextualize(KnowledgeChunkDraft draft, int contextualizedCount) {
        return draft != null
                && StringUtils.hasText(draft.content())
                && draft.content().length() >= properties.getMinChunkChars()
                && contextualizedCount < properties.getMaxChunksPerFile();
    }

    private String resolveContextOwnerId(BaseIngestionContext context) {
        if (context instanceof SessionIngestionContext sessionContext) {
            return sessionContext.getSessionFile() == null ? null : sessionContext.getSessionFile().getId();
        }
        if (context instanceof KnowledgeIngestionContext knowledgeContext) {
            return knowledgeContext.getDocumentId();
        }
        return null;
    }

    private String buildUserPrompt(String chunkContext, String chunkContent) {
        return promptLoader.render(PromptConstants.RAG_CHUNK_CTX_USER, Map.of(
                "chunkContext", StringUtils.hasText(chunkContext) ? chunkContext : "No explicit structural metadata is available.",
                "parentContext", "",
                "chunk", chunkContent,
                "maxContextChars", String.valueOf(properties.getMaxContextChars())
        ));
    }

    private String buildChunkContext(Map<String, Object> metadata) {
        List<String> parts = new ArrayList<>();
        String sectionPath = metadataString(metadata, "sectionPath");
        if (!StringUtils.hasText(sectionPath)) {
            sectionPath = metadataString(metadata, "headingPath");
        }
        if (!StringUtils.hasText(sectionPath)) {
            sectionPath = metadataString(metadata, "title");
        }
        if (StringUtils.hasText(sectionPath)) {
            parts.add("Section: " + sectionPath);
        }
        String pageLabel = resolvePageLabel(metadata);
        if (StringUtils.hasText(pageLabel)) {
            parts.add(pageLabel);
        }
        return String.join(System.lineSeparator(), parts);
    }

    private String resolvePageLabel(Map<String, Object> metadata) {
        String pageStart = metadataString(metadata, "pageStart");
        String pageEnd = metadataString(metadata, "pageEnd");
        if (StringUtils.hasText(pageStart) && StringUtils.hasText(pageEnd)) {
            return pageStart.equals(pageEnd) ? "Page: " + pageStart : "Pages: " + pageStart + "-" + pageEnd;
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

    private String metadataString(Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value != null) {
            target.put(key, value);
        }
    }
}
