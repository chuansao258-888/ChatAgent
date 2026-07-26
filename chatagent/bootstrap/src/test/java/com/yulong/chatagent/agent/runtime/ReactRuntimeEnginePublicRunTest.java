package com.yulong.chatagent.agent.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.AgentMessageBridge;
import com.yulong.chatagent.agent.AgentRunException;
import com.yulong.chatagent.agent.AgentRunResult;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.ToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.chat.routing.BufferedStreamingResponse;
import com.yulong.chatagent.chat.routing.LLMService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Public run() contracts for ordered multi-task evidence execution and final reduction.
 */
class ReactRuntimeEnginePublicRunTest {

    @Test
    void shouldRunKbKbWebAcrossThreeTasksInOrder() {
        RunHarness harness = harness(
                plan(task("T1", request("T1:E1", EvidenceSource.KNOWLEDGE_BASE)),
                        task("T2", request("T2:E1", EvidenceSource.KNOWLEDGE_BASE)),
                        task("T3", request("T3:E1", EvidenceSource.WEB))),
                2,
                true,
                "evidence");

        AgentRunResult result = harness.run();

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.SUCCESS);
        assertThat(harness.routeOrder).containsExactly("T1:E1", "T2:E1", "T3:E1");
    }

    @Test
    void shouldRunKbWebWebAcrossThreeTasksInOrder() {
        RunHarness harness = harness(
                plan(task("T1", request("T1:E1", EvidenceSource.KNOWLEDGE_BASE)),
                        task("T2", request("T2:E1", EvidenceSource.WEB)),
                        task("T3", request("T3:E1", EvidenceSource.WEB))),
                2,
                true,
                "evidence");

        AgentRunResult result = harness.run();

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.SUCCESS);
        assertThat(harness.routeOrder).containsExactly("T1:E1", "T2:E1", "T3:E1");
    }

    @Test
    void shouldSliceOneTaskAsTwoThenOneWithoutReplayingCompletedEvidence() {
        RunHarness harness = harness(
                plan(task("T1",
                        request("T1:E1", EvidenceSource.KNOWLEDGE_BASE),
                        request("T1:E2", EvidenceSource.WEB),
                        request("T1:E3", EvidenceSource.KNOWLEDGE_BASE))),
                2,
                true,
                "evidence");

        AgentRunResult result = harness.run();

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.SUCCESS);
        assertThat(harness.routeOrder).containsExactly("T1:E1", "T1:E2", "T1:E3");
        assertThat(harness.bridge.toolCallBatchSizes()).containsExactly(2, 1);
    }

    @Test
    void shouldMarkUnavailableWebDisabledAndReturnPartialWhenKbStillSucceeds() {
        RunHarness harness = harness(
                plan(task("T1",
                        request("T1:E1", EvidenceSource.KNOWLEDGE_BASE),
                        request("T1:E2", EvidenceSource.WEB))),
                2,
                false,
                "evidence");

        AgentRunResult result = harness.run();

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.PARTIAL);
        assertThat(harness.routeOrder).containsExactly("T1:E1");
    }

    @Test
    void shouldTreatEmptyAndLegalNoEvidenceAnswersAsSuccess() {
        RunHarness empty = harness(plan(task("T1")), 2, true, "evidence");
        RunHarness noEvidence = harness(
                plan(task("T1", request("T1:E1", EvidenceSource.WEB))),
                2,
                true,
                "No evidence found");

        assertThat(empty.run().status()).isEqualTo(AgentRunResult.Status.SUCCESS);
        assertThat(noEvidence.run().status()).isEqualTo(AgentRunResult.Status.SUCCESS);
    }

    @Test
    void shouldThrowTypedErrorWhenEveryEvidenceOutcomeFails() {
        RunHarness harness = harness(
                plan(task("T1", request("T1:E1", EvidenceSource.WEB))),
                2,
                true,
                "Error: web search is temporarily unavailable.");

        assertThatThrownBy(harness::run)
                .isInstanceOf(AgentRunException.class)
                .satisfies(error -> assertThat(((AgentRunException) error).getResult().status())
                        .isEqualTo(AgentRunResult.Status.ERROR));
    }

    @Test
    void toolNoCallMustNotReturnSuccess() {
        RunHarness harness = harness(
                plan(toolTask("T1")),
                2,
                true,
                "unused");

        assertThatThrownBy(harness::run)
                .isInstanceOf(AgentRunException.class)
                .satisfies(error -> assertThat(((AgentRunException) error).getResult().status())
                        .isEqualTo(AgentRunResult.Status.ERROR));
    }

    @Test
    void allBudgetExhaustedMustNotReturnSuccess() {
        TurnExecutionContract base = new TurnExecutionContractBuilder().build(
                plan(task("T1", request("T1:E1", EvidenceSource.WEB))));
        AgentRunBudgetSnapshot exhausted = new AgentRunBudgetSnapshot(
                AgentRunBudgetSnapshot.VERSION,
                4,
                4,
                3,
                1,
                0,
                0,
                0,
                1,
                null,
                Instant.MAX);
        ToolPolicy tools = new ToolPolicy(
                base.tools().allowedTools(),
                base.tools().retrievalVisible(),
                null,
                null,
                null,
                exhausted,
                null);
        TurnExecutionContract contract = new TurnExecutionContract(
                base.version(), base.taskPlan(), base.clarification(), tools,
                base.memory(), base.answer(), base.ordering());
        RunHarness harness = harness(
                contract,
                new AgentRunPolicy(4, 2, 4, 1, 4, 60_000),
                true,
                "unused");

        assertThatThrownBy(harness::run)
                .isInstanceOf(AgentRunException.class)
                .satisfies(error -> assertThat(((AgentRunException) error).getResult().status())
                        .isEqualTo(AgentRunResult.Status.ERROR));
    }

    @ParameterizedTest
    @EnumSource(value = AgentMessageBridge.FinalStreamStatus.class, names = "COMPLETE", mode = EnumSource.Mode.EXCLUDE)
    void everyNonCompleteFinalStreamMustReturnTypedPartial(
            AgentMessageBridge.FinalStreamStatus status) {
        RunHarness harness = harness(plan(task("T1")), 2, true, "unused");
        harness.bridge.finalStreamStatus = status;

        AgentRunResult result = harness.run();

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.PARTIAL);
        assertThat(result.errorType()).isEqualTo("FINAL_STREAM_" + status.name());
    }

    private static RunHarness harness(TurnTaskPlan plan,
                                      int maxCallsPerStep,
                                      boolean includeWeb,
                                      String callbackResult) {
        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(plan);
        AgentRunPolicy policy = new AgentRunPolicy(
                12, maxCallsPerStep, 20, 20, 20, 60_000);
        return harness(contract, policy, includeWeb, callbackResult);
    }

    private static RunHarness harness(TurnExecutionContract contract,
                                      AgentRunPolicy policy,
                                      boolean includeWeb,
                                      String callbackResult) {
        List<String> routeOrder = new ArrayList<>();
        List<ToolCallback> callbacks = new ArrayList<>();
        callbacks.add(callback("SessionFileSearchTool", callbackResult, routeOrder));
        if (includeWeb) {
            callbacks.add(callback("webSearch", callbackResult, routeOrder));
        }
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(64).build();
        memory.add("session", new UserMessage("execute the complete ordered plan"));
        RecordingBridge bridge = new RecordingBridge();
        AgentRunContext context = new AgentRunContext(
                "agent", "assistant", "session", "turn", "system",
                new PromptLoader(new org.springframework.core.io.DefaultResourceLoader()),
                mock(LLMService.class),
                memory,
                DefaultToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false)
                        .build(),
                List.copyOf(callbacks),
                "",
                "",
                bridge,
                policy,
                contract);
        return new RunHarness(
                new ReactRuntimeEngine(context), context, routeOrder, bridge);
    }

    private static ToolCallback callback(
            String name,
            String result,
            List<String> routeOrder) {
        ToolDefinition definition = ToolDefinition.builder()
                .name(name)
                .description(name)
                .inputSchema("{}")
                .build();
        ObjectMapper mapper = new ObjectMapper();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                try {
                    routeOrder.add(mapper.readTree(toolInput).path("routeKey").asText());
                    return result;
                } catch (Exception exception) {
                    throw new IllegalArgumentException(exception);
                }
            }
        };
    }

    private static TurnTaskPlan plan(TurnTask... tasks) {
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(tasks));
    }

    private static TurnTask task(String id, EvidenceRequest... requests) {
        return new TurnTask(
                id,
                "answer " + id,
                TaskOperation.QA,
                TaskExecutionKind.ANSWER,
                null,
                List.of(requests),
                TaskToolPolicy.none(),
                List.of());
    }

    private static TurnTask toolTask(String id) {
        return new TurnTask(
                id,
                "act " + id,
                TaskOperation.ACT,
                TaskExecutionKind.TOOL_ACTION,
                null,
                List.of(),
                new TaskToolPolicy(List.of(), null),
                List.of());
    }

    private static EvidenceRequest request(String id, EvidenceSource source) {
        return new EvidenceRequest(
                id, source, "query " + id, null,
                EvidenceRequestStatus.PENDING, null);
    }

    private record RunHarness(
            ReactRuntimeEngine engine,
            AgentRunContext context,
            List<String> routeOrder,
            RecordingBridge bridge) {

        AgentRunResult run() {
            return engine.run(context);
        }
    }

    private static final class RecordingBridge implements AgentMessageBridge {
        private final List<Message> persisted = new ArrayList<>();
        private FinalStreamStatus finalStreamStatus = FinalStreamStatus.COMPLETE;

        @Override
        public void persistAndPublish(String chatSessionId, String turnId, Message message) {
            persisted.add(message);
        }

        @Override
        public String streamFinalResponse(
                String chatSessionId,
                String turnId,
                Prompt prompt,
                LLMService llmService,
                boolean deepThinking) {
            return "final";
        }

        @Override
        public FinalStreamResult streamFinalResponseWithOutcome(
                String chatSessionId,
                String turnId,
                Prompt prompt,
                LLMService llmService,
                boolean deepThinking) {
            return new FinalStreamResult(finalStreamStatus, "final");
        }

        @Override
        public BufferedStreamingResponse streamDecisionResponse(
                String chatSessionId,
                String turnId,
                Prompt prompt,
                String systemPrompt,
                List<ToolCallback> tools,
                LLMService llmService) {
            throw new AssertionError("Evidence tasks must use deterministic tool planning");
        }

        @Override
        public BufferedStreamingResponse collectDecisionResponse(
                String chatSessionId,
                String turnId,
                Prompt prompt,
                String systemPrompt,
                List<ToolCallback> tools,
                LLMService llmService) {
            throw new AssertionError("Evidence tasks must use deterministic tool planning");
        }

        List<Integer> toolCallBatchSizes() {
            return persisted.stream()
                    .filter(org.springframework.ai.chat.messages.AssistantMessage.class::isInstance)
                    .map(org.springframework.ai.chat.messages.AssistantMessage.class::cast)
                    .map(org.springframework.ai.chat.messages.AssistantMessage::getToolCalls)
                    .filter(calls -> calls != null && !calls.isEmpty())
                    .map(List::size)
                    .toList();
        }
    }
}
