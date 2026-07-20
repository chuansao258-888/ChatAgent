package com.yulong.chatagent.rag.ingestion.enhance;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Properties for required document-level metadata enhancement.
 */
@Component
@ConfigurationProperties(prefix = "chatagent.rag.ingestion.document-enhancer")
@Data
public class DocumentEnhancerProperties {

    private String modelId = "";
    private String promptVersion = "v1";
    private int maxKeywords = 10;
    private int maxQuestions = 5;
    private int maxKeywordChars = 80;
    private int maxQuestionChars = 180;
}
