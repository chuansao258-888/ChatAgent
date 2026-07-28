package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.intent.model.request.RoutePreviewRequest;
import com.yulong.chatagent.intent.port.IntentKnowledgeBaseRepository;
import com.yulong.chatagent.intent.port.IntentNodeRepository;
import com.yulong.chatagent.knowledge.port.KnowledgeBaseRepository;
import com.yulong.chatagent.support.dto.AgentDTO;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** POS-AC-005: preview and a fresh first turn must invoke the planner with one identical input contract. */
class PlannerInputEquivalenceTest {

    private static final String AGENT_ID = "agent-1";
    private static final String USER_TEXT = "Compare the current purchase order policy";

    @Test
    void previewAndFreshFirstTurnUseIdenticalRenderedPromptModelOptionsAndAlignmentInput() {
        PromptLoader promptLoader = new PromptLoader(new DefaultResourceLoader());
        ChatModelRouter router = mock(ChatModelRouter.class);
        ChatClient client = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec responseSpec = mock(ChatClient.CallResponseSpec.class);
        ChatOptions resolvedOptions = ChatOptions.builder().temperature(0.0).maxTokens(1536).build();
        when(router.adaptOptions(anyString(), any(ChatOptions.class), any())).thenReturn(resolvedOptions);
        when(router.route(anyString())).thenReturn(client);
        when(client.prompt(anyString())).thenReturn(requestSpec);
        when(requestSpec.options(any(ChatOptions.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(responseSpec);
        when(responseSpec.content()).thenReturn("{}");

        StructuredUserTaskPlanner planner = spy(new StructuredUserTaskPlanner(
                promptLoader, router, new ObjectMapper(), "deepseek-v4-flash"));
        TurnTaskPlan plan = oneTaskPlan();
        doReturn(StructuredUserTaskPlanner.Result.success(plan))
                .when(planner).parseResponse(anyString(), anyString());

        CurrentIntentTree tree = CurrentIntentTree.empty(AGENT_ID);
        IntentTreeCacheManager cache = mock(IntentTreeCacheManager.class);
        when(cache.loadCurrentTree(AGENT_ID)).thenReturn(tree);
        IntentNodeRouteBinder binder = mock(IntentNodeRouteBinder.class);
        when(binder.bind(anyString(), any(), any()))
                .thenReturn(IntentNodeRouteBinder.Result.failure(RouteBindingFailure.CATALOG_INVALID));
        IntentStructuralDiagnostics diagnostics = new IntentStructuralDiagnostics();

        InternalAssistantService assistants = mock(InternalAssistantService.class);
        when(assistants.getRequiredAssistant()).thenReturn(AgentDTO.builder().id(AGENT_ID).build());
        IntentTreeFacadeServiceImpl facade = new IntentTreeFacadeServiceImpl(
                assistants, mock(IntentNodeRepository.class), mock(IntentKnowledgeBaseRepository.class),
                mock(KnowledgeBaseRepository.class), cache, binder, mock(IntentTreeQualityValidator.class),
                planner, mock(IntentMetricsRecorder.class), diagnostics);

        RoutePreviewRequest preview = new RoutePreviewRequest();
        preview.setTaskText(USER_TEXT);
        facade.routePreview(preview);

        TaskQueryFinalizer finalizer = mock(TaskQueryFinalizer.class);
        when(finalizer.finalizeQueries(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ConversationTurnPreparationService turn = new ConversationTurnPreparationService(
                planner, binder, finalizer, mock(com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder.class),
                cache, mock(TaskClarificationStore.class), mock(TaskClarificationCoordinator.class),
                mock(RouteChoiceReplyInterpreter.class), mock(TaskClarificationControlInterpreter.class),
                mock(PendingToolApprovalStore.class), mock(ToolApprovalReplyInterpreter.class),
                mock(SystemIntentResponseRenderer.class), new AgentRunPolicyProperties(),
                new WebSearchProperties(), new ObjectMapper(), diagnostics);
        turn.prepare(AGENT_ID, "fresh-session", USER_TEXT);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(client, times(2)).prompt(promptCaptor.capture());
        assertThat(promptCaptor.getAllValues()).hasSize(2);
        assertThat(promptCaptor.getAllValues().get(0)).isEqualTo(promptCaptor.getAllValues().get(1));

        ArgumentCaptor<String> modelCaptor = ArgumentCaptor.forClass(String.class);
        verify(router, times(2)).route(modelCaptor.capture());
        assertThat(modelCaptor.getAllValues()).containsExactly("deepseek-v4-flash", "deepseek-v4-flash");

        ArgumentCaptor<ChatOptions> optionsCaptor = ArgumentCaptor.forClass(ChatOptions.class);
        verify(requestSpec, times(2)).options(optionsCaptor.capture());
        assertThat(optionsCaptor.getAllValues()).allSatisfy(options -> {
            assertThat(options).isSameAs(resolvedOptions);
            assertThat(options.getTemperature()).isEqualTo(0.0);
            assertThat(options.getMaxTokens()).isEqualTo(1536);
        });

        ArgumentCaptor<String> alignmentInput = ArgumentCaptor.forClass(String.class);
        verify(planner, times(2)).parseResponse(anyString(), alignmentInput.capture());
        assertThat(alignmentInput.getAllValues()).containsExactly(USER_TEXT, USER_TEXT);
    }

    private TurnTaskPlan oneTaskPlan() {
        EvidenceRequest request = new EvidenceRequest(
                "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                EvidenceRequestStatus.PENDING, null);
        TurnTask task = new TurnTask(
                "T1", USER_TEXT, TaskOperation.COMPARE, null, null,
                List.of(request), null, List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task));
    }
}
