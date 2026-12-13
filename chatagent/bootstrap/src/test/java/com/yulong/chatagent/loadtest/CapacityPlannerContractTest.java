package com.yulong.chatagent.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.chat.ChatModelRouter;
import com.yulong.chatagent.chat.routing.StreamCallback;
import com.yulong.chatagent.intent.application.StructuredUserTaskPlanner;
import com.yulong.chatagent.intent.application.TaskPlanningFailure;
import com.yulong.chatagent.intent.application.TurnPreparationContext;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics;
import com.yulong.chatagent.loadtest.CapacityStubChatModel.CapacityCallMetrics.Stage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * BP-03 contract: the capacity stub answers ONLY the exact current
 * task-planner-v2 rendering with strict single-task JSON that the real
 * {@link StructuredUserTaskPlanner} parses; template drift or plain text must
 * fail the real parse path. Call accounting records bounded stage labels with
 * timing and never prompt/response content.
 */
class CapacityPlannerContractTest {

    private static final long MOCK_TTFT_MS = 30L;
    private static final String USER_INPUT = "请回答：差旅报销的额度是多少？";

    private final CapacityStubChatModel model = new CapacityStubChatModel(MOCK_TTFT_MS, 0L);
    private final PromptLoader promptLoader = new PromptLoader(new DefaultResourceLoader());
    private final ObjectMapper objectMapper = new ObjectMapper();
    private StructuredUserTaskPlanner planner;

    @BeforeEach
    void setUp() {
        CapacityCallMetrics.reset();
        planner = plannerServing(null);
    }

    @Test
    void exactPlannerTemplateParsesThroughRealPlannerAndCountsPlanningCall() {
        StructuredUserTaskPlanner.Result result = planner.plan(turnContext(USER_INPUT));

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks()).hasSize(1);
        var task = result.plan().tasks().get(0);
        assertThat(task.taskId()).isEqualTo("T1");
        assertThat(task.operation().name()).isEqualTo("QA");
        assertThat(task.objective()).isEqualTo(CapacityStubChatModel.PLANNER_TASK_OBJECTIVE);
        assertThat(task.evidenceRequests()).isEmpty();
        assertThat(task.missingDimensions()).isEmpty();

        Map<Stage, CapacityCallMetrics.Stat> snapshot = CapacityCallMetrics.snapshot();
        assertThat(snapshot).containsOnlyKeys(Stage.PLANNING);
        assertThat(snapshot.get(Stage.PLANNING).count()).isEqualTo(1L);
        assertThat(snapshot.get(Stage.PLANNING).totalMillis()).isGreaterThanOrEqualTo(MOCK_TTFT_MS - 10L);
    }

    @Test
    void modifiedTemplateNeverYieldsPlannerJsonThroughTheRealParsePath() {
        String rendered = promptLoader.render(PromptConstants.INTENT_TASK_PLANNER, Map.of(
                "userInputJson", objectMapper.valueToTree(USER_INPUT).toString(),
                "recentContextJson", "[]",
                "sessionAssetsJson", "\"\""));
        assertThat(CapacityStubChatModel.recognizesPlannerPrompt(rendered)).isTrue();

        List<String> variants = List.of(
                rendered.replace("You are the User Task planner", "You are the task planner v3"),
                rendered.replace("Return JSON only. Do not reveal reasoning.", "Return JSON only."),
                rendered.replace("Session asset summary JSON:", "Session assets summary JSON:"),
                rendered.replace("\n\nRecent visible context JSON:", "\nRecent visible context JSON:"));

        for (String variant : variants) {
            assertThat(CapacityStubChatModel.recognizesPlannerPrompt(variant))
                    .as("mutated template must not be recognized")
                    .isFalse();
            StructuredUserTaskPlanner driftPlanner = plannerServing(variant);
            StructuredUserTaskPlanner.Result result = driftPlanner.plan(turnContext(USER_INPUT));
            assertThat(result.successful())
                    .as("mutated template must not pass the real planner")
                    .isFalse();
            assertThat(result.failure()).isEqualTo(TaskPlanningFailure.MALFORMED_RESPONSE);
        }
        assertThat(CapacityCallMetrics.snapshot()).doesNotContainKey(Stage.PLANNING);
    }

    @Test
    void summaryBranchKeepsStructuredSummaryJsonAndIsNotPlannerOutput() throws Exception {
        String content = model.call(new Prompt(
                "You are a structured memory summarizer for an enterprise AI assistant.")).getResult()
                .getOutput().getText();

        JsonNode root = objectMapper.readTree(content);
        assertThat(root.get("summary").asText()).isNotBlank();
        assertThat(root.get("facts").isArray()).isTrue();

        // The summary payload travels the real parse path unchanged: it is valid JSON
        // but not planner output, so the real planner rejects it as a schema failure.
        StructuredUserTaskPlanner summaryPlanner = plannerServing(
                "You are a structured memory summarizer for an enterprise AI assistant.");
        assertThat(summaryPlanner.plan(turnContext(USER_INPUT)).successful()).isFalse();
        assertThat(summaryPlanner.plan(turnContext(USER_INPUT)).failure())
                .isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(CapacityCallMetrics.snapshot()).doesNotContainKey(Stage.PLANNING);
    }

    @Test
    void decisionAndFinalGenerationStagesAreCounted() {
        CapacityTestProperties properties = new CapacityTestProperties();
        properties.setMockTtftMs(MOCK_TTFT_MS);
        properties.setMockStreamTotalMs(0L);
        CapacityStubLlmService service = new CapacityStubLlmService(properties);

        List<String> chunks = new ArrayList<>();
        service.streamChat(new Prompt("任意输入"), false, new StreamCallback() {
            @Override
            public void onContent(String content) {
                chunks.add(content);
            }

            @Override
            public void onComplete() {
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }
        });
        service.streamDecisionWithRouting(new Prompt("任意输入"), "system", List.of(), null, false);

        assertThat(chunks).isNotEmpty();
        Map<Stage, CapacityCallMetrics.Stat> snapshot = CapacityCallMetrics.snapshot();
        assertThat(snapshot.keySet()).containsExactlyInAnyOrder(Stage.DECISION, Stage.FINAL_GENERATION);
        assertThat(snapshot.get(Stage.DECISION).count()).isEqualTo(1L);
        assertThat(snapshot.get(Stage.FINAL_GENERATION).count()).isEqualTo(1L);
        assertThat(snapshot.get(Stage.DECISION).totalMillis()).isGreaterThanOrEqualTo(MOCK_TTFT_MS - 10L);
        assertThat(snapshot.get(Stage.FINAL_GENERATION).totalMillis()).isGreaterThanOrEqualTo(MOCK_TTFT_MS - 10L);
    }

    /**
     * A real planner over the real stub model. When {@code fixedPrompt} is non-null the
     * prompt loader hands that exact text to the planner, so drifted templates and the
     * summary payload traverse the same plan → parse path as production.
     */
    private StructuredUserTaskPlanner plannerServing(String fixedPrompt) {
        PromptLoader loader = fixedPrompt == null ? promptLoader : new PromptLoader(new DefaultResourceLoader()) {
            @Override
            public String render(String templatePath, Map<String, String> variables) {
                return fixedPrompt;
            }
        };
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.route(any())).thenReturn(ChatClient.create(model));
        when(router.adaptOptions(any(), any(ChatOptions.class), any()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        return new StructuredUserTaskPlanner(loader, router, objectMapper, "capacity-stub");
    }

    private static TurnPreparationContext turnContext(String userInput) {
        return new TurnPreparationContext("agent", "session", "user", userInput, List.of(), false, false, null);
    }
}
