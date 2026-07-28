package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.yulong.chatagent.agent.runtime.AgentRunBudget;
import com.yulong.chatagent.agent.runtime.AgentRunPolicy;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.TurnTaskCursor;
import com.yulong.chatagent.agent.runtime.contract.ContractTestSupport;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PendingApprovalContinuationTest {

    @Test
    void shouldValidateSameTaskPlanAndRestoreBudgetIdentity() throws Exception {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ConversationTurnPreparationService service = new ConversationTurnPreparationService(
                null, null, null, null, null, null, null, null, null,
                null, null, null, new AgentRunPolicyProperties(),
                new WebSearchProperties(), mapper, new IntentStructuralDiagnostics());
        TurnExecutionContract continuation = ContractTestSupport.contract("approved action");
        AgentRunBudget budget = new AgentRunBudget(
                new AgentRunPolicy(4, 2, 3, 4, 5, 60_000), System.nanoTime());
        budget.consumeToolProposal();
        String identity = "sendMail:hash";
        budget.recordProposalFingerprint(identity);
        var snapshot = budget.snapshot(identity);
        var cursorSnapshot = new TurnTaskCursor(
                continuation.taskPlan(), budget).snapshot();
        PendingToolApproval pending = new PendingToolApproval(
                PendingToolApproval.VERSION, "session", "turn", "task-1", 0,
                "approval-1", "sendMail", "{}", "argument-hash", "descriptor-hash",
                "policy-v2", TurnExecutionContract.VERSION, "safe preview",
                Instant.now(), Instant.now().plusSeconds(60), false,
                continuation, service.planHash(continuation), snapshot, cursorSnapshot);

        PendingToolApproval roundTripped = mapper.readValue(
                mapper.writeValueAsBytes(pending), PendingToolApproval.class);
        assertThat(service.validApproval(roundTripped)).isTrue();
        TurnExecutionContract approved = service.approvedContract(roundTripped);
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
                "wrong-plan-hash", snapshot, cursorSnapshot);
        assertThat(service.validApproval(tampered)).isFalse();

        PendingToolApproval missingCursor = new PendingToolApproval(
                pending.version(), pending.sessionId(), pending.originatingTurnId(),
                pending.taskId(), pending.taskIndex(), pending.approvalId(), pending.toolName(),
                pending.canonicalArguments(), pending.argumentHash(), pending.descriptorHash(),
                pending.policyVersion(), pending.contractVersion(), pending.safePreview(),
                pending.createdAt(), pending.expiresAt(), false, continuation,
                pending.planHash(), snapshot, null);
        assertThat(service.validApproval(missingCursor)).isFalse();
        assertThat(service.validApproval(pending, "different-session")).isFalse();
    }

    @Test
    void planningBudgetShouldUseConfiguredWebDispatchCap() throws Exception {
        WebSearchProperties web = new WebSearchProperties();
        web.setMaxCallsPerRun(1);
        ConversationTurnPreparationService service = new ConversationTurnPreparationService(
                null, null, null, null, null, null, null, null, null,
                null, null, null, new AgentRunPolicyProperties(), web,
                new ObjectMapper(), new IntentStructuralDiagnostics());
        TurnTask task = new TurnTask(
                "T1", "web", TaskOperation.QA, TaskExecutionKind.ANSWER, null,
                List.of(
                        new EvidenceRequest("E1", EvidenceSource.WEB, "one", null,
                                EvidenceRequestStatus.PENDING, null),
                        new EvidenceRequest("E2", EvidenceSource.WEB, "two", null,
                                EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
        var method = ConversationTurnPreparationService.class
                .getDeclaredMethod("overBudget", TurnTaskPlan.class);
        method.setAccessible(true);

        assertThat((boolean) method.invoke(
                service, new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task))))
                .isTrue();
    }
}
