package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.AgentToolExecutionEngine;
import com.yulong.chatagent.agent.RetrievalToolCallPlanner;
import com.yulong.chatagent.agent.ToolCallOutcome;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression coverage for the PHASE-02 ANSWER evidence reducer. The ANSWER branch
 * must derive a distinct {@link EvidenceRequestStatus} per planned evidence request
 * by correlating each deterministic planned tool response with its route key, instead
 * of collapsing a whole batch into one aggregate outcome (acceptance SRMW-AC-014,
 * plan §5.5 per-request reduction table).
 *
 * <p>The reducer seam under test is {@code ReactRuntimeEngine.retrievalStatusForRequest},
 * which is the single place where a batched tool outcome is split back into per-request
 * terminal states. It must distinguish a hit response from a no-evidence response even
 * when both share one batched {@link AgentToolExecutionEngine.ExecutionOutcome}.</p>
 */
class ReactRuntimeEngineTest {

    @Test
    void shouldMapPerRequestEvidenceStatusInAnswerBranch() throws Exception {
        String turnId = "turn-1";
        EvidenceRequest hitRequest = new EvidenceRequest(
                "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "kb query", null,
                EvidenceRequestStatus.PENDING, null);
        EvidenceRequest emptyRequest = new EvidenceRequest(
                "T1:E2", EvidenceSource.SESSION_FILE, "session query", null,
                EvidenceRequestStatus.PENDING, null);

        String hitCallId = RetrievalToolCallPlanner.deterministicId(turnId, hitRequest.evidenceRequestId());
        String emptyCallId = RetrievalToolCallPlanner.deterministicId(turnId, emptyRequest.evidenceRequestId());

        // One batched outcome whose two responses carry distinct per-request observations.
        // The reducer must correlate each response back to its evidenceRequestId via the
        // deterministic planned tool-call id, not collapse both into a single status.
        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        hitCallId, "SessionFileSearchTool", "Found 3 relevant facts in the knowledge base"),
                new ToolResponseMessage.ToolResponse(
                        emptyCallId, "SessionFileSearchTool", "No evidence found in session files")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome = outcome(
                response, AgentToolExecutionEngine.ExecutionStatus.SUCCESS);

        EvidenceRequestStatus hitStatus = invokeReducer(outcome, turnId, hitRequest);
        EvidenceRequestStatus emptyStatus = invokeReducer(outcome, turnId, emptyRequest);

        assertThat(hitStatus).isEqualTo(EvidenceRequestStatus.SUCCESS);
        assertThat(emptyStatus).isEqualTo(EvidenceRequestStatus.NO_EVIDENCE);
    }

    @Test
    void shouldFailRequestWhenNoMatchingResponseExists() throws Exception {
        // A request whose deterministic id has no matching response is a protocol failure.
        // It must not inherit a sibling response's empty/success semantics.
        String turnId = "turn-1";
        EvidenceRequest orphanRequest = new EvidenceRequest(
                "T1:E9", EvidenceSource.KNOWLEDGE_BASE, "orphan", null,
                EvidenceRequestStatus.PENDING, null);

        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        "unrelated-call-id", "SessionFileSearchTool", "No evidence anywhere")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome = outcome(
                response, AgentToolExecutionEngine.ExecutionStatus.SUCCESS);

        EvidenceRequestStatus status = invokeReducer(outcome, turnId, orphanRequest);
        assertThat(status).isEqualTo(EvidenceRequestStatus.FAILED);
    }

    @Test
    void shouldFailMissingWebResponseWithoutInheritingKbSuccess() throws Exception {
        // Disabled Web is terminalled earlier as DISABLED. This reducer case covers a
        // protocol-incomplete enabled batch: the planned Web response is missing and must
        // not inherit a sibling KB hit (SRMW-AC-014).
        String turnId = "turn-1";
        EvidenceRequest webRequest = new EvidenceRequest(
                "T1:W1", EvidenceSource.WEB, "external rules", null,
                EvidenceRequestStatus.PENDING, null);
        EvidenceRequest kbRequest = new EvidenceRequest(
                "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                EvidenceRequestStatus.PENDING, null);
        String kbCallId = RetrievalToolCallPlanner.deterministicId(turnId, "T1:E1");

        // Only the KB response exists; the planned Web response is absent.
        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        kbCallId, "SessionFileSearchTool", "Found 3 relevant facts in the knowledge base")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome = outcome(
                response, AgentToolExecutionEngine.ExecutionStatus.SUCCESS);

        assertThat(invokeReducer(outcome, turnId, webRequest))
                .isEqualTo(EvidenceRequestStatus.FAILED);
        // The KB request is unaffected and resolves SUCCESS via its own matched response.
        assertThat(invokeReducer(outcome, turnId, kbRequest))
                .isEqualTo(EvidenceRequestStatus.SUCCESS);
    }

    @Test
    void shouldPreserveClassifierDistinctionBetweenWebErrorAndLowercaseKbContent() throws Exception {
        // This focused reducer test mirrors the public-runtime coordinator regression:
        // exact "Error:" is a typed failure, while lowercase "error:" remains legal
        // evidence content. No source-specific runtime classifier is introduced.
        String turnId = "turn-1";
        EvidenceRequest webRequest = new EvidenceRequest(
                "T1:W1", EvidenceSource.WEB, "external", null,
                EvidenceRequestStatus.PENDING, null);
        EvidenceRequest kbRequest = new EvidenceRequest(
                "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                EvidenceRequestStatus.PENDING, null);
        String webCallId = RetrievalToolCallPlanner.deterministicId(turnId, "T1:W1");
        String kbCallId = RetrievalToolCallPlanner.deterministicId(turnId, "T1:E1");

        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        webCallId, "webSearch", "Error: web search is temporarily unavailable."),
                new ToolResponseMessage.ToolResponse(
                        kbCallId, "SessionFileSearchTool", "error: something unexpected")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome = new AgentToolExecutionEngine.ExecutionOutcome(
                false,
                AgentToolExecutionEngine.ExecutionStatus.FAILURE,
                "TOOL_RETRYABLE_FAILURE",
                response,
                List.of(
                        ToolCallOutcome.classify(response.getResponses().get(0)),
                        ToolCallOutcome.classify(response.getResponses().get(1))));

        assertThat(invokeReducer(outcome, turnId, webRequest))
                .isEqualTo(EvidenceRequestStatus.FAILED);
        assertThat(invokeReducer(outcome, turnId, kbRequest))
                .isEqualTo(EvidenceRequestStatus.SUCCESS);
    }

    @Test
    void shouldPersistRequestLocalReasonsAcrossMixedBatchSnapshotRoundTrip() throws Exception {
        String turnId = "turn-mixed";
        List<EvidenceRequest> requests = List.of(
                request("T1:E1"),
                request("T1:E2"),
                request("T1:E3"));
        List<String> callIds = requests.stream()
                .map(request -> RetrievalToolCallPlanner.deterministicId(
                        turnId, request.evidenceRequestId()))
                .toList();
        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        callIds.get(0), "SessionFileSearchTool", "Found relevant evidence"),
                new ToolResponseMessage.ToolResponse(
                        callIds.get(1), "SessionFileSearchTool", "Error: dependency unavailable"),
                new ToolResponseMessage.ToolResponse(
                        callIds.get(2), "webSearch", "WEB_DISPATCH_BUDGET_EXHAUSTED")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome =
                new AgentToolExecutionEngine.ExecutionOutcome(
                        false,
                        AgentToolExecutionEngine.ExecutionStatus.BUDGET_EXHAUSTED,
                        "TOOL_RETRYABLE_FAILURE",
                        response,
                        List.of(
                                new ToolCallOutcome(callIds.get(0), ToolCallOutcome.Code.SUCCESS, null),
                                new ToolCallOutcome(
                                        callIds.get(1),
                                        ToolCallOutcome.Code.CALLBACK_FAILURE,
                                        "TOOL_RETRYABLE_FAILURE"),
                                new ToolCallOutcome(
                                        callIds.get(2),
                                        ToolCallOutcome.Code.BUDGET_EXHAUSTED,
                                        "WEB_DISPATCH_BUDGET_EXHAUSTED")));

        TurnTaskPlan plan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(
                new TurnTask(
                        "T1", "retrieve", TaskOperation.QA, TaskExecutionKind.ANSWER,
                        null, requests, TaskToolPolicy.none(), List.of()),
                new TurnTask(
                        "T2", "approve", TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION,
                        null, List.of(), new TaskToolPolicy(List.of("MailTool"), null), List.of())));
        TurnTaskCursor cursor = new TurnTaskCursor(
                plan, new AgentRunBudget(new AgentRunPolicy(4, 4), System.nanoTime()));

        for (EvidenceRequest request : requests) {
            ReductionView reduction = invokeReduction(outcome, turnId, request);
            cursor.recordEvidence(
                    request.evidenceRequestId(),
                    reduction.status(),
                    reduction.safeReasonCode());
        }
        TurnTaskCursor restored = new TurnTaskCursor(
                plan,
                new AgentRunBudget(new AgentRunPolicy(4, 4), System.nanoTime()),
                cursor.snapshot());

        assertThat(restored.evidenceStatus("T1:E1")).isEqualTo(EvidenceRequestStatus.SUCCESS);
        assertThat(restored.evidenceReason("T1:E1")).isNull();
        assertThat(restored.evidenceStatus("T1:E2")).isEqualTo(EvidenceRequestStatus.FAILED);
        assertThat(restored.evidenceReason("T1:E2")).isEqualTo("TOOL_RETRYABLE_FAILURE");
        assertThat(restored.evidenceStatus("T1:E3"))
                .isEqualTo(EvidenceRequestStatus.BUDGET_EXHAUSTED);
        assertThat(restored.evidenceReason("T1:E3"))
                .isEqualTo("WEB_DISPATCH_BUDGET_EXHAUSTED");
    }

    private static EvidenceRequestStatus invokeReducer(
            AgentToolExecutionEngine.ExecutionOutcome outcome,
            String turnId,
            EvidenceRequest request) throws Exception {
        // Build a minimal engine instance only to reach the private reducer seam.
        // The reducer is pure with respect to (outcome, turnId, request); no runtime
        // state is exercised, so a null-context construct is unnecessary.
        ReactRuntimeEngine engine = createBareEngine();
        Method method = ReactRuntimeEngine.class.getDeclaredMethod(
                "retrievalStatusForRequest",
                AgentToolExecutionEngine.ExecutionOutcome.class,
                String.class,
                EvidenceRequest.class);
        method.setAccessible(true);
        return (EvidenceRequestStatus) method.invoke(engine, outcome, turnId, request);
    }

    private static ReductionView invokeReduction(
            AgentToolExecutionEngine.ExecutionOutcome outcome,
            String turnId,
            EvidenceRequest request) throws Exception {
        ReactRuntimeEngine engine = createBareEngine();
        Method method = ReactRuntimeEngine.class.getDeclaredMethod(
                "retrievalOutcomeForRequest",
                AgentToolExecutionEngine.ExecutionOutcome.class,
                String.class,
                EvidenceRequest.class);
        method.setAccessible(true);
        Object reduction = method.invoke(engine, outcome, turnId, request);
        Method status = reduction.getClass().getDeclaredMethod("status");
        Method reason = reduction.getClass().getDeclaredMethod("safeReasonCode");
        status.setAccessible(true);
        reason.setAccessible(true);
        return new ReductionView(
                (EvidenceRequestStatus) status.invoke(reduction),
                (String) reason.invoke(reduction));
    }

    private static EvidenceRequest request(String id) {
        return new EvidenceRequest(
                id,
                EvidenceSource.KNOWLEDGE_BASE,
                "query-" + id,
                null,
                EvidenceRequestStatus.PENDING,
                null);
    }

    private record ReductionView(
            EvidenceRequestStatus status,
            String safeReasonCode
    ) {
    }

    private static AgentToolExecutionEngine.ExecutionOutcome outcome(
            ToolResponseMessage response,
            AgentToolExecutionEngine.ExecutionStatus status) {
        List<ToolCallOutcome> outcomes = response.getResponses().stream()
                .map(ToolCallOutcome::classify)
                .toList();
        return new AgentToolExecutionEngine.ExecutionOutcome(
                false,
                status,
                outcomes.stream()
                        .map(ToolCallOutcome::safeReasonCode)
                        .filter(java.util.Objects::nonNull)
                        .findFirst()
                        .orElse(null),
                response,
                outcomes);
    }

    private static ReactRuntimeEngine createBareEngine() {
        // The reducer is pure with respect to (outcome, turnId, request) and does not read
        // any instance state. A minimal real engine is constructed so the private seam is
        // reachable; executeCurrentTask/run() are never invoked by these cases.
        com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract contract =
                new com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder()
                        .build(new com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan(
                                com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan.VERSION,
                                java.util.List.of(new com.yulong.chatagent.agent.runtime.contract.TurnTask(
                                        "T1", "placeholder", null, null, null,
                                        java.util.List.of(), null, java.util.List.of()))));
        AgentRunContext context = new AgentRunContext(
                "agent", "assistant", "session", "turn-1", "system",
                new com.yulong.chatagent.agent.prompt.PromptLoader(new org.springframework.core.io.DefaultResourceLoader()),
                org.mockito.Mockito.mock(com.yulong.chatagent.chat.routing.LLMService.class),
                org.mockito.Mockito.mock(org.springframework.ai.chat.memory.ChatMemory.class),
                org.springframework.ai.model.tool.DefaultToolCallingChatOptions.builder()
                        .internalToolExecutionEnabled(false).build(),
                java.util.List.of(),
                "", "",
                org.mockito.Mockito.mock(com.yulong.chatagent.agent.AgentMessageBridge.class),
                new AgentRunPolicy(1, 1),
                contract);
        return new ReactRuntimeEngine(context);
    }
}
