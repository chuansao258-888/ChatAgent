package com.yulong.chatagent.rag.ingestion;

import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/**
 * Transient document-level enhancement payload produced by {@link DocumentEnhancer} and unpacked
 * immediately into the ingestion context.
 */
public record DocumentEnhancementResult(
        List<String> keywords,
        List<String> questions,
        Map<String, Object> metadata,
        String cacheKey
) {

    public static DocumentEnhancementResult empty() {
        return new DocumentEnhancementResult(List.of(), List.of(), Map.of(), null);
    }

    /**
     * Builds the generated document-level retrieval context repeated on every Child row.
     * Raw parser text is deliberately absent from this representation.
     */
    public String documentContext() {
        StringBuilder builder = new StringBuilder();
        Object docType = metadata == null ? null : metadata.get("doc_type");
        if (docType instanceof String value && StringUtils.hasText(value)) {
            builder.append("Document type: ").append(value).append('\n');
        }
        if (keywords != null && !keywords.isEmpty()) {
            builder.append("Keywords: ").append(String.join(", ", keywords)).append('\n');
        }
        if (questions != null && !questions.isEmpty()) {
            builder.append("Candidate questions:");
            for (String question : questions) {
                builder.append("\n- ").append(question);
            }
        }
        String result = builder.toString().trim();
        return result.isEmpty() ? null : result;
    }
}
