package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.agent.runtime.contract.IntentNodeBinding;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Owns the pending-clarification transition and the identity-preserving merge.
 *
 * <p>This replaces the previous "concatenate the raw reply onto the objective and re-plan the whole
 * turn" path. Re-planning produced a fresh task list whose evidence requests were renumbered, so a
 * clarified turn silently lost task and evidence identity. Here the stored plan is patched in place:
 * task IDs, task order and evidence request IDs are carried through untouched, and only the
 * clarified task's governance binding is replaced with the node the user actually chose.</p>
 *
 * <p>The coordinator never calls {@link StructuredUserTaskPlanner#plan}. Whole-turn re-planning is
 * forbidden for a clarification reply because the user answered one question about one task, not a
 * new request.</p>
 */
@Component
public class TaskClarificationCoordinator {

    private final TaskClarificationStore store;
    private final IntentOperationalProperties properties;

    public TaskClarificationCoordinator(TaskClarificationStore store,
                                        IntentOperationalProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    /** What the user's reply turned out to be, once interpreted. */
    public enum ReplyKind {
        /** An opaque choiceId from a rendered button or a constrained free-text selection. */
        CHOICE,
        CANCEL,
        NONE_OF_THESE,
        NEW_TOPIC,
        /** Free text that no owner has interpreted yet. */
        UNINTERPRETED
    }

    /** Typed result of applying one reply to one pending clarification. */
    public enum Status {
        /** The reply won the CAS; {@code mergedPlan} is ready for governance re-derivation. */
        RESOLVED,
        CANCELLED,
        NEW_TOPIC,
        /** The pending clarification no longer matches its plan; the caller must restart. */
        STALE,
        /** The attempt budget is spent. */
        EXHAUSTED,
        /** Reply came from a different user, or the choice was not one that was offered. */
        REJECTED,
        /** Another reply already resolved this clarification; this one must not dispatch again. */
        ALREADY_RESOLVED,
        /** Free text still needs a constrained interpretation before it can resolve anything. */
        NEEDS_INTERPRETATION,
        /** The reply consumed one attempt and atomically installed a typed follow-up. */
        ASK_AGAIN
    }

    public record Outcome(Status status,
                          TurnTaskPlan mergedPlan,
                          PendingTaskClarification pending,
                          String dispatchKey,
                          int nextAttempt) {
        static Outcome of(Status status) {
            return new Outcome(status, null, null, null, 0);
        }

        static Outcome needsInterpretation(int nextAttempt) {
            return new Outcome(Status.NEEDS_INTERPRETATION, null, null, null, nextAttempt);
        }
    }

    /**
     * Applies one interpreted reply.
     *
     * @param choiceId opaque choice identity for {@link ReplyKind#CHOICE}; never a node ID
     */
    public Outcome apply(TurnPreparationContext context,
                         PendingTaskClarification pending,
                         ReplyKind kind,
                         String choiceId) {
        if (pending == null) {
            return Outcome.of(Status.STALE);
        }
        // Identity is checked before anything else so a reply from another user cannot even consume
        // an attempt against the clarification it does not own.
        if (!sameUser(context, pending)) {
            return Outcome.of(Status.REJECTED);
        }
        if (kind == ReplyKind.CANCEL || kind == ReplyKind.NONE_OF_THESE) {
            store.discard(pending.sessionId(), pending.clarificationId());
            return Outcome.of(Status.CANCELLED);
        }
        if (kind == ReplyKind.NEW_TOPIC) {
            store.discard(pending.sessionId(), pending.clarificationId());
            return Outcome.of(Status.NEW_TOPIC);
        }

        int nextAttempt = pending.attemptCount() + 1;
        if (nextAttempt > properties.boundedMaxClarificationAttempts()) {
            store.discard(pending.sessionId(), pending.clarificationId());
            return Outcome.of(Status.EXHAUSTED);
        }
        if (kind == ReplyKind.UNINTERPRETED) {
            // The attempt is spent but the clarification stays PENDING so a constrained
            // interpreter can still resolve it on the next reply.
            return Outcome.needsInterpretation(nextAttempt);
        }

        TurnTask currentTask = taskOf(pending);
        if (currentTask == null) {
            store.discard(pending.sessionId(), pending.clarificationId());
            return Outcome.of(Status.STALE);
        }
        ClarificationChoice choice = pending.choiceById(choiceId);
        if (choice == null || !StringUtils.hasText(choice.nodeId())) {
            // An unknown choiceId is a rejected reply, not a licence to guess a node.
            return Outcome.of(Status.REJECTED);
        }

        String dispatchKey = UUID.randomUUID().toString();
        TaskClarificationStore.ResolveResult resolved = store.resolve(
                pending.sessionId(), pending.clarificationId(), pending.userId(),
                mergeRouteChoice(pending.plan(), currentTask.taskId(), choice.nodeId()),
                null, replyIdentity(context, choiceId), dispatchKey);
        return switch (resolved.outcome()) {
            case RESOLVED -> new Outcome(
                    Status.RESOLVED,
                    resolved.resolved().plan(),
                    resolved.resolved(),
                    resolved.dispatchKey(),
                    nextAttempt);
            case ALREADY_RESOLVED -> Outcome.of(Status.ALREADY_RESOLVED);
            case IDENTITY_MISMATCH -> Outcome.of(Status.REJECTED);
            case POINTER_MOVED, FOLLOW_UP_EXISTS -> Outcome.of(Status.STALE);
            case EXPIRED, NOT_FOUND -> Outcome.of(Status.STALE);
        };
    }

    /** Atomically spends one attempt and replaces the current clarification with a follow-up. */
    public Outcome followUp(TurnPreparationContext context,
                            PendingTaskClarification pending,
                            TurnTaskPlan plan,
                            List<MissingDimension> missingDimensions,
                            List<String> confirmedAnswers) {
        if (pending == null || !sameUser(context, pending)) {
            return Outcome.of(Status.REJECTED);
        }
        int nextAttempt = pending.attemptCount() + 1;
        if (nextAttempt > properties.boundedMaxClarificationAttempts()) {
            store.discard(pending.sessionId(), pending.clarificationId());
            return Outcome.of(Status.EXHAUSTED);
        }
        PendingTaskClarification next = new PendingTaskClarification(
                UUID.randomUUID().toString(), pending.sessionId(), pending.userId(),
                TaskClarificationState.PENDING, plan, pending.currentTaskId(),
                pending.currentEvidenceRequestId(), pending.choices(), missingDimensions,
                nextAttempt, null, pending.originalInput(), confirmedAnswers, null, null);
        TaskClarificationStore.ResolveResult result = store.resolve(
                pending.sessionId(), pending.clarificationId(), pending.userId(), plan, next,
                replyIdentity(context, null), "");
        return switch (result.outcome()) {
            case RESOLVED -> new Outcome(Status.ASK_AGAIN, plan, next, null, nextAttempt);
            case ALREADY_RESOLVED -> Outcome.of(Status.ALREADY_RESOLVED);
            case IDENTITY_MISMATCH -> Outcome.of(Status.REJECTED);
            case EXPIRED, NOT_FOUND, POINTER_MOVED, FOLLOW_UP_EXISTS -> Outcome.of(Status.STALE);
        };
    }

    /** Applies a planner-owned patch to exactly one task while preserving every stable identity. */
    public TurnTaskPlan mergeTaskPatch(TurnTaskPlan plan, String taskId, TurnTask patchedTask) {
        List<TurnTask> tasks = plan.tasks().stream().map(task -> {
            if (!task.taskId().equals(taskId)) {
                return task;
            }
            if (!task.taskId().equals(patchedTask.taskId())
                    || task.evidenceRequests().size() != patchedTask.evidenceRequests().size()) {
                throw new IllegalArgumentException("Task clarification patch changed stable identity");
            }
            for (int index = 0; index < task.evidenceRequests().size(); index++) {
                if (!task.evidenceRequests().get(index).evidenceRequestId().equals(
                        patchedTask.evidenceRequests().get(index).evidenceRequestId())) {
                    throw new IllegalArgumentException("Task clarification patch changed evidence identity");
                }
            }
            return new TurnTask(task.taskId(), patchedTask.objective(), patchedTask.operation(),
                    null, null, patchedTask.evidenceRequests(), null, patchedTask.missingDimensions());
        }).toList();
        return new TurnTaskPlan(plan.version(), tasks);
    }

    /** Wins the pending CAS for an already merged task-scoped plan. */
    public Outcome resolvePlan(TurnPreparationContext context,
                               PendingTaskClarification pending,
                               TurnTaskPlan mergedPlan) {
        if (pending == null || !sameUser(context, pending)) {
            return Outcome.of(Status.REJECTED);
        }
        int nextAttempt = pending.attemptCount() + 1;
        if (nextAttempt > properties.boundedMaxClarificationAttempts()) {
            store.discard(pending.sessionId(), pending.clarificationId());
            return Outcome.of(Status.EXHAUSTED);
        }
        String dispatchKey = UUID.randomUUID().toString();
        TaskClarificationStore.ResolveResult result = store.resolve(
                pending.sessionId(), pending.clarificationId(), pending.userId(),
                mergedPlan, null, replyIdentity(context, null), dispatchKey);
        return switch (result.outcome()) {
            case RESOLVED -> new Outcome(Status.RESOLVED, mergedPlan, result.resolved(),
                    result.dispatchKey(), nextAttempt);
            case ALREADY_RESOLVED -> Outcome.of(Status.ALREADY_RESOLVED);
            case IDENTITY_MISMATCH -> Outcome.of(Status.REJECTED);
            case EXPIRED, NOT_FOUND, POINTER_MOVED, FOLLOW_UP_EXISTS -> Outcome.of(Status.STALE);
        };
    }

    /**
     * Patches one task's binding in place.
     *
     * <p>Everything else is carried through by reference: task IDs, task order, objectives,
     * operations, evidence request IDs and their sources/queries. Only the clarified task's
     * governance binding changes, and downstream re-derivation fills in the execution kind and tool
     * policy from that binding.</p>
     */
    TurnTaskPlan mergeRouteChoice(TurnTaskPlan plan, String taskId, String chosenNodeId) {
        List<TurnTask> tasks = plan.tasks().stream()
                .map(task -> task.taskId().equals(taskId) ? withResolvedNode(task, chosenNodeId) : task)
                .toList();
        return new TurnTaskPlan(plan.version(), tasks);
    }

    /** Privacy-safe, deterministic identity for same-reply dispatch recovery. */
    static String replyIdentity(TurnPreparationContext context, String submittedChoiceId) {
        if (StringUtils.hasText(submittedChoiceId)) {
            return "choice:" + submittedChoiceId.trim();
        }
        String normalized = context == null || context.userInput() == null ? ""
                : context.userInput().trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            return "text:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private TurnTask withResolvedNode(TurnTask task, String chosenNodeId) {
        // Identity only. Every governance field is left empty on purpose: the binder re-derives the
        // complete binding for this node, so the coordinator never becomes a second authority on
        // node kind, KB scope, allowed tools or system prompt override.
        IntentNodeBinding resolutionMarker = new IntentNodeBinding(
                IntentBindingStatus.MATCHED, chosenNodeId, null, null, List.of(), null,
                List.of(), null, null);
        return new TurnTask(
                task.taskId(),
                task.objective(),
                task.operation(),
                // Execution kind and tool policy are governance, re-derived by the contract builder
                // from the newly resolved binding rather than carried over from the ambiguous state.
                null,
                resolutionMarker,
                task.evidenceRequests(),
                null,
                task.missingDimensions());
    }

    private TurnTask taskOf(PendingTaskClarification pending) {
        if (pending.plan() == null || pending.plan().tasks() == null) {
            return null;
        }
        return pending.plan().tasks().stream()
                .filter(task -> task.taskId().equals(pending.currentTaskId()))
                .findFirst()
                .orElse(null);
    }

    private boolean sameUser(TurnPreparationContext context, PendingTaskClarification pending) {
        return context != null
                && StringUtils.hasText(context.userId())
                && StringUtils.hasText(pending.userId())
                && pending.sessionId().equals(context.sessionId())
                && pending.userId().equals(context.userId());
    }
}
