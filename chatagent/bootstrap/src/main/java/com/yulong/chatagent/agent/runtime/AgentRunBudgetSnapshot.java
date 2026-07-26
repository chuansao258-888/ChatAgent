package com.yulong.chatagent.agent.runtime;

import java.time.Instant;

/** Opaque, versioned continuation owned and validated by {@link AgentRunBudget}. */
public record AgentRunBudgetSnapshot(
        String version,
        int maxToolProposals,
        int maxActualDispatches,
        int maxWebDispatches,
        int maxLlmDecisions,
        int toolProposalsConsumed,
        int actualDispatchesConsumed,
        int webDispatchesConsumed,
        int llmDecisionsConsumed,
        String proposalIdentity,
        Instant expiresAt
) {
    public static final String VERSION = "v2";
}
