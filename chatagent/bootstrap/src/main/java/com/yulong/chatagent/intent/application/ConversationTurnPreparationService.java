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
import com.yulong.chatagent.support.dto.ChatMessageDTO;
import com.yulong.chatagent.support.dto.IntentNodeDTO;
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
import java.util.Objects;
import java.util.UUID;

/** Orchestrates v2 task planning, route binding, clarification and dispatch. */
@Component
public class ConversationTurnPreparationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationTurnPreparationService.class);

    private final StructuredUserTaskPlanner taskPlanner;
    private final IntentNodeRouteBinder routeBinder;
    private final TaskQueryFinalizer queryFinalizer;
    private final TurnExecutionContractBuilder contractBuilder;
    private final IntentTreeCacheManager intentTreeCacheManager;
    private final TaskClarificationStore clarificationStore;
    private final TaskClarificationCoordinator clarificationCoordinator;
    private final RouteChoiceReplyInterpreter routeChoiceReplyInterpreter;
    private final TaskClarificationControlInterpreter clarificationControlInterpreter;
    private final PendingToolApprovalStore approvalStore;
    private final ToolApprovalReplyInterpreter toolApprovalReplyInterpreter;
    private final SystemIntentResponseRenderer systemRenderer;
    private final AgentRunPolicy runPolicy;
    private final WebSearchProperties webSearchProperties;
    private final ObjectMapper objectMapper;
    private final IntentStructuralDiagnostics structuralDiagnostics;

    public ConversationTurnPreparationService(StructuredUserTaskPlanner taskPlanner,
                                              IntentNodeRouteBinder routeBinder,
                                              TaskQueryFinalizer queryFinalizer,
                                              TurnExecutionContractBuilder contractBuilder,
                                              IntentTreeCacheManager intentTreeCacheManager,
                                              TaskClarificationStore clarificationStore,
                                              TaskClarificationCoordinator clarificationCoordinator,
                                              RouteChoiceReplyInterpreter routeChoiceReplyInterpreter,
                                              TaskClarificationControlInterpreter clarificationControlInterpreter,
                                              PendingToolApprovalStore approvalStore,
                                              ToolApprovalReplyInterpreter toolApprovalReplyInterpreter,
                                              SystemIntentResponseRenderer systemRenderer,
                                              AgentRunPolicyProperties runPolicyProperties,
                                              WebSearchProperties webSearchProperties,
                                              ObjectMapper objectMapper,
                                              IntentStructuralDiagnostics structuralDiagnostics) {
        this.taskPlanner = taskPlanner;
        this.routeBinder = routeBinder;
        this.queryFinalizer = queryFinalizer;
        this.contractBuilder = contractBuilder;
        this.intentTreeCacheManager = intentTreeCacheManager;
        this.clarificationStore = clarificationStore;
        this.clarificationCoordinator = clarificationCoordinator;
        this.routeChoiceReplyInterpreter = routeChoiceReplyInterpreter;
        this.clarificationControlInterpreter = clarificationControlInterpreter;
        this.approvalStore = approvalStore;
        this.toolApprovalReplyInterpreter = toolApprovalReplyInterpreter;
        this.systemRenderer = systemRenderer;
        this.runPolicy = AgentRunPolicy.react(runPolicyProperties);
        this.webSearchProperties = webSearchProperties;
        this.objectMapper = objectMapper;
        this.structuralDiagnostics = structuralDiagnostics;
    }

    public TurnPreparationResult prepare(String agentId, String sessionId, String userInput) {
        return prepare(new TurnPreparationContext(
                agentId, sessionId, null, userInput, List.of(), false, false, null));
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
        PendingTaskClarification pending = clarificationStore.findCurrent(context.sessionId());
        if (pending != null) {
            if (pending.state() == TaskClarificationState.RESOLVED
                    && StringUtils.hasText(pending.dispatchKey())) {
                ChatMessageDTO.TaskClarificationMetadata submitted = context.userMessageMetadata() == null
                        ? null : context.userMessageMetadata().getTaskClarification();
                String selectedChoiceId = submitted == null ? null : submitted.selectedChoiceId();
                String replyIdentity = TaskClarificationCoordinator.replyIdentity(
                        context, selectedChoiceId);
                if (!Objects.equals(pending.userId(), context.userId())
                        || !replyIdentity.equals(pending.resolvedReplyIdentity())) {
                    return TurnPreparationResult.failure(
                            "TASK_CLARIFICATION_CONFLICT_OR_STALE",
                            "This reply does not match the clarification being recovered. Please retry the current request.");
                }
                TurnPreparationResult recovered = bindFinalizeAndRoute(
                        context, pending.plan(), pending.attemptCount(), pending.confirmedAnswers());
                TurnPreparationResult result = recovered.executionContract() == null ? recovered
                        : TurnPreparationResult.dispatch(recovered.executionContract(),
                        pending.clarificationId(), pending.dispatchKey());
                return result.withResolvedClarification(pending.clarificationId())
                        .withUserReplyMetadata(clarificationReplyMetadata(
                                context, pending, result));
            }
            TurnPreparationResult resolved = resolveClarification(context, pending);
            return resolved.withUserReplyMetadata(clarificationReplyMetadata(
                    context, pending, resolved));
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
        // IRN-PHASE-01 diagnostic: closed-vocabulary planner/tree structural shape emitted after a
        // successful plan and before route binding. It never leaves this method and never re-loads
        // the tree, re-validates quality, or calls a model. Field names are fixed lower-camel.
        structuralDiagnostics.logStructuralShape(planned, currentTree);
        IntentNodeRouteBinder.Result bound = routeBinder.bind(context.agentId(), planned, currentTree);
        if (bound.plan() == null) {
            logFinalTurnBranch("ROUTE_BINDING_FAILED");
            return TurnPreparationResult.failure(
                    "ROUTE_BINDING_FAILED",
                    "I could not safely bind the requested tasks. Please try again.");
        }
        TurnTaskPlan finalized = queryFinalizer.finalizeQueries(bound.plan());
        TurnExecutionContract contract = contractBuilder.build(finalized);

        TurnTask unresolved = firstUnresolved(contract);
        if (unresolved != null) {
            logFinalTurnBranch("CLARIFICATION");
            return startClarification(
                    context, finalized, unresolved, clarificationAttempt,
                    confirmedAnswers, clarificationQuestion(unresolved));
        }
        if (allFailed(contract)) {
            logFinalTurnBranch("ALL_FAILED");
            return TurnPreparationResult.failure(
                    "ROUTE_BINDING_FAILED",
                    "None of the requested tasks can be executed safely with the available scope.");
        }
        if (contract.taskPlan().tasks().size() == 1
                && contract.taskPlan().tasks().get(0).executionKind() == TaskExecutionKind.SYSTEM_DIRECT) {
            logFinalTurnBranch("SYSTEM_DIRECT");
            TurnTask task = contract.taskPlan().tasks().get(0);
            return TurnPreparationResult.direct(
                    systemRenderer.render(task.governanceBinding(), task.objective()),
                    task.objective());
        }
        logFinalTurnBranch("DISPATCH");
        return TurnPreparationResult.dispatch(contract);
    }

    private TurnPreparationResult resolveClarification(TurnPreparationContext context,
                                                       PendingTaskClarification pending) {
        TurnTask currentTask = pending.plan().tasks().stream()
                .filter(task -> task.taskId().equals(pending.currentTaskId()))
                .findFirst().orElse(null);
        if (currentTask == null) {
            clarificationStore.discardCurrent(context.sessionId());
            return TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_STALE",
                    "The pending task clarification is stale. Please send the request again.");
        }

        TaskClarificationControlInterpreter.Result control =
                clarificationControlInterpreter.interpret(context.userInput());
        if (control.outcome() == TaskClarificationControlInterpreter.Outcome.CANCEL
                || control.outcome() == TaskClarificationControlInterpreter.Outcome.NONE_OF_THESE) {
            TaskClarificationCoordinator.Outcome outcome = clarificationCoordinator.apply(
                    context, pending,
                    control.outcome() == TaskClarificationControlInterpreter.Outcome.CANCEL
                            ? TaskClarificationCoordinator.ReplyKind.CANCEL
                            : TaskClarificationCoordinator.ReplyKind.NONE_OF_THESE,
                    null);
            return outcome.status() == TaskClarificationCoordinator.Status.REJECTED
                    ? rejectedClarification() : TurnPreparationResult.direct("The pending task plan was cancelled.");
        }
        if (control.outcome() == TaskClarificationControlInterpreter.Outcome.NEW_TOPIC) {
            TaskClarificationCoordinator.Outcome outcome = clarificationCoordinator.apply(
                    context, pending, TaskClarificationCoordinator.ReplyKind.NEW_TOPIC, null);
            if (outcome.status() == TaskClarificationCoordinator.Status.REJECTED) {
                return rejectedClarification();
            }
            String topic = StringUtils.hasText(control.newTopicText())
                    ? control.newTopicText() : context.userInput();
            return prepare(new TurnPreparationContext(
                    context.agentId(), context.sessionId(), context.userId(), topic,
                    context.recentVisibleTurns(), context.contextAvailable(),
                    context.contextTruncated(), context.sessionAssetSummary(), null));
        }

        ChatMessageDTO.TaskClarificationMetadata submitted = context.userMessageMetadata() == null
                ? null : context.userMessageMetadata().getTaskClarification();
        if (submitted != null && StringUtils.hasText(submitted.selectedChoiceId())) {
            if (!pending.clarificationId().equals(submitted.clarificationId())) {
                return rejectedClarification();
            }
            return completeClarification(context, clarificationCoordinator.apply(
                    context, pending, TaskClarificationCoordinator.ReplyKind.CHOICE,
                    submitted.selectedChoiceId()));
        }

        if (!pending.choices().isEmpty()) {
            RouteChoiceReplyInterpreter.Result interpreted = routeChoiceReplyInterpreter.interpret(
                    currentTask, pending.choices(), context.userInput());
            if (interpreted.failure() != RouteChoiceReplyInterpreter.Failure.NONE) {
                return TurnPreparationResult.failure(
                        "TASK_CLARIFICATION_INTERPRETATION_FAILED",
                        "I could not interpret that clarification reply safely. Please try the same clarification again.");
            }
            if (interpreted.outcome() == RouteChoiceReplyInterpreter.Outcome.STILL_AMBIGUOUS) {
                return followUpClarification(context, pending, pending.plan(), pending.missingDimensions());
            }
            if (interpreted.outcome() == RouteChoiceReplyInterpreter.Outcome.NONE_OF_THESE) {
                return completeClarification(context, clarificationCoordinator.apply(
                        context, pending, TaskClarificationCoordinator.ReplyKind.NONE_OF_THESE, null));
            }
            return completeClarification(context, clarificationCoordinator.apply(
                    context, pending, TaskClarificationCoordinator.ReplyKind.CHOICE,
                    interpreted.choiceId()));
        }

        StructuredUserTaskPlanner.PatchResult patched =
                taskPlanner.patchTask(currentTask, context.userInput());
        if (!patched.successful()) {
            return TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_INTERPRETATION_FAILED",
                    "I could not apply that clarification detail safely. Please try the same clarification again.");
        }
        TurnTaskPlan updated;
        try {
            updated = clarificationCoordinator.mergeTaskPatch(
                    pending.plan(), pending.currentTaskId(), patched.task());
        } catch (IllegalArgumentException invalidPatch) {
            return rejectedClarification();
        }
        List<String> answers = new ArrayList<>(pending.confirmedAnswers());
        answers.add(context.userInput().trim());
        if (!patched.task().missingDimensions().isEmpty()) {
            return followUpClarification(
                    context, pending, updated, patched.task().missingDimensions(), List.copyOf(answers));
        }
        return completeClarification(
                context, clarificationCoordinator.resolvePlan(context, pending, updated));
    }

    private TurnPreparationResult followUpClarification(TurnPreparationContext context,
                                                        PendingTaskClarification pending,
                                                        TurnTaskPlan plan,
                                                        List<MissingDimension> missingDimensions) {
        return followUpClarification(
                context, pending, plan, missingDimensions, pending.confirmedAnswers());
    }

    private TurnPreparationResult followUpClarification(TurnPreparationContext context,
                                                        PendingTaskClarification pending,
                                                        TurnTaskPlan plan,
                                                        List<MissingDimension> missingDimensions,
                                                        List<String> answers) {
        TaskClarificationCoordinator.Outcome outcome = clarificationCoordinator.followUp(
                context, pending, plan, missingDimensions, answers);
        if (outcome.status() == TaskClarificationCoordinator.Status.ASK_AGAIN) {
            return clarificationDirect(outcome.pending(), clarificationQuestion(
                    plan.tasks().stream().filter(task -> task.taskId().equals(pending.currentTaskId()))
                            .findFirst().orElse(plan.tasks().get(0))));
        }
        return completeClarification(context, outcome);
    }

    private TurnPreparationResult completeClarification(TurnPreparationContext context,
                                                        TaskClarificationCoordinator.Outcome outcome) {
        return switch (outcome.status()) {
            case RESOLVED -> {
                TurnPreparationResult prepared = bindFinalizeAndRoute(
                        context, outcome.mergedPlan(), outcome.nextAttempt(), List.of());
                if (prepared.executionContract() != null) {
                    yield TurnPreparationResult.dispatch(
                            prepared.executionContract(), outcome.pending().clarificationId(),
                            outcome.dispatchKey());
                }
                // Direct/failure replies still need durable message persistence before the recovery
                // pointer may be cleared. The transactional conversation owner finalizes after commit.
                yield prepared.withResolvedClarification(outcome.pending().clarificationId());
            }
            case CANCELLED -> TurnPreparationResult.direct("The pending task plan was cancelled.");
            case NEW_TOPIC -> TurnPreparationResult.direct("The pending task plan was replaced.");
            case EXHAUSTED -> TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_EXHAUSTED",
                    "I could not resolve the task safely after the allowed clarification attempts.");
            case ALREADY_RESOLVED -> TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_ALREADY_RESOLVED", "This clarification was already resolved.");
            case REJECTED -> rejectedClarification();
            case STALE -> TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_STALE", "The pending task clarification is stale.");
            case NEEDS_INTERPRETATION, ASK_AGAIN -> TurnPreparationResult.direct(
                    "Please clarify the pending task with one concrete answer.");
        };
    }

    private TurnPreparationResult rejectedClarification() {
        return TurnPreparationResult.failure(
                "TASK_CLARIFICATION_REJECTED", "That clarification reply is not valid for this request.");
    }

    private void logPlanningFailure(StructuredUserTaskPlanner.Result result) {
        // Only the fixed failure and stage enums are logged. The diagnostic stage is closed-vocabulary
        // internal evidence; user input, prompt, provider content, JSON fragments, IDs, and exception
        // messages are never part of this warning.
        log.warn("Turn task planning failed: failure={}, stage={}",
                result.failure(), result.stage());
    }

    // ---- IRN-PHASE-01 final-branch diagnostic ------------------------------------
    //
    // The shared planner/tree shape is owned by IntentStructuralDiagnostics. This remaining DEBUG
    // line observes only the final branch already chosen on this call path and never changes the
    // returned plan, binding, contract, or clarification.

    /**
     * IRN-PHASE-01 final turn branch. Emitted once per routed turn from the fixed vocabulary
     * {@code ROUTE_BINDING_FAILED, CLARIFICATION, ALL_FAILED, SYSTEM_DIRECT, DISPATCH}. The branch is
     * a closed-enum summary of which terminal path this turn took; it never carries identities or text.
     */
    private void logFinalTurnBranch(String branch) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug("Turn route final branch: branch={}", branch);
    }

    private TurnPreparationResult resolveApproval(TurnPreparationContext context,
                                                  PendingToolApproval pending) {
        ToolApprovalReplyInterpreter.Result reply =
                toolApprovalReplyInterpreter.interpret(context.userInput());
        if (reply.outcome() == ToolApprovalReplyInterpreter.Outcome.CANCEL) {
            approvalStore.delete(context.sessionId());
            return TurnPreparationResult.direct("The pending tool action was cancelled.");
        }
        if (reply.outcome() == ToolApprovalReplyInterpreter.Outcome.NEW_TOPIC) {
            approvalStore.delete(context.sessionId());
            String topic = StringUtils.hasText(reply.newTopicText())
                    ? reply.newTopicText() : context.userInput();
            return prepare(new TurnPreparationContext(
                    context.agentId(), context.sessionId(), context.userId(), topic,
                    context.recentVisibleTurns(), context.contextAvailable(),
                    context.contextTruncated(), context.sessionAssetSummary()));
        }
        if (reply.outcome() != ToolApprovalReplyInterpreter.Outcome.CONFIRM) {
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
        // Ambiguity candidates survive from the single classifier call into the pending
        // clarification; re-classifying or guessing them later would break the one-call contract.
        List<String> candidateNodeIds = task.governanceBinding() == null
                ? List.of() : task.governanceBinding().ambiguousNodeIds();
        // Each ambiguous node becomes an opaque choice. The node ID stays server-side so a client
        // can only ever submit a choiceId the binder actually offered.
        List<ClarificationChoice> choices = new ArrayList<>();
        CurrentIntentTree tree = intentTreeCacheManager.loadCurrentTree(context.agentId());
        for (int index = 0; index < candidateNodeIds.size(); index++) {
            IntentNodeDTO node = tree == null ? null : tree.findNode(candidateNodeIds.get(index));
            String label = node == null || !StringUtils.hasText(node.getName())
                    ? "Option " + (index + 1) : node.getName();
            String path = node == null ? label : tree.pathTo(node.getId()).stream()
                    .map(IntentNodeDTO::getName)
                    .filter(StringUtils::hasText)
                    .collect(java.util.stream.Collectors.joining(" / "));
            choices.add(new ClarificationChoice(
                    UUID.randomUUID().toString(), label,
                    node == null ? null : node.getDescription(), path, candidateNodeIds.get(index)));
        }
        PendingTaskClarification pending = new PendingTaskClarification(
                UUID.randomUUID().toString(),
                context.sessionId(),
                context.userId(),
                TaskClarificationState.PENDING,
                plan,
                task.taskId(),
                requestId,
                List.copyOf(choices),
                task.missingDimensions(),
                attempt,
                null,
                context.userInput(),
                answers,
                null,
                null);
        if (clarificationStore.create(pending) != TaskClarificationStore.CreateOutcome.CREATED) {
            return TurnPreparationResult.failure(
                    "TASK_CLARIFICATION_CONFLICT",
                    "Another clarification is already pending for this conversation.");
        }
        PendingTaskClarification stored = clarificationStore.findById(
                pending.sessionId(), pending.clarificationId());
        return clarificationDirect(stored == null ? pending : stored, question);
    }

    private TurnPreparationResult clarificationDirect(PendingTaskClarification pending, String question) {
        String kind = pending.choices().isEmpty() ? "MISSING_DETAIL_FREE_TEXT" : "ROUTE_CHOICE";
        List<ChatMessageDTO.TaskClarificationChoiceView> views = pending.choices().stream()
                .map(choice -> new ChatMessageDTO.TaskClarificationChoiceView(
                        choice.choiceId(), choice.label(), choice.description(), choice.path()))
                .toList();
        ChatMessageDTO.TaskClarificationMetadata clarification =
                new ChatMessageDTO.TaskClarificationMetadata(
                        true, pending.clarificationId(), kind, "PENDING", views, null);
        return TurnPreparationResult.direct(question,
                ChatMessageDTO.MetaData.builder().taskClarification(clarification).build());
    }

    private ChatMessageDTO.MetaData clarificationReplyMetadata(TurnPreparationContext context,
                                                               PendingTaskClarification pending,
                                                               TurnPreparationResult result) {
        ChatMessageDTO.TaskClarificationMetadata submitted = context.userMessageMetadata() == null
                ? null : context.userMessageMetadata().getTaskClarification();
        String selectedChoiceId = submitted == null ? null : submitted.selectedChoiceId();
        String kind = pending.choices().isEmpty() ? "MISSING_DETAIL_FREE_TEXT" : "ROUTE_CHOICE";
        String status = "TASK_CLARIFICATION_INTERPRETATION_FAILED".equals(result.failureCode())
                ? "PENDING" : "REPLIED";
        return ChatMessageDTO.MetaData.builder()
                .taskClarification(new ChatMessageDTO.TaskClarificationMetadata(
                        true, pending.clarificationId(), kind, status, List.of(), selectedChoiceId,
                        result.effectiveRequest()))
                .build();
    }

    public void finalizeClarificationDispatch(String sessionId, String clarificationId) {
        clarificationStore.finalizeDispatch(sessionId, clarificationId);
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
