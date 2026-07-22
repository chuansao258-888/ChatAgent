package com.yulong.chatagent.rag.retrieve;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.TestPromptLoader;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LlmRetrievalRerankerTest {

    @Mock
    private ChatModelRouter chatModelRouter;

    @Mock
    private ChatClient chatClient;

    @Mock
    private ChatClient.ChatClientRequestSpec requestSpec;

    @Mock
    private ChatClient.CallResponseSpec callSpec;

    private LlmRetrievalReranker reranker;

    @BeforeEach
    void setUp() {
        RerankerProperties properties = new RerankerProperties();
        properties.setModelId("reranker-model");
        reranker = new LlmRetrievalReranker(TestPromptLoader.create(), chatModelRouter, properties, new ObjectMapper());
    }

    @Test
    void shouldIncludeDocumentSignalsInPrompt() {
        String prompt = reranker.buildUserPrompt("leave policy", List.of(
                MilvusSearchHit.builder()
                        .chunkId("chunk-1")
                        .documentId("doc-1")
                        .documentName("HR Handbook")
                        .chunkIndex(2)
                        .contextText("Annual leave section")
                        .content("Employees may carry over up to five days.")
                        .build()
        ));

        assertThat(prompt).contains("chunkId: chunk-1");
        assertThat(prompt).contains("documentName: HR Handbook");
        assertThat(prompt).contains("context: Annual leave section");
        assertThat(prompt).contains("content: Employees may carry over up to five days.");
    }

    @Test
    void shouldSendAllTwelveCandidatesAndUntruncatedRetrievalTextToModel() {
        when(chatModelRouter.route("reranker-model")).thenReturn(chatClient);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.content()).thenReturn("""
                ["chunk-11","chunk-10","chunk-9","chunk-8","chunk-7","chunk-6",
                 "chunk-5","chunk-4","chunk-3","chunk-2","chunk-1","chunk-0"]
                """);
        String longRetrievalText = "Content: " + "z".repeat(1_200)
                + " SENTINEL_AFTER_OLD_900_LIMIT Document: handbook.md";
        List<MilvusSearchHit> candidates = new ArrayList<>();
        for (int index = 0; index < 12; index++) {
            candidates.add(MilvusSearchHit.builder()
                    .chunkId("chunk-" + index)
                    .documentName("document-" + index)
                    .content("raw-" + index)
                    .retrievalText(index == 11 ? longRetrievalText : "Content: candidate-" + index)
                    .build());
        }

        List<MilvusSearchHit> result = reranker.rerank("leave policy", candidates);

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(requestSpec).user(prompt.capture());
        assertThat(prompt.getValue())
                .contains("chunkId: chunk-0", "chunkId: chunk-11", "SENTINEL_AFTER_OLD_900_LIMIT")
                .hasSizeGreaterThan(longRetrievalText.length());
        assertThat(result).hasSize(12);
        assertThat(result).extracting(MilvusSearchHit::chunkId)
                .containsExactly("chunk-11", "chunk-10", "chunk-9", "chunk-8", "chunk-7", "chunk-6",
                        "chunk-5", "chunk-4", "chunk-3", "chunk-2", "chunk-1", "chunk-0");
    }
}
