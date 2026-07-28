package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentKnowledgeBaseScopeResolver;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.port.AgentKnowledgeBaseRepository;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The full ambiguity chain: classifier response → route binding → turn contract → pending
 * clarification.
 *
 * <p>Asserting only the parser's temporary {@code BatchResult} would leave the competing candidates
 * free to be dropped anywhere downstream, which is exactly what used to happen: the binding kept
 * the AMBIGUOUS status but not the nodes, and clarification was persisted with an empty candidate
 * list.</p>
 */
class IntentRouteAmbiguityChainTest {

    private static final String AMBIGUOUS_RESPONSE =
            "{\"bindings\":[{\"taskId\":\"T1\",\"outcome\":\"AMBIGUOUS\",\"nodeIds\":[\"n-a\",\"n-b\"]}]}";

    @Test
    void shouldKeepClassifierCandidatesOnTheBoundTask() {
        IntentNodeRouteBinder.Result result = binder(AMBIGUOUS_RESPONSE)
                .bind("agent", question("how do I handle this request"), tree());

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks().get(0).governanceBinding().status())
                .isEqualTo(IntentBindingStatus.AMBIGUOUS);
        assertThat(result.plan().tasks().get(0).governanceBinding().ambiguousNodeIds())
                .containsExactly("n-a", "n-b");
    }

    @Test
    void shouldPreserveCandidatesThroughTheTurnExecutionContract() {
        IntentNodeRouteBinder.Result bound = binder(AMBIGUOUS_RESPONSE)
                .bind("agent", question("how do I handle this request"), tree());

        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(bound.plan());

        assertThat(contract.clarification().blocking()).isTrue();
        assertThat(contract.taskPlan().tasks().get(0).governanceBinding().ambiguousNodeIds())
                .containsExactly("n-a", "n-b");
    }

    @Test
    void shouldSurviveJsonRoundTripSoQueuedAndPersistedPayloadsAgree() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        IntentNodeRouteBinder.Result bound = binder(AMBIGUOUS_RESPONSE)
                .bind("agent", question("how do I handle this request"), tree());
        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(bound.plan());

        String json = objectMapper.writeValueAsString(contract);
        TurnExecutionContract restored = objectMapper.readValue(json, TurnExecutionContract.class);

        assertThat(restored.taskPlan().tasks().get(0).governanceBinding().ambiguousNodeIds())
                .containsExactly("n-a", "n-b");
    }

    @Test
    void shouldPersistCandidatesOnThePendingClarificationWithoutDispatching() {
        StructuredUserTaskPlanner planner = mock(StructuredUserTaskPlanner.class);
        IntentTreeCacheManager cacheManager = mock(IntentTreeCacheManager.class);
        TaskClarificationStore clarificationStore = mock(TaskClarificationStore.class);
        PendingToolApprovalStore approvalStore = mock(PendingToolApprovalStore.class);
        when(planner.plan(any())).thenReturn(StructuredUserTaskPlanner.Result.success(
                question("how do I handle this request")));
        when(cacheManager.loadCurrentTree("agent")).thenReturn(tree());
        TaskQueryFinalizer queryFinalizer = mock(TaskQueryFinalizer.class);
        when(queryFinalizer.finalizeQueries(any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(clarificationStore.create(any()))
                .thenReturn(TaskClarificationStore.CreateOutcome.CREATED);

        ConversationTurnPreparationService service = new ConversationTurnPreparationService(
                planner, binder(AMBIGUOUS_RESPONSE), queryFinalizer,
                new TurnExecutionContractBuilder(), cacheManager,
                clarificationStore, mock(TaskClarificationCoordinator.class),
                mock(RouteChoiceReplyInterpreter.class), mock(TaskClarificationControlInterpreter.class),
                approvalStore, mock(ToolApprovalReplyInterpreter.class), null,
                new AgentRunPolicyProperties(),
                new WebSearchProperties(), new ObjectMapper(), new IntentStructuralDiagnostics());

        TurnPreparationResult result = service.prepare("agent", "session-1", "how do I handle this request");

        // Ambiguity must clarify, never dispatch.
        assertThat(result.executionContract()).isNull();
        ArgumentCaptor<PendingTaskClarification> captor =
                ArgumentCaptor.forClass(PendingTaskClarification.class);
        verify(clarificationStore).create(captor.capture());
        PendingTaskClarification pending = captor.getValue();
        // Each ambiguous node becomes an opaque choice. The node ID is retained server-side so the
        // reply can be resolved, but the choiceId is the only identity a client ever sees.
        assertThat(pending.choices()).extracting(ClarificationChoice::nodeId)
                .containsExactly("n-a", "n-b");
        assertThat(pending.choices()).extracting(ClarificationChoice::choiceId)
                .allSatisfy(choiceId -> assertThat(choiceId)
                        .matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                .doesNotHaveDuplicates();
        assertThat(pending.state()).isEqualTo(TaskClarificationState.PENDING);
        assertThat(pending.clarificationId()).isNotBlank();
    }

    private IntentNodeRouteBinder binder(String classifierResponse) {
        AgentKnowledgeBaseRepository links = mock(AgentKnowledgeBaseRepository.class);
        KnowledgeBaseRepository bases = mock(KnowledgeBaseRepository.class);
        when(links.findKnowledgeBaseIdsByAgentId(any())).thenReturn(List.of("kb-default"));
        when(bases.filterActiveIds(any())).thenReturn(List.of("kb-default"));
        AgentToolCatalogService catalog = mock(AgentToolCatalogService.class);
        when(catalog.currentToolNames(any())).thenReturn(Set.of());
        return new IntentNodeRouteBinder(
                new IntentTreeQualityValidator(catalog, mock(KnowledgeBaseRepository.class)),
                catalog,
                new PromptLoader(new DefaultResourceLoader()),
                router(classifierResponse),
                new ObjectMapper(),
                new AgentKnowledgeBaseScopeResolver(links, bases),
                mock(IntentMetricsRecorder.class),
                "model",
                false);
    }

    private ChatModelRouter router(String response) {
        ChatModelRouter router = mock(ChatModelRouter.class);
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(router.route(anyString())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content()).thenReturn(response);
        return router;
    }

    private CurrentIntentTree tree() {
        return new CurrentIntentTree("agent", List.of(
                leaf("n-a", "Annual Leave", "Paid time off",
                        List.of("annual leave balance", "annual leave process")),
                leaf("n-b", "Sick Leave", "Medical absence",
                        List.of("sick leave balance", "sick leave process"))), Map.of());
    }

    private IntentNodeDTO leaf(String id, String name, String description, List<String> examples) {
        return IntentNodeDTO.builder().id(id).name(name).description(description)
                .examples(examples).intentKind(IntentKind.KB).nodeLevel(IntentNodeLevel.DOMAIN)
                .enabled(true).sortOrder(0).build();
    }

    private TurnTaskPlan question(String objective) {
        TurnTask task = new TurnTask(
                "T1", objective, TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, objective,
                        null, EvidenceRequestStatus.PENDING, null)),
                null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }
}
