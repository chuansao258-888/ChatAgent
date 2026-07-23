package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.AgentRunBudgetSnapshot;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;

import java.time.Instant;
import java.util.List;

/** Runtime approval continuation, isolated from pre-execution task clarification. */
public record PendingToolApproval(
        String version,
        String sessionId,
        String originatingTurnId,
        String taskId,
        int taskIndex,
        String approvalId,
        String toolName,
        String canonicalArguments,
        String argumentHash,
        String descriptorHash,
        String policyVersion,
        String contractVersion,
        String safePreview,
        Instant createdAt,
        Instant expiresAt,
        boolean cancelled,
        TurnExecutionContract continuation,
        String planHash,
        AgentRunBudgetSnapshot budgetSnapshot,
        List<String> completedOutcomeReferences
) {
    public static final String VERSION = "v2";

    public PendingToolApproval {
        version = version == null ? VERSION : version;
        completedOutcomeReferences = completedOutcomeReferences == null
                ? List.of() : List.copyOf(completedOutcomeReferences);
    }
}
