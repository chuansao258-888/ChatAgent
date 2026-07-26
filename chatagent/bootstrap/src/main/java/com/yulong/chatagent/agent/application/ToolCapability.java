package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolEffectClass;

/**
 * One tool an assistant may currently use, described without exposing transport or callbacks.
 *
 * <p>Route governance reads this to decide whether an intent node is compatible; the runtime
 * reads the same value to materialize callbacks. Neither side re-derives availability.</p>
 */
public record ToolCapability(
        String backendName,
        String description,
        ToolEffectClass effectClass,
        boolean requiresConfirmation,
        Source source,
        Tool tool
) {
    public enum Source {
        /** Always attached; not subject to the Agent allowlist or MCP rollout. */
        FIXED_SYSTEM,
        /** Optional in-process tool gated by feature availability and the Agent allowlist. */
        OPTIONAL_SYSTEM,
        /** MCP-backed tool gated by server/catalog state, the Agent allowlist and MCP rollout. */
        MCP
    }
}
