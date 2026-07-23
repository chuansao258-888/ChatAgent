package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.QueryRewritePreservationValidator;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;

/** Deterministically finalizes each source query without creating a global rewrite authority. */
@Component
public class TaskQueryFinalizer {

    private final QueryRewritePreservationValidator preservationValidator;

    public TaskQueryFinalizer(QueryRewritePreservationValidator preservationValidator) {
        this.preservationValidator = preservationValidator;
    }

    public TurnTaskPlan finalizeQueries(TurnTaskPlan plan) {
        if (plan == null) {
            return null;
        }
        List<TurnTask> tasks = plan.tasks().stream().map(task -> {
            List<EvidenceRequest> requests = task.evidenceRequests().stream()
                    .map(request -> finalizeRequest(task, request))
                    .toList();
            return new TurnTask(
                    task.taskId(), task.objective(), task.operation(), task.executionKind(),
                    task.governanceBinding(), requests, task.toolPolicy(), task.missingDimensions());
        }).toList();
        return new TurnTaskPlan(plan.version(), tasks);
    }

    private EvidenceRequest finalizeRequest(TurnTask task, EvidenceRequest request) {
        String query = StringUtils.hasText(request.query())
                ? request.query().trim() : task.objective().trim();
        if (!preservationValidator.validate(task.objective(), query).preserved()) {
            query = task.objective().trim();
        }
        if (request.source() == EvidenceSource.KNOWLEDGE_BASE
                && request.intentNodeBinding() != null
                && request.intentNodeBinding().status() == IntentBindingStatus.MATCHED) {
            String leaf = leafLabel(request.intentNodeBinding().pathLabel());
            if (StringUtils.hasText(leaf) && !query.contains(leaf)) {
                query = leaf + " " + query;
            }
        }
        return new EvidenceRequest(
                request.evidenceRequestId(), request.source(), query,
                request.intentNodeBinding(), request.initialStatus(), request.safeReasonCode());
    }

    private String leafLabel(String pathLabel) {
        if (!StringUtils.hasText(pathLabel)) {
            return null;
        }
        int separator = pathLabel.lastIndexOf('>');
        return separator < 0 ? pathLabel.trim() : pathLabel.substring(separator + 1).trim();
    }
}
