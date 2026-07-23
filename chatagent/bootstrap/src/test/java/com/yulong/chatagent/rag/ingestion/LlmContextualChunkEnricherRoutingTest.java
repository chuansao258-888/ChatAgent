package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.knowledge.port.KnowledgeEnrichmentDraftRepository;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LlmContextualChunkEnricherRoutingTest {

    @Test
    void shouldSanitizeConfiguredModelRoutingFailureAsTerminal() {
        ChatModelRouter router = mock(ChatModelRouter.class);
        ContextualChunkEnricherProperties properties = new ContextualChunkEnricherProperties();
        properties.setModelId("missing-model");
        when(router.route("missing-model"))
                .thenThrow(new IllegalStateException("available: internal-model-name"));
        LlmContextualChunkEnricher enricher = new LlmContextualChunkEnricher(
                mock(PromptLoader.class), router, properties, new ObjectMapper(),
                mock(KnowledgeEnrichmentDraftRepository.class));
        ParentChildChunkDraft draft = new ParentChildChunkDraft(
                "child-1", "parent-1", 0, 0, "Text block 1",
                "raw child", "raw parent", null, "{}");

        assertThatThrownBy(() -> enricher.enrichParentChild(
                KnowledgeIngestionContext.builder().documentId("doc-1").build(), List.of(draft)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Configured contextual enrichment model is unavailable")
                .hasMessageNotContaining("internal-model-name")
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldKeepMissingPromptConfigurationTerminal() {
        ChatModelRouter router = mock(ChatModelRouter.class);
        PromptLoader promptLoader = mock(PromptLoader.class);
        ContextualChunkEnricherProperties properties = new ContextualChunkEnricherProperties();
        properties.setModelId("context-model");
        when(router.route("context-model")).thenReturn(mock(org.springframework.ai.chat.client.ChatClient.class));
        when(promptLoader.load(org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new IllegalStateException("missing prompt file path"));
        LlmContextualChunkEnricher enricher = new LlmContextualChunkEnricher(
                promptLoader, router, properties, new ObjectMapper(),
                mock(KnowledgeEnrichmentDraftRepository.class));

        assertThatThrownBy(() -> enricher.enrichParentChild(
                KnowledgeIngestionContext.builder().documentId("doc-1").build(), List.of(draft())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Configured contextual enrichment prompt is unavailable")
                .hasMessageNotContaining("file path")
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    private ParentChildChunkDraft draft() {
        return new ParentChildChunkDraft(
                "child-1", "parent-1", 0, 0, "Text block 1",
                "raw child", "raw parent", null, "{}");
    }
}
