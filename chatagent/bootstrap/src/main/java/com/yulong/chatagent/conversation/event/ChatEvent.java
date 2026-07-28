package com.yulong.chatagent.conversation.event;

import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import lombok.Data;

/** Minimal v2 turn snapshot shared by local and MQ dispatch. */
@Data
public class ChatEvent {

    private String agentId;
    private String sessionId;
    private String turnId;
    private Long turnSeq;
    private String chatMessageId;
    private String userInput;
    private int recentHistorySize;
    private String userId;
    private TurnExecutionContract executionContract;
    /** Outbox-only stable identity; omitted from the v2 MQ payload. */
    private String dispatchIdempotencyKey;

    public ChatEvent(String agentId,
                     String sessionId,
                     String turnId,
                     Long turnSeq,
                     String chatMessageId,
                     String userInput,
                     int recentHistorySize,
                     String userId,
                     TurnExecutionContract executionContract) {
        this.agentId = agentId;
        this.sessionId = sessionId;
        this.turnId = turnId;
        this.turnSeq = turnSeq;
        this.chatMessageId = chatMessageId;
        this.userInput = userInput;
        this.recentHistorySize = recentHistorySize;
        this.userId = userId;
        this.executionContract = executionContract;
    }

    public ChatEvent(String agentId,
                     String sessionId,
                     String turnId,
                     Long turnSeq,
                     String chatMessageId,
                     String userInput,
                     int recentHistorySize,
                     String userId,
                     TurnExecutionContract executionContract,
                     String dispatchIdempotencyKey) {
        this(agentId, sessionId, turnId, turnSeq, chatMessageId, userInput,
                recentHistorySize, userId, executionContract);
        this.dispatchIdempotencyKey = dispatchIdempotencyKey;
    }
}
