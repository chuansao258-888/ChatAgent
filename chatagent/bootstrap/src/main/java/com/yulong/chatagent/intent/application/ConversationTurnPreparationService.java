package com.yulong.chatagent.intent.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.runtime.AgentRunBudgetSnapshot;
import com.yulong.chatagent.agent.runtime.AgentRunPolicy;
import com.yulong.chatagent.agent.runtime.AgentRunPolicyProperties;
import com.yulong.chatagent.agent.runtime.TurnTaskCursor;
import com.yulong.chatagent.agent.runtime.contract.ApprovedToolProposal;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.ToolPolicy;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContractBuilder;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.websearch.WebSearchProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Orchestrates v2 task planning, route binding, clarification and dispatch. */
@Component
public class ConversationTurnPreparationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationTurnPreparationService.class);

    private final StructuredUserTaskPlanner taskPlanner;
    private final IntentNodeRouteBinder routeBinder;
    private final TaskQueryFinalizer queryFinalizer;
    private final TurnExecutionContractBuilder contractBuilder;
    private final IntentTreeCacheManager intentTreeCacheManager;
    private final PendingTaskClarificationStore clarificationStore;
    private final PendingToolApprovalStore approvalStore;
    private final ClarificationResolver clarificationResolver;
    private final SystemIntentResponseRenderer systemRenderer;
    private final IntentOperationalProperties intentPolicyProperties;
    private final AgentRunPolicy runPolicy;
    private final WebSearchProperties webSearchProperties;
    private final ObjectMapper objectMapper;

    public ConversationTurnPreparationService(StructuredUserTaskPlanner taskPlanner,
                                              IntentNodeRouteBinder routeBinder,
                                              TaskQueryFinalizer queryFinalizer,
                                              TurnExecutionContractBuilder contractBuilder,
                                              IntentTreeCacheManager intentTreeCacheManager,
                                              PendingTaskClarificationStore clarificationStore,
                                              PendingToolApprovalStore approvalStore,
                                              ClarificationResolver clarificationResolver,
                                              SystemIntentResponseRenderer systemRenderer,
                                              IntentOperationalProperties intentPolicyProperties,
                                              AgentRunPolicyProperties runPolicyProperties,
                                              WebSearchProperties webSearchProperties,
                                              ObjectMapper objectMapper) {
        this.taskPlanner = taskPlanner;
        this.routeBinder = routeBinder;
        this.queryFinalizer = queryFinalizer;
        this.contractBuilder = contractBuilder;
        this.intentTreeCacheManager = intentTreeCacheManager;
        this.clarificationStore = clarificationStore;
        this.approvalStore = approvalStore;
        this.clarificationResolver = clarificationResolver;
        this.systemRenderer = systemRenderer;
        this.intentPolicyProperties = intentPolicyProperties;
        this.runPolicy = AgentRunPolicy.react(runPolicyProperties);
        this.webSearchProperties = webSearchProperties;
        this.objectMapper = objectMapper;
    }

    public TurnPreparationResult prepare(String agentId, String sessionId, String userInput) {
        return prepare(new TurnPreparationContext(
                agentId, sessionId, userInput, List.of(), false, false, null));
    }

    public TurnPreparationResult prepare(TurnPreparationContext context) {
        if (context == null || !StringUtils.hasText(context.agentId())
                || !StringUtils.hasText(context.sessionId())
                || !StringUtils.hasText(context.userInput())) {
            return TurnPreparationResult.failure(
                    "TASK_PLAN_INVALID_INPUT", "I could not prepare this request. Please send a non-empty message.");
        }
        PendingToolApproval approval = approvalStore.get(context.sessionId());
        if (approval != null) {
            return resolveApproval(context, approval);
        }
        PendingTaskClarification pending = clarificationStore.get(context.sessionId());
        if (pending != null) {
            return resolveClarification(context, pending);
        }
        StructuredUserTaskPlanner.Result planned = taskPlanner.plan(context);
        if (!planned.successful()) {
            logPlanningFailure(planned);
            return TurnPreparationResult.failure(
                    "TASK_PLAN_FAILED",
                    "I could not build a safe task plan for this request. Please rephrase and try again.");
        }
        return bindFinalizeAndRoute(context, planned.plan(), 0, List.of());
    }

    private TurnPreparationResult bindFinalizeAndRoute(TurnPreparationContext context,
                                                       TurnTaskPlan planned,
                                                       int clarificationAttempt,
                                                       List<String> confirmedAnswers) {
        if (overBudget(planned)) {
            return startClarification(
                    context, planned, planned.tasks().get(0), clarificationAttempt,
                    confirmedAnswers, "This request exceeds the current execution budget. Please narrow its scope.");
        }
        CurrentIntentTree currentTree = intentTreeCacheManager.loadCurrentTree(context.agentId());
        IntentNodeRouteBinder.Result bound = routeBinder.bind(context.agentId(), planned, currentTree);
        if (bound.plan() == null) {
            return TurnPreparationResult.failure(
                    "ROUTE_BINDING_FAILED",
                    "I could not safely bind the requested tasks. Please try again.");
        }
        TurnTaskPlan finalized = queryFinalizer.finalizeQueries(bound.plan());
        TurnExecutionContract contract = contractBuilder.build(finalized);

        TurnTask unresolved = firstUnresolved(contract);
        if (unresolved != null) {
            return startClarification(
                    context, finalized, unresolved, clarificationAttempt,
                    confirmedAnswers, clarificationQuestion(unresolved));
        }
        if (allFailed(contract)) {
            return TurnPreparationResult.failure(
                    "ROUTE_BINDING_FAILED",
                    "None of the requested tasks can be executed safely with the available scope.");
        }
        if (contract.taskPlan().tasks().size() == 1
                && contract.taskPlan().tasks().get(0).executionKind() == TaskExecutionKind.SYSTEM_DIRECT) {
            TurnTask task = contract.taskPlan().tasks().get(0);
            return TurnPreparationResult.direct(
                    systemRenderer.render(task.governanceBinding(), task.objective()));
        }
        clarificationStore.delete(context.sessionId());
        return TurnPreparationResult.dispatch(contract);
    }

    private TurnPreparationResult resolveClarification(TurnPreparationContext context,
                                                       PendingTaskClarification pending) {
        ClarificationResolver.ClarificationReply reply =
                clarificationResolver.resolveActionConfirmation(context.userInput());
        if (reply.outcome() == ClarificationResolver.ReplyOutcome.CANCEL
                || reply.outcome() == ClarificationResolver.ReplyOutcome.NONE_OF_THESE) {
            clarificationStore.delete(context.sessionId());
            return TurnPreparationResult.direct("The pending task plan was cancelled.");
        }
        if (reply.outcome() == ClarificationResolver.ReplyOutcome.NEW_TOPIC) {
            clarificationStore.delete(context.sessionId());
            String topic = StringUtils.hasText(reply.newTopicText())
                    ? reply.newTopicText() : context.userInput();
            return prepare(new TurnPreparationContext(
                    context.agentId(), context.sessionId(), topic,
                    context.recentVisibleTurns(), context.contextAvailable(),
                    context.contextTruncated(), context.sessionAssetSummary()));
        }
        int nextAttempt = pending.attemptCount() + 1;
        if (nextAttempt > intentPolicyProperties.boundedMaxClarificationAttempts()) {
            clarificationStore.delete(context.sessionId());
            return TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_EXHAUSTED",
                    "I could not resolve the task safely after the allowed clarification attempts.");
        }
        TurnTask currentTask = pending.plan().tasks().stream()
                .filter(task -> task.taskId().equals(pending.currentTaskId()))
                .findFirst().orElse(null);
        if (currentTask == null) {
            clarificationStore.delete(context.sessionId());
            return TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_STALE",
                    "The pending task clarification is stale. Please send the request again.");
        }
        String clarifiedInput = currentTask.objective()
                + "\nUser clarification: " + context.userInput().trim();
        StructuredUserTaskPlanner.Result clarified = taskPlanner.plan(new TurnPreparationContext(
                context.agentId(), context.sessionId(), clarifiedInput,
                context.recentVisibleTurns(), context.contextAvailable(),
                context.contextTruncated(), context.sessionAssetSummary()));
        if (!clarified.successful() || clarified.plan().tasks().size() != 1) {
            if (!clarified.successful()) {
                logPlanningFailure(clarified);
            }
            return TurnPreparationResult.direct(
                    "Please clarify only task " + currentTask.taskId() + " with one concrete source or missing detail.");
        }
        TurnTaskPlan updated = applyClarification(
                pending.plan(), pending.currentTaskId(), clarified.plan().tasks().get(0));
        List<String> answers = new ArrayList<>(pending.confirmedAnswers());
        answers.add(context.userInput().trim());
        return bindFinalizeAndRoute(context, updated, nextAttempt, List.copyOf(answers));
    }

    private void logPlanningFailure(StructuredUserTaskPlanner.Result result) {
        log.warn("Turn task planning failed: failure={}", result.failure());
    }

    private TurnPreparationResult resolveApproval(TurnPreparationContext context,
                                                  PendingToolApproval pending) {
        ClarificationResolver.ClarificationReply reply =
                clarificationResolver.resolveActionConfirmation(context.userInput());
        if (reply.outcome() == ClarificationResolver.ReplyOutcome.CANCEL
                || reply.outcome() == ClarificationResolver.ReplyOutcome.NONE_OF_THESE) {
            approvalStore.delete(context.sessionId());
            return TurnPreparationResult.direct("The pending tool action was cancelled.");
        }
        if (reply.outcome() == ClarificationResolver.ReplyOutcome.NEW_TOPIC) {
            approvalStore.delete(context.sessionId());
            String topic = StringUtils.hasText(reply.newTopicText())
                    ? reply.newTopicText() : context.userInput();
            return prepare(new TurnPreparationContext(
                    context.agentId(), context.sessionId(), topic,
                    context.recentVisibleTurns(), context.contextAvailable(),
                    context.contextTruncated(), context.sessionAssetSummary()));
        }
        if (reply.outcome() != ClarificationResolver.ReplyOutcome.SELECT_ONE) {
            return TurnPreparationResult.direct(
                    "Please reply 'confirm' to execute the exact pending tool action, or 'cancel'.");
        }
        if (!validApproval(pending, context.sessionId())) {
            approvalStore.delete(context.sessionId());
            return TurnPreparationResult.failure(
                    "TOOL_APPROVAL_STALE",
                    "The pending tool approval is stale. Please request the action again.");
        }
        TurnExecutionContract approvedContract = approvedContract(pending);
        approvalStore.delete(context.sessionId());
        return TurnPreparationResult.dispatch(approvedContract);
    }

    TurnExecutionContract approvedContract(PendingToolApproval pending) {
        ApprovedToolProposal approved = new ApprovedToolProposal(
                pending.approvalId(), pending.toolName(), pending.canonicalArguments(),
                pending.argumentHash(), pending.descriptorHash(),
                pending.policyVersion(), pending.contractVersion());
        TurnExecutionContract continuation = pending.continuation();
        ToolPolicy tools = new ToolPolicy(
                continuation.tools().allowedTools(),
                continuation.tools().retrievalVisible(),
                approved,
                pending.taskId(),
                pending.taskIndex(),
                pending.budgetSnapshot(),
                pending.cursorSnapshot());
        return new TurnExecutionContract(
                continuation.version(),
                continuation.taskPlan(),
                continuation.clarification(),
                tools,
                continuation.memory(),
                continuation.answer(),
                continuation.ordering());
    }

    boolean validApproval(PendingToolApproval pending) {
        return validApproval(pending, pending == null ? null : pending.sessionId());
    }

    boolean validApproval(PendingToolApproval pending, String expectedSessionId) {
        return pending != null
                && PendingToolApproval.VERSION.equals(pending.version())
                && TurnExecutionContract.VERSION.equals(pending.contractVersion())
                && StringUtils.hasText(expectedSessionId)
                && expectedSessionId.equals(pending.sessionId())
                && !pending.cancelled()
                && pending.expiresAt() != null
                && pending.expiresAt().isAfter(Instant.now())
                && pending.continuation() != null
                && pending.budgetSnapshot() != null
                && AgentRunBudgetSnapshot.VERSION.equals(pending.budgetSnapshot().version())
                && pending.cursorSnapshot() != null
                && StringUtils.hasText(pending.approvalId())
                && StringUtils.hasText(pending.toolName())
                && StringUtils.hasText(pending.argumentHash())
                && StringUtils.hasText(pending.descriptorHash())
                && StringUtils.hasText(pending.planHash())
                && pending.planHash().equals(planHash(pending.continuation()))
                && pending.taskIndex() >= 0
                && pending.taskIndex() < pending.continuation().taskPlan().tasks().size()
                && StringUtils.hasText(pending.taskId())
                && pending.taskId().equals(
                        pending.continuation().taskPlan().tasks().get(pending.taskIndex()).taskId())
                && TurnTaskCursor.isValidSnapshot(
                        pending.continuation().taskPlan(),
                        pending.cursorSnapshot(),
                        pending.taskIndex(),
                        pending.taskId());
    }

    private TurnPreparationResult startClarification(TurnPreparationContext context,
                                                     TurnTaskPlan plan,
                                                     TurnTask task,
                                                     int attempt,
                                                     List<String> answers,
                                                     String question) {
        String requestId = task.evidenceRequests().stream()
                .filter(request -> request.initialStatus()
                        == com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus.NO_AUTHORIZED_SCOPE)
                .map(EvidenceRequest::evidenceRequestId).findFirst().orElse(null);
        clarificationStore.save(new PendingTaskClarification(
                PendingTaskClarification.VERSION,
                context.sessionId(),
                plan,
                task.taskId(),
                requestId,
                List.of(),
                task.missingDimensions(),
                attempt,
                null,
                context.userInput(),
                answers));
        return TurnPreparationResult.direct(question);
    }

    private TurnTaskPlan applyClarification(TurnTaskPlan plan,
                                            String taskId,
                                            TurnTask clarified) {
        List<TurnTask> tasks = plan.tasks().stream().map(task -> {
            if (!task.taskId().equals(taskId)) {
                return task;
            }
            List<EvidenceRequest> requests = java.util.stream.IntStream
                    .range(0, clarified.evidenceRequests().size())
                    .mapToObj(index -> {
                        EvidenceRequest request = clarified.evidenceRequests().get(index);
                        return new EvidenceRequest(
                            taskId + ":E" + (index + 1), request.source(),
                            request.query(), null,
                            com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus.PENDING,
                            null);
                    })
                    .toList();
            return new TurnTask(
                    task.taskId(), clarified.objective(), clarified.operation(), null, null,
                    requests, null, clarified.missingDimensions());
        }).toList();
        return new TurnTaskPlan(TurnTaskPlan.VERSION, tasks);
    }

    private TurnTask firstUnresolved(TurnExecutionContract contract) {
        if (contract.clarification().blocking()) {
            return contract.taskPlan().tasks().stream()
                    .filter(task -> !task.missingDimensions().isEmpty()
                            || task.governanceBinding() != null
                            && (task.governanceBinding().status() == IntentBindingStatus.AMBIGUOUS
                            || task.governanceBinding().status() == IntentBindingStatus.UNRESOLVED_NO_SCOPE
                            || task.governanceBinding().status()
                            == IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE)
                            || contract.taskPlan().tasks().size() > 1
                            && task.executionKind() == TaskExecutionKind.SYSTEM_DIRECT)
                    .findFirst().orElse(contract.taskPlan().tasks().get(0));
        }
        return null;
    }

    private String clarificationQuestion(TurnTask task) {
        if (task.governanceBinding() != null
                && task.governanceBinding().status() == IntentBindingStatus.UNRESOLVED_NO_SCOPE) {
            return "No authorized knowledge-base scope is available for task "
                    + task.taskId() + ". Please clarify the source or narrow the request.";
        }
        if (task.governanceBinding() != null
                && task.governanceBinding().status()
                == IntentBindingStatus.UNRESOLVED_NO_TOOL_SCOPE) {
            return "No authorized tool scope is available for task "
                    + task.taskId() + ". Please choose an allowed action or narrow the request.";
        }
        if (task.executionKind() == TaskExecutionKind.SYSTEM_DIRECT) {
            return "A system command cannot be combined with other tasks. Please send it separately.";
        }
        return "Please clarify task " + task.taskId() + ": " + task.objective();
    }

    private boolean overBudget(TurnTaskPlan plan) {
        long requests = plan.tasks().stream().mapToLong(task -> task.evidenceRequests().size()).sum();
        long web = plan.tasks().stream().flatMap(task -> task.evidenceRequests().stream())
                .filter(request -> request.source() == EvidenceSource.WEB).count();
        long plannedSteps = plan.tasks().stream().mapToLong(task -> {
            if (task.evidenceRequests().isEmpty()) {
                return 1L;
            }
            return (task.evidenceRequests().size()
                    + Math.max(runPolicy.getMaxToolCallsPerStep(), 1) - 1L)
                    / Math.max(runPolicy.getMaxToolCallsPerStep(), 1);
        }).sum() + 1L;
        return web > Math.max(1, webSearchProperties.getMaxCallsPerRun())
                || plannedSteps > runPolicy.getMaxSteps()
                || runPolicy.getMaxTotalToolCalls() > 0
                && requests > runPolicy.getMaxTotalToolCalls();
    }

    private boolean allFailed(TurnExecutionContract contract) {
        return contract.taskPlan().tasks().stream().allMatch(task ->
                task.governanceBinding() != null
                        && task.governanceBinding().status() == IntentBindingStatus.FAILED);
    }

    String planHash(TurnExecutionContract contract) {
        try {
            byte[] bytes = objectMapper.writeValueAsString(contract)
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialize task plan", exception);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
