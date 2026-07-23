package com.yulong.chatagent.agent.runtime.contract;

import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.ScopePolicy;

import java.util.List;

public record IntentNodeBinding(
        IntentBindingStatus status,
        String nodeId,
        IntentKind nodeKind,
        String pathLabel,
        List<String> scopedKbIds,
        ScopePolicy scopePolicy,
        List<String> allowedTools,
        String systemPromptOverride,
        String reasonCode
) {
    public IntentNodeBinding {
        status = status == null ? IntentBindingStatus.UNMATCHED : status;
        scopedKbIds = scopedKbIds == null ? List.of() : List.copyOf(scopedKbIds);
        allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
    }

    public static IntentNodeBinding unmatched() {
        return new IntentNodeBinding(
                IntentBindingStatus.UNMATCHED, null, null, null,
                List.of(), null, List.of(), null, "NO_INTENT_NODE_MATCH");
    }
}
