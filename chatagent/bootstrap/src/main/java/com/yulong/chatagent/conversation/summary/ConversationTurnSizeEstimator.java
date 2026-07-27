package com.yulong.chatagent.conversation.summary;

import com.yulong.chatagent.support.text.TextBudgetEstimator;

import java.util.List;

/**
 * Conversation-turn size estimate for compaction policy decisions.
 *
 * <p>This owns only the conversation-shaped part: how a list of atomic turns maps onto text.
 * The character heuristic itself belongs to {@link TextBudgetEstimator}, and every caller that
 * needs the primitive calls that class directly instead of routing through here.</p>
 */
public final class ConversationTurnSizeEstimator {

    private ConversationTurnSizeEstimator() {
    }

    public static int estimateTurns(List<AtomicConversationTurn> turns) {
        if (turns == null || turns.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (AtomicConversationTurn turn : turns) {
            if (turn.userMessages() != null) {
                for (String message : turn.userMessages()) {
                    total += TextBudgetEstimator.estimateUnits(message);
                }
            }
            total += TextBudgetEstimator.estimateUnits(turn.assistantConclusion());
        }
        return total;
    }
}
