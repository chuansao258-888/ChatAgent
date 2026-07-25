package com.yulong.chatagent.rag;

import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.runtime.contract.RetrievalFallbackPolicy;
import com.yulong.chatagent.agent.runtime.contract.RetrievalMode;
import com.yulong.chatagent.agent.runtime.contract.RetrievalPlan;
import com.yulong.chatagent.agent.runtime.contract.RetrievalSource;
import com.yulong.chatagent.conversation.port.ChatSessionRepository;
import com.yulong.chatagent.file.port.ChatSessionFileRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.rag.model.RetrievalExecutionOutcome;
import com.yulong.chatagent.rag.model.RetrievalExecutionResult;
import com.yulong.chatagent.rag.retrieve.KnowledgeBaseSimilaritySearcher;
import com.yulong.chatagent.rag.retrieve.ParentAwareRetrievalFinalizer;
import com.yulong.chatagent.rag.retrieve.RetrievalReranker;
import com.yulong.chatagent.rag.retrieve.SessionFileSimilaritySearcher;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import com.yulong.chatagent.support.dto.ChatSessionDTO;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SearchScopeResolverTest {

    @Test
    void shouldLimitFusedHitsToCandidateKBeforeReranking() {
        ChatSessionRepository chatSessionRepo = mock(ChatSessionRepository.class);
        ChatSessionFileRepository chatSessionFileRepo = mock(ChatSessionFileRepository.class);
        AgentKnowledgeBaseScopeResolver kbScopeResolver = mock(AgentKnowledgeBaseScopeResolver.class);
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        SessionFileSimilaritySearcher sessionSearcher = mock(SessionFileSimilaritySearcher.class);
        KnowledgeBaseSimilaritySearcher kbSearcher = mock(KnowledgeBaseSimilaritySearcher.class);
        RetrievalReranker reranker = mock(RetrievalReranker.class);
        ParentAwareRetrievalFinalizer finalizer = new ParentAwareRetrievalFinalizer();
        @SuppressWarnings("unchecked")
        ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterProvider = mock(ObjectProvider.class);

        ChatSessionDTO sessionDTO = mock(ChatSessionDTO.class);
        when(sessionDTO.getAgentId()).thenReturn("agent-1");
        when(chatSessionRepo.findById("session-1")).thenReturn(sessionDTO);

        when(kbScopeResolver.resolveActiveIds("agent-1")).thenReturn(List.of("kb-1"));
        when(kbRepo.filterActiveIds(anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        List<MilvusSearchHit> kbHits = createHits("kb-doc", 5);
        List<MilvusSearchHit> sessionHits = createHits("session-doc", 5);

        when(kbSearcher.searchCandidateHitsByKnowledgeBaseIds(anyList(), anyString())).thenReturn(kbHits);
        when(sessionSearcher.searchCandidateHitsBySessionFileIds(anyList(), anyString())).thenReturn(sessionHits);

        ChatSessionFileDTO sessionFileDTO = mock(ChatSessionFileDTO.class);
        when(sessionFileDTO.getId()).thenReturn("sf-1");
        when(chatSessionFileRepo.findBySessionId("session-1")).thenReturn(List.of(sessionFileDTO));

        when(reranker.rerank(anyString(), anyList())).thenAnswer(invocation -> invocation.getArgument(1));

        int topK = 3;
        int candidateK = 4; // PK-034: bound pool to candidateK (4)
        int rrfK = 60;

        SearchScopeResolver resolver = new SearchScopeResolver(
                chatSessionRepo, chatSessionFileRepo, kbScopeResolver, kbRepo,
                sessionSearcher, kbSearcher, reranker, finalizer,
                topK, candidateK, rrfK, meterProvider);

        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.MIXED_SESSION_AND_KB,
                List.of("kb-1"), RetrievalFallbackPolicy.NONE, true);

        RetrievalExecutionResult result = resolver.searchByContract("session-1", "query text", plan, RetrievalSource.MIXED_SESSION_AND_KB);

        assertThat(result.outcome()).isEqualTo(RetrievalExecutionOutcome.HIT);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MilvusSearchHit>> candidatesCaptor = ArgumentCaptor.forClass(List.class);
        verify(reranker).rerank(eq("query text"), candidatesCaptor.capture());

        // PK-034 assertion: candidate list passed to reranker must be limited to candidateK (4), not total (10)
        assertThat(candidatesCaptor.getValue()).hasSize(candidateK);
    }

    private List<MilvusSearchHit> createHits(String prefix, int count) {
        List<MilvusSearchHit> hits = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            hits.add(MilvusSearchHit.builder()
                    .chunkId(prefix + "-chunk-" + i)
                    .documentId(prefix + "-doc-" + i)
                    .chunkIndex(i)
                    .content("content " + i)
                    .score((double) (0.9f - i * 0.05f))
                    .build());
        }
        return hits;
    }
}
