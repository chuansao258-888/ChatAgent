package com.yulong.chatagent.agent.runtime.contract;

public enum TurnTaskStatus {
    PENDING,
    RUNNING,
    WAITING_APPROVAL,
    SUCCESS,
    NO_TOOL_CALL,
    FAILED,
    BUDGET_EXHAUSTED
}
