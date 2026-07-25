package com.yulong.chatagent.agent;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RetrievalToolCallPlannerTest {

    private final RetrievalToolCallPlanner planner = new RetrievalToolCallPlanner();

    @Test
    void shouldPlanWebCallsWithDeterministicIdentityAndRouteKey() {
        TurnExecutionContract contract = contract(webAnswerTask());
        List<AssistantMessage.ToolCall> calls = planner.planWeb(contract, "turn-1", "T1", 4);

        assertThat(calls).hasSize(2);
        for (int i = 0; i < calls.size(); i++) {
            AssistantMessage.ToolCall call = calls.get(i);
            assertThat(call.name()).isEqualTo(RetrievalToolCallPlanner.WEB_TOOL_NAME);
            String expectedId = RetrievalToolCallPlanner.deterministicId("turn-1", "T1:W" + (i + 1));
            assertThat(call.id()).isEqualTo(expectedId);
            assertThat(call.arguments()).contains("\"routeKey\":\"T1:W" + (i + 1) + "\"");
        }
        // Distinct requests map to distinct deterministic ids.
        assertThat(calls.get(0).id()).isNotEqualTo(calls.get(1).id());
    }

    @Test
    void shouldKeepWebAndRagPlanningSeparate() {
        TurnExecutionContract contract = contract(mixedAnswerTask());
        List<AssistantMessage.ToolCall> ragCalls = planner.plan(contract, "turn-1", "T1", "", 4);
        List<AssistantMessage.ToolCall> webCalls = planner.planWeb(contract, "turn-1", "T1", 4);

        assertThat(ragCalls).hasSize(1);
        assertThat(ragCalls.get(0).name()).isEqualTo(RetrievalToolCallPlanner.TOOL_NAME);
        assertThat(webCalls).hasSize(1);
        assertThat(webCalls.get(0).name()).isEqualTo(RetrievalToolCallPlanner.WEB_TOOL_NAME);
        // Same request-id namespace produces stable, distinct ids across tool kinds.
        assertThat(ragCalls.get(0).id())
                .isEqualTo(RetrievalToolCallPlanner.deterministicId("turn-1", "T1:E1"));
        assertThat(webCalls.get(0).id())
                .isEqualTo(RetrievalToolCallPlanner.deterministicId("turn-1", "T1:W1"));
    }

    @Test
    void shouldBoundWebCallsToMaxToolCalls() {
        TurnExecutionContract contract = contract(webAnswerTask());
        List<AssistantMessage.ToolCall> calls = planner.planWeb(contract, "turn-1", "T1", 1);
        assertThat(calls).hasSize(1);
    }

    @Test
    void shouldReturnEmptyWhenNoWebRequestsPending() {
        TurnExecutionContract contract = contract(kbOnlyTask());
        assertThat(planner.planWeb(contract, "turn-1", "T1", 4)).isEmpty();
    }

    private TurnExecutionContract contract(TurnTask task) {
        return new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)));
    }

    private TurnTask webAnswerTask() {
        return new TurnTask("T1", "external rules", TaskOperation.QA, TaskExecutionKind.ANSWER,
                null, List.of(
                        new EvidenceRequest("T1:W1", EvidenceSource.WEB, "tax rules 2026", null,
                                EvidenceRequestStatus.PENDING, null),
                        new EvidenceRequest("T1:W2", EvidenceSource.WEB, "vat threshold", null,
                                EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
    }

    private TurnTask mixedAnswerTask() {
        return new TurnTask("T1", "mixed", TaskOperation.QA, TaskExecutionKind.ANSWER,
                null, List.of(
                        new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                                EvidenceRequestStatus.PENDING, null),
                        new EvidenceRequest("T1:W1", EvidenceSource.WEB, "external update", null,
                                EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
    }

    private TurnTask kbOnlyTask() {
        return new TurnTask("T1", "policy", TaskOperation.QA, TaskExecutionKind.ANSWER,
                null, List.of(new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                        EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
    }
}
