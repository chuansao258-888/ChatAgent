package com.yulong.chatagent.rag.ingestion.enrich;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration for the contextual chunk enricher, bound to
 * {@code chatagent.rag.ingestion.contextual-enricher}.
 */
@Component
@ConfigurationProperties(prefix = "chatagent.rag.ingestion.contextual-enricher")
@Data
public class ContextualChunkEnricherProperties {

    /** Model id used to generate required contextual prefixes. */
    private String modelId = "";
    /** Prompt artifact version persisted with every Child. */
    private String promptVersion = "v2";
    /** Maximum characters of generated context to prepend to each chunk. */
    private int maxContextChars = 600;
}
