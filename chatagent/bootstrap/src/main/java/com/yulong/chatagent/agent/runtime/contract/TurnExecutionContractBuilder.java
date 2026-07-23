package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.intent.model.IntentKind;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;

/** Sole owner that derives executable task kinds and policies from route bindings. */
@Component
public class TurnExecutionContractBuilder {

    public TurnExecutionContract build(TurnTaskPlan boundPlan) {
        if (boundPlan == null || boundPlan.tasks().isEmpty()) {
            throw new IllegalArgumentException("A non-empty task plan is required");
        }
        List<TurnTask> tasks = boundPlan.tasks().stream().map(this::deriveTask).toList();
        boolean mixedSystem = tasks.size() > 1 && tasks.stream()
                .anyMatch(task -> task.executionKind() == TaskExecutionKind.SYSTEM_DIRECT);
        boolean unresolved = tasks.stream().anyMatch(this::requiresClarification);
        ClarificationPlan clarification = mixedSystem
                ? new ClarificationPlan(
                        ClarificationKind.SOURCE_SCOPE,
                        true,
                        "A system command cannot be combined with other tasks. Please send it separately.")
                : unresolved
                ? new ClarificationPlan(
                        ClarificationKind.SOURCE_SCOPE,
                        true,
                        "Please clarify the earliest unresolved task before execution.")
                : ClarificationPlan.none();
        boolean citationRequired = tasks.stream().flatMap(task -> task.evidenceRequests().stream())
                .anyMatch(request -> request.source() != EvidenceSource.WEB);
        return new TurnExecutionContract(
                TurnExecutionContract.VERSION,
                new TurnTaskPlan(TurnTaskPlan.VERSION, tasks),
                clarification,
                new ToolPolicy(List.of(), hasAnyToolVisible(tasks)),
                MemoryPolicy.defaultRecall(),
                new AnswerContract(citationRequired, true, true),
                OrderingPolicy.SESSION_SERIAL);
    }

    private TurnTask deriveTask(TurnTask task) {
        IntentNodeBinding binding = task.governanceBinding();
        TaskExecutionKind kind = task.operation() == TaskOperation.ACT
                ? TaskExecutionKind.TOOL_ACTION : TaskExecutionKind.ANSWER;
        TaskToolPolicy policy = task.operation() == TaskOperation.ACT
                ? new TaskToolPolicy(List.of(), TaskToolScopeMode.STRICT_TOOL_ONLY)
                : TaskToolPolicy.none();
        if (binding != null && binding.status() == IntentBindingStatus.MATCHED) {
            if (binding.nodeKind() == IntentKind.SYSTEM) {
                kind = TaskExecutionKind.SYSTEM_DIRECT;
            } else if (binding.nodeKind() == IntentKind.TOOL) {
                kind = TaskExecutionKind.TOOL_ACTION;
                policy = new TaskToolPolicy(
                        List.copyOf(new LinkedHashSet<>(binding.allowedTools())),
                        binding.scopePolicy() == com.yulong.chatagent.intent.model.ScopePolicy.STRICT
                                ? TaskToolScopeMode.STRICT_TOOL_ONLY : TaskToolScopeMode.OPTIONAL);
            }
        }
        return new TurnTask(
                task.taskId(), task.objective(), task.operation(), kind,
                binding, task.evidenceRequests(), policy, task.missingDimensions());
    }

    private boolean requiresClarification(TurnTask task) {
        if (!task.missingDimensions().isEmpty()) {
            return true;
        }
        return task.governanceBinding() != null
                && (task.governanceBinding().status() == IntentBindingStatus.AMBIGUOUS
                || task.governanceBinding().status() == IntentBindingStatus.UNRESOLVED_NO_SCOPE
                || task.governanceBinding().status() == IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE);
    }

    private boolean hasAnyToolVisible(List<TurnTask> tasks) {
        return tasks.stream().anyMatch(task -> task.executionKind() == TaskExecutionKind.TOOL_ACTION
                || !task.evidenceRequests().isEmpty());
    }
}
