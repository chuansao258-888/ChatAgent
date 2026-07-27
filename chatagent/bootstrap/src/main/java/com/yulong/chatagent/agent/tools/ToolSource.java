package com.yulong.chatagent.agent.tools;

/**
 * Where one currently usable tool came from.
 *
 * <p>The registry that produced the tool declares this. It is never inferred from a tool name:
 * an ordinary System tool may legitimately be called {@code mcp_something}, and an MCP server may
 * expose a tool whose normalized name carries no prefix.</p>
 */
public enum ToolSource {

    /** Always attached; not subject to the Agent allowlist or MCP rollout. */
    FIXED_SYSTEM,

    /** Optional in-process tool gated by feature availability and the Agent allowlist. */
    OPTIONAL_SYSTEM,

    /** MCP-backed tool gated by server/catalog state, the Agent allowlist and MCP rollout. */
    MCP
}
