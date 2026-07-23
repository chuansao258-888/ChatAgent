package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;

/** Complete preparation outcome: direct terminal reply or one v2 runtime contract. */
public record TurnPreparationResult(
        String directReply,
        TurnExecutionContract executionContract,
        String failureCode
) {
    public boolean isDirectReply() {
        return directReply != null && !directReply.isBlank();
    }

    public static TurnPreparationResult dispatch(TurnExecutionContract contract) {
        return new TurnPreparationResult(null, contract, null);
    }

    public static TurnPreparationResult direct(String reply) {
        return new TurnPreparationResult(reply, null, null);
    }

    public static TurnPreparationResult failure(String code, String reply) {
        return new TurnPreparationResult(reply, null, code);
    }
}
