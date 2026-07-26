package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskExecutionState;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sole mutable owner of ordered task position and task/evidence terminal state. */
public final class TurnTaskCursor {

    private final TurnTaskPlan plan;
    private final AgentRunBudget budget;
    private final Map<String, EvidenceRequestStatus> evidenceStates = new LinkedHashMap<>();
    private final Map<String, String> evidenceReasons = new LinkedHashMap<>();
    private final Map<String, TurnTaskCursorSnapshot.CompletedEvidenceReference> evidenceReferences =
            new LinkedHashMap<>();
    private final List<TurnTaskExecutionState> taskStates = new ArrayList<>();
    private int currentTaskIndex;

    public TurnTaskCursor(TurnTaskPlan plan, AgentRunBudget budget) {
        if (plan == null || plan.tasks().isEmpty()) {
            throw new IllegalArgumentException("A non-empty task plan is required");
        }
        this.plan = plan;
        this.budget = budget;
        for (TurnTask task : plan.tasks()) {
            taskStates.add(new TurnTaskExecutionState(task.taskId(), TurnTaskStatus.PENDING, null));
            for (EvidenceRequest request : task.evidenceRequests()) {
                evidenceStates.put(request.evidenceRequestId(), request.initialStatus());
                evidenceReasons.put(request.evidenceRequestId(), request.safeReasonCode());
                evidenceReferences.put(request.evidenceRequestId(), null);
            }
        }
        this.currentTaskIndex = 0;
    }

    public TurnTaskCursor(TurnTaskPlan plan,
                          AgentRunBudget budget,
                          TurnTaskCursorSnapshot snapshot) {
        this(plan, budget);
        validateSnapshot(plan, snapshot);
        taskStates.clear();
        taskStates.addAll(snapshot.taskStates());
        evidenceStates.clear();
        evidenceReasons.clear();
        evidenceReferences.clear();
        for (TurnTaskCursorSnapshot.EvidenceState state : snapshot.evidenceStates()) {
            evidenceStates.put(state.evidenceRequestId(), state.status());
            evidenceReasons.put(state.evidenceRequestId(), state.safeReasonCode());
            evidenceReferences.put(state.evidenceRequestId(), state.completedReference());
        }
        this.currentTaskIndex = snapshot.currentTaskIndex();
    }

    public TurnTask currentTask() {
        return allTerminal() ? null : plan.tasks().get(currentTaskIndex);
    }

    public int currentTaskIndex() {
        return currentTaskIndex;
    }

    public String currentTaskId() {
        TurnTask task = currentTask();
        return task == null ? null : task.taskId();
    }

    public AgentRunBudget budget() {
        return budget;
    }

    public List<EvidenceRequest> pendingEvidence(int maximum) {
        TurnTask task = currentTask();
        if (task == null || task.executionKind() != TaskExecutionKind.ANSWER) {
            return List.of();
        }
        return task.evidenceRequests().stream()
                .filter(request -> evidenceStates.get(request.evidenceRequestId())
                        == EvidenceRequestStatus.PENDING)
                .limit(Math.max(maximum, 1))
                .toList();
    }

    public void recordEvidence(String requestId,
                               EvidenceRequestStatus status,
                               String safeReasonCode) {
        recordEvidence(requestId, status, safeReasonCode, null);
    }

    public void recordEvidence(
            String requestId,
            EvidenceRequestStatus status,
            String safeReasonCode,
            TurnTaskCursorSnapshot.CompletedEvidenceReference completedReference) {
        if (!evidenceStates.containsKey(requestId) || status == EvidenceRequestStatus.PENDING) {
            throw new IllegalArgumentException("Evidence outcome must target a known request and be terminal");
        }
        evidenceStates.put(requestId, status);
        evidenceReasons.put(requestId, safeReasonCode);
        evidenceReferences.put(requestId, completedReference);
        reduceCurrentAnswer(safeReasonCode);
    }

    public void completeTool(TurnTaskStatus status, String safeReasonCode) {
        TurnTask task = currentTask();
        if (task == null || task.executionKind() != TaskExecutionKind.TOOL_ACTION
                || status == TurnTaskStatus.PENDING || status == TurnTaskStatus.RUNNING) {
            throw new IllegalStateException("Current task is not a completable TOOL task");
        }
        setCurrent(status, safeReasonCode);
        if (status != TurnTaskStatus.WAITING_APPROVAL) {
            advance();
        }
    }

    public void failCurrent(String safeReasonCode) {
        if (currentTask() == null) {
            return;
        }
        setCurrent(TurnTaskStatus.FAILED, safeReasonCode);
        advance();
    }

    public void completeEmptyAnswer() {
        TurnTask task = currentTask();
        if (task == null || task.executionKind() != TaskExecutionKind.ANSWER
                || !task.evidenceRequests().isEmpty()) {
            throw new IllegalStateException("Current task is not an empty ANSWER task");
        }
        setCurrent(TurnTaskStatus.SUCCESS, null);
        advance();
    }

    public boolean allTerminal() {
        return currentTaskIndex >= plan.tasks().size();
    }

    public boolean finalAllowed() {
        return allTerminal() && taskStates.stream().allMatch(state ->
                state.status() == TurnTaskStatus.SUCCESS
                        || state.status() == TurnTaskStatus.NO_TOOL_CALL
                        || state.status() == TurnTaskStatus.FAILED
                        || state.status() == TurnTaskStatus.BUDGET_EXHAUSTED);
    }

    public RunOutcome runOutcome() {
        if (!allTerminal()) {
            throw new IllegalStateException("Run outcome requires every task to be terminal");
        }
        boolean positive = false;
        boolean negative = false;
        for (TurnTaskExecutionState state : taskStates) {
            switch (state.status()) {
                case SUCCESS -> positive = true;
                case NO_TOOL_CALL, FAILED, BUDGET_EXHAUSTED -> negative = true;
                case PENDING, RUNNING, WAITING_APPROVAL ->
                        throw new IllegalStateException("Run outcome contains a non-terminal task");
            }
        }
        for (EvidenceRequestStatus status : evidenceStates.values()) {
            switch (status) {
                case SUCCESS -> positive = true;
                case NO_EVIDENCE -> {
                    // Legal empty evidence is neither a failure nor an independent success signal.
                }
                case DISABLED, NO_AUTHORIZED_SCOPE, FAILED, BUDGET_EXHAUSTED -> negative = true;
                case PENDING -> throw new IllegalStateException(
                        "Run outcome contains a non-terminal evidence request");
            }
        }
        if (negative) {
            return positive ? RunOutcome.PARTIAL : RunOutcome.FAILURE;
        }
        return RunOutcome.SUCCESS;
    }

    public String terminalReason() {
        for (TurnTaskExecutionState state : taskStates) {
            if (state.status() != TurnTaskStatus.SUCCESS && state.safeReasonCode() != null) {
                return state.safeReasonCode();
            }
        }
        for (String reason : evidenceReasons.values()) {
            if (reason != null) {
                return reason;
            }
        }
        return "TASK_PLAN_FAILURE";
    }

    public void exhaustRemaining(String safeReasonCode) {
        while (!allTerminal()) {
            TurnTask task = currentTask();
            if (task.executionKind() == TaskExecutionKind.ANSWER) {
                if (task.evidenceRequests().isEmpty()) {
                    setCurrent(TurnTaskStatus.BUDGET_EXHAUSTED, safeReasonCode);
                    advance();
                    continue;
                }
                task.evidenceRequests().stream()
                        .filter(request -> evidenceStates.get(request.evidenceRequestId())
                                == EvidenceRequestStatus.PENDING)
                        .forEach(request -> {
                            evidenceStates.put(
                                    request.evidenceRequestId(),
                                    EvidenceRequestStatus.BUDGET_EXHAUSTED);
                            evidenceReasons.put(request.evidenceRequestId(), safeReasonCode);
                        });
                reduceCurrentAnswer(safeReasonCode);
                continue;
            }
            setCurrent(TurnTaskStatus.BUDGET_EXHAUSTED, safeReasonCode);
            advance();
        }
    }

    public List<TurnTaskExecutionState> taskStates() {
        return List.copyOf(taskStates);
    }

    public EvidenceRequestStatus evidenceStatus(String requestId) {
        return evidenceStates.get(requestId);
    }

    public String evidenceReason(String requestId) {
        return evidenceReasons.get(requestId);
    }

    public TurnTaskCursorSnapshot snapshot() {
        List<TurnTaskCursorSnapshot.EvidenceState> evidence = plan.tasks().stream()
                .flatMap(task -> task.evidenceRequests().stream())
                .map(request -> new TurnTaskCursorSnapshot.EvidenceState(
                        request.evidenceRequestId(),
                        evidenceStates.get(request.evidenceRequestId()),
                        evidenceReasons.get(request.evidenceRequestId()),
                        evidenceReferences.get(request.evidenceRequestId())))
                .toList();
        return new TurnTaskCursorSnapshot(
                TurnTaskCursorSnapshot.VERSION,
                currentTaskIndex,
                taskStates,
                evidence);
    }

    public static boolean isValidSnapshot(TurnTaskPlan plan,
                                          TurnTaskCursorSnapshot snapshot,
                                          int expectedTaskIndex,
                                          String expectedTaskId) {
        try {
            validateSnapshot(plan, snapshot);
            return snapshot.currentTaskIndex() == expectedTaskIndex
                    && java.util.Objects.equals(
                    plan.tasks().get(expectedTaskIndex).taskId(), expectedTaskId);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public enum RunOutcome {
        SUCCESS,
        PARTIAL,
        FAILURE
    }

    private static void validateSnapshot(TurnTaskPlan plan, TurnTaskCursorSnapshot snapshot) {
        if (plan == null || snapshot == null
                || !TurnTaskCursorSnapshot.VERSION.equals(snapshot.version())
                || snapshot.currentTaskIndex() < 0
                || snapshot.currentTaskIndex() >= plan.tasks().size()
                || snapshot.taskStates().size() != plan.tasks().size()) {
            throw new IllegalArgumentException("Cursor snapshot is incompatible with the task plan");
        }
        for (int index = 0; index < plan.tasks().size(); index++) {
            TurnTaskExecutionState state = snapshot.taskStates().get(index);
            if (state == null
                    || !java.util.Objects.equals(plan.tasks().get(index).taskId(), state.taskId())
                    || state.status() == null
                    || index < snapshot.currentTaskIndex() && !terminal(state.status())
                    || index == snapshot.currentTaskIndex() && terminal(state.status())
                    || index > snapshot.currentTaskIndex() && state.status() != TurnTaskStatus.PENDING) {
                throw new IllegalArgumentException("Cursor task snapshot is inconsistent");
            }
        }
        List<EvidenceRequest> requests = plan.tasks().stream()
                .flatMap(task -> task.evidenceRequests().stream())
                .toList();
        if (snapshot.evidenceStates().size() != requests.size()) {
            throw new IllegalArgumentException("Cursor evidence snapshot size is inconsistent");
        }
        int evidenceIndex = 0;
        for (int taskIndex = 0; taskIndex < plan.tasks().size(); taskIndex++) {
            for (EvidenceRequest request : plan.tasks().get(taskIndex).evidenceRequests()) {
                TurnTaskCursorSnapshot.EvidenceState state =
                        snapshot.evidenceStates().get(evidenceIndex++);
                if (state == null || state.status() == null) {
                    throw new IllegalArgumentException("Cursor evidence snapshot is inconsistent");
                }
                boolean pastTaskStillPending = taskIndex < snapshot.currentTaskIndex()
                        && state.status() == EvidenceRequestStatus.PENDING;
                boolean futureTaskChanged = taskIndex > snapshot.currentTaskIndex()
                        && (state.status() != request.initialStatus()
                        || !java.util.Objects.equals(
                        state.safeReasonCode(), request.safeReasonCode())
                        || state.completedReference() != null);
                TurnTaskCursorSnapshot.CompletedEvidenceReference reference =
                        state.completedReference();
                boolean invalidReference = reference != null
                        && (taskIndex >= snapshot.currentTaskIndex()
                        || state.status() == EvidenceRequestStatus.PENDING
                        || !hasText(reference.executionKey())
                        || !hasText(reference.responseMessageId())
                        || !hasText(reference.originatingTurnId())
                        || !hasText(reference.toolCallId()));
                if (!java.util.Objects.equals(
                        request.evidenceRequestId(), state.evidenceRequestId())
                        || pastTaskStillPending
                        || futureTaskChanged
                        || invalidReference) {
                    throw new IllegalArgumentException("Cursor evidence snapshot is inconsistent");
                }
            }
        }
    }

    private static boolean terminal(TurnTaskStatus status) {
        return switch (status) {
            case SUCCESS, NO_TOOL_CALL, FAILED, BUDGET_EXHAUSTED -> true;
            case PENDING, RUNNING, WAITING_APPROVAL -> false;
        };
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void reduceCurrentAnswer(String safeReasonCode) {
        TurnTask task = currentTask();
        if (task == null || task.executionKind() != TaskExecutionKind.ANSWER) {
            return;
        }
        List<EvidenceRequestStatus> statuses = task.evidenceRequests().stream()
                .map(request -> evidenceStates.get(request.evidenceRequestId())).toList();
        if (statuses.stream().anyMatch(status -> status == EvidenceRequestStatus.PENDING)) {
            setCurrent(TurnTaskStatus.RUNNING, null);
            return;
        }
        boolean success = statuses.contains(EvidenceRequestStatus.SUCCESS);
        boolean budgetExhausted = statuses.contains(EvidenceRequestStatus.BUDGET_EXHAUSTED);
        boolean failure = statuses.stream().anyMatch(status -> status == EvidenceRequestStatus.FAILED
                || status == EvidenceRequestStatus.DISABLED
                || status == EvidenceRequestStatus.NO_AUTHORIZED_SCOPE);
        TurnTaskStatus terminal;
        if (statuses.stream().allMatch(status -> status == EvidenceRequestStatus.SUCCESS
                || status == EvidenceRequestStatus.NO_EVIDENCE)) {
            terminal = TurnTaskStatus.SUCCESS;
        } else if (success) {
            terminal = TurnTaskStatus.SUCCESS;
        } else if (budgetExhausted) {
            terminal = TurnTaskStatus.BUDGET_EXHAUSTED;
        } else if (failure) {
            terminal = TurnTaskStatus.FAILED;
        } else {
            terminal = TurnTaskStatus.SUCCESS;
        }
        setCurrent(terminal, safeReasonCode);
        advance();
    }

    private void setCurrent(TurnTaskStatus status, String safeReasonCode) {
        TurnTask task = currentTask();
        if (task != null) {
            taskStates.set(currentTaskIndex, new TurnTaskExecutionState(
                    task.taskId(), status, safeReasonCode));
        }
    }

    private void advance() {
        currentTaskIndex++;
    }
}
