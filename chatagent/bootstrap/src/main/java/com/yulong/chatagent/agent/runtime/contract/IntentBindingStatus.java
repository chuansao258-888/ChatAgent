package com.yulong.chatagent.agent.runtime.contract;

public enum IntentBindingStatus {
    MATCHED,
    UNMATCHED,
    UNMATCHED_DEFAULT_SCOPE,
    AMBIGUOUS,
    UNRESOLVED_NO_SCOPE,
    UNRESOLVED_NO_TOOL_SCOPE,
    FAILED
}
