package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.application.ToolCapability;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptor;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Materializes callbacks for the Agent-authorized base catalog.
 *
 * <p>Permission, availability, model-facing naming and tool source are all decided by
 * {@link AgentToolCatalogService}; this factory only attaches execution policy to the callbacks
 * that catalog already produced. Per-task narrowing by execution kind, planned evidence source
 * and intent allowlist happens once in {@code ReactRuntimeEngine.scopeCallbacks}, so this factory
 * never reads the turn contract.</p>
 */
@Component
public class AgentToolCallbackFactory {

    private final AgentToolCatalogService toolCatalogService;

    public AgentToolCallbackFactory(AgentToolCatalogService toolCatalogService) {
        this.toolCatalogService = toolCatalogService;
    }

    public List<ToolCallback> createCatalog(AgentDTO agentConfig) {
        Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
        for (AgentToolCatalogService.MaterializedTool materialized
                : toolCatalogService.currentMaterializedTools(agentConfig)) {
            for (ToolCallback callback : materialized.callbacks()) {
                register(callbacks, describe(materialized.capability(), callback));
            }
        }
        return List.copyOf(callbacks.values());
    }

    private ToolCallback describe(ToolCapability capability, ToolCallback callback) {
        boolean returnDirect = callback.getToolMetadata() != null
                && callback.getToolMetadata().returnDirect();
        return new DescribedToolCallback(
                callback,
                new ToolExecutionDescriptor(
                        callback.getToolDefinition().name(),
                        capability.effectClass(),
                        capability.deadlineMode(),
                        returnDirect,
                        capability.perRunDispatchCap(),
                        capability.requiresConfirmation()),
                capability.backendName(),
                capability.source());
    }

    private void register(Map<String, ToolCallback> callbacks, ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        if (StringUtils.hasText(name)) {
            callbacks.putIfAbsent(name, callback);
        }
    }
}
