package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.AgentMessageBridge;
import com.yulong.chatagent.agent.AgentRunException;
import com.yulong.chatagent.agent.AgentRunResult;
import com.yulong.chatagent.agent.AgentState;
import com.yulong.chatagent.agent.AgentThinkingEngine;
import com.yulong.chatagent.agent.AgentToolExecutionEngine;
import com.yulong.chatagent.agent.prompt.PromptConstants;
import com.yulong.chatagent.agent.prompt.PromptLoader;
import com.yulong.chatagent.agent.tools.ToolDispatchContext;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptorResolver;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskStatus;
import com.yulong.chatagent.chat.routing.LLMService;
import com.yulong.chatagent.trace.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 标准 ReAct 运行时引擎。
 * <p>
 * 从 ChatAgent.run() 提取的 ReAct 循环逻辑：
 * Reason (think) -> Act (tool call) -> Observe (tool response) -> Answer (final)。
 * <p>
 * 每次用户消息由 ChatAgent 创建一个新的 ReactRuntimeEngine 实例，
 * 保证运行态数据限制在当前 turn 内。
 */
@Slf4j
public class ReactRuntimeEngine implements AgentRuntimeEngine {

    private final AgentRunPolicy policy;
    private AgentThinkingEngine thinkingEngine;
    private AgentToolExecutionEngine toolExecutionEngine;
    private final AgentMessageBridge messageBridge;
    private final ChatMemory chatMemory;
    private final String chatSessionId;
    private final String agentId;
    private final ChatOptions chatOptions;
    private final PromptLoader promptLoader;
    private final LLMService llmService;
    private final String sessionFileSummary;
    private final String relevantLongTermMemories;
    private final String turnId;
    // ARRB Phase 1（F-5）：run-wide 预算与 descriptor 解析器，在每次逻辑模型请求/派发处消耗。
    private final AgentRunBudget budget;
    private final com.yulong.chatagent.agent.tools.ToolExecutionDescriptorResolver descriptorResolver;
    private final List<ToolCallback> availableToolCatalog;
    private final com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract executionContract;
    private final TurnTaskCursor taskCursor;
    private final AgentRunContext runContext;

    private AgentState agentState;
    private AgentMessageBridge.FinalStreamResult finalStreamResult;
    private ChatResponse lastChatResponse;
    private AgentRunResult.Status stopStatus;
    private String stopReason;

    public ReactRuntimeEngine(AgentRunContext context) {
        this.policy = context.policy();
        this.chatMemory = context.chatMemory();
        this.chatSessionId = context.chatSessionId();
        this.agentId = context.agentId();
        this.chatOptions = context.chatOptions();
        this.promptLoader = context.promptLoader();
        this.llmService = context.llmService();
        this.sessionFileSummary = context.sessionFileSummary();
        this.relevantLongTermMemories = context.relevantLongTermMemories();
        this.turnId = context.turnId();
        this.messageBridge = context.messageBridge();
        this.agentState = AgentState.IDLE;
        this.runContext = context;
        this.availableToolCatalog = context.availableTools() == null ? List.of() : context.availableTools();
        this.executionContract = context.executionContract();

        // ARRB Phase 1（cross-review F-1/F-2/F-4/F-5）：构造 run-wide budget、descriptor 解析器、
        // 派发上下文，并注入 tool engine。budget 在每次逻辑模型请求/工具派发处消耗（见 run/step）。
        this.descriptorResolver = new ToolExecutionDescriptorResolver(context.availableTools());
        int webDispatchCap = this.descriptorResolver
                .resolve(com.yulong.chatagent.agent.RetrievalToolCallPlanner.WEB_TOOL_NAME)
                .perRunDispatchCap();
        this.budget = context.executionContract() != null
                && context.executionContract().tools() != null
                && context.executionContract().tools().budgetSnapshot() != null
                ? AgentRunBudget.restore(
                        context.executionContract().tools().budgetSnapshot(), System.nanoTime())
                : new AgentRunBudget(policy, webDispatchCap, System.nanoTime());
        if (executionContract == null) {
            this.taskCursor = null;
        } else if (executionContract.tools().cursorSnapshot() != null) {
            this.taskCursor = new TurnTaskCursor(
                    executionContract.taskPlan(),
                    this.budget,
                    executionContract.tools().cursorSnapshot());
        } else {
            if (executionContract.tools().approvedProposal() != null) {
                throw new IllegalArgumentException(
                        "Approved tool continuation requires a cursor snapshot");
            }
            this.taskCursor = new TurnTaskCursor(executionContract.taskPlan(), this.budget);
        }
        configureEngines(taskCursor == null ? null : taskCursor.currentTask(), taskCursor == null);
    }

    @Override
    public AgentRunResult run(AgentRunContext context) {
        if (agentState != AgentState.IDLE) {
            throw new IllegalStateException("Agent is not idle");
        }

        long startTime = System.nanoTime();
        int executedSteps = 0;
        int maxSteps = policy.getMaxSteps();
        log.info("Agent run started: traceId={}, agentId={}, sessionId={}, maxSteps={}",
                TraceContext.getTraceId(), agentId, chatSessionId, maxSteps);

        try {
            restoreCompletedEvidenceForApproval();
            if (context.executionContract() != null && context.executionContract().tools() != null
                    && context.executionContract().tools().approvedProposal() != null) {
                replayApprovedProposal(context.executionContract().tools().approvedProposal());
                if (stopStatus != null) {
                    return stopResult(startTime);
                }
            }
            for (int i = 0; i < maxSteps && agentState != AgentState.FINISHED; i++) {
                int currentStep = i + 1;
                step();
                executedSteps = currentStep;

                if (currentStep >= maxSteps && agentState != AgentState.FINISHED) {
                    if (taskCursor != null && !taskCursor.allTerminal()) {
                        log.warn("Max steps reached before all planned tasks became terminal");
                        taskCursor.exhaustRemaining("TASK_PLAN_STEP_BUDGET_EXHAUSTED");
                        agentState = AgentState.FINISHED;
                        stopStatus = AgentRunResult.Status.PARTIAL;
                        stopReason = "TASK_PLAN_STEP_BUDGET_EXHAUSTED";
                    } else {
                        log.warn("Max steps reached ({}), forcing final synthesis", maxSteps);
                        forceFinalSynthesis();
                    }
                }
            }
            agentState = AgentState.FINISHED;

            long durationMs = (System.nanoTime() - startTime) / 1_000_000;
            log.info("Agent run finished: traceId={}, agentId={}, sessionId={}, steps={}, durationMs={}",
                    TraceContext.getTraceId(), agentId, chatSessionId, executedSteps, durationMs);
            if (stopStatus == AgentRunResult.Status.BLOCKED) {
                return AgentRunResult.blocked(durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(), stopReason);
            }
            if (finalStreamResult != null && !finalStreamResult.complete()) {
                return AgentRunResult.partial(durationMs,
                        CurrentTurnKnowledgeHitHolder.isKnowledgeHit(),
                        "FINAL_STREAM_" + finalStreamResult.status().name());
            }
            if (taskCursor != null && taskCursor.allTerminal()) {
                switch (taskCursor.runOutcome()) {
                    case SUCCESS -> {
                        // Continue: a separate final-stream/budget stop may still make the run partial.
                    }
                    case PARTIAL -> {
                        return AgentRunResult.partial(
                                durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(),
                                "TASK_PLAN_PARTIAL");
                    }
                    case FAILURE -> {
                        String reason = taskCursor.terminalReason();
                        throw new AgentRunException(
                                "Task plan completed without a successful task or evidence outcome",
                                null,
                                AgentRunResult.failure(
                                        durationMs,
                                        CurrentTurnKnowledgeHitHolder.isKnowledgeHit(),
                                        reason));
                    }
                }
            }
            if (stopStatus == AgentRunResult.Status.PARTIAL) {
                return AgentRunResult.partial(durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(), stopReason);
            }
            return AgentRunResult.success(durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit());
        } catch (AgentRunException e) {
            agentState = AgentState.ERROR;
            throw e;
        } catch (Exception e) {
            agentState = AgentState.ERROR;
            long durationMs = (System.nanoTime() - startTime) / 1_000_000;
            log.error("Error running agent: traceId={}, agentId={}, sessionId={}, steps={}, durationMs={}",
                    TraceContext.getTraceId(), agentId, chatSessionId, executedSteps, durationMs, e);
            throw new AgentRunException(
                    "Error running agent",
                    e,
                    AgentRunResult.failure(durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(), e)
            );
        }
    }

    /**
     * 执行一次 ReAct 迭代。
     * <p>
     * 单步只有两个阶段：先让模型"想一步"，如果没有工具调用就说明已经给出最终答案；
     * 如果返回了 tool calls，就执行工具、写回记忆，然后下一轮继续让模型基于工具结果推理。
     * <p>
     * tool calls 数量上限由 {@link AgentThinkingEngine} 在持久化前截断，
     * 保证 DB 中 assistant tool_calls 与后续 tool_response 严格配对。
     */
    private void step() {
        if (taskCursor != null && !taskCursor.allTerminal()) {
            executeCurrentTask();
            return;
        }
        if (taskCursor != null && !taskCursor.finalAllowed()) {
            agentState = AgentState.FINISHED;
            stopStatus = AgentRunResult.Status.PARTIAL;
            stopReason = "TASKS_NOT_TERMINAL";
            return;
        }
        configureEngines(null, true);
        // ARRB Phase 1（F-5/AC-007）：每次逻辑模型请求（决策 think）消耗一次 LLM 预算。
        if (!budget.consumeLlmDecision()) {
            String reason = budget.exhaustedCounter();
            log.warn("Agent run stopped by budget: reason={}", reason == null ? "LLM_DECISION_BUDGET_EXHAUSTED" : reason);
            agentState = AgentState.FINISHED;
            stopStatus = AgentRunResult.Status.PARTIAL;
            stopReason = reason == null ? "LLM_DECISION_BUDGET_EXHAUSTED" : reason;
            return;
        }
        this.lastChatResponse = this.thinkingEngine.think(this.chatMemory, this.chatSessionId);
        org.springframework.util.Assert.notNull(this.lastChatResponse, "Last chat client response cannot be null");

        if (!this.lastChatResponse.hasToolCalls()) {
            AgentMessageBridge.FinalStreamResult streamResult =
                    this.thinkingEngine.getLastFinalStreamResult();
            if (streamResult != null && !streamResult.complete()) {
                stopStatus = AgentRunResult.Status.PARTIAL;
                stopReason = "FINAL_STREAM_" + streamResult.status().name();
            }
            agentState = AgentState.FINISHED;
            return;
        }

        AgentToolExecutionEngine.ExecutionOutcome outcome = this.toolExecutionEngine.executeWithOutcome(
                this.chatMemory,
                this.chatSessionId,
                this.lastChatResponse
        );
        if (outcome.blocked()) {
            this.agentState = AgentState.FINISHED;
            this.stopStatus = AgentRunResult.Status.BLOCKED;
            this.stopReason = outcome.stopReason();
        } else if (outcome.partial()) {
            this.agentState = AgentState.FINISHED;
            this.stopStatus = AgentRunResult.Status.PARTIAL;
            this.stopReason = outcome.stopReason();
        } else if (outcome.terminated()) {
            this.agentState = AgentState.FINISHED;
            log.info("Task finished via terminate tool");
        }
    }

    private void executeCurrentTask() {
        TurnTask task = taskCursor.currentTask();
        if (task.executionKind() == TaskExecutionKind.ANSWER) {
            if (task.evidenceRequests().isEmpty()) {
                taskCursor.completeEmptyAnswer();
                return;
            }
            markUnavailableWebRequestsDisabled();
            if (taskCursor.currentTask() != task) {
                return;
            }
            List<EvidenceRequest> pending = taskCursor.pendingEvidence(policy.getMaxToolCallsPerStep());
            if (pending.isEmpty()) {
                return;
            }
            configureEngines(task, false, pending);
            if (!budget.consumeLlmDecision()) {
                pending.forEach(request -> taskCursor.recordEvidence(
                        request.evidenceRequestId(),
                        EvidenceRequestStatus.BUDGET_EXHAUSTED,
                        "LLM_DECISION_BUDGET_EXHAUSTED"));
                return;
            }
            this.lastChatResponse = thinkingEngine.think(chatMemory, chatSessionId);
            if (lastChatResponse == null || !lastChatResponse.hasToolCalls()) {
                pending.forEach(request -> taskCursor.recordEvidence(
                        request.evidenceRequestId(),
                        EvidenceRequestStatus.FAILED,
                        "PLANNED_EVIDENCE_EARLY_FINAL"));
                return;
            }
            AgentToolExecutionEngine.ExecutionOutcome outcome =
                    toolExecutionEngine.executeWithOutcome(chatMemory, chatSessionId, lastChatResponse);
            if (outcome.blocked()) {
                pending.forEach(request -> taskCursor.recordEvidence(
                        request.evidenceRequestId(), EvidenceRequestStatus.FAILED,
                        outcome.stopReason()));
                agentState = AgentState.FINISHED;
                stopStatus = AgentRunResult.Status.BLOCKED;
                stopReason = outcome.stopReason();
                return;
            }
            pending.forEach(request -> {
                EvidenceReduction reduction =
                        retrievalOutcomeForRequest(outcome, runContext.turnId(), request);
                String toolCallId = com.yulong.chatagent.agent.RetrievalToolCallPlanner.deterministicId(
                        runContext.turnId(), request.evidenceRequestId());
                AgentToolExecutionEngine.CompletedToolReference completed =
                        outcome.completedReference(toolCallId);
                taskCursor.recordEvidence(
                        request.evidenceRequestId(),
                        reduction.status(),
                        reduction.safeReasonCode(),
                        completed == null ? null
                                : new TurnTaskCursorSnapshot.CompletedEvidenceReference(
                                completed.executionKey(), completed.responseMessageId(),
                                completed.originatingTurnId(), completed.toolCallId()));
            });
            return;
        }
        if (task.executionKind() == TaskExecutionKind.TOOL_ACTION) {
            configureEngines(task, false);
            if (!budget.consumeLlmDecision()) {
                taskCursor.completeTool(
                        TurnTaskStatus.BUDGET_EXHAUSTED, "LLM_DECISION_BUDGET_EXHAUSTED");
                return;
            }
            this.lastChatResponse = thinkingEngine.think(chatMemory, chatSessionId);
            if (lastChatResponse == null || !lastChatResponse.hasToolCalls()) {
                taskCursor.completeTool(TurnTaskStatus.NO_TOOL_CALL, "TOOL_NO_CALL");
                return;
            }
            AgentToolExecutionEngine.ExecutionOutcome outcome =
                    toolExecutionEngine.executeWithOutcome(chatMemory, chatSessionId, lastChatResponse);
            switch (outcome.status()) {
                case SUCCESS -> taskCursor.completeTool(TurnTaskStatus.SUCCESS, null);
                case NO_CALL -> taskCursor.completeTool(TurnTaskStatus.NO_TOOL_CALL, "TOOL_NO_CALL");
                case BLOCKED -> {
                    taskCursor.completeTool(TurnTaskStatus.WAITING_APPROVAL, outcome.stopReason());
                    agentState = AgentState.FINISHED;
                    stopStatus = AgentRunResult.Status.BLOCKED;
                    stopReason = outcome.stopReason();
                }
                case BUDGET_EXHAUSTED -> taskCursor.completeTool(
                        TurnTaskStatus.BUDGET_EXHAUSTED, outcome.stopReason());
                case FAILURE -> taskCursor.completeTool(TurnTaskStatus.FAILED, outcome.stopReason());
            }
            return;
        }
        taskCursor.failCurrent("SYSTEM_TASK_REACHED_REACT");
    }

    private void markUnavailableWebRequestsDisabled() {
        boolean webAvailable = availableToolCatalog.stream()
                .map(ToolCallback::getToolDefinition)
                .filter(java.util.Objects::nonNull)
                .anyMatch(definition -> com.yulong.chatagent.agent.RetrievalToolCallPlanner.WEB_TOOL_NAME
                        .equals(definition.name()));
        if (webAvailable) {
            return;
        }
        taskCursor.pendingEvidence(Integer.MAX_VALUE).stream()
                .filter(request -> request.source() == EvidenceSource.WEB)
                .toList()
                .forEach(request -> taskCursor.recordEvidence(
                        request.evidenceRequestId(),
                        EvidenceRequestStatus.DISABLED,
                        "WEB_SEARCH_DISABLED"));
    }

    private EvidenceRequestStatus retrievalStatusForRequest(AgentToolExecutionEngine.ExecutionOutcome outcome,
                                                             String turnId,
                                                             EvidenceRequest request) {
        return retrievalOutcomeForRequest(outcome, turnId, request).status();
    }

    private EvidenceReduction retrievalOutcomeForRequest(
            AgentToolExecutionEngine.ExecutionOutcome outcome,
            String turnId,
            EvidenceRequest request) {
        if (outcome.response() == null || outcome.response().getResponses() == null) {
            return new EvidenceReduction(EvidenceRequestStatus.FAILED, "TOOL_RESPONSE_MISSING");
        }
        String expectedToolCallId = com.yulong.chatagent.agent.RetrievalToolCallPlanner.deterministicId(
                turnId, request.evidenceRequestId());
        org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse matchedResponse =
                outcome.response().getResponses().stream()
                        .filter(resp -> expectedToolCallId.equals(resp.id())
                                || request.evidenceRequestId().equals(resp.id()))
                        .findFirst()
                        .orElse(null);

        if (matchedResponse == null || matchedResponse.responseData() == null) {
            return new EvidenceReduction(EvidenceRequestStatus.FAILED, "TOOL_RESPONSE_MISSING");
        }
        com.yulong.chatagent.agent.ToolCallOutcome typedOutcome =
                outcome.callOutcome(expectedToolCallId);
        if (typedOutcome == null) {
            typedOutcome = outcome.callOutcome(request.evidenceRequestId());
        }
        if (typedOutcome == null) {
            return new EvidenceReduction(EvidenceRequestStatus.FAILED, "TOOL_OUTCOME_MISSING");
        }
        switch (typedOutcome.code()) {
            case BUDGET_EXHAUSTED -> {
                return new EvidenceReduction(
                        EvidenceRequestStatus.BUDGET_EXHAUSTED,
                        typedOutcome.safeReasonCode());
            }
            case SUCCESS -> {
                // Continue below: legal tool success may still be an empty evidence result.
            }
            case APPROVAL_REQUIRED, APPROVAL_FAILURE, BATCH_STOPPED_FOR_APPROVAL,
                    DEADLINE_FAILURE, UNKNOWN_TOOL, INVALID_ARGUMENTS, SCHEMA_FAILURE,
                    REPEATED_CALL_BLOCKED, LEDGER_FAILURE, CALLBACK_FAILURE -> {
                return new EvidenceReduction(
                        EvidenceRequestStatus.FAILED,
                        typedOutcome.safeReasonCode());
            }
        }

        String value = matchedResponse.responseData().toLowerCase(java.util.Locale.ROOT);
        boolean noEvidence = value.contains("no relevant")
                || value.contains("no evidence")
                || value.contains("no authorized")
                || value.contains("no web search results");
        return new EvidenceReduction(
                noEvidence ? EvidenceRequestStatus.NO_EVIDENCE : EvidenceRequestStatus.SUCCESS,
                null);
    }

    private record EvidenceReduction(
            EvidenceRequestStatus status,
            String safeReasonCode
    ) {
    }

    private void restoreCompletedEvidenceForApproval() {
        if (taskCursor == null || executionContract == null || executionContract.tools() == null
                || executionContract.tools().approvedProposal() == null
                || executionContract.tools().cursorSnapshot() == null
                || runContext.ledgerPort() == null) {
            return;
        }
        com.yulong.chatagent.agent.tools.ToolExecutionLedgerPort.CommittedToolEvidence latest = null;
        for (TurnTaskCursorSnapshot.EvidenceState state
                : executionContract.tools().cursorSnapshot().evidenceStates()) {
            TurnTaskCursorSnapshot.CompletedEvidenceReference reference = state.completedReference();
            if (reference == null) {
                continue;
            }
            String expectedCallId = com.yulong.chatagent.agent.RetrievalToolCallPlanner.deterministicId(
                    reference.originatingTurnId(), state.evidenceRequestId());
            EvidenceRequest request = executionContract.taskPlan().tasks().stream()
                    .flatMap(task -> task.evidenceRequests().stream())
                    .filter(candidate -> candidate.evidenceRequestId().equals(state.evidenceRequestId()))
                    .findFirst()
                    .orElseThrow(this::invalidApprovalEvidenceReference);
            String expectedToolName = request.source() == EvidenceSource.WEB
                    ? com.yulong.chatagent.agent.RetrievalToolCallPlanner.WEB_TOOL_NAME
                    : com.yulong.chatagent.agent.RetrievalToolCallPlanner.TOOL_NAME;
            if (!expectedCallId.equals(reference.toolCallId())) {
                throw invalidApprovalEvidenceReference();
            }
            var committed = runContext.ledgerPort().loadCommittedEvidence(
                    reference.executionKey(), reference.responseMessageId(),
                    runContext.chatSessionId(), reference.originatingTurnId())
                    .orElseThrow(this::invalidApprovalEvidenceReference);
            if (committed.response() == null
                    || !reference.toolCallId().equals(committed.response().id())
                    || !expectedToolName.equals(committed.response().name())) {
                throw invalidApprovalEvidenceReference();
            }
            // Every TOOL message stores the cumulative turn evidence at its commit.
            // Validate every reference, then restore the latest snapshot exactly once.
            latest = committed;
        }
        if (latest != null) {
            messageBridge.restoreContinuationEvidence(
                    runContext.chatSessionId(), runContext.turnId(),
                    List.of(new AgentMessageBridge.EvidenceSnapshot(
                            latest.citations(), latest.retrieval())));
        }
    }

    private AgentRunException invalidApprovalEvidenceReference() {
        return new AgentRunException(
                "Approval evidence reference failed integrity validation",
                null,
                AgentRunResult.failure(
                        0, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(),
                        "APPROVAL_EVIDENCE_REFERENCE_INVALID"));
    }

    private void configureEngines(TurnTask task, boolean finalSynthesis) {
        List<EvidenceRequest> pendingSlice = taskCursor == null || task == null
                || task.executionKind() != TaskExecutionKind.ANSWER || finalSynthesis
                ? List.of()
                : taskCursor.pendingEvidence(policy.getMaxToolCallsPerStep());
        configureEngines(task, finalSynthesis, pendingSlice);
    }

    private void configureEngines(TurnTask task,
                                  boolean finalSynthesis,
                                  List<EvidenceRequest> pendingSlice) {
        List<ToolCallback> callbacks = callbacksFor(task, finalSynthesis);
        this.thinkingEngine = new AgentThinkingEngine(
                runContext.promptLoader(),
                runContext.llmService(),
                runContext.chatOptions(),
                callbacks,
                runContext.sessionFileSummary(),
                runContext.relevantLongTermMemories(),
                runContext.turnId(),
                runContext.messageBridge(),
                policy.getMaxToolCallsPerStep(),
                executionContract,
                pendingSlice,
                finalSynthesis,
                task == null ? null : task.objective());
        this.toolExecutionEngine = new AgentToolExecutionEngine(
                callbacks,
                runContext.chatOptions(),
                runContext.turnId(),
                runContext.messageBridge(),
                policy.getMaxToolCallsPerStep());
        if (runContext.approvalPort() != null && runContext.ledgerPort() != null) {
            var tools = executionContract == null ? null : executionContract.tools();
            boolean approvedTask = tools != null
                    && tools.approvedProposal() != null
                    && java.util.Objects.equals(tools.approvedTaskId(), task == null ? null : task.taskId())
                    && java.util.Objects.equals(
                            tools.approvedTaskIndex(),
                            taskCursor == null ? null : taskCursor.currentTaskIndex());
            var approved = approvedTask ? tools.approvedProposal() : null;
            this.toolExecutionEngine.configureDispatchContext(new ToolDispatchContext(
                    runContext.chatSessionId(), runContext.turnId(),
                    runContext.approvalPort(), runContext.ledgerPort(), budget,
                    new ToolExecutionDescriptorResolver(callbacks), approved,
                    "agent-runtime-v2",
                     executionContract == null ? null : executionContract.version(),
                     task == null ? null : task.taskId(),
                     taskCursor == null ? 0 : taskCursor.currentTaskIndex(),
                     executionContract,
                     taskCursor == null ? null : taskCursor.snapshot()));
        }
    }

    List<ToolCallback> callbacksFor(TurnTask task, boolean finalSynthesis) {
        return scopeCallbacks(availableToolCatalog, task, finalSynthesis);
    }

    static List<ToolCallback> scopeCallbacks(List<ToolCallback> catalog,
                                             TurnTask task,
                                             boolean finalSynthesis) {
        if (finalSynthesis || task == null) {
            return List.of();
        }
        if (task.executionKind() == TaskExecutionKind.ANSWER) {
            // This is the single place evidence-source narrowing happens: the base catalog is
            // permission-only, so an ANSWER task sees exactly the tools its own planned sources
            // need, and never a sibling task's sources.
            boolean needsRetrieval = task.evidenceRequests().stream()
                    .anyMatch(request -> request.source() != EvidenceSource.WEB);
            boolean needsWeb = task.evidenceRequests().stream()
                    .anyMatch(request -> request.source() == EvidenceSource.WEB);
            return catalog.stream()
                    .filter(callback -> callback.getToolDefinition() != null)
                    .filter(callback -> {
                        String name = callback.getToolDefinition().name();
                        if ("SessionFileSearchTool".equals(name)) {
                            return needsRetrieval;
                        }
                        return needsWeb
                                && com.yulong.chatagent.agent.RetrievalToolCallPlanner.WEB_TOOL_NAME
                                        .equals(name);
                    })
                    .toList();
        }
        if (task.executionKind() != TaskExecutionKind.TOOL_ACTION) {
            return List.of();
        }
        java.util.Set<String> allowlist =
                new java.util.LinkedHashSet<>(task.toolPolicy().taskAllowedTools());
        return catalog.stream()
                .filter(callback -> callback.getToolDefinition() != null
                        && (allowlist.contains(callback.getToolDefinition().name())
                        || callback instanceof com.yulong.chatagent.agent.tools.DescribedToolCallback described
                        && allowlist.contains(described.ownerToolName())))
                .toList();
    }

    /**
     * 达到最大步数时的强制最终综合。
     * <p>
     * 用已收集到的观察结果生成一个有边界的最终回答，包含不确定性说明。
     * 不再调用任何工具，清空工具列表，直接通过 messageBridge 流式输出最终答案。
     * <p>
     * 如果最终回答流式输出失败，抛出 {@link AgentRunException} 而非静默返回 SUCCESS，
     * 保证 "max-step runs still produce a user-visible final message" 的验收条件。
     */
    private void forceFinalSynthesis() {
        log.info("Forcing final synthesis after max steps reached");
        if (!budget.consumeLlmDecision()) {
            stopStatus = AgentRunResult.Status.PARTIAL;
            stopReason = budget.exhaustedCounter() == null
                    ? "LLM_DECISION_BUDGET_EXHAUSTED" : budget.exhaustedCounter();
            agentState = AgentState.FINISHED;
            return;
        }
        try {
            ChatOptions streamOptions = this.chatOptions.copy();
            if (streamOptions instanceof ToolCallingChatOptions toolOptions) {
                toolOptions.setToolCallbacks(List.of());
            }

            List<Message> promptMessages = this.chatMemory.get(this.chatSessionId);
            List<Message> finalPromptMessages = new ArrayList<>(promptMessages.size() + 1);

            Map<String, String> vars = Map.of(
                    "sessionFileSummary", this.sessionFileSummary,
                    "relevantLongTermMemories", this.relevantLongTermMemories,
                    "latestUserRequest", latestUserRequest(promptMessages)
            );
            String finalAnswerPrompt = this.promptLoader.render(PromptConstants.AGENT_FINAL_ANSWER, vars);

            finalPromptMessages.add(new SystemMessage(finalAnswerPrompt));
            finalPromptMessages.addAll(promptMessages);

            Prompt prompt = Prompt.builder()
                    .chatOptions(streamOptions)
                    .messages(finalPromptMessages)
                    .build();

            this.finalStreamResult = this.messageBridge.streamFinalResponseWithOutcome(
                    chatSessionId, turnId, prompt, this.llmService, false);
            if (this.finalStreamResult == null) {
                this.finalStreamResult = new AgentMessageBridge.FinalStreamResult(
                        AgentMessageBridge.FinalStreamStatus.COMPLETE,
                        this.messageBridge.streamFinalResponse(
                                chatSessionId, turnId, prompt, this.llmService, false));
            }
        } catch (Exception e) {
            log.error("Failed to force final synthesis after max steps reached", e);
            throw new AgentRunException(
                    "Failed to produce final answer after max steps reached",
                    e,
                    AgentRunResult.failure(0, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(), e)
            );
        }
        agentState = AgentState.FINISHED;
    }

    private void replayApprovedProposal(com.yulong.chatagent.agent.runtime.contract.ApprovedToolProposal approved) {
        AssistantMessage assistant = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        approved.approvalId(), "function", approved.toolName(),
                        approved.canonicalArguments())))
                .build();
        chatMemory.add(chatSessionId, assistant);
        messageBridge.persistAndPublish(chatSessionId, turnId, assistant);
        ChatResponse response = new ChatResponse(List.of(new org.springframework.ai.chat.model.Generation(assistant)));
        AgentToolExecutionEngine.ExecutionOutcome outcome =
                toolExecutionEngine.executeWithOutcome(chatMemory, chatSessionId, response);
        if (taskCursor == null || taskCursor.currentTask() == null
                || taskCursor.currentTask().executionKind() != TaskExecutionKind.TOOL_ACTION) {
            return;
        }
        switch (outcome.status()) {
            case SUCCESS -> taskCursor.completeTool(TurnTaskStatus.SUCCESS, null);
            case NO_CALL -> taskCursor.completeTool(TurnTaskStatus.NO_TOOL_CALL, "TOOL_NO_CALL");
            case BLOCKED -> {
                taskCursor.completeTool(TurnTaskStatus.WAITING_APPROVAL, outcome.stopReason());
                stopStatus = AgentRunResult.Status.BLOCKED;
                stopReason = outcome.stopReason();
                agentState = AgentState.FINISHED;
            }
            case BUDGET_EXHAUSTED -> taskCursor.completeTool(
                    TurnTaskStatus.BUDGET_EXHAUSTED, outcome.stopReason());
            case FAILURE -> taskCursor.completeTool(TurnTaskStatus.FAILED, outcome.stopReason());
        }
    }

    private AgentRunResult stopResult(long startTime) {
        long durationMs = (System.nanoTime() - startTime) / 1_000_000;
        return stopStatus == AgentRunResult.Status.BLOCKED
                ? AgentRunResult.blocked(durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(), stopReason)
                : AgentRunResult.partial(durationMs, CurrentTurnKnowledgeHitHolder.isKnowledgeHit(), stopReason);
    }

    private String latestUserRequest(List<Message> promptMessages) {
        if (executionContract != null) {
            return executionContract.effectiveRequest();
        }
        for (int i = promptMessages.size() - 1; i >= 0; i--) {
            if (promptMessages.get(i) instanceof UserMessage userMessage
                    && StringUtils.hasText(userMessage.getText())) {
                return userMessage.getText();
            }
        }
        return "No user-role message is present in the current conversation history.";
    }
}
