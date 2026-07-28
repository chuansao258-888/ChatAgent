package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.chat.ChatModelRouter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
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

    // --- TPR-PHASE-01 diagnostic-stage regressions ------------------------------------------
    // A real provider response must be diagnosable: JSON syntax failures, schema rejections and ID
    // rejections each surface the owned closed stage, so they can no longer collapse into one
    // ambiguous MALFORMED_RESPONSE. None of these stages carries user text, JSON fragments, IDs or
    // exception messages — only the fixed enum value.

    @Test
    void shouldAssignJsonSyntaxStageOnlyForInvalidJson() {
        StructuredUserTaskPlanner.Result result = planner.parseResponse("{ not json");

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.MALFORMED_RESPONSE);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.JSON_SYNTAX);
        assertThat(result.successful()).isFalse();
    }

    @Test
    void shouldAssignBlankStageForEmptyContent() {
        StructuredUserTaskPlanner.Result result = planner.parseResponse("   ");

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.BLANK_RESPONSE);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.BLANK_CONTENT);
    }

    @Test
    void shouldAssignRootSchemaStageWhenTheEnvelopeIsWrong() {
        // Valid JSON, but the root is not the expected {tasks:[...]} envelope.
        StructuredUserTaskPlanner.Result result = planner.parseResponse("{\"items\":[]}");

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.ROOT_SCHEMA);
    }

    @Test
    void shouldAssignTaskSchemaStageForWrongTaskFields() {
        String unknownTaskField = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":[],"extra":true}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(unknownTaskField);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.TASK_SCHEMA);
    }

    @Test
    void shouldAssignTaskEnumStageForAnInvalidOperation() {
        String badOperation = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"NOT_A_REAL_OPERATION",
                  "evidenceRequests":[],"missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(badOperation);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.TASK_ENUM);
    }

    @Test
    void shouldAssignDuplicateIdFailureAndEvidenceIdStageForNonSequentialOrDuplicateRequestIds() {
        // T1:E2 instead of T1:E1 — an out-of-sequence ID is a DUPLICATE_ID contract violation (not a
        // schema failure), owned by the EVIDENCE_ID stage, so it is never misdiagnosed as a schema issue.
        String nonSequential = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[{"evidenceRequestId":"T1:E2","source":"KNOWLEDGE_BASE","query":"x"}],
                  "missingDimensions":[]}]}
                """;
        String duplicate = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[
                    {"evidenceRequestId":"T1:E1","source":"KNOWLEDGE_BASE","query":"a"},
                    {"evidenceRequestId":"T1:E1","source":"KNOWLEDGE_BASE","query":"b"}
                  ],
                  "missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result nonSequentialResult = planner.parseResponse(nonSequential);
        StructuredUserTaskPlanner.Result duplicateResult = planner.parseResponse(duplicate);

        assertThat(nonSequentialResult.failure()).isEqualTo(TaskPlanningFailure.DUPLICATE_ID);
        assertThat(nonSequentialResult.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_ID);
        assertThat(duplicateResult.failure()).isEqualTo(TaskPlanningFailure.DUPLICATE_ID);
        assertThat(duplicateResult.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_ID);
    }

    @Test
    void shouldAssignEvidenceEnumStageForAnInvalidSource() {
        String badSource = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"NOT_A_SOURCE","query":"x"}],
                  "missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(badSource);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_ENUM);
    }

    @Test
    void shouldAssignMissingDimensionEnumStageForAnInvalidDimension() {
        String badDimension = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],
                  "missingDimensions":["NOT_A_DIMENSION"]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(badDimension);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.MISSING_DIMENSION_ENUM);
    }

    @Test
    void shouldAssignTaskIdStageWhenTaskIdsAreOutOfSequence() {
        // T2 where T1 is expected — the ordered-id rule, kept distinct from evidence IDs.
        String outOfOrder = """
                {"tasks":[{"taskId":"T2","objective":"x","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(outOfOrder);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.DUPLICATE_ID);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.TASK_ID);
    }

    @Test
    void shouldCarryNoneStageOnASuccessfulStrictPlan() {
        String valid = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(valid);

        assertThat(result.successful()).isTrue();
        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.NONE);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.NONE);
    }

    // --- F1 producer regressions: every failure/stage pair has a real producer ----------------

    @Test
    void shouldAssignInputInvalidStageForBlankTurnContext() {
        // plan() with a null/blank context is the INPUT_INVALID producer: INVALID_SCHEMA owned by the
        // input boundary, not by any response-parsing branch.
        StructuredUserTaskPlanner blankPlanner =
                new StructuredUserTaskPlanner(promptLoader(), neutralRouter(), new ObjectMapper(), "model");

        StructuredUserTaskPlanner.Result nullContext = blankPlanner.plan(null);
        StructuredUserTaskPlanner.Result blankInput = blankPlanner.plan(
                new TurnPreparationContext("agent", "session", "user", "   ", List.of(), false, false, null));

        assertThat(nullContext.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(nullContext.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.INPUT_INVALID);
        assertThat(blankInput.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(blankInput.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.INPUT_INVALID);
    }

    @Test
    void shouldAssignEvidenceSchemaStageForWrongEvidenceRequestFields() {
        // An evidence request with an extra/missing field is a schema rejection owned by EVIDENCE_SCHEMA,
        // distinct from an ID violation.
        String wrongRequestFields = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"KNOWLEDGE_BASE","query":"x","extra":true}],
                  "missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(wrongRequestFields);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_SCHEMA);
    }

    @Test
    void shouldAssignTheOwningSchemaStageWhenARequiredTextFieldIsBlank() {
        // requiredText rejections are schema failures owned by the stage of the enclosing object:
        // a blank task field is TASK_SCHEMA, a blank evidence field is EVIDENCE_SCHEMA. Neither is
        // an ID violation and neither may collapse into UNKNOWN_VALIDATION.
        String blankObjective = """
                {"tasks":[{"taskId":"T1","objective":"   ","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":[]}]}
                """;
        String blankQuery = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[{"evidenceRequestId":"T1:E1","source":"KNOWLEDGE_BASE","query":"  "}],
                  "missingDimensions":[]}]}
                """;

        StructuredUserTaskPlanner.Result taskResult = planner.parseResponse(blankObjective);
        StructuredUserTaskPlanner.Result evidenceResult = planner.parseResponse(blankQuery);

        assertThat(taskResult.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(taskResult.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.TASK_SCHEMA);
        assertThat(evidenceResult.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(evidenceResult.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.EVIDENCE_SCHEMA);
    }

    // --- TPR-PHASE-02: missingDimensions prompt/enum vocabulary contract ----------------------
    // The Java enum is the single vocabulary authority; the prompt is an exact mirror of it. A
    // divergence here is what caused the real TPR-F3-RUN-2 failure: the prompt advertised a token
    // (TIME) that MissingDimension does not declare, so a prompt-obedient response was rejected as
    // INVALID_SCHEMA/MISSING_DIMENSION_ENUM. Parsing stays strict — this contract removes the reason
    // a model emits an invalid token, it does not make any invalid token acceptable.

    @Test
    void shouldDeclareExactlyTheMissingDimensionVocabularyInThePlannerPrompt() {
        String prompt = promptLoader().load(PromptConstants.INTENT_TASK_PLANNER);
        Matcher declaration = Pattern
                .compile("missingDimensions contains only ([^.]+)\\.")
                .matcher(prompt);

        assertThat(declaration.find())
                .as("planner prompt must declare the missingDimensions vocabulary exactly once")
                .isTrue();
        Set<String> declared = java.util.Arrays.stream(declaration.group(1).split(","))
                .map(String::trim)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> actual = java.util.Arrays.stream(MissingDimension.values())
                .map(Enum::name)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));

        assertThat(declared)
                .as("prompt vocabulary must equal MissingDimension.values() — no extras, no omissions")
                .containsExactlyInAnyOrderElementsOf(actual);
        assertThat(declaration.find())
                .as("exactly one missingDimensions declaration, so there is one authority mirror")
                .isFalse();
    }

    @Test
    void shouldParseEveryDeclaredMissingDimensionConstant() {
        // Every constant the prompt is allowed to name must actually parse, including the two the
        // prompt previously failed to declare correctly: TIME_OR_VERSION and ORDER.
        String allDimensions = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],
                  "missingDimensions":["SOURCE","OBJECT","TIME_OR_VERSION","ACTION","ORDER","CONFIRMATION"]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(allDimensions);

        assertThat(result.successful()).isTrue();
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.NONE);
        assertThat(result.plan().tasks().get(0).missingDimensions())
                .containsExactly(MissingDimension.values());
    }

    @Test
    void shouldStillRejectTheNonConstantTimeDimensionAfterThePromptRepair() {
        // TPR-P2-AC-003: the repair removes the reason a model emits TIME; it must NOT make TIME
        // acceptable. No alias, synonym, prefix match, or lenient fallback may be introduced.
        String legacyTimeToken = """
                {"tasks":[{"taskId":"T1","objective":"x","operation":"QA",
                  "evidenceRequests":[],"missingDimensions":["TIME"]}]}
                """;

        StructuredUserTaskPlanner.Result result = planner.parseResponse(legacyTimeToken);

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.MISSING_DIMENSION_ENUM);
        assertThat(result.plan()).isNull();
    }

    // --- F2 exception-boundary regressions: JSON-syntax vs unclassified runtime ----------------

    @Test
    void shouldAssignJsonSyntaxOnlyForJacksonJsonProcessingException() {
        // A real ObjectMapper rejects only genuine JSON-syntax errors as MALFORMED_RESPONSE/JSON_SYNTAX.
        StructuredUserTaskPlanner.Result result = planner.parseResponse("{ not json");

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.MALFORMED_RESPONSE);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.JSON_SYNTAX);
    }

    @Test
    void shouldFailClosedUnknownValidationWhenReadTreeThrowsANonJsonRuntimeException() {
        // If the mapper itself throws a non-JSON runtime exception at readTree (not JsonProcessingException),
        // it must not be mislabeled JSON_SYNTAX; it is fail-closed INVALID_SCHEMA/UNKNOWN_VALIDATION.
        ObjectMapper throwingMapper = mock(ObjectMapper.class);
        try {
            when(throwingMapper.readTree(anyString()))
                    .thenThrow(new IllegalStateException("mapper internal failure"));
        } catch (JsonProcessingException ignored) {
            // readTree declares JsonProcessingException; the stubbing API forces the catch, but the
            // stubbed throw is the IllegalStateException asserted below.
        }
        StructuredUserTaskPlanner throwingPlanner =
                new StructuredUserTaskPlanner(promptLoader(), neutralRouter(), throwingMapper, "model");

        StructuredUserTaskPlanner.Result result = throwingPlanner.parseResponse("anything");

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.UNKNOWN_VALIDATION);
    }

    @Test
    void shouldFailClosedUnknownValidationWhenValidationThrowsANonSchemaRuntimeException() {
        // A runtime failure inside the validation region that is neither a SchemaException nor an
        // IdFormatException must not escape to plan()'s provider catch as PROVIDER_FAILURE. It is caught
        // by the validation-region RuntimeException guard and fail-closed as UNKNOWN_VALIDATION. We force
        // the path by stubbing a JsonNode whose get("tasks") throws a non-schema RuntimeException after
        // the root envelope passes the field-set check.
        ObjectMapper mapper = mock(ObjectMapper.class);
        JsonNode root = mock(JsonNode.class);
        when(root.isObject()).thenReturn(true);
        // exactFields iterates fieldNames; return exactly ROOT_FIELDS so the envelope passes.
        when(root.fieldNames()).thenReturn(java.util.Arrays.asList("tasks").iterator());
        JsonNode tasksNode = mock(JsonNode.class);
        when(tasksNode.isArray()).thenReturn(true);
        when(tasksNode.isEmpty()).thenThrow(new IllegalStateException("unexpected traversal failure"));
        when(root.get("tasks")).thenReturn(tasksNode);
        try {
            when(mapper.readTree(anyString())).thenReturn(root);
        } catch (JsonProcessingException ignored) {
            // readTree declares JsonProcessingException; stubbing forces the catch.
        }
        StructuredUserTaskPlanner throwingPlanner =
                new StructuredUserTaskPlanner(promptLoader(), neutralRouter(), mapper, "model");

        StructuredUserTaskPlanner.Result result = throwingPlanner.parseResponse("anything");

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.INVALID_SCHEMA);
        assertThat(result.stage())
                .isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.UNKNOWN_VALIDATION);
    }

    @Test
    void shouldMapTimeoutExceptionToTimeoutFailureAndStage() {
        ChatModelRouter router = neutralRouter();
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(router.route(any())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content())
                .thenThrow(new RuntimeException(new java.util.concurrent.TimeoutException("planner timed out")));
        StructuredUserTaskPlanner timeoutPlanner =
                new StructuredUserTaskPlanner(promptLoader(), router, new ObjectMapper(), "model");

        StructuredUserTaskPlanner.Result result = timeoutPlanner.plan(
                new TurnPreparationContext("agent", "session", "user", "valid input", List.of(), false, false, null));

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.TIMEOUT);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.PROVIDER_TIMEOUT);
    }

    @Test
    void shouldMapNonTimeoutProviderExceptionToProviderFailureAndStage() {
        ChatModelRouter router = neutralRouter();
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        when(router.route(any())).thenReturn(client);
        when(client.prompt(anyString()).options(any()).call().content())
                .thenThrow(new RuntimeException("provider connection refused"));
        StructuredUserTaskPlanner providerPlanner =
                new StructuredUserTaskPlanner(promptLoader(), router, new ObjectMapper(), "model");

        StructuredUserTaskPlanner.Result result = providerPlanner.plan(
                new TurnPreparationContext("agent", "session", "user", "valid input", List.of(), false, false, null));

        assertThat(result.failure()).isEqualTo(TaskPlanningFailure.PROVIDER_FAILURE);
        assertThat(result.stage()).isEqualTo(StructuredUserTaskPlanner.TaskPlanningStage.PROVIDER_FAILURE);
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

    /** A real PromptLoader that resolves the production task-planner prompt template. */
    private static PromptLoader promptLoader() {
        return new PromptLoader(new DefaultResourceLoader());
    }
}
