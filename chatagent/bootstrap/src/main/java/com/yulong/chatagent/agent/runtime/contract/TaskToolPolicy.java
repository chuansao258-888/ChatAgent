package com.yulong.chatagent.agent.runtime.contract;

import java.util.List;

public record TaskToolPolicy(
        List<String> taskAllowedTools,
        TaskToolScopeMode scopeMode
) {
    public TaskToolPolicy {
        taskAllowedTools = taskAllowedTools == null ? List.of() : List.copyOf(taskAllowedTools);
        scopeMode = scopeMode == null ? TaskToolScopeMode.OPTIONAL : scopeMode;
    }

    public static TaskToolPolicy none() {
        return new TaskToolPolicy(List.of(), TaskToolScopeMode.OPTIONAL);
    }
}
