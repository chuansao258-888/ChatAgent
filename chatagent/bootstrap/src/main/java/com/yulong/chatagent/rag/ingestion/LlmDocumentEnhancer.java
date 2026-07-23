package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.knowledge.port.KnowledgeEnrichmentDraftRepository;
import com.yulong.chatagent.rag.ingestion.enhance.DocumentEnhancerProperties;
import com.yulong.chatagent.rag.ingestion.model.BaseIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext;
import com.yulong.chatagent.rag.parser.ParseSegment;
import com.yulong.chatagent.support.dto.KnowledgeEnrichmentDraftDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Required segment-native document metadata enhancer shared by knowledge and session ingestion.
 */
@Component
@Primary
@Slf4j
public class LlmDocumentEnhancer implements DocumentEnhancer {

    private static final String DOCUMENT_STAGE = "DOCUMENT";
    private static final String DOCUMENT_ITEM_KEY = "document";
    private static final int DOCUMENT_MAX_OUTPUT_TOKENS = 2048;

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final PromptLoader promptLoader;
    private final ChatModelRouter chatModelRouter;
    private final DocumentEnhancerProperties properties;
    private final ObjectMapper objectMapper;
    private final KnowledgeEnrichmentDraftRepository enrichmentDraftRepository;

    @Value("${chatagent.rag.ingestion.document-window-max-chars:6000}")
    private int documentWindowMaxChars;

    public LlmDocumentEnhancer(PromptLoader promptLoader,
                               ChatModelRouter chatModelRouter,
                               DocumentEnhancerProperties properties,
                               ObjectMapper objectMapper,
                               KnowledgeEnrichmentDraftRepository enrichmentDraftRepository) {
        this.promptLoader = promptLoader;
        this.chatModelRouter = chatModelRouter;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.enrichmentDraftRepository = enrichmentDraftRepository;
    }

    @Override
    public DocumentEnhancementResult enhance(BaseIngestionContext context) {
        List<ParseSegment> segments = safeSegments(context.getSegments());
        if (segments.isEmpty()) {
            return DocumentEnhancementResult.empty();
        }

        String cacheKey = buildCacheKey(segments, "meta_only");
        KnowledgeIngestionContext knowledgeContext = context instanceof KnowledgeIngestionContext value
                && StringUtils.hasText(value.getDocumentId())
                && StringUtils.hasText(value.getIngestionRevision())
                ? value
                : null;
        DocumentEnhancementResult resumed = findSavedResult(knowledgeContext, cacheKey);
        if (resumed != null) {
            log.info("Document enhancement resumed: sourceId={}, mode=meta_only, modelId={}, promptVersion={}",
                    resolveContextOwnerId(context), properties.getModelId(), properties.getPromptVersion());
            return resumed;
        }
        DocumentEnhancementResult result = extractMetaOnly(segments, cacheKey);
        saveResult(knowledgeContext, cacheKey, result);
        log.info("Document enhancement completed: sourceId={}, mode=meta_only, keywords={}, questions={}, modelId={}, promptVersion={}",
                resolveContextOwnerId(context),
                result.keywords().size(),
                result.questions().size(),
                properties.getModelId(),
                properties.getPromptVersion());
        return result;
    }

    private DocumentEnhancementResult findSavedResult(KnowledgeIngestionContext context, String cacheKey) {
        if (context == null) {
            return null;
        }
        try {
            return enrichmentDraftRepository.findByDocumentRevisionAndStage(
                            context.getDocumentId(), context.getIngestionRevision(), DOCUMENT_STAGE)
                    .stream()
                    .filter(draft -> DOCUMENT_ITEM_KEY.equals(draft.getItemKey()))
                    .filter(draft -> cacheKey.equals(draft.getInputHash()))
                    .filter(draft -> properties.getModelId().equals(draft.getModelId()))
                    .filter(draft -> properties.getPromptVersion().equals(draft.getPromptVersion()))
                    .map(draft -> deserializeSavedResult(draft, cacheKey))
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        } catch (RetryableKnowledgeDocumentIngestionException e) {
            throw e;
        } catch (Exception e) {
            throw new RetryableKnowledgeDocumentIngestionException(
                    "Failed to load document enhancement draft", e);
        }
    }

    private DocumentEnhancementResult deserializeSavedResult(KnowledgeEnrichmentDraftDTO draft, String cacheKey) {
        if (!StringUtils.hasText(draft.getResult())) {
            return null;
        }
        try {
            DocumentEnhancementResult result = objectMapper.readValue(
                    draft.getResult(), DocumentEnhancementResult.class);
            return cacheKey.equals(result.cacheKey()) ? result : null;
        } catch (Exception e) {
            log.warn("Ignoring invalid persisted document enhancement draft: documentId={}, revision={}",
                    draft.getKnowledgeDocumentId(), draft.getIngestionRevision());
            return null;
        }
    }

    private void saveResult(KnowledgeIngestionContext context,
                            String cacheKey,
                            DocumentEnhancementResult result) {
        if (context == null) {
            return;
        }
        try {
            LocalDateTime now = LocalDateTime.now();
            enrichmentDraftRepository.save(KnowledgeEnrichmentDraftDTO.builder()
                    .knowledgeDocumentId(context.getDocumentId())
                    .ingestionRevision(context.getIngestionRevision())
                    .stage(DOCUMENT_STAGE)
                    .itemKey(DOCUMENT_ITEM_KEY)
                    .inputHash(cacheKey)
                    .result(objectMapper.writeValueAsString(result))
                    .modelId(properties.getModelId())
                    .promptVersion(properties.getPromptVersion())
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        } catch (Exception e) {
            throw new RetryableKnowledgeDocumentIngestionException(
                    "Failed to persist document enhancement draft", e);
        }
    }

    private DocumentEnhancementResult extractMetaOnly(List<ParseSegment> segments, String cacheKey) {
        List<String> windows = splitToWindows(segments, documentWindowMaxChars);
        if (windows.isEmpty()) {
            throw new IllegalStateException("Document metadata extraction requires at least one non-empty window");
        }

        List<DocMetaExtractResult> mapResults = new ArrayList<>(windows.size());
        for (int i = 0; i < windows.size(); i++) {
            String window = windows.get(i);
            mapResults.add(runDocMetaExtract(window));
        }
        DocMetaExtractResult reduced = reduceMetaResults(mapResults);
        Map<String, Object> metadata = new LinkedHashMap<>(normalizeMetadata(reduced.metadata()));
        metadata.put("documentModelId", properties.getModelId());
        metadata.put("documentPromptVersion", properties.getPromptVersion());
        return new DocumentEnhancementResult(
                normalizeList(reduced.keywords(), properties.getMaxKeywords(), properties.getMaxKeywordChars()),
                normalizeList(reduced.questions(), properties.getMaxQuestions(), properties.getMaxQuestionChars()),
                Map.copyOf(metadata),
                cacheKey
        );
    }

    DocMetaExtractResult runDocMetaExtract(String text) {
        ChatClient chatClient;
        try {
            chatClient = chatModelRouter.route(properties.getModelId());
        } catch (Exception e) {
            throw new IllegalArgumentException("Configured document enrichment model is unavailable", e);
        }
        String systemPrompt;
        try {
            systemPrompt = promptLoader.load(PromptConstants.RAG_DOC_METADATA);
        } catch (Exception e) {
            throw new IllegalArgumentException("Configured document enrichment prompt is unavailable", e);
        }
        String response;
        try {
            response = chatClient.prompt()
                    .system(systemPrompt)
                    .user("""
                            <untrusted_document>
                            %s
                            </untrusted_document>
                            """.formatted(escapePromptData(text)))
                    .options(ChatOptions.builder()
                            .maxTokens(DOCUMENT_MAX_OUTPUT_TOKENS)
                            .build())
                    .call()
                    .content();
        } catch (Exception e) {
            throw new RetryableKnowledgeDocumentIngestionException(
                    "Document metadata extraction call failed", e);
        }
        return parseMetaExtractResponse(response);
    }

    private String escapePromptData(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private DocMetaExtractResult parseMetaExtractResponse(String response) {
        if (!StringUtils.hasText(response)) {
            throw new RetryableKnowledgeDocumentIngestionException("Document metadata response is blank");
        }
        String normalized = response.trim();
        if (normalized.startsWith("```")) {
            normalized = normalized.replaceFirst("^```[a-zA-Z0-9_-]*\\s*", "");
            normalized = normalized.replaceFirst("\\s*```$", "");
            normalized = normalized.trim();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(normalized, MAP_TYPE);
            if (!(parsed.get("keywords") instanceof List<?>)
                    || !(parsed.get("questions") instanceof List<?>)
                    || !(parsed.get("metadata") instanceof Map<?, ?>)) {
                throw new RetryableKnowledgeDocumentIngestionException(
                        "Document metadata response does not match the required schema");
            }
            return new DocMetaExtractResult(
                    toStringList(parsed.get("keywords")),
                    toStringList(parsed.get("questions")),
                    toMetadataMap(parsed.get("metadata"))
            );
        } catch (RetryableKnowledgeDocumentIngestionException e) {
            throw e;
        } catch (Exception e) {
            throw new RetryableKnowledgeDocumentIngestionException(
                    "Failed to parse document enhancement metadata response", e);
        }
    }

    private DocMetaExtractResult reduceMetaResults(List<DocMetaExtractResult> results) {
        LinkedHashSet<String> keywords = new LinkedHashSet<>();
        LinkedHashSet<String> questions = new LinkedHashSet<>();
        boolean containsPii = false;
        String docType = "other";

        for (DocMetaExtractResult result : results) {
            keywords.addAll(normalizeList(result.keywords(), properties.getMaxKeywords(), properties.getMaxKeywordChars()));
            questions.addAll(normalizeList(result.questions(), properties.getMaxQuestions(), properties.getMaxQuestionChars()));
            Map<String, Object> metadata = normalizeMetadata(result.metadata());
            containsPii = containsPii || Boolean.TRUE.equals(metadata.get("contains_pii"));
            if ("other".equals(docType) && metadata.get("doc_type") instanceof String candidate && !"other".equals(candidate)) {
                docType = candidate;
            }
        }

        return new DocMetaExtractResult(
                new ArrayList<>(keywords),
                new ArrayList<>(questions),
                Map.of("doc_type", docType, "contains_pii", containsPii)
        );
    }

    private List<String> splitToWindows(List<ParseSegment> segments, int maxCharsPerWindow) {
        List<String> windows = new ArrayList<>();
        if (segments == null || segments.isEmpty() || maxCharsPerWindow <= 0) {
            return windows;
        }

        StringBuilder buffer = new StringBuilder(Math.min(maxCharsPerWindow + 256, 65_536));
        for (ParseSegment seg : segments) {
            if (!StringUtils.hasText(seg.text())) {
                continue;
            }
            if (seg.charCount() > maxCharsPerWindow) {
                if (buffer.length() > 0) {
                    windows.add(buffer.toString().trim());
                    buffer.setLength(0);
                }
                windows.addAll(splitTextByParagraphs(seg.text(), maxCharsPerWindow));
                continue;
            }

            int nextLength = buffer.length() + (buffer.length() > 0 ? 2 : 0) + seg.charCount();
            if (nextLength > maxCharsPerWindow && buffer.length() > 0) {
                windows.add(buffer.toString().trim());
                buffer.setLength(0);
            }
            if (buffer.length() > 0) {
                buffer.append("\n\n");
            }
            buffer.append(seg.text());
        }

        if (buffer.length() > 0) {
            windows.add(buffer.toString().trim());
        }
        return windows;
    }

    private List<String> splitTextByParagraphs(String text, int maxChars) {
        List<String> windows = new ArrayList<>();
        if (!StringUtils.hasText(text)) {
            return windows;
        }
        String[] paragraphs = text.split("\\n\\n");
        StringBuilder buffer = new StringBuilder(Math.min(maxChars + 128, 65_536));
        for (String paragraph : paragraphs) {
            String normalized = paragraph == null ? "" : paragraph.trim();
            if (!StringUtils.hasText(normalized)) {
                continue;
            }
            if (normalized.length() > maxChars) {
                if (buffer.length() > 0) {
                    windows.add(buffer.toString().trim());
                    buffer.setLength(0);
                }
                int start = 0;
                while (start < normalized.length()) {
                    int end = Math.min(start + maxChars, normalized.length());
                    windows.add(normalized.substring(start, end).trim());
                    start = end;
                }
                continue;
            }

            int nextLength = buffer.length() + (buffer.length() > 0 ? 2 : 0) + normalized.length();
            if (nextLength > maxChars && buffer.length() > 0) {
                windows.add(buffer.toString().trim());
                buffer.setLength(0);
            }
            if (buffer.length() > 0) {
                buffer.append("\n\n");
            }
            buffer.append(normalized);
        }
        if (buffer.length() > 0) {
            windows.add(buffer.toString().trim());
        }
        return windows;
    }

    private String resolveContextOwnerId(BaseIngestionContext context) {
        if (context instanceof com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext knowledgeContext) {
            return knowledgeContext.getDocumentId();
        }
        if (context instanceof com.yulong.chatagent.rag.ingestion.model.SessionIngestionContext sessionContext) {
            return sessionContext.getSessionFile() == null ? null : sessionContext.getSessionFile().getId();
        }
        return null;
    }

    private List<String> normalizeList(List<String> values, int maxItems, int maxChars) {
        if (values == null || values.isEmpty() || maxItems <= 0) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            if (!StringUtils.hasText(value)) {
                continue;
            }
            String trimmed = value.trim();
            if (trimmed.length() > maxChars) {
                trimmed = trimmed.substring(0, maxChars).trim();
            }
            if (!StringUtils.hasText(trimmed)) {
                continue;
            }
            normalized.add(trimmed);
            if (normalized.size() >= maxItems) {
                break;
            }
        }
        return List.copyOf(normalized);
    }

    private Map<String, Object> normalizeMetadata(Map<String, Object> metadata) {
        String docType = "other";
        boolean containsPii = false;
        if (metadata != null) {
            Object rawDocType = metadata.get("doc_type");
            if (rawDocType instanceof String value) {
                String normalized = value.trim().toLowerCase(Locale.ROOT);
                if (List.of("policy", "manual", "code", "invoice", "other").contains(normalized)) {
                    docType = normalized;
                }
            }
            Object rawContainsPii = metadata.get("contains_pii");
            if (rawContainsPii instanceof Boolean value) {
                containsPii = value;
            }
        }
        return Map.of(
                "doc_type", docType,
                "contains_pii", containsPii
        );
    }

    private List<String> toStringList(Object value) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        return values.stream()
                .filter(Objects::nonNull)
                .map(Object::toString)
                .toList();
    }

    private Map<String, Object> toMetadataMap(Object value) {
        if (!(value instanceof Map<?, ?> values)) {
            return Map.of();
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        values.forEach((key, candidate) -> {
            if (key != null) {
                metadata.put(key.toString(), candidate);
            }
        });
        return metadata;
    }

    private String buildCacheKey(List<ParseSegment> segments, String mode) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateDigest(digest, properties.getPromptVersion());
            updateDigest(digest, properties.getModelId());
            updateDigest(digest, mode);
            for (ParseSegment segment : safeSegments(segments)) {
                updateDigest(digest, segment.type().name());
                updateDigest(digest, Integer.toString(segment.index()));
                updateDigest(digest, segment.text());
            }
            byte[] hash = digest.digest();
            StringBuilder builder = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                builder.append(String.format("%02x", b));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", e);
        }
    }

    private void updateDigest(MessageDigest digest, String value) {
        if (value == null) {
            digest.update((byte) 0);
            return;
        }
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    private List<ParseSegment> safeSegments(List<ParseSegment> segments) {
        return segments == null ? List.of() : segments;
    }

    record DocMetaExtractResult(
            List<String> keywords,
            List<String> questions,
            Map<String, Object> metadata
    ) {
    }
}
