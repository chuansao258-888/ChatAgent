package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskClarificationCoordinatorTest {
    @Test
    void shouldPreserveTaskOrderAndEvidenceIdsAndPersistTheMergedPlanInTheCas() {
        TaskClarificationStore store = mock(TaskClarificationStore.class);
        TaskClarificationCoordinator coordinator =
                new TaskClarificationCoordinator(store, new IntentOperationalProperties());
        PendingTaskClarification pending = pending();
        when(store.resolve(eq("session"), eq("clarification"), eq("user"),
                any(TurnTaskPlan.class), eq(null), any(), any()))
                .thenAnswer(invocation -> {
                    TurnTaskPlan merged = invocation.getArgument(3);
                    PendingTaskClarification resolved = new PendingTaskClarification(
                            "clarification", "session", "user", TaskClarificationState.RESOLVED,
                            merged, "T2", null, pending.choices(), List.of(), 0, null,
                            "original", List.of(), invocation.getArgument(6), invocation.getArgument(5));
                    return new TaskClarificationStore.ResolveResult(
                            TaskClarificationStore.ResolveOutcome.RESOLVED,
                            resolved, invocation.getArgument(6));
                });

        TaskClarificationCoordinator.Outcome outcome = coordinator.apply(
                new TurnPreparationContext("agent", "session", "user", "Inventory",
                        List.of(), false, false, null),
                pending, TaskClarificationCoordinator.ReplyKind.CHOICE, "c2");

        assertThat(outcome.status()).isEqualTo(TaskClarificationCoordinator.Status.RESOLVED);
        assertThat(outcome.mergedPlan().tasks()).extracting(TurnTask::taskId)
                .containsExactly("T1", "T2");
        assertThat(outcome.mergedPlan().tasks().get(1).evidenceRequests())
                .extracting(EvidenceRequest::evidenceRequestId).containsExactly("T2:E1");
        ArgumentCaptor<TurnTaskPlan> storedPlan = ArgumentCaptor.forClass(TurnTaskPlan.class);
        ArgumentCaptor<String> replyIdentity = ArgumentCaptor.forClass(String.class);
        verify(store).resolve(eq("session"), eq("clarification"), eq("user"),
                storedPlan.capture(), eq(null), replyIdentity.capture(), any());
        assertThat(storedPlan.getValue()).isEqualTo(outcome.mergedPlan());
        assertThat(replyIdentity.getValue()).isEqualTo("choice:c2");
    }

    @Test
    void shouldRejectWrongUserOrSessionBeforeMutatingTheStore() {
        TaskClarificationStore store = mock(TaskClarificationStore.class);
        TaskClarificationCoordinator coordinator =
                new TaskClarificationCoordinator(store, new IntentOperationalProperties());
        PendingTaskClarification pending = pending();

        assertThat(coordinator.apply(
                new TurnPreparationContext("agent", "session", "other-user", "c2",
                        List.of(), false, false, null),
                pending, TaskClarificationCoordinator.ReplyKind.CHOICE, "c2").status())
                .isEqualTo(TaskClarificationCoordinator.Status.REJECTED);
        assertThat(coordinator.apply(
                new TurnPreparationContext("agent", "other-session", "user", "c2",
                        List.of(), false, false, null),
                pending, TaskClarificationCoordinator.ReplyKind.CHOICE, "c2").status())
                .isEqualTo(TaskClarificationCoordinator.Status.REJECTED);
        verify(store, never()).resolve(any(), any(), any(), any(), any(), any(), any());
    }

    private PendingTaskClarification pending() {
        TurnTask first = new TurnTask("T1", "first", TaskOperation.QA, null, null,
                List.of(), null, List.of());
        TurnTask second = new TurnTask("T2", "route me", TaskOperation.QA, null, null,
                List.of(new EvidenceRequest("T2:E1", EvidenceSource.KNOWLEDGE_BASE, "query",
                        null, EvidenceRequestStatus.PENDING, null)), null, List.of());
        return new PendingTaskClarification(
                "clarification", "session", "user", TaskClarificationState.PENDING,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(first, second)), "T2", null,
                List.of(new ClarificationChoice("c1", "Orders", "node-a"),
                        new ClarificationChoice("c2", "Inventory", "node-b")),
                List.of(), 0, null, "original", List.of(), null, null);
    }
}
