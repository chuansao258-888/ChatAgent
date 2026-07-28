package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.support.dto.ChatMessageDTO;

import java.util.List;

/** Immutable, sanitized turn-preparation input assembled by the conversation owner. */
public record TurnPreparationContext(
        String agentId,
        String sessionId,
        String userId,
        String userInput,
        List<RecentVisibleTurn> recentVisibleTurns,
        boolean contextAvailable,
        boolean contextTruncated,
        String sessionAssetSummary,
        ChatMessageDTO.MetaData userMessageMetadata
) {
    public TurnPreparationContext {
        userInput = userInput == null ? "" : userInput;
        recentVisibleTurns = recentVisibleTurns == null ? List.of() : List.copyOf(recentVisibleTurns);
    }

    /** Compatibility constructor for callers that have no typed reply metadata. */
    public TurnPreparationContext(String agentId,
                                  String sessionId,
                                  String userId,
                                  String userInput,
                                  List<RecentVisibleTurn> recentVisibleTurns,
                                  boolean contextAvailable,
                                  boolean contextTruncated,
                                  String sessionAssetSummary) {
        this(agentId, sessionId, userId, userInput, recentVisibleTurns, contextAvailable,
                contextTruncated, sessionAssetSummary, null);
    }
}
