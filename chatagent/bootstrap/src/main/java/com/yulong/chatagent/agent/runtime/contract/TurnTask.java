package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.intent.application.MissingDimension;

import java.util.List;

public record TurnTask(
        String taskId,
        String objective,
        TaskOperation operation,
        TaskExecutionKind executionKind,
        IntentNodeBinding governanceBinding,
        List<EvidenceRequest> evidenceRequests,
        TaskToolPolicy toolPolicy,
        List<MissingDimension> missingDimensions
) {
    public TurnTask {
        evidenceRequests = evidenceRequests == null ? List.of() : List.copyOf(evidenceRequests);
        toolPolicy = toolPolicy == null ? TaskToolPolicy.none() : toolPolicy;
        missingDimensions = missingDimensions == null ? List.of() : List.copyOf(missingDimensions);
    }
}
