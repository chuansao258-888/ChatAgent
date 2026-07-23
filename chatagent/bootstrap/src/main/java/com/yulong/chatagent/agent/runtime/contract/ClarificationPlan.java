package com.yulong.chatagent.agent.runtime.contract;

/**
 * Clarification policy for the turn.
 *
 * <p>The v2 task planner uses this turn-level view for the earliest blocking
 * task; task-scoped pending state remains authoritative for continuation.</p>
 *
 * @param kind          clarification category
 * @param blocking      whether the turn is blocked until the user clarifies
 * @param userQuestion  question to show the user when blocking
 */
public record ClarificationPlan(
        ClarificationKind kind,
        boolean blocking,
        String userQuestion
) {
    /** A non-blocking, no-clarification plan. */
    public static ClarificationPlan none() {
        return new ClarificationPlan(ClarificationKind.NONE, false, null);
    }
}
