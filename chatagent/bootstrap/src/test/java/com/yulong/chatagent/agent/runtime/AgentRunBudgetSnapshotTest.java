package com.yulong.chatagent.agent.runtime;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRunBudgetSnapshotTest {

    @Test
    void shouldRestoreCountersIdentityAndUnlimitedDeadline() {
        AgentRunBudget original = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 3, 4, 5, 0), 2, System.nanoTime());
        assertThat(original.consumeToolProposal()).isTrue();
        assertThat(original.consumeActualDispatch(true)).isTrue();
        assertThat(original.consumeLlmDecision()).isTrue();

        AgentRunBudget restored = AgentRunBudget.restore(
                original.snapshot("proposal-1"), System.nanoTime());

        assertThat(restored.getToolProposalsConsumed()).isEqualTo(1);
        assertThat(restored.getActualDispatchesConsumed()).isEqualTo(1);
        assertThat(restored.getWebDispatchesConsumed()).isEqualTo(1);
        assertThat(restored.getMaxWebDispatches()).isEqualTo(2);
        assertThat(restored.getLlmDecisionsConsumed()).isEqualTo(1);
        assertThat(restored.getMaxElapsedMs()).isEqualTo(Long.MAX_VALUE);
        assertThat(restored.recordProposalFingerprint("proposal-1")).isFalse();
        assertThat(restored.consumeActualDispatch(true)).isTrue();
        assertThat(restored.consumeActualDispatch(true)).isFalse();
        assertThat(restored.consumeActualDispatch(false)).isTrue();
    }

    @Test
    void expiredAbsoluteDeadlineImmediatelyRejectsEveryConsumptionPath() {
        Instant now = Instant.parse("2026-07-26T00:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);

        for (Instant expiresAt : new Instant[]{now.minusSeconds(1), now}) {
            AgentRunBudget restored = AgentRunBudget.restore(
                    snapshot(expiresAt), System.nanoTime(), clock);

            assertThat(restored.consumeToolProposal()).isFalse();
            assertThat(restored.consumeActualDispatch(false)).isFalse();
            assertThat(restored.consumeActualDispatch(true)).isFalse();
            assertThat(restored.consumeLlmDecision()).isFalse();
            assertThat(restored.getToolProposalsConsumed()).isZero();
            assertThat(restored.getActualDispatchesConsumed()).isZero();
            assertThat(restored.getWebDispatchesConsumed()).isZero();
            assertThat(restored.getLlmDecisionsConsumed()).isZero();
            assertThat(restored.exhaustedCounter())
                    .isEqualTo("ELAPSED_DEADLINE_EXHAUSTED");
        }
    }

    @Test
    void futureAbsoluteDeadlineRemainsConsumableAndIsNotExtendedBySnapshot() {
        Instant now = Instant.parse("2026-07-26T00:00:00Z");
        Instant expiresAt = now.plusSeconds(30);
        AgentRunBudget restored = AgentRunBudget.restore(
                snapshot(expiresAt), System.nanoTime(), Clock.fixed(now, ZoneOffset.UTC));

        assertThat(restored.consumeToolProposal()).isTrue();
        assertThat(restored.consumeActualDispatch(true)).isTrue();
        assertThat(restored.consumeLlmDecision()).isTrue();
        assertThat(restored.snapshot("proposal-1").expiresAt()).isEqualTo(expiresAt);
    }

    private static AgentRunBudgetSnapshot snapshot(Instant expiresAt) {
        return new AgentRunBudgetSnapshot(
                AgentRunBudgetSnapshot.VERSION,
                4, 4, 4, 4,
                0, 0, 0, 0,
                "proposal-1",
                expiresAt);
    }
}
