package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.mcp.runtime.McpRolloutPolicy;
import com.yulong.chatagent.mcp.runtime.McpToolWrapper;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * The single authority for which tools an assistant may currently use.
 *
 * <p>The base catalog answers "what exists and is permitted for this assistant" only. It
 * deliberately does not read the turn contract, a task, or planned evidence sources: narrowing by
 * execution kind, evidence source and intent allowlist happens once, later, at the task layer.</p>
 *
 * <p>The three tool classes keep their existing and different permission rules. Collapsing them
 * into one intersection would silently remove fixed retrieval and memory tools from any assistant
 * whose allowlist does not enumerate them.</p>
 */
@Service
public class AgentToolCatalogService {

    private final ToolFacadeService toolFacadeService;
    private final McpRolloutPolicy rolloutPolicy;

    public AgentToolCatalogService(ToolFacadeService toolFacadeService,
                                   McpRolloutPolicy rolloutPolicy) {
        this.toolFacadeService = toolFacadeService;
        this.rolloutPolicy = rolloutPolicy;
    }

    public List<ToolCapability> currentCapabilities(AgentDTO agentConfig) {
        List<String> agentAllowlist = agentConfig == null || agentConfig.getAllowedTools() == null
                ? List.of() : agentConfig.getAllowedTools();
        String agentId = agentConfig == null ? null : agentConfig.getId();

        List<ToolCapability> capabilities = new ArrayList<>();
        for (Tool tool : toolFacadeService.getFixedTools()) {
            // Fixed tools pass their own availability gate only; no allowlist, no rollout.
            capabilities.add(capability(tool, ToolCapability.Source.FIXED_SYSTEM));
        }
        for (Tool tool : toolFacadeService.getOptionalTools()) {
            boolean mcp = isMcpTool(tool);
            if (!agentAllowlist.isEmpty() && !agentAllowlist.contains(tool.getName())) {
                continue;
            }
            if (mcp && !rolloutPolicy.isAgentAllowed(agentId)) {
                continue;
            }
            capabilities.add(capability(tool, mcp
                    ? ToolCapability.Source.MCP : ToolCapability.Source.OPTIONAL_SYSTEM));
        }
        return List.copyOf(capabilities);
    }

    private ToolCapability capability(Tool tool, ToolCapability.Source source) {
        return new ToolCapability(
                tool.getName(),
                tool.getDescription(),
                tool.effectClass(),
                tool.requiresConfirmation(),
                source,
                tool);
    }

    private boolean isMcpTool(Tool tool) {
        return tool instanceof McpToolWrapper
                || tool.getName() != null && tool.getName().startsWith("mcp_");
    }
}
