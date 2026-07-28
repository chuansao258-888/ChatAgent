package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.support.dto.ChatMessageDTO;

/** Complete preparation outcome: direct terminal reply or one v2 runtime contract. */
public record TurnPreparationResult(
        String directReply,
        TurnExecutionContract executionContract,
        String failureCode,
        ChatMessageDTO.MetaData directReplyMetadata,
        ChatMessageDTO.MetaData userReplyMetadata,
        String resolvedClarificationId,
        String dispatchIdempotencyKey,
        String effectiveRequest
) {
    public boolean isDirectReply() {
        return directReply != null && !directReply.isBlank();
    }

    public static TurnPreparationResult dispatch(TurnExecutionContract contract) {
        return new TurnPreparationResult(null, contract, null, null, null, null, null,
                contract.effectiveRequest());
    }

    public static TurnPreparationResult dispatch(TurnExecutionContract contract,
                                                 String resolvedClarificationId,
                                                 String dispatchIdempotencyKey) {
        return new TurnPreparationResult(
                null, contract, null, null, null, resolvedClarificationId, dispatchIdempotencyKey,
                contract.effectiveRequest());
    }

    public static TurnPreparationResult direct(String reply) {
        return new TurnPreparationResult(reply, null, null, null, null, null, null, null);
    }

    public static TurnPreparationResult direct(String reply, String effectiveRequest) {
        return new TurnPreparationResult(reply, null, null, null, null, null, null, effectiveRequest);
    }

    public static TurnPreparationResult direct(String reply, ChatMessageDTO.MetaData metadata) {
        return new TurnPreparationResult(reply, null, null, metadata, null, null, null, null);
    }

    public static TurnPreparationResult failure(String code, String reply) {
        return new TurnPreparationResult(reply, null, code, null, null, null, null, null);
    }

    public TurnPreparationResult withUserReplyMetadata(ChatMessageDTO.MetaData metadata) {
        return new TurnPreparationResult(directReply, executionContract, failureCode,
                directReplyMetadata, metadata, resolvedClarificationId, dispatchIdempotencyKey,
                effectiveRequest);
    }

    public TurnPreparationResult withResolvedClarification(String clarificationId) {
        return new TurnPreparationResult(directReply, executionContract, failureCode,
                directReplyMetadata, userReplyMetadata, clarificationId, dispatchIdempotencyKey,
                effectiveRequest);
    }
}
