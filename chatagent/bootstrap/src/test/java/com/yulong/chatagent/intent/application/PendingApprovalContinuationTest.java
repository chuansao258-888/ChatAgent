package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.yulong.chatagent.agent.runtime.AgentRunBudget;
import com.yulong.chatagent.agent.runtime.AgentRunPolicy;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PendingApprovalContinuationTest {

    @Test
    void shouldValidateSameTaskPlanAndRestoreBudgetIdentity() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ConversationTurnPreparationService service = new ConversationTurnPreparationService(
                null, null, null, null, null, null, null, null, null,
                new IntentPolicyProperties(), new AgentRunPolicyProperties(), mapper);
        TurnExecutionContract continuation = ContractTestSupport.contract("approved action");
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 3, 4, 5, 60_000), System.nanoTime());
        budget.consumeToolProposal();
        String identity = "sendMail:hash";
        budget.recordProposalFingerprint(identity);
        var snapshot = budget.snapshot(identity);
        PendingToolApproval pending = new PendingToolApproval(
                PendingToolApproval.VERSION, "session", "turn", "task-1", 0,
                "approval-1", "sendMail", "{}", "argument-hash", "descriptor-hash",
                "policy-v2", TurnExecutionContract.VERSION, "safe preview",
                Instant.now(), Instant.now().plusSeconds(60), false,
                continuation, service.planHash(continuation), snapshot, List.of());

        assertThat(service.validApproval(pending)).isTrue();
        TurnExecutionContract approved = service.approvedContract(pending);
        assertThat(approved.tools().approvedTaskId()).isEqualTo("task-1");
        assertThat(approved.tools().approvedTaskIndex()).isZero();
        AgentRunBudget restored = AgentRunBudget.restore(
                approved.tools().budgetSnapshot(), System.nanoTime());
        assertThat(restored.getToolProposalsConsumed()).isEqualTo(1);
        assertThat(restored.recordProposalFingerprint(identity)).isFalse();

        PendingToolApproval tampered = new PendingToolApproval(
                pending.version(), pending.sessionId(), pending.originatingTurnId(),
                pending.taskId(), pending.taskIndex(), pending.approvalId(), pending.toolName(),
                pending.canonicalArguments(), pending.argumentHash(), pending.descriptorHash(),
                pending.policyVersion(), pending.contractVersion(), pending.safePreview(),
                pending.createdAt(), pending.expiresAt(), false, continuation,
                "wrong-plan-hash", snapshot, List.of());
        assertThat(service.validApproval(tampered)).isFalse();
    }
}
