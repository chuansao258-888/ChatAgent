package com.yulong.chatagent.rag.retrieve;

import com.yulong.chatagent.rag.embedding.OllamaEmbeddingClient;
import com.yulong.chatagent.rag.vector.milvus.KnowledgeBaseMilvusIndexService;
import com.yulong.chatagent.rag.vector.milvus.MilvusIndexService;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SimilaritySearcherFusionKeyTest {

    @Test
    void knowledgeRrfNamespacesSameChildIdByKnowledgeBase() {
        OllamaEmbeddingClient embeddingClient = mock(OllamaEmbeddingClient.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<KnowledgeBaseMilvusIndexService> provider = mock(ObjectProvider.class);
        KnowledgeBaseMilvusIndexService indexService = mock(KnowledgeBaseMilvusIndexService.class);
        when(embeddingClient.embed("query")).thenReturn(new float[]{1.0f});
        when(provider.getIfAvailable()).thenReturn(indexService);
        when(indexService.searchByKnowledgeBaseIds(List.of("kb-a", "kb-b"), new float[]{1.0f}, 12))
                .thenReturn(List.of(hit("shared-child", "kb-a")));
        when(indexService.searchByKnowledgeBaseIdsBm25(List.of("kb-a", "kb-b"), "query", 12))
                .thenReturn(List.of(hit("shared-child", "kb-b")));
        KnowledgeBaseSimilaritySearcher searcher = new KnowledgeBaseSimilaritySearcher(
                embeddingClient, 3, 12, 60, mock(RetrievalReranker.class),
                mock(ParentAwareRetrievalFinalizer.class), provider);

        List<MilvusSearchHit> hits = searcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("kb-a", "kb-b"), "query");

        assertThat(hits).extracting(MilvusSearchHit::sourceId).containsExactlyInAnyOrder("kb-a", "kb-b");
    }

    @Test
    void sessionRrfNamespacesSameChildIdBySessionFile() {
        OllamaEmbeddingClient embeddingClient = mock(OllamaEmbeddingClient.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<MilvusIndexService> provider = mock(ObjectProvider.class);
        MilvusIndexService indexService = mock(MilvusIndexService.class);
        when(embeddingClient.embed("query")).thenReturn(new float[]{1.0f});
        when(provider.getIfAvailable()).thenReturn(indexService);
        when(indexService.searchBySessionFileIds(List.of("file-a", "file-b"), new float[]{1.0f}, 12))
                .thenReturn(List.of(hit("shared-child", "file-a")));
        when(indexService.searchBySessionFileIdsBm25(List.of("file-a", "file-b"), "query", 12))
                .thenReturn(List.of(hit("shared-child", "file-b")));
        SessionFileSimilaritySearcher searcher = new SessionFileSimilaritySearcher(
                embeddingClient, 3, 12, 60, mock(RetrievalReranker.class),
                mock(ParentAwareRetrievalFinalizer.class), provider);

        List<MilvusSearchHit> hits = searcher.searchCandidateHitsBySessionFileIds(
                List.of("file-a", "file-b"), "query");

        assertThat(hits).extracting(MilvusSearchHit::sourceId).containsExactlyInAnyOrder("file-a", "file-b");
    }

    private MilvusSearchHit hit(String childId, String sourceId) {
        return MilvusSearchHit.builder()
                .chunkId(childId)
                .sourceId(sourceId)
                .documentId("doc")
                .content("raw")
                .score(1.0d)
                .build();
    }
}
