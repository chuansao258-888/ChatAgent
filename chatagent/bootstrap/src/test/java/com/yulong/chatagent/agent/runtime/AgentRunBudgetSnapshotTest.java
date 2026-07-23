package com.yulong.chatagent.agent.runtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRunBudgetSnapshotTest {

    @Test
    void shouldRestoreCountersIdentityAndUnlimitedDeadline() {
        AgentRunBudget original = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 3, 4, 5, 0), System.nanoTime());
        assertThat(original.consumeToolProposal()).isTrue();
        assertThat(original.consumeActualDispatch()).isTrue();
        assertThat(original.consumeLlmDecision()).isTrue();

        AgentRunBudget restored = AgentRunBudget.restore(
                original.snapshot("proposal-1"), System.nanoTime());

        assertThat(restored.getToolProposalsConsumed()).isEqualTo(1);
        assertThat(restored.getActualDispatchesConsumed()).isEqualTo(1);
        assertThat(restored.getLlmDecisionsConsumed()).isEqualTo(1);
        assertThat(restored.getMaxElapsedMs()).isEqualTo(Long.MAX_VALUE);
        assertThat(restored.recordProposalFingerprint("proposal-1")).isFalse();
    }
}
