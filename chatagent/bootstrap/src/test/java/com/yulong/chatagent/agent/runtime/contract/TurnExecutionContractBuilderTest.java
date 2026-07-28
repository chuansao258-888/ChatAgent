package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.ScopePolicy;
import com.yulong.chatagent.intent.application.MissingDimension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class TurnExecutionContractBuilderTest {

    @Test
    void shouldDeriveToolPolicyWithoutMutatingPlannerSemantics() {
        IntentNodeBinding binding = new IntentNodeBinding(
                IntentBindingStatus.MATCHED, "notify", IntentKind.TOOL, "Actions > Notify",
                List.of(), ScopePolicy.STRICT, List.of("MailTool"), null, "MATCHED");
        TurnTask planned = new TurnTask(
                "T1", "notify finance", TaskOperation.ACT, null, binding,
                List.of(), null, List.of());

        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(planned)));
        TurnTask executable = contract.taskPlan().tasks().get(0);

        assertThat(contract.version()).isEqualTo("v2");
        assertThat(executable.taskId()).isEqualTo(planned.taskId());
        assertThat(executable.objective()).isEqualTo(planned.objective());
        assertThat(executable.operation()).isEqualTo(planned.operation());
        assertThat(executable.executionKind()).isEqualTo(TaskExecutionKind.TOOL_ACTION);
        assertThat(executable.toolPolicy().taskAllowedTools()).containsExactly("MailTool");
        assertThat(executable.toolPolicy().scopeMode()).isEqualTo(TaskToolScopeMode.STRICT_TOOL_ONLY);
    }

    @Test
    void shouldRequireClarificationForFirstUnresolvedScope() {
        TurnTask task = new TurnTask(
                "T1", "answer from policy", TaskOperation.QA, null,
                new IntentNodeBinding(
                        IntentBindingStatus.UNRESOLVED_NO_SCOPE, null, IntentKind.KB, null,
                        List.of(), ScopePolicy.STRICT, List.of(), null, "NO_SCOPE"),
                List.of(new EvidenceRequest(
                        "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                        EvidenceRequestStatus.NO_AUTHORIZED_SCOPE, "NO_SCOPE")),
                null, List.of());

        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)));

        assertThat(contract.clarification().blocking()).isTrue();
        assertThat(contract.clarification().kind()).isEqualTo(ClarificationKind.SOURCE_SCOPE);
        assertThat(contract.taskPlan().tasks().get(0).executionKind()).isEqualTo(TaskExecutionKind.ANSWER);
    }

    @ParameterizedTest
    @MethodSource("typedClarificationCases")
    void shouldDeriveTypedClarificationKindWithoutChangingBlockingQuestion(
            IntentBindingStatus status,
            MissingDimension missingDimension,
            ClarificationKind expectedKind) {
        IntentNodeBinding binding = status == null ? null : new IntentNodeBinding(
                status, null, IntentKind.KB, null, List.of(), ScopePolicy.STRICT,
                List.of(), null, status.name());
        TurnTask task = new TurnTask(
                "T1", "clarify me", TaskOperation.QA, null, binding, List.of(), null,
                missingDimension == null ? List.of() : List.of(missingDimension));

        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)));

        assertThat(contract.clarification().kind()).isEqualTo(expectedKind);
        assertThat(contract.clarification().blocking()).isTrue();
        assertThat(contract.clarification().userQuestion())
                .isEqualTo("Please clarify the earliest unresolved task before execution.");
    }

    private static Stream<Arguments> typedClarificationCases() {
        return Stream.of(
                Arguments.of(IntentBindingStatus.AMBIGUOUS, null, ClarificationKind.ROUTE_CHOICE),
                Arguments.of(IntentBindingStatus.UNRESOLVED_NO_SCOPE, null,
                        ClarificationKind.SOURCE_SCOPE),
                Arguments.of(IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE, null,
                        ClarificationKind.ACTION_CONFIRMATION),
                Arguments.of(null, MissingDimension.SOURCE, ClarificationKind.SOURCE_SCOPE),
                Arguments.of(null, MissingDimension.OBJECT, ClarificationKind.OBJECT_IDENTITY),
                Arguments.of(null, MissingDimension.TIME_OR_VERSION, ClarificationKind.TIME_OR_VERSION),
                Arguments.of(null, MissingDimension.ACTION, ClarificationKind.ACTION_CONFIRMATION),
                Arguments.of(null, MissingDimension.ORDER, ClarificationKind.ACTION_CONFIRMATION),
                Arguments.of(null, MissingDimension.CONFIRMATION,
                        ClarificationKind.ACTION_CONFIRMATION));
    }

    @Test
    void shouldKeepMixedSystemCompositionAsSourceScope() {
        IntentNodeBinding systemBinding = new IntentNodeBinding(
                IntentBindingStatus.MATCHED, "system", IntentKind.SYSTEM, "System",
                List.of(), ScopePolicy.STRICT, List.of(), null, "MATCHED");
        TurnTask system = new TurnTask("T1", "system", TaskOperation.QA,
                null, systemBinding, List.of(), null, List.of());
        TurnTask answer = new TurnTask("T2", "answer", TaskOperation.QA,
                TaskExecutionKind.ANSWER, null, List.of(), TaskToolPolicy.none(), List.of());

        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(system, answer)));

        assertThat(contract.clarification().kind()).isEqualTo(ClarificationKind.SOURCE_SCOPE);
        assertThat(contract.clarification().blocking()).isTrue();
        assertThat(contract.clarification().userQuestion())
                .isEqualTo("A system command cannot be combined with other tasks. Please send it separately.");
    }

    @Test
    void shouldRenderEffectiveRequestFromOrderedTaskObjectives() {
        TurnTask first = new TurnTask("T1", "  summarize policy  ", TaskOperation.QA,
                TaskExecutionKind.ANSWER, null, List.of(), TaskToolPolicy.none(), List.of());
        TurnTask second = new TurnTask("T2", "notify the owner", TaskOperation.ACT,
                TaskExecutionKind.TOOL_ACTION, null, List.of(), TaskToolPolicy.none(), List.of());

        TurnExecutionContract contract = new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(first, second)));

        assertThat(contract.effectiveRequest())
                .isEqualTo("1. summarize policy\n2. notify the owner");
    }
}
