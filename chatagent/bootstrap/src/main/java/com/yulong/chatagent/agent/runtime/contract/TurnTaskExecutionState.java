package com.yulong.chatagent.agent.runtime.contract;

public record TurnTaskExecutionState(
        String taskId,
        TurnTaskStatus status,
        String safeReasonCode
) {
}
