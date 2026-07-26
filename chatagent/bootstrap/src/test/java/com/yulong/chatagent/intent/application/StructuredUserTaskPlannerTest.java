package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.chat.ChatModelRouter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.ChatOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StructuredUserTaskPlannerTest {

    private final StructuredUserTaskPlanner planner =
            new StructuredUserTaskPlanner(
                    null, neutralRouter(), new ObjectMapper(), "model");

    @Test
    void shouldParseOrderedMultiTaskPlanWithStrictIds() {
        String json = """
                {"tasks":[
                  {"taskId":"T1","objective":"summarize the upload","operation":"SUMMARIZE",
                   "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"SESSION_FILE","query":"uploaded report"}],
                   "missingDimensions":[]},
                  {"taskId":"T2","objective":"compare policy","operation":"COMPARE",
                   "evidenceRequests":[{"evidenceRequestId":"T2:E1","source":"KNOWLEDGE_BASE","query":"travel policy"}],
                   "missingDimensions":[]}
                ]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(json);

        assertThat(result.successful()).isTrue();
        assertThat(result.plan().tasks()).extracting(task -> task.taskId())
                .containsExactly("T1", "T2");
        assertThat(result.plan().tasks().get(0).operation()).isEqualTo(TaskOperation.SUMMARIZE);
        assertThat(result.plan().tasks().get(1).evidenceRequests().get(0).source())
                .isEqualTo(EvidenceSource.KNOWLEDGE_BASE);
    }

    @Test
    void shouldRejectUnknownFieldsDuplicateIdsAndMalformedJson() {
        String unknown = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":[],"extra":true}]}
                """;
        String duplicate = """
                {"tasks":[
                  {"taskId":"T1","objective":"x","operation":"QA","evidenceRequests":[],"missingDimensions":[]},
                  {"taskId":"T1","objective":"y","operation":"QA","evidenceRequests":[],"missingDimensions":[]}
                ]}
                """;

        assertThat(planner.parseResponse(unknown).failure())
                .isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(planner.parseResponse(duplicate).failure())
                .isEqualTo(TaskPlanningFailure.DUPLICATE_ID);
        assertThat(planner.parseResponse("{").failure())
                .isEqualTo(TaskPlanningFailure.MALFORMED_RESPONSE);
    }

    @Test
    void shouldRequestProviderNeutralJsonObjectOptionsOnce() {
        ChatModelRouter router = mock(ChatModelRouter.class);
        ChatOptions mapped = ChatOptions.builder().temperature(0.0).maxTokens(1536).build();
        when(router.adaptOptions(
                eq("deepseek-v4-flash"), any(ChatOptions.class),
                eq(ChatModelRouter.OutputIntent.JSON_OBJECT))).thenReturn(mapped);
        StructuredUserTaskPlanner deepSeekPlanner =
                new StructuredUserTaskPlanner(
                        null, router, new ObjectMapper(), "deepseek-v4-flash");
        ChatOptions options = deepSeekPlanner.plannerOptions();

        assertThat(options).isSameAs(mapped);
        verify(router).adaptOptions(
                eq("deepseek-v4-flash"), any(ChatOptions.class),
                eq(ChatModelRouter.OutputIntent.JSON_OBJECT));
    }

    @Test
    void shouldAlignOnlyExplicitUniqueNumberedTaskSources() {
        String json = """
                {"tasks":[
                  {"taskId":"T1","objective":"alpha","operation":"QA",
                   "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"WEB","query":"alpha"}],
                   "missingDimensions":[]},
                  {"taskId":"T2","objective":"gamma","operation":"QA",
                   "evidenceRequests":[{"evidenceRequestId":"T2:E1","source":"WEB","query":"gamma"}],
                   "missingDimensions":[]},
                  {"taskId":"T3","objective":"status","operation":"QA",
                   "evidenceRequests":[{"evidenceRequestId":"T3:E1","source":"SESSION_FILE","query":"status"}],
                   "missingDimensions":[]}
                ]}
                """;
        String userInput = """
                Complete these tasks.
                1. From the internal knowledge base, report Alpha.
                2. From the uploaded session note, report Gamma.
                3. Search the public web for status.
                """;

        StructuredUserTaskPlanner.Result result =
                planner.parseResponse(json, userInput);

        assertThat(result.plan().tasks())
                .extracting(task -> task.evidenceRequests().get(0).source())
                .containsExactly(
                        EvidenceSource.KNOWLEDGE_BASE,
                        EvidenceSource.SESSION_FILE,
                        EvidenceSource.WEB);
    }

    @Test
    void shouldNotOverrideAmbiguousOrUnnumberedSources() {
        String json = """
                {"tasks":[
                  {"taskId":"T1","objective":"compare","operation":"COMPARE",
                   "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"KNOWLEDGE_BASE","query":"compare"}],
                   "missingDimensions":[]}
                ]}
                """;

        StructuredUserTaskPlanner.Result ambiguous = planner.parseResponse(
                json,
                "1. Compare the knowledge base with the public web.");
        StructuredUserTaskPlanner.Result unnumbered = planner.parseResponse(
                json,
                "Search the public web.");

        assertThat(ambiguous.plan().tasks().get(0).evidenceRequests().get(0).source())
                .isEqualTo(EvidenceSource.KNOWLEDGE_BASE);
        assertThat(unnumbered.plan().tasks().get(0).evidenceRequests().get(0).source())
                .isEqualTo(EvidenceSource.KNOWLEDGE_BASE);
    }

    private static ChatModelRouter neutralRouter() {
        ChatModelRouter router = mock(ChatModelRouter.class);
        when(router.adaptOptions(any(), any(ChatOptions.class), any()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        return router;
    }
}
