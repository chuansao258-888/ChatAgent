package com.yulong.chatagent.conversation.summary;

import com.yulong.chatagent.support.text.TextBudgetEstimator;

import java.util.List;

/**
 * Turn-level token estimate for compaction policy decisions.
 *
 * <p>The character heuristic itself lives in {@link TextBudgetEstimator} so that intent
 * route budgeting uses the same rule instead of a second copy.</p>
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int estimateTokens(String text) {
        return TextBudgetEstimator.estimateUnits(text);
    }

    public static int estimateTurns(List<AtomicConversationTurn> turns) {
        if (turns == null || turns.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (AtomicConversationTurn turn : turns) {
            if (turn.userMessages() != null) {
                for (String message : turn.userMessages()) {
                    total += estimateTokens(message);
                }
            }
            total += estimateTokens(turn.assistantConclusion());
        }
        return total;
    }
}
