package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.AgentToolExecutionEngine;
import com.yulong.chatagent.agent.RetrievalToolCallPlanner;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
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
        AgentToolExecutionEngine.ExecutionOutcome outcome = new AgentToolExecutionEngine.ExecutionOutcome(
                false, false, false, null, response);

        EvidenceRequestStatus hitStatus = invokeReducer(outcome, turnId, hitRequest);
        EvidenceRequestStatus emptyStatus = invokeReducer(outcome, turnId, emptyRequest);

        assertThat(hitStatus).isEqualTo(EvidenceRequestStatus.SUCCESS);
        assertThat(emptyStatus).isEqualTo(EvidenceRequestStatus.NO_EVIDENCE);
    }

    @Test
    void shouldFallbackToAggregateStatusWhenNoMatchingResponse() throws Exception {
        // A request whose deterministic id has no matching response must still resolve to a
        // terminal status via the aggregate path rather than throwing or silently succeeding.
        String turnId = "turn-1";
        EvidenceRequest orphanRequest = new EvidenceRequest(
                "T1:E9", EvidenceSource.KNOWLEDGE_BASE, "orphan", null,
                EvidenceRequestStatus.PENDING, null);

        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        "unrelated-call-id", "SessionFileSearchTool", "No evidence anywhere")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome = new AgentToolExecutionEngine.ExecutionOutcome(
                false, false, false, null, response);

        EvidenceRequestStatus status = invokeReducer(outcome, turnId, orphanRequest);
        // Aggregate path sees the "no evidence" phrase and returns NO_EVIDENCE.
        assertThat(status).isEqualTo(EvidenceRequestStatus.NO_EVIDENCE);
    }

    @Test
    void shouldTerminalDisabledWebRequestAsFailedWithoutInheritingKbSuccess() throws Exception {
        // F-1: in a mixed KB+WEB run with Web search disabled, the webSearch tool is absent,
        // so the WEB request has no matching response. It must terminal as FAILED rather than
        // fall through to the aggregate path, which would inspect the KB hit response and
        // mislabel the disabled Web request as SUCCESS (SRMW-AC-014).
        String turnId = "turn-1";
        EvidenceRequest webRequest = new EvidenceRequest(
                "T1:W1", EvidenceSource.WEB, "external rules", null,
                EvidenceRequestStatus.PENDING, null);
        EvidenceRequest kbRequest = new EvidenceRequest(
                "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "policy", null,
                EvidenceRequestStatus.PENDING, null);
        String kbCallId = RetrievalToolCallPlanner.deterministicId(turnId, "T1:E1");

        // Only the KB response exists; the Web response is absent (tool disabled).
        ToolResponseMessage response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(
                        kbCallId, "SessionFileSearchTool", "Found 3 relevant facts in the knowledge base")
        )).build();
        AgentToolExecutionEngine.ExecutionOutcome outcome = new AgentToolExecutionEngine.ExecutionOutcome(
                false, false, false, null, response);

        assertThat(invokeReducer(outcome, turnId, webRequest))
                .isEqualTo(EvidenceRequestStatus.FAILED);
        // The KB request is unaffected and resolves SUCCESS via its own matched response.
        assertThat(invokeReducer(outcome, turnId, kbRequest))
                .isEqualTo(EvidenceRequestStatus.SUCCESS);
    }

    @Test
    void shouldMapWebErrorResponseToFailedButKeepKbErrorPrefixUnchanged() throws Exception {
        // F-2: the "error:" FAILED mapping is Web-only. A Web "Error: ..." resolves FAILED,
        // while a KB/session-file response that happens to start with "error:" keeps the
        // established aggregate-only semantics (NO_EVIDENCE/SUCCESS) — it must NOT be
        // reclassified as FAILED by the per-request Web branch.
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
                false, false, false, null, response);

        assertThat(invokeReducer(outcome, turnId, webRequest))
                .isEqualTo(EvidenceRequestStatus.FAILED);
        // KB matched response keeps pre-PHASE-03 semantics: no "no evidence" phrase → SUCCESS.
        assertThat(invokeReducer(outcome, turnId, kbRequest))
                .isEqualTo(EvidenceRequestStatus.SUCCESS);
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
