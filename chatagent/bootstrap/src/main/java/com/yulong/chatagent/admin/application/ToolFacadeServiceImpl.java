package com.yulong.chatagent.admin.application;

import com.yulong.chatagent.agent.application.ToolFacadeService;

import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolSource;
import com.yulong.chatagent.agent.tools.ToolType;
import com.yulong.chatagent.agent.tools.WebSearchTools;
import com.yulong.chatagent.mcp.runtime.McpRuntimeToolRegistry;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Default implementation of tool catalog queries backed by Spring-managed tool beans.
 */
@Service
@AllArgsConstructor
public class ToolFacadeServiceImpl implements ToolFacadeService {

    private final List<Tool> tools;
    private final McpRuntimeToolRegistry mcpRuntimeToolRegistry;

    @Override
    public List<Tool> getAllTools() {
        List<Tool> allTools = new ArrayList<>(tools.stream()
                .filter(this::isVisible)
                .toList());
        allTools.addAll(mcpRuntimeToolRegistry.getOptionalTools());
        return List.copyOf(allTools);
    }

    /**
     * The source comes from which registry produced the tool: Spring-managed {@code OPTIONAL}
     * beans are in-process System tools, and everything in the MCP runtime registry is MCP-backed.
     * A tool name is never consulted.
     */
    @Override
    public List<SourcedTool> getOptionalSourcedTools() {
        List<SourcedTool> optionalTools = new ArrayList<>(getToolsByType(ToolType.OPTIONAL).stream()
                .map(tool -> new SourcedTool(tool, ToolSource.OPTIONAL_SYSTEM))
                .toList());
        mcpRuntimeToolRegistry.getOptionalTools()
                .forEach(tool -> optionalTools.add(new SourcedTool(tool, ToolSource.MCP)));
        return List.copyOf(optionalTools);
    }

    @Override
    public List<Tool> getFixedTools() {
        return getToolsByType(ToolType.FIXED);
    }

    /**
     * Filters the full tool list by tool type.
     *
     * @param type target tool type
     * @return matching tools
     */
    private List<Tool> getToolsByType(ToolType type) {
        return tools.stream()
                .filter(tool -> tool.getType().equals(type))
                .filter(this::isVisible)
                .toList();
    }

    private boolean isVisible(Tool tool) {
        if (tool instanceof WebSearchTools webSearchTools) {
            return webSearchTools.isAvailable();
        }
        return true;
    }
}
