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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TurnTaskCursorTest {

    @Test
    void shouldReduceEvidenceOutcomesAndGateFinalAnswer() {
        record Case(EvidenceRequestStatus first, EvidenceRequestStatus second,
                    TurnTaskStatus expected, TurnTaskCursor.RunOutcome runOutcome) {
        }
        List<Case> cases = List.of(
                new Case(EvidenceRequestStatus.SUCCESS, EvidenceRequestStatus.SUCCESS,
                        TurnTaskStatus.SUCCESS, TurnTaskCursor.RunOutcome.SUCCESS),
                new Case(EvidenceRequestStatus.NO_EVIDENCE, EvidenceRequestStatus.NO_EVIDENCE,
                        TurnTaskStatus.SUCCESS, TurnTaskCursor.RunOutcome.SUCCESS),
                new Case(EvidenceRequestStatus.SUCCESS, EvidenceRequestStatus.FAILED,
                        TurnTaskStatus.SUCCESS, TurnTaskCursor.RunOutcome.PARTIAL),
                new Case(EvidenceRequestStatus.FAILED, EvidenceRequestStatus.NO_AUTHORIZED_SCOPE,
                        TurnTaskStatus.FAILED, TurnTaskCursor.RunOutcome.FAILURE),
                new Case(EvidenceRequestStatus.BUDGET_EXHAUSTED, EvidenceRequestStatus.FAILED,
                        TurnTaskStatus.BUDGET_EXHAUSTED, TurnTaskCursor.RunOutcome.FAILURE));

        for (Case testCase : cases) {
            TurnTaskCursor cursor = new TurnTaskCursor(plan(answer("T1", 2)), unlimitedBudget());
            assertThat(cursor.finalAllowed()).isFalse();
            cursor.recordEvidence("T1:E1", testCase.first(), "FIRST");
            assertThat(cursor.finalAllowed()).isFalse();
            cursor.recordEvidence("T1:E2", testCase.second(), "SECOND");
            assertThat(cursor.taskStates().get(0).status()).isEqualTo(testCase.expected());
            assertThat(cursor.evidenceReason("T1:E1")).isEqualTo("FIRST");
            assertThat(cursor.evidenceReason("T1:E2")).isEqualTo("SECOND");
            assertThat(cursor.finalAllowed()).isTrue();
            assertThat(cursor.runOutcome()).isEqualTo(testCase.runOutcome());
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

    @Test
    void shouldRestoreExactTaskAndEvidencePosition() {
        TurnTaskPlan plan = plan(answer("T1", 1), tool("T2"), answer("T3", 1));
        TurnTaskCursor original = new TurnTaskCursor(plan, unlimitedBudget());
        original.recordEvidence("T1:E1", EvidenceRequestStatus.SUCCESS, null);
        original.completeTool(TurnTaskStatus.WAITING_APPROVAL, "CONFIRMATION_REQUIRED");

        TurnTaskCursor restored =
                new TurnTaskCursor(plan, unlimitedBudget(), original.snapshot());

        assertThat(restored.currentTaskId()).isEqualTo("T2");
        assertThat(restored.currentTaskIndex()).isEqualTo(1);
        assertThat(restored.taskStates().get(0).status()).isEqualTo(TurnTaskStatus.SUCCESS);
        assertThat(restored.taskStates().get(1).status())
                .isEqualTo(TurnTaskStatus.WAITING_APPROVAL);
        assertThat(restored.evidenceStatus("T1:E1")).isEqualTo(EvidenceRequestStatus.SUCCESS);
        assertThat(restored.evidenceStatus("T3:E1")).isEqualTo(EvidenceRequestStatus.PENDING);
    }

    @Test
    void shouldRejectOldVersionReorderedEvidenceAndMutatedFutureState() {
        TurnTaskPlan plan = plan(answer("T1", 1), tool("T2"), answer("T3", 1));
        TurnTaskCursor cursor = new TurnTaskCursor(plan, unlimitedBudget());
        cursor.recordEvidence("T1:E1", EvidenceRequestStatus.SUCCESS, null);
        cursor.completeTool(TurnTaskStatus.WAITING_APPROVAL, "CONFIRMATION_REQUIRED");
        TurnTaskCursorSnapshot valid = cursor.snapshot();

        TurnTaskCursorSnapshot old = new TurnTaskCursorSnapshot(
                "v0", valid.currentTaskIndex(), valid.taskStates(), valid.evidenceStates());
        assertThatThrownBy(() -> new TurnTaskCursor(plan, unlimitedBudget(), old))
                .isInstanceOf(IllegalArgumentException.class);

        TurnTaskCursorSnapshot reordered = new TurnTaskCursorSnapshot(
                valid.version(), valid.currentTaskIndex(), valid.taskStates(),
                List.of(valid.evidenceStates().get(1), valid.evidenceStates().get(0)));
        assertThatThrownBy(() -> new TurnTaskCursor(plan, unlimitedBudget(), reordered))
                .isInstanceOf(IllegalArgumentException.class);

        TurnTaskCursorSnapshot futureChanged = new TurnTaskCursorSnapshot(
                valid.version(), valid.currentTaskIndex(), valid.taskStates(),
                List.of(
                        valid.evidenceStates().get(0),
                        new TurnTaskCursorSnapshot.EvidenceState(
                                "T3:E1", EvidenceRequestStatus.SUCCESS, null)));
        assertThatThrownBy(() -> new TurnTaskCursor(plan, unlimitedBudget(), futureChanged))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldRestoreNoEvidencePartialAndFailedPreApprovalOutcomesExactly() {
        record PriorOutcome(EvidenceRequestStatus first, EvidenceRequestStatus second) {
        }
        List<PriorOutcome> cases = List.of(
                new PriorOutcome(EvidenceRequestStatus.NO_EVIDENCE, EvidenceRequestStatus.NO_EVIDENCE),
                new PriorOutcome(EvidenceRequestStatus.SUCCESS, EvidenceRequestStatus.FAILED),
                new PriorOutcome(EvidenceRequestStatus.FAILED, EvidenceRequestStatus.NO_AUTHORIZED_SCOPE));

        for (PriorOutcome prior : cases) {
            TurnTaskPlan plan = plan(answer("T1", 2), tool("T2"));
            TurnTaskCursor original = new TurnTaskCursor(plan, unlimitedBudget());
            original.recordEvidence("T1:E1", prior.first(), "FIRST");
            original.recordEvidence("T1:E2", prior.second(), "SECOND");
            original.completeTool(TurnTaskStatus.WAITING_APPROVAL, "CONFIRMATION_REQUIRED");

            TurnTaskCursor restored =
                    new TurnTaskCursor(plan, unlimitedBudget(), original.snapshot());

            assertThat(restored.currentTaskId()).isEqualTo("T2");
            assertThat(restored.currentTaskIndex()).isEqualTo(1);
            assertThat(restored.taskStates()).isEqualTo(original.taskStates());
            assertThat(restored.evidenceStatus("T1:E1")).isEqualTo(prior.first());
            assertThat(restored.evidenceStatus("T1:E2")).isEqualTo(prior.second());
            assertThat(restored.evidenceReason("T1:E1")).isEqualTo("FIRST");
            assertThat(restored.evidenceReason("T1:E2")).isEqualTo("SECOND");
        }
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
