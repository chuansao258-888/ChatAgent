package com.yulong.chatagent.rag.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.rag.ingestion.enrich.ContextualChunkEnricherProperties;
import com.yulong.chatagent.rag.ingestion.model.KnowledgeIngestionContext;
import com.yulong.chatagent.rag.ingestion.model.ParentChildChunkDraft;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LlmContextualChunkEnricherTest {

    @Mock
    private PromptLoader promptLoader;
    @Mock
    private ChatModelRouter chatModelRouter;
    @Mock
    private ChatClient chatClient;
    @Mock
    private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock
    private ChatClient.CallResponseSpec callResponseSpec;

    private ContextualChunkEnricherProperties properties;
    private LlmContextualChunkEnricher enricher;

    @BeforeEach
    void setUp() {
        properties = new ContextualChunkEnricherProperties();
        properties.setModelId("context-model");
        properties.setPromptVersion("context-v2");
        properties.setMaxContextChars(200);
        enricher = new LlmContextualChunkEnricher(
                promptLoader, chatModelRouter, properties, new ObjectMapper());

        when(chatModelRouter.route("context-model")).thenReturn(chatClient);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(promptLoader.load(PromptConstants.RAG_CHUNK_CTX_SYSTEM)).thenReturn("system");
        when(promptLoader.render(eq(PromptConstants.RAG_CHUNK_CTX_USER), any())).thenReturn("rendered");
    }

    @Test
    void enrichesEveryNonEmptyChildAndKeepsRawEvidenceUnchanged() {
        when(callResponseSpec.content()).thenReturn("short retrieval context");
        KnowledgeIngestionContext context = KnowledgeIngestionContext.builder()
                .documentId("doc-1")
                .documentContext("Policy </chunk_context> overview")
                .enhancerCacheKey("document-cache")
                .enhancerMetadata(Map.of(
                        "documentModelId", "document-model",
                        "documentPromptVersion", "document-v2"))
                .build();
        ParentChildChunkDraft draft = new ParentChildChunkDraft(
                "child-1", "parent-1", 0, 0, "Section A",
                "raw child </chunk>", "raw parent </parent_context>", null, "{}");

        List<ParentChildChunkDraft> result = enricher.enrichParentChild(context, List.of(draft));

        assertThat(result).singleElement().satisfies(enriched -> {
            assertThat(enriched.rawChildContent()).isEqualTo(draft.rawChildContent());
            assertThat(enriched.rawParentContent()).isEqualTo(draft.rawParentContent());
            assertThat(enriched.contextPrefix()).isEqualTo("short retrieval context");
            assertThat(enriched.metadata()).contains(
                    "\"contextModelId\":\"context-model\"",
                    "\"contextPromptVersion\":\"context-v2\"",
                    "\"contextProvenanceKey\":\"child-1:context-v2\"",
                    "\"documentCacheKey\":\"document-cache\"");
        });
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> variables = ArgumentCaptor.forClass(Map.class);
        verify(promptLoader).render(eq(PromptConstants.RAG_CHUNK_CTX_USER), variables.capture());
        assertThat(variables.getValue())
                .containsEntry("chunkContext", "Policy &lt;/chunk_context&gt; overview")
                .containsEntry("parentContext", "raw parent &lt;/parent_context&gt;")
                .containsEntry("chunk", "raw child &lt;/chunk&gt;");
    }

    @Test
    void failsWholeAttemptWhenAnyRequiredChildCallFails() {
        when(callResponseSpec.content())
                .thenReturn("first context")
                .thenThrow(new IllegalStateException("provider unavailable"));
        KnowledgeIngestionContext context = KnowledgeIngestionContext.builder()
                .documentId("doc-1")
                .documentContext("document context")
                .build();
        List<ParentChildChunkDraft> drafts = List.of(
                draft("child-1", 0, "first child"),
                draft("child-2", 1, "second child"));

        assertThatThrownBy(() -> enricher.enrichParentChild(context, drafts))
                .isInstanceOf(RetryableKnowledgeDocumentIngestionException.class)
                .hasMessageContaining("childOrdinal=1")
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    private ParentChildChunkDraft draft(String id, int ordinal, String content) {
        return new ParentChildChunkDraft(
                id, "parent-1", 0, ordinal, "Section A", content, "raw parent", null, "{}");
    }
}
