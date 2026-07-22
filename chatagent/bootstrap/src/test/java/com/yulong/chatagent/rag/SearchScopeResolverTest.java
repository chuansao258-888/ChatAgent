package com.yulong.chatagent.rag;

import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.agent.runtime.contract.RetrievalFallbackPolicy;
import com.yulong.chatagent.agent.runtime.contract.RetrievalMode;
import com.yulong.chatagent.agent.runtime.contract.RetrievalPlan;
import com.yulong.chatagent.agent.runtime.contract.RetrievalSource;
import com.yulong.chatagent.conversation.port.ChatSessionRepository;
import com.yulong.chatagent.file.port.ChatSessionFileRepository;
import com.yulong.chatagent.intent.application.IntentResolution;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.rag.model.RagSourceType;
import com.yulong.chatagent.rag.model.RetrievalExecutionOutcome;
import com.yulong.chatagent.rag.model.RetrievalExecutionResult;
import com.yulong.chatagent.rag.model.RetrievalHit;
import com.yulong.chatagent.rag.retrieve.KnowledgeBaseSimilaritySearcher;
import com.yulong.chatagent.rag.retrieve.ParentAwareRetrievalFinalizer;
import com.yulong.chatagent.rag.retrieve.RetrievalReranker;
import com.yulong.chatagent.rag.retrieve.SessionFileSimilaritySearcher;
import com.yulong.chatagent.rag.vector.milvus.model.MilvusSearchHit;
import com.yulong.chatagent.support.dto.ChatSessionDTO;
import com.yulong.chatagent.support.dto.ChatSessionFileDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SearchScopeResolverTest {

    @Mock
    private ChatSessionRepository chatSessionRepository;

    @Mock
    private ChatSessionFileRepository chatSessionFileRepository;

    @Mock
    private AgentKnowledgeBaseRepository agentKnowledgeBaseRepository;

    @Mock
    private KnowledgeBaseRepository knowledgeBaseRepository;

    @Mock
    private SessionFileSimilaritySearcher sessionFileSimilaritySearcher;

    @Mock
    private KnowledgeBaseSimilaritySearcher knowledgeBaseSimilaritySearcher;

    @Mock
    private RetrievalReranker retrievalReranker;

    private SearchScopeResolver searchScopeResolver;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider = mock(org.springframework.beans.factory.ObjectProvider.class);
        when(meterRegistryProvider.getIfAvailable()).thenReturn(null);
        searchScopeResolver = new SearchScopeResolver(
                chatSessionRepository,
                chatSessionFileRepository,
                agentKnowledgeBaseRepository,
                knowledgeBaseRepository,
                sessionFileSimilaritySearcher,
                knowledgeBaseSimilaritySearcher,
                retrievalReranker,
                new ParentAwareRetrievalFinalizer(),
                3,
                12,
                60,
                meterRegistryProvider
        );
    }

    @Test
    void shouldMergeKnowledgeBaseAndSessionHitsUsingUnifiedRerank() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1")
                .agentId("assistant-1")
                .build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()
        ));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of("kb-1", "kb-2"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("kb-1", "kb-2"))).thenReturn(List.of("kb-1"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of("kb-1"), "leave policy")).thenReturn(List.of(
                candidateHit("kb-chunk-1", "kb-1", "doc-1", "HR Handbook", 1, "Benefits / Leave", "Carry over policy", "Carry over up to 5 days", 0.91f),
                candidateHit("kb-chunk-2", "kb-1", "doc-2", "Operations FAQ", 2, "Remote Work", "Remote work FAQ", "Remote work policy", 0.72f)
        ));
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(List.of("file-1"), "leave policy")).thenReturn(List.of(
                candidateHit("file-chunk-1", "file-1", "file-1", "upload.md", 0, null, "leave request form", "leave request form", 0.88f)
        ));
        when(retrievalReranker.rerank(eq("leave policy"), anyList())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<MilvusSearchHit> candidates = (List<MilvusSearchHit>) invocation.getArgument(1);
            return List.of(
                    candidates.get(1).withScore(0.95d).withScoreType("reranker"),
                    candidates.get(0).withScore(0.85d).withScoreType("reranker"),
                    candidates.get(2).withScore(0.71d).withScoreType("reranker")
            );
        });

        List<RetrievalHit> hits = searchScopeResolver.searchBySession("session-1", "leave policy");

        assertThat(hits).hasSize(3);
        assertThat(hits.get(0).sourceType()).isEqualTo(RagSourceType.SESSION_FILE);
        assertThat(hits.get(0).documentId()).isEqualTo("file-1");
        assertThat(hits.get(0).score()).isEqualTo(0.95d);
        assertThat(hits.get(0).scoreType()).isEqualTo("reranker");
        assertThat(hits.get(0).isFallback()).isFalse();
        assertThat(hits.get(1).score()).isEqualTo(0.85d);
        assertThat(hits.get(2).score()).isEqualTo(0.71d);
        assertThat(hits).extracting(RetrievalHit::documentId)
                .containsExactly("file-1", "doc-1", "doc-2");
        verify(sessionFileSimilaritySearcher).searchCandidateHitsBySessionFileIds(List.of("file-1"), "leave policy");
        verify(knowledgeBaseSimilaritySearcher).searchCandidateHitsByKnowledgeBaseIds(List.of("kb-1"), "leave policy");
        verify(retrievalReranker).rerank(eq("leave policy"), anyList());
    }

    @Test
    void shouldReturnEmptyWhenSessionDoesNotExist() {
        when(chatSessionRepository.findById("missing")).thenReturn(null);

        assertThat(searchScopeResolver.searchBySession("missing", "any")).isEmpty();
    }

    @Test
    void shouldBoundMixedCrossSourcePoolToCandidateKBeforeRerank() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());

        // Supply more than candidateK (12) fused candidates across both sources so the
        // cross-source RRF pool exceeds 12 unless bounded exactly once (RAG-RR-AC-005).
        java.util.List<MilvusSearchHit> kbHits = new java.util.ArrayList<>();
        java.util.List<MilvusSearchHit> sessionHits = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            kbHits.add(candidateHit("kb-" + i, "kb-1", "doc-kb", "KB Doc", i, "KB", "kb content " + i, "kb content " + i, 0.9d - i * 0.01));
        }
        for (int i = 0; i < 10; i++) {
            sessionHits.add(candidateHit("sf-" + i, "file-1", "file-1", "upload.md", i, null, "session content " + i, "session content " + i, 0.9d - i * 0.01));
        }
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of(), "policy")).thenReturn(kbHits);
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(List.of("file-1"), "policy")).thenReturn(sessionHits);

        org.mockito.ArgumentCaptor<java.util.List<MilvusSearchHit>> captor = org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        when(retrievalReranker.rerank(eq("policy"), captor.capture()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        searchScopeResolver.searchBySession("session-1", "policy");

        // Exactly candidateK (12) cross-source RRF candidates reach the reranker, not 20.
        assertThat(captor.getValue()).hasSize(12);
    }

    @Test
    void shouldBoundKnowledgeOnlyPoolToCandidateKBeforeRerank() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of());
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(List.of(), "policy"))
                .thenReturn(List.of());
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1"))
                .thenReturn(List.of("kb-1"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("kb-1"))).thenReturn(List.of("kb-1"));
        List<MilvusSearchHit> kbHits = new java.util.ArrayList<>();
        for (int index = 0; index < 20; index++) {
            kbHits.add(candidateHit("kb-" + index, "kb-1", "doc-" + index, "KB Doc", index,
                    "KB", "content " + index, "content " + index, 0.9d - index * 0.01d));
        }
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of("kb-1"), "policy"))
                .thenReturn(kbHits);
        org.mockito.ArgumentCaptor<java.util.List<MilvusSearchHit>> captor =
                org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        when(retrievalReranker.rerank(eq("policy"), captor.capture()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        searchScopeResolver.searchBySession("session-1", "policy");

        assertThat(captor.getValue()).hasSize(12);
    }

    @Test
    void shouldBoundSessionOnlyPoolToCandidateKBeforeRerank() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of(), "policy"))
                .thenReturn(List.of());
        List<MilvusSearchHit> sessionHits = new java.util.ArrayList<>();
        for (int index = 0; index < 20; index++) {
            sessionHits.add(candidateHit("sf-" + index, "file-1", "file-1", "upload.md", index,
                    null, "content " + index, "content " + index, 0.9d - index * 0.01d));
        }
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(List.of("file-1"), "policy"))
                .thenReturn(sessionHits);
        org.mockito.ArgumentCaptor<java.util.List<MilvusSearchHit>> captor =
                org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        when(retrievalReranker.rerank(eq("policy"), captor.capture()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        searchScopeResolver.searchBySession("session-1", "policy");

        assertThat(captor.getValue()).hasSize(12);
    }

    @Test
    void shouldFallbackToAssistantKnowledgeBasesOnlyWhenPolicyAllows() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1")
                .agentId("assistant-1")
                .build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of());
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of("kb-1", "kb-2"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("scoped-kb"))).thenReturn(List.of("scoped-kb"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("kb-1", "kb-2"))).thenReturn(List.of("kb-1", "kb-2"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of("scoped-kb"), "travel reimbursement"))
                .thenReturn(List.of());
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of("kb-1", "kb-2"), "travel reimbursement"))
                .thenReturn(List.of(candidateHit("kb-chunk-1", "kb-1", "doc-1", "Finance Handbook", 0, "报销", "报销政策", "报销政策", 0.91f)));
        when(retrievalReranker.rerank(eq("travel reimbursement"), anyList())).thenAnswer(invocation -> invocation.getArgument(1));

        List<RetrievalHit> hits = searchScopeResolver.searchBySession(
                "session-1",
                "travel reimbursement",
                new IntentResolution(IntentKind.KB, List.of(), List.of("scoped-kb"), ScopePolicy.FALLBACK_ALLOWED, List.of(), null)
        );

        assertThat(hits).hasSize(1);
        verify(knowledgeBaseSimilaritySearcher).searchCandidateHitsByKnowledgeBaseIds(List.of("scoped-kb"), "travel reimbursement");
        verify(knowledgeBaseSimilaritySearcher).searchCandidateHitsByKnowledgeBaseIds(List.of("kb-1", "kb-2"), "travel reimbursement");
    }

    @Test
    void shouldPropagateFallbackMetadataWhenRerankerReturnsNullScores() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1")
                .agentId("assistant-1")
                .build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()
        ));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(List.of("file-1"), "leave policy")).thenReturn(List.of(
                candidateHit("file-chunk-1", "file-1", "file-1", "upload.md", 0, null, "leave request form", "leave request form", 0.88f),
                candidateHit("file-chunk-2", "file-1", "file-2", "upload-2.md", 1, null, "carry over rules", "carry over rules", 0.74f)
        ));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of(), "leave policy")).thenReturn(List.of());
        when(retrievalReranker.rerank(eq("leave policy"), anyList())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<MilvusSearchHit> candidates = (List<MilvusSearchHit>) invocation.getArgument(1);
            return candidates.stream()
                    .map(hit -> hit.withScore(null).withScoreType("fallback"))
                    .toList();
        });

        List<RetrievalHit> hits = searchScopeResolver.searchBySession("session-1", "leave policy");

        assertThat(hits).hasSize(2);
        assertThat(hits).allSatisfy(hit -> {
            assertThat(hit.score()).isNull();
            assertThat(hit.scoreType()).isEqualTo("fallback");
            assertThat(hit.isFallback()).isTrue();
        });
    }

    @Test
    void shouldPropagateFilteredMetadataWithoutMarkingFallback() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1")
                .agentId("assistant-1")
                .build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()
        ));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(List.of("file-1"), "leave policy")).thenReturn(List.of(
                candidateHit("file-chunk-1", "file-1", "file-1", "upload.md", 0, null, "leave request form", "leave request form", 0.88f),
                candidateHit("file-chunk-2", "file-1", "file-2", "upload-2.md", 1, null, "carry over rules", "carry over rules", 0.74f)
        ));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(List.of(), "leave policy")).thenReturn(List.of());
        when(retrievalReranker.rerank(eq("leave policy"), anyList())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<MilvusSearchHit> candidates = (List<MilvusSearchHit>) invocation.getArgument(1);
            return candidates.stream()
                    .map(hit -> hit.withScore(null).withScoreType("filtered"))
                    .toList();
        });

        List<RetrievalHit> hits = searchScopeResolver.searchBySession("session-1", "leave policy");

        assertThat(hits).hasSize(2);
        assertThat(hits).allSatisfy(hit -> {
            assertThat(hit.score()).isNull();
            assertThat(hit.scoreType()).isEqualTo("filtered");
            assertThat(hit.isFallback()).isFalse();
        });
    }

    @Test
    void shouldKeepGeneratedRetrievalTextOutOfRawSessionEvidenceAndNewLocations() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());
        MilvusSearchHit v2SessionHit = new MilvusSearchHit(
                "child-1", "file-1", "file-1", 2, "upload.doc", null,
                "", null, "Document context: generated\n\nContent: generated-like retrieval text",
                0.9d, "retrieval", "parent-1", "raw parent", "generated document context",
                "Document > block 1", "rev-1", "generated prefix");
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(
                List.of("file-1"), "policy")).thenReturn(List.of(v2SessionHit));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of(), "policy")).thenReturn(List.of());
        when(retrievalReranker.rerank(eq("policy"), anyList()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        List<RetrievalHit> hits = searchScopeResolver.searchBySession("session-1", "policy");

        assertThat(hits).singleElement().satisfies(hit -> {
            assertThat(hit.content()).isEmpty();
            assertThat(hit.retrievalContext()).contains("generated-like retrieval text");
            assertThat(hit.sourceLocator()).isEqualTo("Document > block 1");
            assertThat(hit.sectionPath()).isNull();
        });
    }

    @Test
    void shouldRetainGenericChunkLocationOnlyForHistoricalSessionRows() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(chatSessionFileRepository.findBySessionId("session-1")).thenReturn(List.of(
                ChatSessionFileDTO.builder().id("file-1").build()));
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1")).thenReturn(List.of());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());
        when(sessionFileSimilaritySearcher.searchCandidateHitsBySessionFileIds(
                List.of("file-1"), "policy")).thenReturn(List.of(candidateHit(
                "legacy-child", "file-1", "file-1", "upload.txt", 2,
                null, "raw legacy child", "legacy retrieval text", 0.8d)));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of(), "policy")).thenReturn(List.of());
        when(retrievalReranker.rerank(eq("policy"), anyList()))
                .thenAnswer(invocation -> invocation.getArgument(1));

        List<RetrievalHit> hits = searchScopeResolver.searchBySession("session-1", "policy");

        assertThat(hits).singleElement()
                .satisfies(hit -> assertThat(hit.sectionPath()).isEqualTo("chunk[2]"));
    }

    @Test
    void shouldSearchOnlyScopedKbForStrictContractSource() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(knowledgeBaseRepository.filterActiveIds(List.of("scoped-kb")))
                .thenReturn(List.of("scoped-kb"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("scoped-kb"), "leave policy"))
                .thenReturn(List.of(candidateHit(
                        "chunk-1", "scoped-kb", "doc-1", "Policy", 0,
                        "Leave", "leave content", "leave content", 0.9d)));
        when(retrievalReranker.rerank(eq("leave policy"), anyList()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.INTENT_KB,
                List.of("scoped-kb"),
                RetrievalFallbackPolicy.NONE,
                true);

        List<RetrievalHit> hits = searchScopeResolver.searchBySession(
                "session-1", "leave policy", null, plan, RetrievalSource.INTENT_KB);

        assertThat(hits).extracting(RetrievalHit::sourceId).containsExactly("scoped-kb");
        verify(sessionFileSimilaritySearcher, never())
                .searchCandidateHitsBySessionFileIds(anyList(), eq("leave policy"));
        verify(knowledgeBaseSimilaritySearcher, never())
                .searchCandidateHitsByKnowledgeBaseIds(List.of("default-kb"), "leave policy");
    }

    @Test
    void shouldNotLetQueryPlanSourceEscapeStrictRetrievalSource() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(knowledgeBaseRepository.filterActiveIds(List.of("scoped-kb")))
                .thenReturn(List.of("scoped-kb"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("scoped-kb"), "leave policy"))
                .thenReturn(List.of());
        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.INTENT_KB,
                List.of("scoped-kb"),
                RetrievalFallbackPolicy.NONE,
                true);

        searchScopeResolver.searchBySession(
                "session-1", "leave policy", null, plan, RetrievalSource.SESSION_FILES);

        verify(sessionFileSimilaritySearcher, never())
                .searchCandidateHitsBySessionFileIds(anyList(), eq("leave policy"));
        verify(knowledgeBaseSimilaritySearcher)
                .searchCandidateHitsByKnowledgeBaseIds(List.of("scoped-kb"), "leave policy");
    }

    @Test
    void shouldApplyOnlyContractDeclaredAgentKbFallback() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1"))
                .thenReturn(List.of("default-kb"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("scoped-kb")))
                .thenReturn(List.of("scoped-kb"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("default-kb")))
                .thenReturn(List.of("default-kb"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("scoped-kb"), "travel policy")).thenReturn(List.of());
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("default-kb"), "travel policy"))
                .thenReturn(List.of(candidateHit(
                        "chunk-1", "default-kb", "doc-1", "Handbook", 0,
                        "Travel", "travel content", "travel content", 0.8d)));
        when(retrievalReranker.rerank(eq("travel policy"), anyList()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.INTENT_KB,
                List.of("scoped-kb"),
                RetrievalFallbackPolicy.AGENT_DEFAULT_KB,
                true);

        List<RetrievalHit> hits = searchScopeResolver.searchBySession(
                "session-1", "travel policy", null, plan, RetrievalSource.INTENT_KB);

        assertThat(hits).extracting(RetrievalHit::sourceId).containsExactly("default-kb");
        verify(knowledgeBaseSimilaritySearcher)
                .searchCandidateHitsByKnowledgeBaseIds(List.of("scoped-kb"), "travel policy");
        verify(knowledgeBaseSimilaritySearcher)
                .searchCandidateHitsByKnowledgeBaseIds(List.of("default-kb"), "travel policy");
    }

    @Test
    void typedDisabledAndStrictEmptyScopeRemainDistinctWithoutSearchCalls() {
        RetrievalExecutionResult disabled = searchScopeResolver.searchByContract(
                " ", " ", RetrievalPlan.disabled(), RetrievalSource.NONE);

        assertThat(disabled.outcome()).isEqualTo(RetrievalExecutionOutcome.DISABLED);
        verify(chatSessionRepository, never()).findById(anyString());

        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(knowledgeBaseRepository.filterActiveIds(List.of())).thenReturn(List.of());
        RetrievalPlan strictEmpty = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.INTENT_KB,
                List.of(),
                RetrievalFallbackPolicy.NONE,
                true);

        RetrievalExecutionResult blocked = searchScopeResolver.searchByContract(
                "session-1", "leave policy", strictEmpty, RetrievalSource.INTENT_KB);

        assertThat(blocked.outcome()).isEqualTo(RetrievalExecutionOutcome.BLOCKED_NO_SCOPE);
        assertThat(blocked.reasonCode()).isEqualTo(RetrievalExecutionResult.ReasonCode.NO_ALLOWED_SCOPE);
        verify(knowledgeBaseSimilaritySearcher, never())
                .searchCandidateHitsByKnowledgeBaseIds(anyList(), eq("leave policy"));
        verify(agentKnowledgeBaseRepository, never()).findKnowledgeBaseIdsByAgentId("assistant-1");
    }

    @Test
    void typedDeclaredPolicyFallbackIsSeparateFromRerankerFallback() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(knowledgeBaseRepository.filterActiveIds(List.of("scoped-kb")))
                .thenReturn(List.of("scoped-kb"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("scoped-kb"), "travel policy")).thenReturn(List.of());
        when(agentKnowledgeBaseRepository.findKnowledgeBaseIdsByAgentId("assistant-1"))
                .thenReturn(List.of("default-kb"));
        when(knowledgeBaseRepository.filterActiveIds(List.of("default-kb")))
                .thenReturn(List.of("default-kb"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("default-kb"), "travel policy"))
                .thenReturn(List.of(candidateHit(
                        "chunk-1", "default-kb", "doc-1", "Handbook", 0,
                        "Travel", "travel content", "travel content", 0.8d)));
        when(retrievalReranker.rerank(eq("travel policy"), anyList()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.INTENT_KB,
                List.of("scoped-kb"),
                RetrievalFallbackPolicy.AGENT_DEFAULT_KB,
                true);

        RetrievalExecutionResult result = searchScopeResolver.searchByContract(
                "session-1", "travel policy", plan, RetrievalSource.INTENT_KB);

        assertThat(result.outcome()).isEqualTo(RetrievalExecutionOutcome.FALLBACK_HIT);
        assertThat(result.policyFallbackApplied()).isTrue();
        assertThat(result.actualSources())
                .containsExactly(RetrievalSource.INTENT_KB, RetrievalSource.AGENT_DEFAULT_KB);
        assertThat(result.hits()).singleElement()
                .satisfies(hit -> assertThat(hit.isFallback()).isFalse());
    }

    @Test
    void typedRerankerFallbackDoesNotClaimPolicyFallback() {
        when(chatSessionRepository.findById("session-1")).thenReturn(ChatSessionDTO.builder()
                .id("session-1").agentId("assistant-1").build());
        when(knowledgeBaseRepository.filterActiveIds(List.of("scoped-kb")))
                .thenReturn(List.of("scoped-kb"));
        when(knowledgeBaseSimilaritySearcher.searchCandidateHitsByKnowledgeBaseIds(
                List.of("scoped-kb"), "leave policy"))
                .thenReturn(List.of(candidateHit(
                        "chunk-1", "scoped-kb", "doc-1", "Policy", 0,
                        "Leave", "leave content", "leave content", 0.9d)));
        when(retrievalReranker.rerank(eq("leave policy"), anyList()))
                .thenAnswer(invocation -> ((List<MilvusSearchHit>) invocation.getArgument(1)).stream()
                        .map(hit -> hit.withScore(null).withScoreType("fallback"))
                        .toList());
        RetrievalPlan plan = new RetrievalPlan(
                RetrievalMode.REQUIRED_BEFORE_ANSWER,
                RetrievalSource.INTENT_KB,
                List.of("scoped-kb"),
                RetrievalFallbackPolicy.NONE,
                true);

        RetrievalExecutionResult result = searchScopeResolver.searchByContract(
                "session-1", "leave policy", plan, RetrievalSource.INTENT_KB);

        assertThat(result.outcome()).isEqualTo(RetrievalExecutionOutcome.HIT);
        assertThat(result.policyFallbackApplied()).isFalse();
        assertThat(result.hits()).singleElement()
                .satisfies(hit -> assertThat(hit.isFallback()).isTrue());
    }

    private MilvusSearchHit candidateHit(String chunkId,
                                         String sourceId,
                                         String documentId,
                                         String documentName,
                                         int chunkIndex,
                                         String sectionPath,
                                         String content,
                                         String retrievalText,
                                         double score) {
        return new MilvusSearchHit(
                chunkId,
                sourceId,
                documentId,
                chunkIndex,
                documentName,
                sectionPath,
                content,
                "context",
                retrievalText,
                score
        );
    }
}
