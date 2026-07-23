package com.yulong.chatagent.intent.application;

public enum TaskPlanningFailure {
    NONE,
    BLANK_RESPONSE,
    MALFORMED_RESPONSE,
    INVALID_SCHEMA,
    DUPLICATE_ID,
    OVER_BUDGET,
    TIMEOUT,
    PROVIDER_FAILURE
}
