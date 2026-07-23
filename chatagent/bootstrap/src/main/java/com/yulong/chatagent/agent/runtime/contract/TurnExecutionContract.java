package com.yulong.chatagent.agent.runtime.contract;

/** Immutable v2 execution authority for one ordered User Task plan. */
public record TurnExecutionContract(
        String version,
        TurnTaskPlan taskPlan,
        ClarificationPlan clarification,
        ToolPolicy tools,
        MemoryPolicy memory,
        AnswerContract answer,
        OrderingPolicy ordering
) {
    public static final String VERSION = "v2";

    public TurnExecutionContract {
        if (!VERSION.equals(version)) {
            throw new IllegalArgumentException("Turn execution contract version must be v2");
        }
        if (taskPlan == null || !TurnTaskPlan.VERSION.equals(taskPlan.version())
                || taskPlan.tasks().isEmpty()) {
            throw new IllegalArgumentException("Turn task plan v2 is required");
        }
        clarification = clarification == null ? ClarificationPlan.none() : clarification;
        tools = tools == null ? new ToolPolicy(java.util.List.of(), false) : tools;
        memory = memory == null ? MemoryPolicy.defaultRecall() : memory;
        answer = answer == null ? AnswerContract.defaults() : answer;
        ordering = ordering == null ? OrderingPolicy.SESSION_SERIAL : ordering;
    }
}
