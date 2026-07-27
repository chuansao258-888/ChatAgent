package com.yulong.chatagent.conversation.summary;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationTurnSizeEstimatorTest {

    @Test
    void shouldEstimateTurns() {
        AtomicConversationTurn turn = new AtomicConversationTurn(
                "t-1", 1L, 3L,
                List.of("hello", "你好world"),
                "response"
        );
        // "hello"=5, "你好world"=2*2+5=9, "response"=8 → total=22
        assertThat(ConversationTurnSizeEstimator.estimateTurns(List.of(turn))).isEqualTo(22);
    }

    @Test
    void shouldReturnZeroForEmptyTurnList() {
        assertThat(ConversationTurnSizeEstimator.estimateTurns(List.of())).isZero();
    }

    @Test
    void shouldReturnZeroForNullTurnList() {
        assertThat(ConversationTurnSizeEstimator.estimateTurns(null)).isZero();
    }

    @Test
    void shouldHandleTurnWithNullUserMessages() {
        AtomicConversationTurn turn = new AtomicConversationTurn(
                "t-1", 1L, 2L, null, "ok"
        );
        assertThat(ConversationTurnSizeEstimator.estimateTurns(List.of(turn))).isEqualTo(2);
    }
}
