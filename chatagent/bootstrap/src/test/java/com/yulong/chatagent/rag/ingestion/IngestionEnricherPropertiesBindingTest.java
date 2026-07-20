package com.yulong.chatagent.rag.ingestion;

import com.yulong.chatagent.rag.ingestion.enhance.DocumentEnhancerProperties;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

class IngestionEnricherPropertiesBindingTest {

    @Test
    void shouldBindBothRequiredEnrichersToEffectiveDefaultModel() throws Exception {
        ConfigurableEnvironment environment = new StandardEnvironment();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        for (PropertySource<?> propertySource : loader.load(
                "application", new ClassPathResource("application.yaml"))) {
            environment.getPropertySources().addFirst(propertySource);
        }

        DocumentEnhancerProperties documentProperties = Binder.get(environment)
                .bind("chatagent.rag.ingestion.document-enhancer", DocumentEnhancerProperties.class)
                .orElseThrow(() -> new IllegalStateException("Document enhancer properties were not bound"));
        ContextualChunkEnricherProperties contextualProperties = Binder.get(environment)
                .bind("chatagent.rag.ingestion.contextual-enricher", ContextualChunkEnricherProperties.class)
                .orElseThrow(() -> new IllegalStateException("Contextual enricher properties were not bound"));

        assertThat(documentProperties.getModelId())
                .isEqualTo(environment.getProperty("chat.routing.default-model"));
        assertThat(contextualProperties.getModelId())
                .isEqualTo(environment.getProperty("chat.routing.default-model"));
        assertThat(documentProperties.getModelId()).isNotBlank();
    }
}
