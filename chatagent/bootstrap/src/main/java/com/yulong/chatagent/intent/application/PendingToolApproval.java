package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.AgentRunBudgetSnapshot;
import com.yulong.chatagent.agent.runtime.TurnTaskCursorSnapshot;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;

import java.time.Instant;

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
        TurnTaskCursorSnapshot cursorSnapshot
) {
    public static final String VERSION = "v2";

    public PendingToolApproval {
        version = version == null ? VERSION : version;
    }
}
