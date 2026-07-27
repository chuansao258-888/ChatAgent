package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolSource;

import java.util.List;

/**
 * Read-only facade for tool catalog queries used by agent administration.
 */
public interface ToolFacadeService {

    /**
     * Optional tools paired with the registry that owns each of them.
     *
     * <p>This is the only authority on whether an optional tool is in-process or MCP-backed.
     * Callers must not re-derive it from the tool name or implementation class.</p>
     *
     * @return optional tools with an explicit source
     */
    List<SourcedTool> getOptionalSourcedTools();

    /** One optional tool and the registry that produced it. */
    record SourcedTool(Tool tool, ToolSource source) {
    }

    /**
     * Returns every tool known to the registry.
     *
     * @return all tools
     */
    List<Tool> getAllTools();

    /**
     * Returns tools that may be optionally selected by an agent, without their source.
     *
     * <p>Derived from {@link #getOptionalSourcedTools()} so the two can never disagree.</p>
     *
     * @return optional tools
     */
    default List<Tool> getOptionalTools() {
        return getOptionalSourcedTools().stream().map(SourcedTool::tool).toList();
    }

    /**
     * Returns tools that are always attached or otherwise fixed.
     *
     * @return fixed tools
     */
    List<Tool> getFixedTools();
}
