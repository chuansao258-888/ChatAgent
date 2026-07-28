package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;

import java.time.Instant;
import java.util.List;

/**
 * One pending pre-execution task clarification, identified by {@code clarificationId}.
 *
 * <p>This is the payload of the primary hash. It never stores tool approval data: a task
 * selection must not be able to approve a tool, so that lives in its own store and coordinator.</p>
 *
 * <p>{@code userId} is retained so a reply from a different user or session can be rejected
 * rather than silently resolving someone else's clarification. {@code dispatchKey} is the single
 * idempotent identity for the outbox: a retry of the same reply reuses it instead of creating a
 * second dispatch. {@code resolvedReplyIdentity} is a privacy-safe identity derived from the
 * winning opaque choice or normalized free text; recovery must match it before replaying the
 * stored plan.</p>
 */
public record PendingTaskClarification(
        String clarificationId,
        String sessionId,
        String userId,
        TaskClarificationState state,
        TurnTaskPlan plan,
        String currentTaskId,
        String currentEvidenceRequestId,
        List<ClarificationChoice> choices,
        List<MissingDimension> missingDimensions,
        int attemptCount,
        Instant expiresAt,
        String originalInput,
        List<String> confirmedAnswers,
        String dispatchKey,
        String resolvedReplyIdentity
) {
    public PendingTaskClarification {
        state = state == null ? TaskClarificationState.PENDING : state;
        choices = choices == null ? List.of() : List.copyOf(choices);
        missingDimensions = missingDimensions == null ? List.of() : List.copyOf(missingDimensions);
        confirmedAnswers = confirmedAnswers == null ? List.of() : List.copyOf(confirmedAnswers);
    }

    /** Resolves a submitted opaque choice id against the stored choice set, or null when unknown. */
    public ClarificationChoice choiceById(String choiceId) {
        if (choiceId == null) {
            return null;
        }
        return choices.stream()
                .filter(choice -> choiceId.equals(choice.choiceId()))
                .findFirst()
                .orElse(null);
    }
}
