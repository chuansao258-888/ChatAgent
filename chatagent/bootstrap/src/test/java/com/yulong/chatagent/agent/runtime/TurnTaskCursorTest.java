package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TurnTaskCursorTest {

    @Test
    void shouldReduceEvidenceOutcomesAndGateFinalAnswer() {
        record Case(EvidenceRequestStatus first, EvidenceRequestStatus second,
                    TurnTaskStatus expected, boolean partial) {
        }
        List<Case> cases = List.of(
                new Case(EvidenceRequestStatus.SUCCESS, EvidenceRequestStatus.SUCCESS,
                        TurnTaskStatus.SUCCESS, false),
                new Case(EvidenceRequestStatus.NO_EVIDENCE, EvidenceRequestStatus.NO_EVIDENCE,
                        TurnTaskStatus.SUCCESS, false),
                new Case(EvidenceRequestStatus.SUCCESS, EvidenceRequestStatus.FAILED,
                        TurnTaskStatus.SUCCESS, true),
                new Case(EvidenceRequestStatus.FAILED, EvidenceRequestStatus.NO_AUTHORIZED_SCOPE,
                        TurnTaskStatus.FAILED, false),
                new Case(EvidenceRequestStatus.BUDGET_EXHAUSTED, EvidenceRequestStatus.FAILED,
                        TurnTaskStatus.BUDGET_EXHAUSTED, false));

        for (Case testCase : cases) {
            TurnTaskCursor cursor = new TurnTaskCursor(plan(answer("T1", 2)), unlimitedBudget());
            assertThat(cursor.finalAllowed()).isFalse();
            cursor.recordEvidence("T1:E1", testCase.first(), "FIRST");
            assertThat(cursor.finalAllowed()).isFalse();
            cursor.recordEvidence("T1:E2", testCase.second(), "SECOND");
            assertThat(cursor.taskStates().get(0).status()).isEqualTo(testCase.expected());
            assertThat(cursor.evidenceReason("T1:E1")).isEqualTo("FIRST");
            assertThat(cursor.evidenceReason("T1:E2")).isEqualTo("SECOND");
            assertThat(cursor.partial()).isEqualTo(testCase.partial());
            assertThat(cursor.finalAllowed()).isTrue();
        }
    }

    @Test
    void shouldKeepStrictTaskOrderAndApprovalPosition() {
        TurnTaskCursor cursor = new TurnTaskCursor(
                plan(answer("T1", 0), tool("T2"), answer("T3", 0)), unlimitedBudget());

        cursor.completeEmptyAnswer();
        assertThat(cursor.currentTaskId()).isEqualTo("T2");
        cursor.completeTool(TurnTaskStatus.WAITING_APPROVAL, "APPROVAL_REQUIRED");
        assertThat(cursor.currentTaskId()).isEqualTo("T2");
        assertThat(cursor.finalAllowed()).isFalse();
        cursor.completeTool(TurnTaskStatus.SUCCESS, null);
        assertThat(cursor.currentTaskId()).isEqualTo("T3");
        cursor.completeEmptyAnswer();
        assertThat(cursor.finalAllowed()).isTrue();
    }

    private TurnTask answer(String id, int evidenceCount) {
        List<EvidenceRequest> requests = java.util.stream.IntStream.rangeClosed(1, evidenceCount)
                .mapToObj(index -> new EvidenceRequest(
                        id + ":E" + index, EvidenceSource.KNOWLEDGE_BASE,
                        "query-" + index, null, EvidenceRequestStatus.PENDING, null))
                .toList();
        return new TurnTask(id, "answer " + id, TaskOperation.QA, TaskExecutionKind.ANSWER,
                null, requests, TaskToolPolicy.none(), List.of());
    }

    private TurnTask tool(String id) {
        return new TurnTask(id, "act " + id, TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION,
                null, List.of(), new TaskToolPolicy(List.of("MailTool"), null), List.of());
    }

    private TurnTaskPlan plan(TurnTask... tasks) {
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(tasks));
    }

    private AgentRunBudget unlimitedBudget() {
        return new AgentRunBudget(new AgentRunPolicy(4, 4), System.nanoTime());
    }
}
