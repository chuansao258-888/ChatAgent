package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;

import java.time.Instant;
import java.util.List;

/** Session-scoped pre-execution continuation; it never stores tool approval data. */
public record PendingTaskClarification(
        String version,
        String sessionId,
        TurnTaskPlan plan,
        String currentTaskId,
        String currentEvidenceRequestId,
        List<String> candidateNodeIds,
        List<MissingDimension> missingDimensions,
        int attemptCount,
        Instant expiresAt,
        String originalInput,
        List<String> confirmedAnswers
) {
    public static final String VERSION = "v2";

    public PendingTaskClarification {
        version = version == null ? VERSION : version;
        candidateNodeIds = candidateNodeIds == null ? List.of() : List.copyOf(candidateNodeIds);
        missingDimensions = missingDimensions == null ? List.of() : List.copyOf(missingDimensions);
        confirmedAnswers = confirmedAnswers == null ? List.of() : List.copyOf(confirmedAnswers);
    }
}
