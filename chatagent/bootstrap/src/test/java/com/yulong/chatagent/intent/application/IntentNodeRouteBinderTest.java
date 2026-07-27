package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IntentNodeRouteBinderTest {

    @Test
    void shouldUseActiveAgentDefaultKbWhenTreeIsEmpty() {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId("agent")).thenReturn(List.of("kb-1", "deleted"));
        when(bases.filterActiveIds(List.of("kb-1", "deleted"))).thenReturn(List.of("kb-1"));
        IntentNodeRouteBinder binder = binder(links, bases);

        IntentNodeRouteBinder.Result result = binder.bind(
                "agent", kbPlan(), CurrentIntentTree.empty("agent"));

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(IntentBindingStatus.UNMATCHED_DEFAULT_SCOPE);
        assertThat(result.plan().tasks().get(0).evidenceRequests().get(0)
                .intentNodeBinding().scopedKbIds()).containsExactly("kb-1");
    }

    @Test
    void shouldMarkNoAuthorizedScopeInsteadOfSearchingGlobally() {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId("agent")).thenReturn(List.of());
        when(bases.filterActiveIds(List.of())).thenReturn(List.of());

        IntentNodeRouteBinder.Result result =
                binder(links, bases).bind("agent", kbPlan(), CurrentIntentTree.empty("agent"));

        assertThat(result.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(IntentBindingStatus.UNRESOLVED_NO_SCOPE);
        assertThat(result.plan().tasks().get(0).evidenceRequests().get(0).initialStatus())
                .isEqualTo(EvidenceRequestStatus.NO_AUTHORIZED_SCOPE);
    }

    private IntentNodeRouteBinder binder(AgentKnowledgeBaseRepository links,
                                         KnowledgeBaseRepository bases) {
        return new IntentNodeRouteBinder(
                noFindingValidator(), null, null, null, new ObjectMapper(),
                new AgentKnowledgeBaseScopeResolver(links, bases), mock(IntentMetricsRecorder.class), "model", false);
    }

    private TurnTaskPlan kbPlan() {
        TurnTask task = new TurnTask(
                "T1", "policy", TaskOperation.QA, null, null,
                List.of(new EvidenceRequest(
                        "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy",
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }

    @Test
    void shouldFailClosedWhenActHasNoAuthorizedToolBinding() {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId("agent")).thenReturn(List.of());
        when(bases.filterActiveIds(List.of())).thenReturn(List.of());
        TurnTask act = new TurnTask(
                "T1", "send the notice", TaskOperation.ACT, null, null,
                List.of(), null, List.of());

        IntentNodeRouteBinder.Result result = binder(links, bases).bind(
                "agent",
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(act)),
                CurrentIntentTree.empty("agent"));

        assertThat(result.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE);
        assertThat(new com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder()
                .build(result.plan()).clarification().blocking()).isTrue();
    }

    /** A validator whose registry/knowledge-base reads report nothing wrong. */
    private IntentTreeQualityValidator noFindingValidator() {
        return new IntentTreeQualityValidator(
                mock(com.yulong.chatagent.agent.application.AgentToolCatalogService.class),
                mock(KnowledgeBaseRepository.class));
    }
}
