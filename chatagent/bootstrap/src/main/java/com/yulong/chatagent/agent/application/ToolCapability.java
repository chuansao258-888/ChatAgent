package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.tools.DeadlineMode;
import com.yulong.chatagent.agent.tools.ToolEffectClass;
import com.yulong.chatagent.agent.tools.ToolSource;

import java.util.List;

/**
 * One tool an assistant may currently use, described once for every reader.
 *
 * <p>Route governance decides intent-node compatibility from this, the runtime materializes
 * callbacks from this, and the MCP safety prompt reads {@link #source()} from this. No reader
 * re-derives provenance, model-facing naming or availability on its own, and in particular no
 * reader infers the source from a name prefix.</p>
 *
 * <p>{@code functions} is the model-facing projection: one entry per callback the model can
 * actually invoke for this tool. A tool that exposes no callable function is not
 * {@link #available()} and never reaches the model or route compatibility.</p>
 */
public record ToolCapability(
        String backendName,
        String description,
        ToolEffectClass effectClass,
        DeadlineMode deadlineMode,
        boolean requiresConfirmation,
        int perRunDispatchCap,
        ToolSource source,
        List<ToolFunction> functions
) {
    public ToolCapability {
        functions = functions == null ? List.of() : List.copyOf(functions);
    }

    /** Whether the model can currently call this tool at all. */
    public boolean available() {
        return !functions.isEmpty();
    }

    public List<String> modelFacingNames() {
        return functions.stream().map(ToolFunction::modelFacingName).toList();
    }

    /**
     * One model-facing function of a tool.
     *
     * @param modelFacingName the exact {@code ToolDefinition.name()} the model calls
     * @param description     the description the model sees
     * @param inputSchema     the JSON schema the model must satisfy
     */
    public record ToolFunction(String modelFacingName, String description, String inputSchema) {
    }
}
