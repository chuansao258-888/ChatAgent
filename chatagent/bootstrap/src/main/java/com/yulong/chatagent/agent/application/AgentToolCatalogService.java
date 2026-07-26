package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.port.AgentRepository;
import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.mcp.runtime.McpRolloutPolicy;
import com.yulong.chatagent.mcp.runtime.McpToolWrapper;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
    private final AgentRepository agentRepository;

    public AgentToolCatalogService(ToolFacadeService toolFacadeService,
                                   McpRolloutPolicy rolloutPolicy,
                                   AgentRepository agentRepository) {
        this.toolFacadeService = toolFacadeService;
        this.rolloutPolicy = rolloutPolicy;
        this.agentRepository = agentRepository;
    }

    /**
     * Canonical names of the tools this assistant may currently use.
     *
     * <p>Route governance uses this to decide whether a TOOL node is still reachable. It reads
     * names only: an intent node may narrow this set, never widen it.</p>
     */
    public Set<String> currentToolNames(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return Set.of();
        }
        AgentDTO agentConfig = agentRepository.findById(agentId);
        Set<String> names = new LinkedHashSet<>();
        for (ToolCapability capability : currentCapabilities(agentConfig)) {
            if (StringUtils.hasText(capability.backendName())) {
                names.add(capability.backendName());
            }
        }
        return Set.copyOf(names);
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
