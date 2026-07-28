package com.yulong.chatagent.intent.application;

/**
 * One selectable option in a route clarification.
 *
 * <p>{@code choiceId} is the only identity the client ever sees or submits. {@code nodeId} stays
 * server-side: a client that could submit a node ID would be choosing a route the binder never
 * offered, so it is resolved from the stored choice set instead of trusted from the request.</p>
 */
public record ClarificationChoice(
        String choiceId,
        String label,
        String description,
        String path,
        String nodeId
) {
    /** Compatibility constructor for server-side tests that do not need presentation fields. */
    public ClarificationChoice(String choiceId, String label, String nodeId) {
        this(choiceId, label, null, label, nodeId);
    }
}
