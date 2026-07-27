package com.yulong.chatagent.agent.application;

import com.yulong.chatagent.agent.port.AgentRepository;
import com.yulong.chatagent.agent.tools.DirectToolCallbackSource;
import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolSource;
import com.yulong.chatagent.mcp.runtime.McpRolloutPolicy;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 *
 * <p>This service is also the one place a tool is materialized into its model-facing functions,
 * so route governance, callback materialization and the runtime safety prompt all read the same
 * name, schema, effect class, source and availability.</p>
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
     * backend names only: an intent node may narrow this set, never widen it.</p>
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

    /**
     * Every backend tool name the registry knows about, regardless of assistant permission or
     * rollout. Catalog quality validation uses this to tell an unknown reference apart from a
     * reference that is merely out of one assistant's current scope.
     */
    public Set<String> knownToolNames() {
        Set<String> names = new LinkedHashSet<>();
        for (Tool tool : toolFacadeService.getAllTools()) {
            if (tool != null && StringUtils.hasText(tool.getName())) {
                names.add(tool.getName());
            }
        }
        return Set.copyOf(names);
    }

    /** Currently permitted capabilities; only tools with at least one callable function appear. */
    public List<ToolCapability> currentCapabilities(AgentDTO agentConfig) {
        return currentMaterializedTools(agentConfig).stream()
                .map(MaterializedTool::capability)
                .toList();
    }

    /**
     * Currently permitted capabilities together with the callbacks they materialize to.
     *
     * <p>Materialization happens here once so that no other component has to re-scan a tool to
     * learn its model-facing name or schema.</p>
     */
    public List<MaterializedTool> currentMaterializedTools(AgentDTO agentConfig) {
        List<String> agentAllowlist = agentConfig == null || agentConfig.getAllowedTools() == null
                ? List.of() : agentConfig.getAllowedTools();
        String agentId = agentConfig == null ? null : agentConfig.getId();

        List<MaterializedTool> materialized = new ArrayList<>();
        for (Tool tool : toolFacadeService.getFixedTools()) {
            // Fixed tools pass their own availability gate only; no allowlist, no rollout.
            addIfCallable(materialized, tool, ToolSource.FIXED_SYSTEM);
        }
        for (ToolFacadeService.SourcedTool sourced : toolFacadeService.getOptionalSourcedTools()) {
            Tool tool = sourced.tool();
            if (!agentAllowlist.isEmpty() && !agentAllowlist.contains(tool.getName())) {
                continue;
            }
            if (sourced.source() == ToolSource.MCP && !rolloutPolicy.isAgentAllowed(agentId)) {
                continue;
            }
            addIfCallable(materialized, tool, sourced.source());
        }
        return List.copyOf(materialized);
    }

    private void addIfCallable(List<MaterializedTool> materialized, Tool tool, ToolSource source) {
        List<ToolCallback> callbacks = materializeCallbacks(tool);
        if (callbacks.isEmpty()) {
            // A tool that exposes no model-facing function cannot be called; treating it as
            // available would let route governance bind an intent node to nothing.
            return;
        }
        materialized.add(new MaterializedTool(capability(tool, source, callbacks), callbacks));
    }

    private List<ToolCallback> materializeCallbacks(Tool tool) {
        if (tool instanceof DirectToolCallbackSource source) {
            return dedupeByName(source.getToolCallbacks());
        }
        Object target = AopProxyUtils.getSingletonTarget(tool);
        if (target == null) {
            target = tool;
        }
        return dedupeByName(List.of(MethodToolCallbackProvider.builder()
                .toolObjects(target).build().getToolCallbacks()));
    }

    private List<ToolCallback> dedupeByName(List<ToolCallback> callbacks) {
        Map<String, ToolCallback> byName = new LinkedHashMap<>();
        for (ToolCallback callback : callbacks) {
            if (callback == null || callback.getToolDefinition() == null) {
                continue;
            }
            String name = callback.getToolDefinition().name();
            if (StringUtils.hasText(name)) {
                byName.putIfAbsent(name, callback);
            }
        }
        return List.copyOf(byName.values());
    }

    private ToolCapability capability(Tool tool, ToolSource source, List<ToolCallback> callbacks) {
        return new ToolCapability(
                tool.getName(),
                tool.getDescription(),
                tool.effectClass(),
                tool.deadlineMode(),
                tool.requiresConfirmation(),
                tool.perRunDispatchCap(),
                source,
                callbacks.stream()
                        .map(callback -> new ToolCapability.ToolFunction(
                                callback.getToolDefinition().name(),
                                callback.getToolDefinition().description(),
                                callback.getToolDefinition().inputSchema()))
                        .toList());
    }

    /** One currently permitted tool and the callbacks the model may invoke for it. */
    public record MaterializedTool(ToolCapability capability, List<ToolCallback> callbacks) {
        public MaterializedTool {
            callbacks = callbacks == null ? List.of() : List.copyOf(callbacks);
        }
    }
}
