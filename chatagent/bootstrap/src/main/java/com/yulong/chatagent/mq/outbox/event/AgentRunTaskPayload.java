package com.yulong.chatagent.mq.outbox.event;

import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.conversation.event.ChatEvent;

/** Breaking v2 MQ envelope. No v1 execution authority is retained. */
public record AgentRunTaskPayload(
        int schemaVersion,
        String agentId,
        String sessionId,
        String turnId,
        Long turnSeq,
        String chatMessageId,
        String userInput,
        int recentHistorySize,
        String userId,
        boolean forceRollback,
        TurnExecutionContract executionContract
) {
    public static final int SCHEMA_VERSION = 2;

    public static AgentRunTaskPayload fromChatEvent(ChatEvent event) {
        return new AgentRunTaskPayload(
                SCHEMA_VERSION,
                event.getAgentId(),
                event.getSessionId(),
                event.getTurnId(),
                event.getTurnSeq(),
                event.getChatMessageId(),
                event.getUserInput(),
                event.getRecentHistorySize(),
                event.getUserId() == null ? "" : event.getUserId(),
                false,
                event.getExecutionContract());
    }

    public AgentRunTaskPayload withForceRollback(boolean forceRollback) {
        return new AgentRunTaskPayload(
                schemaVersion, agentId, sessionId, turnId, turnSeq, chatMessageId,
                userInput, recentHistorySize, userId, forceRollback, executionContract);
    }

    public ChatEvent toChatEvent() {
        return new ChatEvent(
                agentId, sessionId, turnId, turnSeq, chatMessageId, userInput,
                recentHistorySize, userId, executionContract);
    }
}
