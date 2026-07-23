package com.yulong.chatagent.agent.runtime.contract;

import java.util.List;

public record TurnTaskPlan(
        String version,
        List<TurnTask> tasks
) {
    public static final String VERSION = "v2";

    public TurnTaskPlan {
        version = version == null ? VERSION : version;
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
    }
}
