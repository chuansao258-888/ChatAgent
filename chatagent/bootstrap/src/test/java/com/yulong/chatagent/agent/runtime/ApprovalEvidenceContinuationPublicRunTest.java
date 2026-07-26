package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.AgentMessageBridge;
import com.yulong.chatagent.agent.AgentRunException;
import com.yulong.chatagent.agent.AgentRunResult;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.runtime.contract.ApprovedToolProposal;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TaskOperation;
import com.yulong.chatagent.agent.runtime.contract.TaskToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.ToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.agent.tools.DeadlineMode;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.ToolApprovalChallenge;
import com.yulong.chatagent.agent.tools.ToolApprovalPort;
import com.yulong.chatagent.agent.tools.ToolEffectClass;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptor;
import com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort;
import com.yulong.chatagent.agent.tools.ToolArgumentCanonicalizer;
import com.yulong.chatagent.chat.routing.BufferedStreamingResponse;
import com.yulong.chatagent.chat.routing.LLMService;
import com.yulong.chatagent.rag.model.CitationMetadata;
import com.yulong.chatagent.rag.model.RagSourceType;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.time.LocalDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ApprovalEvidenceContinuationPublicRunTest {

    @Test
    void shouldExposeUnknownToolThroughPublicRunWithoutDispatch() {
        ToolCallback catalogAnchor = described(
                "catalogAnchor", "must-not-run", ToolEffectClass.READ_ONLY,
                new AtomicInteger());
        assertPublicToolFailure(
                "ghostTool", List.of(catalogAnchor),
                List.of(toolCall("unknown-1", "ghostTool", "{}")),
                null, new RecordingApproval(), "TOOL_UNKNOWN", 0);
    }

    @Test
    void shouldExposeSchemaFailureThroughPublicRunWithoutDispatch() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback callback = describedWithSchema(
                "strictTool", "unused", ToolEffectClass.READ_ONLY,
                DeadlineMode.ENFORCED,
                "{\"type\":\"object\",\"required\":[\"value\"],"
                        + "\"properties\":{\"value\":{\"type\":\"string\"}},"
                        + "\"additionalProperties\":false}",
                dispatches);

        assertPublicToolFailure(
                "strictTool", List.of(callback),
                List.of(toolCall("schema-1", "strictTool", "{}")),
                null, new RecordingApproval(), "TOOL_SCHEMA_INVALID", 0);
        assertThat(dispatches).hasValue(0);
    }

    @Test
    void shouldExposeUnsupportedDeadlineThroughPublicRunWithoutDispatch() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback callback = describedWithSchema(
                "deadlineTool", "unused", ToolEffectClass.READ_ONLY,
                DeadlineMode.UNSUPPORTED, "{}", dispatches);

        assertPublicToolFailure(
                "deadlineTool", List.of(callback),
                List.of(toolCall("deadline-1", "deadlineTool", "{}")),
                null, new RecordingApproval(), "TOOL_DEADLINE_UNSUPPORTED", 0);
        assertThat(dispatches).hasValue(0);
    }

    @Test
    void shouldExposeRepeatedCallThroughPublicRunAndDispatchOnlyOnce() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback callback = described(
                "readTool", "result", ToolEffectClass.READ_ONLY, dispatches);

        assertPublicToolFailure(
                "readTool", List.of(callback),
                List.of(
                        toolCall("repeat-1", "readTool", "{}"),
                        toolCall("repeat-2", "readTool", "{}")),
                null, new RecordingApproval(), "REPEATED_CALL_BLOCKED", 1);
        assertThat(dispatches).hasValue(1);
    }

    @Test
    void shouldExposeApprovalFailureThroughPublicRunWithoutDispatch() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback callback = described(
                "writeTool", "unused", ToolEffectClass.NON_IDEMPOTENT, dispatches);

        assertPublicToolFailure(
                "writeTool", List.of(callback),
                List.of(toolCall("approval-1", "writeTool", "{}")),
                null, new RecordingApproval(true), "CONFIRMATION_REJECTED", 0);
        assertThat(dispatches).hasValue(0);
    }

    @Test
    void shouldExposeDispatchBudgetExhaustionThroughPublicRunWithoutDispatch() {
        AtomicInteger dispatches = new AtomicInteger();
        ToolCallback callback = described(
                "budgetTool", "unused", ToolEffectClass.READ_ONLY, dispatches);
        AgentRunBudgetSnapshot exhaustedDispatch = new AgentRunBudgetSnapshot(
                AgentRunBudgetSnapshot.VERSION,
                4, 1, 3, 4,
                0, 1, 0, 0,
                null, Instant.MAX);

        assertPublicToolFailure(
                "budgetTool", List.of(callback),
                List.of(toolCall("budget-1", "budgetTool", "{}")),
                exhaustedDispatch, new RecordingApproval(),
                "TOOL_DISPATCH_BUDGET_EXHAUSTED", 0);
        assertThat(dispatches).hasValue(0);
    }

    @Test
    void shouldExposeExactDisabledMissingEmptyAndProviderFailureEvidenceStates() {
        TurnTaskCursorSnapshot.EvidenceState disabled = captureWebEvidenceState(null);
        TurnTaskCursorSnapshot.EvidenceState missing = captureWebEvidenceState(described(
                "webSearch", "Tool execution produced no paired response",
                ToolEffectClass.READ_ONLY, new AtomicInteger()));
        TurnTaskCursorSnapshot.EvidenceState empty = captureWebEvidenceState(described(
                "webSearch", "No web search results found.",
                ToolEffectClass.READ_ONLY, new AtomicInteger()));
        TurnTaskCursorSnapshot.EvidenceState failure = captureWebEvidenceState(described(
                "webSearch", "Error: web search is temporarily unavailable.",
                ToolEffectClass.READ_ONLY, new AtomicInteger()));

        assertThat(disabled.status()).isEqualTo(EvidenceRequestStatus.DISABLED);
        assertThat(disabled.safeReasonCode()).isEqualTo("WEB_SEARCH_DISABLED");
        assertThat(missing.status()).isEqualTo(EvidenceRequestStatus.FAILED);
        assertThat(missing.safeReasonCode()).isEqualTo("TOOL_RESPONSE_MISSING");
        assertThat(empty.status()).isEqualTo(EvidenceRequestStatus.NO_EVIDENCE);
        assertThat(empty.safeReasonCode()).isNull();
        assertThat(failure.status()).isEqualTo(EvidenceRequestStatus.FAILED);
        assertThat(failure.safeReasonCode()).isEqualTo("TOOL_RETRYABLE_FAILURE");
    }

    @Test
    void shouldClassifyWebErrorButKeepLowercaseKbErrorAsSuccessfulEvidence() {
        AtomicInteger kbDispatches = new AtomicInteger();
        AtomicInteger webDispatches = new AtomicInteger();
        ToolCallback kb = described("SessionFileSearchTool", "error: valid KB content",
                ToolEffectClass.READ_ONLY, kbDispatches);
        ToolCallback web = described("webSearch", "Error: web search is temporarily unavailable.",
                ToolEffectClass.READ_ONLY, webDispatches);
        ToolCallback action = described("sendEmail", "unused",
                ToolEffectClass.NON_IDEMPOTENT, new AtomicInteger());
        TurnTask answer = new TurnTask(
                "T1", "compare evidence", TaskOperation.QA, TaskExecutionKind.ANSWER, null,
                List.of(
                        new EvidenceRequest("T1:E1", EvidenceSource.KNOWLEDGE_BASE,
                                "KB", null, EvidenceRequestStatus.PENDING, null),
                        new EvidenceRequest("T1:E2", EvidenceSource.WEB,
                                "Web", null, EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
        TurnTask actionTask = new TurnTask(
                "T2", "pause", TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION, null,
                List.of(), new TaskToolPolicy(List.of("sendEmail"), null), List.of());
        TurnTaskPlan plan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(answer, actionTask));
        TurnExecutionContract defaults = new TurnExecutionContractBuilder().build(plan);
        TurnExecutionContract contract = new TurnExecutionContract(
                defaults.version(), plan, defaults.clarification(),
                new ToolPolicy(List.of("sendEmail"), true), defaults.memory(),
                defaults.answer(), defaults.ordering());
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(64).build();
        memory.add("session", new UserMessage("compare KB and Web"));
        RecordingApproval approval = new RecordingApproval();
        InMemoryLedger ledger = new InMemoryLedger();
        ContinuationBridge bridge = new ContinuationBridge(citation());
        AgentRunContext run = context(
                "turn-classifier", memory, List.of(kb, web, action), bridge,
                contract, approval, ledger);

        AgentRunResult result = new ReactRuntimeEngine(run).run(run);

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.BLOCKED);
        assertThat(kbDispatches).hasValue(1);
        assertThat(webDispatches).hasValue(1);
        assertThat(approval.request.cursorSnapshot().evidenceStates())
                .extracting(TurnTaskCursorSnapshot.EvidenceState::status)
                .containsExactly(EvidenceRequestStatus.SUCCESS, EvidenceRequestStatus.FAILED);
        assertThat(approval.request.cursorSnapshot().evidenceStates().get(1).safeReasonCode())
                .isEqualTo("TOOL_RETRYABLE_FAILURE");
    }

    @Test
    void shouldRestoreCompletedKbEvidenceAcrossApprovalWithoutRedispatch() {
        AtomicInteger kbDispatches = new AtomicInteger();
        AtomicInteger actionDispatches = new AtomicInteger();
        ToolCallback kb = described("SessionFileSearchTool", "T1 KB evidence [1]",
                ToolEffectClass.READ_ONLY, kbDispatches);
        ToolCallback action = described("sendEmail", "T2 action sent",
                ToolEffectClass.NON_IDEMPOTENT, actionDispatches);
        List<ToolCallback> callbacks = List.of(kb, action);
        TurnTaskPlan plan = plan();
        TurnExecutionContract defaults = new TurnExecutionContractBuilder().build(plan);
        TurnExecutionContract initial = new TurnExecutionContract(
                defaults.version(), plan, defaults.clarification(),
                new ToolPolicy(List.of("sendEmail"), true), defaults.memory(),
                defaults.answer(), defaults.ordering());
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(64).build();
        memory.add("session", new UserMessage("answer T1, then perform T2"));
        RecordingApproval approval = new RecordingApproval();
        InMemoryLedger ledger = new InMemoryLedger();
        ContinuationBridge firstBridge = new ContinuationBridge(
                List.of(citation(), citation()));

        AgentRunResult first = new ReactRuntimeEngine(context(
                "turn-1", memory, callbacks, firstBridge, initial, approval, ledger)).run(
                context("turn-1", memory, callbacks, firstBridge, initial, approval, ledger));

        assertThat(kbDispatches).hasValue(1);
        assertThat(actionDispatches).hasValue(0);
        assertThat(approval.request).isNotNull();
        assertThat(first.status()).isEqualTo(AgentRunResult.Status.BLOCKED);
        assertThat(approval.request.cursorSnapshot().evidenceStates()).singleElement()
                .satisfies(state -> {
                    assertThat(state.status()).isEqualTo(EvidenceRequestStatus.SUCCESS);
                    assertThat(state.completedReference()).isNotNull();
                    assertThat(state.completedReference().originatingTurnId()).isEqualTo("turn-1");
                });

        ToolExecutionDescriptor actionDescriptor = ((DescribedToolCallback) action).descriptor();
        ToolApprovalChallenge challenge = approval.challenge;
        ApprovedToolProposal approved = new ApprovedToolProposal(
                challenge.approvalId(), challenge.toolName(), challenge.canonicalArguments(),
                challenge.argumentHash(), actionDescriptor.stableHash(),
                "agent-runtime-v2", TurnExecutionContract.VERSION);
        ToolPolicy continuedTools = new ToolPolicy(
                initial.tools().allowedTools(), initial.tools().retrievalVisible(), approved,
                "T2", 1, approval.request.budgetSnapshot(), approval.request.cursorSnapshot());
        TurnExecutionContract continuation = new TurnExecutionContract(
                initial.version(), initial.taskPlan(), initial.clarification(), continuedTools,
                initial.memory(), initial.answer(), initial.ordering());
        memory.add("session", new UserMessage("confirm"));
        ContinuationBridge secondBridge = new ContinuationBridge(citation());
        AgentRunContext secondContext = context(
                "turn-2", memory, callbacks, secondBridge, continuation, approval, ledger);

        AgentRunResult second = new ReactRuntimeEngine(secondContext).run(secondContext);

        assertThat(second.status()).isEqualTo(AgentRunResult.Status.SUCCESS);
        assertThat(kbDispatches).hasValue(1);
        assertThat(actionDispatches).hasValue(1);
        assertThat(secondBridge.restored).containsExactly(citation(), citation());
        assertThat(secondBridge.finalContent).contains("T1 citation", "T2 action sent");
        assertThat(ledger.evidenceLoads).isEqualTo(1);
    }

    @Test
    void shouldFailClosedBeforeApprovedSideEffectWhenEvidenceReferenceIsCorrupt() {
        AtomicInteger kbDispatches = new AtomicInteger();
        AtomicInteger actionDispatches = new AtomicInteger();
        ToolCallback kb = described("SessionFileSearchTool", "T1 evidence",
                ToolEffectClass.READ_ONLY, kbDispatches);
        ToolCallback action = described("sendEmail", "must-not-run",
                ToolEffectClass.NON_IDEMPOTENT, actionDispatches);
        List<ToolCallback> callbacks = List.of(kb, action);
        TurnTaskPlan plan = plan();
        TurnExecutionContract defaults = new TurnExecutionContractBuilder().build(plan);
        TurnExecutionContract initial = new TurnExecutionContract(
                defaults.version(), plan, defaults.clarification(),
                new ToolPolicy(List.of("sendEmail"), true), defaults.memory(),
                defaults.answer(), defaults.ordering());
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(64).build();
        memory.add("session", new UserMessage("answer T1, then perform T2"));
        RecordingApproval approval = new RecordingApproval();
        InMemoryLedger ledger = new InMemoryLedger();
        ContinuationBridge firstBridge = new ContinuationBridge(citation());
        AgentRunContext firstContext = context(
                "turn-1", memory, callbacks, firstBridge, initial, approval, ledger);
        assertThat(new ReactRuntimeEngine(firstContext).run(firstContext).status())
                .isEqualTo(AgentRunResult.Status.BLOCKED);

        TurnTaskCursorSnapshot original = approval.request.cursorSnapshot();
        TurnTaskCursorSnapshot.CompletedEvidenceReference reference =
                original.evidenceStates().get(0).completedReference();
        List<TurnTaskCursorSnapshot> corruptions = List.of(
                replaceReference(original, new TurnTaskCursorSnapshot.CompletedEvidenceReference(
                        reference.executionKey(), reference.responseMessageId(),
                        reference.originatingTurnId(), "planned-swapped")),
                replaceReference(original, new TurnTaskCursorSnapshot.CompletedEvidenceReference(
                        reference.executionKey(), "missing-message",
                        reference.originatingTurnId(), reference.toolCallId())));

        for (TurnTaskCursorSnapshot corrupt : corruptions) {
            TurnExecutionContract continuation = continuation(
                    initial, action, approval, corrupt);
            AgentRunContext resumed = context(
                    "turn-confirm", memory, callbacks,
                    new ContinuationBridge(citation()), continuation, approval, ledger);

            assertThatThrownBy(() -> new ReactRuntimeEngine(resumed).run(resumed))
                    .isInstanceOf(AgentRunException.class)
                    .satisfies(error -> assertThat(((AgentRunException) error).getResult().errorType())
                            .isEqualTo("APPROVAL_EVIDENCE_REFERENCE_INVALID"));
        }

        assertThat(kbDispatches).hasValue(1);
        assertThat(actionDispatches).hasValue(0);
    }

    private static TurnTaskCursorSnapshot replaceReference(
            TurnTaskCursorSnapshot original,
            TurnTaskCursorSnapshot.CompletedEvidenceReference replacement) {
        TurnTaskCursorSnapshot.EvidenceState state = original.evidenceStates().get(0);
        return new TurnTaskCursorSnapshot(
                original.version(), original.currentTaskIndex(), original.taskStates(),
                List.of(new TurnTaskCursorSnapshot.EvidenceState(
                        state.evidenceRequestId(), state.status(),
                        state.safeReasonCode(), replacement)));
    }

    private static TurnExecutionContract continuation(
            TurnExecutionContract initial,
            ToolCallback action,
            RecordingApproval approval,
            TurnTaskCursorSnapshot cursor) {
        ToolExecutionDescriptor descriptor = ((DescribedToolCallback) action).descriptor();
        ToolApprovalChallenge challenge = approval.challenge;
        ApprovedToolProposal approved = new ApprovedToolProposal(
                challenge.approvalId(), challenge.toolName(), challenge.canonicalArguments(),
                challenge.argumentHash(), descriptor.stableHash(),
                "agent-runtime-v2", TurnExecutionContract.VERSION);
        ToolPolicy tools = new ToolPolicy(
                initial.tools().allowedTools(), initial.tools().retrievalVisible(), approved,
                "T2", 1, approval.request.budgetSnapshot(), cursor);
        return new TurnExecutionContract(
                initial.version(), initial.taskPlan(), initial.clarification(), tools,
                initial.memory(), initial.answer(), initial.ordering());
    }

    private static AgentRunContext context(
            String turnId,
            ChatMemory memory,
            List<ToolCallback> callbacks,
            AgentMessageBridge bridge,
            TurnExecutionContract contract,
            ToolApprovalPort approval,
            ToolExecutionLedgerPort ledger) {
        return new AgentRunContext(
                "agent", "assistant", "session", turnId, "system",
                new PromptLoader(new org.springframework.core.io.DefaultResourceLoader()),
                mock(LLMService.class), memory,
                DefaultToolCallingChatOptions.builder().internalToolExecutionEnabled(false).build(),
                callbacks, "", "", bridge,
                new AgentRunPolicy(12, 2, 20, 20, 20, 60_000), contract, approval, ledger);
    }

    private static TurnTaskCursorSnapshot.EvidenceState captureWebEvidenceState(
            ToolCallback webCallback) {
        ToolCallback action = described("sendEmail", "unused",
                ToolEffectClass.NON_IDEMPOTENT, new AtomicInteger());
        TurnTask answer = new TurnTask(
                "T1", "web state", TaskOperation.QA, TaskExecutionKind.ANSWER, null,
                List.of(new EvidenceRequest(
                        "T1:E1", EvidenceSource.WEB, "web query", null,
                        EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
        TurnTask actionTask = new TurnTask(
                "T2", "pause", TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION, null,
                List.of(), new TaskToolPolicy(List.of("sendEmail"), null), List.of());
        TurnTaskPlan plan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(answer, actionTask));
        TurnExecutionContract defaults = new TurnExecutionContractBuilder().build(plan);
        TurnExecutionContract contract = new TurnExecutionContract(
                defaults.version(), plan, defaults.clarification(),
                new ToolPolicy(List.of("sendEmail"), true), defaults.memory(),
                defaults.answer(), defaults.ordering());
        List<ToolCallback> callbacks = webCallback == null
                ? List.of(action) : List.of(webCallback, action);
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(64).build();
        memory.add("session", new UserMessage("web state"));
        RecordingApproval approval = new RecordingApproval();
        InMemoryLedger ledger = new InMemoryLedger();
        ContinuationBridge bridge = new ContinuationBridge(citation());
        AgentRunContext run = context(
                "turn-state-" + (webCallback == null ? "disabled" : System.nanoTime()),
                memory, callbacks, bridge, contract, approval, ledger);

        AgentRunResult result = new ReactRuntimeEngine(run).run(run);

        assertThat(result.status()).isEqualTo(AgentRunResult.Status.BLOCKED);
        assertThat(approval.request).isNotNull();
        assertThat(bridge.finalStreamCalls).isZero();
        return approval.request.cursorSnapshot().evidenceStates().get(0);
    }

    private static TurnTaskPlan plan() {
        TurnTask answer = new TurnTask(
                "T1", "answer from KB", TaskOperation.QA, TaskExecutionKind.ANSWER, null,
                List.of(new EvidenceRequest(
                        "T1:E1", EvidenceSource.KNOWLEDGE_BASE, "T1 query", null,
                        EvidenceRequestStatus.PENDING, null)),
                TaskToolPolicy.none(), List.of());
        TurnTask action = new TurnTask(
                "T2", "send result", TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION, null,
                List.of(), new TaskToolPolicy(List.of("sendEmail"), null), List.of());
        return new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(answer, action));
    }

    private static void assertPublicToolFailure(
            String allowedTool,
            List<ToolCallback> callbacks,
            List<AssistantMessage.ToolCall> calls,
            AgentRunBudgetSnapshot budgetSnapshot,
            RecordingApproval approval,
            String expectedReason,
            int expectedDispatches) {
        List<String> taskAllowedTools = new ArrayList<>();
        taskAllowedTools.add(allowedTool);
        callbacks.stream()
                .map(ToolCallback::getToolDefinition)
                .filter(java.util.Objects::nonNull)
                .map(ToolDefinition::name)
                .filter(name -> !taskAllowedTools.contains(name))
                .forEach(taskAllowedTools::add);
        TurnTask toolTask = new TurnTask(
                "T1", "exercise " + allowedTool,
                TaskOperation.ACT, TaskExecutionKind.TOOL_ACTION, null,
                List.of(), new TaskToolPolicy(taskAllowedTools, null), List.of());
        TurnTaskPlan plan = new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(toolTask));
        TurnExecutionContract defaults = new TurnExecutionContractBuilder().build(plan);
        ToolPolicy toolPolicy = new ToolPolicy(
                taskAllowedTools, false, null, null, null, budgetSnapshot, null);
        TurnExecutionContract contract = new TurnExecutionContract(
                defaults.version(), plan, defaults.clarification(), toolPolicy,
                defaults.memory(), defaults.answer(), defaults.ordering());
        ChatMemory memory = MessageWindowChatMemory.builder().maxMessages(64).build();
        memory.add("session", new UserMessage("exercise the public runtime tool path"));
        ModelToolBridge bridge = new ModelToolBridge(calls);
        InMemoryLedger ledger = new InMemoryLedger();
        AgentRunContext run = context(
                "turn-public-" + expectedReason, memory, callbacks, bridge,
                contract, approval, ledger);

        assertThatThrownBy(() -> new ReactRuntimeEngine(run).run(run))
                .isInstanceOf(AgentRunException.class)
                .satisfies(error -> {
                    AgentRunResult result = ((AgentRunException) error).getResult();
                    assertThat(result.status()).isEqualTo(AgentRunResult.Status.ERROR);
                    assertThat(result.errorType()).isEqualTo(expectedReason);
                });
        assertThat(bridge.persistedToolResponses).hasSize(expectedDispatches);
    }

    private static AssistantMessage.ToolCall toolCall(
            String id, String name, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", name, arguments);
    }

    private static ToolCallback described(
            String name, String result, ToolEffectClass effect, AtomicInteger dispatches) {
        return describedWithSchema(
                name, result, effect, DeadlineMode.ENFORCED, "{}", dispatches);
    }

    private static ToolCallback describedWithSchema(
            String name,
            String result,
            ToolEffectClass effect,
            DeadlineMode deadlineMode,
            String schema,
            AtomicInteger dispatches) {
        ToolDefinition definition = ToolDefinition.builder()
                .name(name).description(name).inputSchema(schema).build();
        ToolCallback delegate = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String input) {
                dispatches.incrementAndGet();
                return result;
            }
        };
        return new DescribedToolCallback(delegate, new ToolExecutionDescriptor(
                name, effect, deadlineMode, false, 0));
    }

    private static CitationMetadata citation() {
        return new CitationMetadata(
                RagSourceType.KNOWLEDGE_BASE, "kb-1", "doc-1", "T1 document",
                "section", 0, "T1 citation", 1.0, "RERANK", false);
    }

    private static final class RecordingApproval implements ToolApprovalPort {
        private final boolean reject;
        private ToolApprovalRequest request;
        private ToolApprovalChallenge challenge;

        private RecordingApproval() {
            this(false);
        }

        private RecordingApproval(boolean reject) {
            this.reject = reject;
        }

        @Override
        public ToolApprovalChallenge stageProposal(ToolApprovalRequest request) {
            this.request = request;
            String canonical = ToolArgumentCanonicalizer.canonicalize(request.rawArguments());
            this.challenge = new ToolApprovalChallenge(
                    "approval-1", request.toolName(), canonical,
                    ToolArgumentCanonicalizer.sha256(canonical), "{}",
                    reject ? "TOOL_APPROVAL_REJECTED" : null);
            return challenge;
        }
    }

    private static final class ModelToolBridge implements AgentMessageBridge {
        private final List<AssistantMessage.ToolCall> calls;
        private final List<ToolExecutionLedgerPort.PersistedToolResponse> persistedToolResponses =
                new ArrayList<>();

        private ModelToolBridge(List<AssistantMessage.ToolCall> calls) {
            this.calls = List.copyOf(calls);
        }

        @Override
        public void persistAndPublish(String sessionId, String turnId, Message message) {
        }

        @Override
        public void publishPersistedToolResponse(
                ToolExecutionLedgerPort.PersistedToolResponse persisted) {
            persistedToolResponses.add(persisted);
        }

        @Override
        public String streamFinalResponse(
                String sessionId, String turnId, Prompt prompt, LLMService llm, boolean deep) {
            return "final";
        }

        @Override
        public BufferedStreamingResponse streamDecisionResponse(
                String sessionId, String turnId, Prompt prompt, String systemPrompt,
                List<ToolCallback> tools, LLMService llm) {
            return decision();
        }

        @Override
        public BufferedStreamingResponse collectDecisionResponse(
                String sessionId, String turnId, Prompt prompt, String systemPrompt,
                List<ToolCallback> tools, LLMService llm) {
            return decision();
        }

        private BufferedStreamingResponse decision() {
            AssistantMessage assistant = AssistantMessage.builder()
                    .content("").toolCalls(calls).build();
            return new BufferedStreamingResponse(
                    new ChatResponse(List.of(new Generation(assistant))), List.of());
        }
    }

    private static final class ContinuationBridge implements AgentMessageBridge {
        private final List<CitationMetadata> currentCitations;
        private final List<CitationMetadata> restored = new ArrayList<>();
        private final List<String> currentToolResults = new ArrayList<>();
        private String finalContent = "";
        private int finalStreamCalls;

        private ContinuationBridge(CitationMetadata currentCitation) {
            this(List.of(currentCitation));
        }

        private ContinuationBridge(List<CitationMetadata> currentCitations) {
            this.currentCitations = List.copyOf(currentCitations);
        }

        @Override
        public void persistAndPublish(String sessionId, String turnId, Message message) {
        }

        @Override
        public void publishPersistedToolResponse(
                ToolExecutionLedgerPort.PersistedToolResponse persisted) {
            currentToolResults.add(persisted.committed().response().responseData());
        }

        @Override
        public EvidenceSnapshot snapshotCurrentEvidence(String sessionId, String turnId) {
            return "turn-1".equals(turnId)
                    ? new EvidenceSnapshot(currentCitations, null)
                    : EvidenceSnapshot.empty();
        }

        @Override
        public void restoreContinuationEvidence(
                String sessionId, String turnId, List<EvidenceSnapshot> evidence) {
            evidence.forEach(snapshot -> restored.addAll(snapshot.citations()));
        }

        @Override
        public String streamFinalResponse(
                String sessionId, String turnId, Prompt prompt, LLMService llm, boolean deep) {
            String priorEvidence = restored.stream()
                    .map(CitationMetadata::snippet)
                    .collect(java.util.stream.Collectors.joining(" "));
            finalContent = priorEvidence + " " + String.join(" ", currentToolResults);
            return finalContent;
        }

        @Override
        public FinalStreamResult streamFinalResponseWithOutcome(
                String sessionId, String turnId, Prompt prompt, LLMService llm, boolean deep) {
            finalStreamCalls++;
            return new FinalStreamResult(FinalStreamStatus.COMPLETE,
                    streamFinalResponse(sessionId, turnId, prompt, llm, deep));
        }

        @Override
        public BufferedStreamingResponse streamDecisionResponse(
                String sessionId, String turnId, Prompt prompt, String systemPrompt,
                List<ToolCallback> tools, LLMService llm) {
            return actionDecision();
        }

        @Override
        public BufferedStreamingResponse collectDecisionResponse(
                String sessionId, String turnId, Prompt prompt, String systemPrompt,
                List<ToolCallback> tools, LLMService llm) {
            return actionDecision();
        }

        private BufferedStreamingResponse actionDecision() {
            AssistantMessage assistant = AssistantMessage.builder().content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall(
                            "model-action", "function", "sendEmail", "{}")))
                    .build();
            return new BufferedStreamingResponse(
                    new ChatResponse(List.of(new Generation(assistant))), List.of());
        }
    }

    private static final class InMemoryLedger implements ToolExecutionLedgerPort {
        private final Map<String, JournalEntry> entries = new LinkedHashMap<>();
        private final Map<String, CommittedToolEvidence> committed = new LinkedHashMap<>();
        private int messageSequence;
        private int evidenceLoads;

        @Override
        public Optional<JournalEntry> prepare(JournalEntry entry) {
            if (entries.containsKey(entry.executionKey())) {
                return Optional.empty();
            }
            JournalEntry prepared = withState(entry, "PREPARED", null, null, null);
            entries.put(entry.executionKey(), prepared);
            return Optional.of(prepared);
        }

        @Override
        public boolean tryDispatch(
                String executionKey, String expectedState, int attempt, LocalDateTime dispatchedAt) {
            JournalEntry entry = entries.get(executionKey);
            if (entry == null || !expectedState.equals(entry.state())) {
                return false;
            }
            entries.put(executionKey, withState(entry, "DISPATCHING", null, null, dispatchedAt));
            return true;
        }

        @Override
        public boolean commitTerminal(String key, String expectedState, TerminalUpdate update) {
            JournalEntry entry = entries.get(key);
            if (entry == null || !expectedState.equals(entry.state())) {
                return false;
            }
            entries.put(key, withState(
                    entry, update.newState(), update.responseMessageId(), update.safeErrorCode(),
                    entry.dispatchedAt()));
            return true;
        }

        @Override
        public PersistedToolResponse commitTerminalResponse(
                String key, String expectedState, TerminalUpdate update,
                ToolResponseCommitRequest response) {
            String messageId = "tool-message-" + (++messageSequence);
            TerminalUpdate bound = new TerminalUpdate(
                    update.newState(), messageId, update.responseHash(),
                    update.safeErrorCode(), update.expectedAttempt());
            if (!commitTerminal(key, expectedState, bound)) {
                throw new IllegalStateException("terminal CAS failed");
            }
            committed.put(key, new CommittedToolEvidence(
                    response.response(), response.citations(), response.retrieval()));
            return new PersistedToolResponse(messageId, (long) messageSequence, response);
        }

        @Override
        public Optional<JournalEntry> findByExecutionKey(String key) {
            return Optional.ofNullable(entries.get(key));
        }

        @Override
        public Optional<ToolResponseMessage.ToolResponse> loadCommittedResponse(String key) {
            return Optional.ofNullable(committed.get(key)).map(CommittedToolEvidence::response);
        }

        @Override
        public Optional<CommittedToolEvidence> loadCommittedEvidence(
                String key, String responseMessageId, String sessionId, String originatingTurnId) {
            JournalEntry entry = entries.get(key);
            if (entry == null || !responseMessageId.equals(entry.responseMessageId())
                    || !sessionId.equals(entry.sessionId())
                    || !originatingTurnId.equals(entry.turnId())) {
                return Optional.empty();
            }
            evidenceLoads++;
            return Optional.ofNullable(committed.get(key));
        }

        private static JournalEntry withState(
                JournalEntry entry, String state, String responseMessageId,
                String safeErrorCode, LocalDateTime dispatchedAt) {
            return new JournalEntry(
                    entry.id(), entry.executionKey(), entry.sessionId(), entry.turnId(),
                    entry.approvalId(), entry.assistantMessageId(), entry.toolCallId(),
                    entry.toolName(), entry.argumentHash(), entry.effectClass(), entry.attempt(),
                    state, safeErrorCode, responseMessageId, entry.responseHash(), dispatchedAt,
                    entry.callDeadlineMs(), entry.createdAt(), LocalDateTime.now());
        }
    }
}
