package com.yulong.chatagent.agent.runtime.contract;

import java.util.List;

public final class ContractTestSupport {

    private ContractTestSupport() {
    }

    public static TestContractBuilder contractBuilder() {
        return new TestContractBuilder();
    }

    public static TurnExecutionContract contract(String objective) {
        TurnTask task = new TurnTask(
                "task-1",
                objective,
                TaskOperation.QA,
                TaskExecutionKind.ANSWER,
                null,
                List.of(),
                TaskToolPolicy.none(),
                List.of());
        return new TurnExecutionContractBuilder().build(
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)));
    }

    public static final class TestContractBuilder {
        public TurnExecutionContract build(Object ignored, String objective, Object ignoredAgain) {
            return contract(objective);
        }
    }
}
