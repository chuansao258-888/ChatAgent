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
    private final List<TurnTaskExecutionState> taskStates = new ArrayList<>();
    private int currentTaskIndex;

    public TurnTaskCursor(TurnTaskPlan plan, AgentRunBudget budget) {
        this(plan, budget, 0);
    }

    public TurnTaskCursor(TurnTaskPlan plan, AgentRunBudget budget, int startTaskIndex) {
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
            }
        }
        if (startTaskIndex < 0 || startTaskIndex >= plan.tasks().size()) {
            throw new IllegalArgumentException("Task continuation index is outside the plan");
        }
        for (int i = 0; i < startTaskIndex; i++) {
            TurnTask task = plan.tasks().get(i);
            taskStates.set(i, new TurnTaskExecutionState(task.taskId(), TurnTaskStatus.SUCCESS, null));
        }
        this.currentTaskIndex = startTaskIndex;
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
        if (!evidenceStates.containsKey(requestId) || status == EvidenceRequestStatus.PENDING) {
            throw new IllegalArgumentException("Evidence outcome must target a known request and be terminal");
        }
        evidenceStates.put(requestId, status);
        evidenceReasons.put(requestId, safeReasonCode);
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

    public boolean partial() {
        boolean success = taskStates.stream()
                .anyMatch(state -> state.status() == TurnTaskStatus.SUCCESS);
        boolean failure = taskStates.stream().anyMatch(state ->
                state.status() == TurnTaskStatus.FAILED
                        || state.status() == TurnTaskStatus.BUDGET_EXHAUSTED);
        if (success && failure) {
            return true;
        }
        for (TurnTask task : plan.tasks()) {
            boolean requestSuccess = task.evidenceRequests().stream()
                    .anyMatch(request -> evidenceStates.get(request.evidenceRequestId())
                            == EvidenceRequestStatus.SUCCESS);
            boolean requestFailure = task.evidenceRequests().stream()
                    .anyMatch(request -> switch (evidenceStates.get(request.evidenceRequestId())) {
                        case FAILED, DISABLED, NO_AUTHORIZED_SCOPE, BUDGET_EXHAUSTED -> true;
                        default -> false;
                    });
            if (requestSuccess && requestFailure) {
                return true;
            }
        }
        return false;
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
