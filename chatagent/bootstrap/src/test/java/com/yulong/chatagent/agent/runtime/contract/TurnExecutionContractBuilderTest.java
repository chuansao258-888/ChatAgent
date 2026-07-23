package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.ScopePolicy;
import org.junit.jupiter.api.Test;

import java.util.List;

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
        assertThat(contract.taskPlan().tasks().get(0).executionKind()).isEqualTo(TaskExecutionKind.ANSWER);
    }
}
