package com.yulong.chatagent.agent.runtime.contract;

import org.springframework.util.StringUtils;

import java.util.stream.IntStream;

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

    /**
     * Returns the semantic request represented by this immutable task plan.
     *
     * <p>The transport-level user input may be a clarification protocol reply such as
     * an opaque choice ID. Runtime, memory, tools and retrieval must consume this value
     * instead of re-interpreting that transport field.</p>
     */
    public String effectiveRequest() {
        var objectives = taskPlan.tasks().stream()
                .map(TurnTask::objective)
                .filter(StringUtils::hasText)
                .map(String::trim)
                .toList();
        if (objectives.isEmpty()) {
            throw new IllegalStateException("Turn task plan has no effective objective");
        }
        if (objectives.size() == 1) {
            return objectives.get(0);
        }
        return IntStream.range(0, objectives.size())
                .mapToObj(index -> (index + 1) + ". " + objectives.get(index))
                .collect(java.util.stream.Collectors.joining("\n"));
    }
}
