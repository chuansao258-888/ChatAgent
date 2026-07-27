package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.ScopePolicy;

import java.util.List;

/**
 * Governance attached to one planned task.
 *
 * <p>{@code ambiguousNodeIds} is only populated for {@link IntentBindingStatus#AMBIGUOUS} and
 * carries the competing candidates the classifier could not separate. It is a server-side fact
 * used to build a clarification: a client never submits a node ID to authorize anything.</p>
 */
public record IntentNodeBinding(
        IntentBindingStatus status,
        String nodeId,
        IntentKind nodeKind,
        String pathLabel,
        List<String> scopedKbIds,
        ScopePolicy scopePolicy,
        List<String> allowedTools,
        String systemPromptOverride,
        String reasonCode,
        List<String> ambiguousNodeIds
) {
    public IntentNodeBinding {
        status = status == null ? IntentBindingStatus.UNMATCHED : status;
        scopedKbIds = scopedKbIds == null ? List.of() : List.copyOf(scopedKbIds);
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
        ambiguousNodeIds = ambiguousNodeIds == null ? List.of() : List.copyOf(ambiguousNodeIds);
    }

    /** Every binding except AMBIGUOUS carries no competing candidates. */
    public IntentNodeBinding(IntentBindingStatus status,
                             String nodeId,
                             IntentKind nodeKind,
                             String pathLabel,
                             List<String> scopedKbIds,
                             ScopePolicy scopePolicy,
                             List<String> allowedTools,
                             String systemPromptOverride,
                             String reasonCode) {
        this(status, nodeId, nodeKind, pathLabel, scopedKbIds, scopePolicy,
                allowedTools, systemPromptOverride, reasonCode, List.of());
    }

    public static IntentNodeBinding unmatched() {
        return new IntentNodeBinding(
                IntentBindingStatus.UNMATCHED, null, null, null,
                List.of(), null, List.of(), null, "NO_INTENT_NODE_MATCH");
    }
}
