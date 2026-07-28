package com.yulong.chatagent.intent.application;

/**
 * Lifecycle of one task clarification.
 *
 * <p>The transition {@code PENDING -> RESOLVED} is the only legal one and is performed by a
 * multi-key Lua CAS so that exactly one reply can win. There is deliberately no version,
 * snapshot, or generation concept: the clarificationId primary hash is the sole state
 * authority and the session pointer only supports discovery and dispatch recovery.</p>
 */
public enum TaskClarificationState {
    PENDING,
    RESOLVED
}
