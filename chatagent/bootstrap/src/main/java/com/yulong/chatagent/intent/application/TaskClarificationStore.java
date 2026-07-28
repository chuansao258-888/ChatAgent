package com.yulong.chatagent.intent.application;

import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;

/**
 * Ownership boundary for pending task clarifications.
 *
 * <p>The clarificationId primary hash is the state authority. The session pointer exists only so a
 * reply that carries no metadata can still discover the current clarification, and so a process
 * that died between the CAS and the outbox insert can recover; it is never a second source of
 * truth.</p>
 *
 * <p>Every mutating operation returns an explicit typed outcome. Redis mutation counts are not a
 * success signal — {@code ZADD XX} returns 0 when it updates an existing member, and the same
 * ambiguity applies to {@code HSET} on an existing field (see {@code PK-016}).</p>
 */
public interface TaskClarificationStore {

    /** Outcome of creating a clarification and pointing the session at it. */
    enum CreateOutcome { CREATED, ALREADY_EXISTS }

    /** Outcome of the single legal {@code PENDING -> RESOLVED} transition. */
    enum ResolveOutcome {
        /** This reply won the CAS and owns the resulting dispatch identity. */
        RESOLVED,
        /** No primary hash for that clarificationId; a dangling pointer was repaired. */
        NOT_FOUND,
        /** Another reply already won; this one must not produce a second dispatch. */
        ALREADY_RESOLVED,
        /** Reply came from a different user or session than the one that was asked. */
        IDENTITY_MISMATCH,
        /** The session has already moved to another clarification. */
        POINTER_MOVED,
        /** The requested follow-up identity already exists and was not overwritten. */
        FOLLOW_UP_EXISTS,
        /** The clarification outlived its TTL before this reply arrived. */
        EXPIRED
    }

    /** Outcome of closing the legacy retry window once the outbox insert succeeded. */
    enum FinalizeOutcome { FINALIZED, POINTER_ALREADY_MOVED }

    CreateOutcome create(PendingTaskClarification pending);

    /** Reads by primary identity; null when absent or expired. */
    PendingTaskClarification findById(String sessionId, String clarificationId);

    /**
     * Reads whatever the session pointer currently designates, repairing the pointer when it
     * designates a clarification whose primary hash no longer exists.
     */
    PendingTaskClarification findCurrent(String sessionId);

    /**
     * Atomically transitions one clarification to {@code RESOLVED} and, in the same script,
     * either creates the follow-up clarification and switches the pointer to it, or removes the
     * pointer when nothing further needs asking.
     *
     * @param followUp the next clarification to ask, or null when this reply completes the chain
     * @param resolvedReplyIdentity privacy-safe identity of the reply that wins this transition
     */
    default ResolveResult resolve(String sessionId,
                                  String clarificationId,
                                  String userId,
                                  PendingTaskClarification followUp,
                                  String resolvedReplyIdentity,
                                  String dispatchKey) {
        return resolve(sessionId, clarificationId, userId, null, followUp,
                resolvedReplyIdentity, dispatchKey);
    }

    ResolveResult resolve(String sessionId,
                          String clarificationId,
                          String userId,
                          TurnTaskPlan resolvedPlan,
                          PendingTaskClarification followUp,
                          String resolvedReplyIdentity,
                          String dispatchKey);

    /** Clears the recovery pointer after the outbox insert succeeded, if it still points here. */
    FinalizeOutcome finalizeDispatch(String sessionId, String clarificationId);

    /**
     * Abandons a clarification without resolving it — cancel, none-of-these, or an explicit topic
     * switch. Primary hash and pointer are removed together so neither is orphaned.
     */
    void discard(String sessionId, String clarificationId);

    /**
     * Abandons whatever the session pointer currently designates. Used where only the session is
     * known, such as clearing a stale clarification before a fresh dispatch.
     */
    void discardCurrent(String sessionId);

    /**
     * Result of a resolve attempt. {@code dispatchKey} is populated only for {@code RESOLVED} and
     * is the idempotent identity a retry of the same reply must reuse.
     */
    record ResolveResult(ResolveOutcome outcome, PendingTaskClarification resolved, String dispatchKey) {
        static ResolveResult of(ResolveOutcome outcome) {
            return new ResolveResult(outcome, null, null);
        }
    }
}
