package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.application.ToolCapability;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptor;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Materializes callbacks for the Agent-authorized base catalog.
 *
 * <p>Permission and availability are decided by {@link AgentToolCatalogService}. Per-task
 * narrowing by execution kind, planned evidence source and intent allowlist happens once in
 * {@code ReactRuntimeEngine.scopeCallbacks}, so this factory never reads the turn contract.</p>
 */
@Component
public class AgentToolCallbackFactory {

    private final AgentToolCatalogService toolCatalogService;

    public AgentToolCallbackFactory(AgentToolCatalogService toolCatalogService) {
        this.toolCatalogService = toolCatalogService;
    }

    public List<ToolCallback> createCatalog(AgentDTO agentConfig) {
        Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
        for (ToolCapability capability : toolCatalogService.currentCapabilities(agentConfig)) {
            Tool tool = capability.tool();
            if (tool instanceof DirectToolCallbackSource source) {
                source.getToolCallbacks().forEach(callback ->
                        register(callbacks, describe(tool, callback)));
                continue;
            }
            Object target = AopProxyUtils.getSingletonTarget(tool);
            if (target == null) {
                target = tool;
            }
            for (ToolCallback callback : MethodToolCallbackProvider.builder()
                    .toolObjects(target).build().getToolCallbacks()) {
                register(callbacks, describe(tool, callback));
            }
        }
        return List.copyOf(callbacks.values());
    }

    private ToolCallback describe(Tool tool, ToolCallback callback) {
        boolean returnDirect = callback.getToolMetadata() != null
                && callback.getToolMetadata().returnDirect();
        return new DescribedToolCallback(
                callback,
                new ToolExecutionDescriptor(
                        callback.getToolDefinition().name(),
                        tool.effectClass(),
                        tool.deadlineMode(),
                        returnDirect,
                        tool.perRunDispatchCap(),
                        tool.requiresConfirmation()),
                tool.getName());
    }

    private void register(Map<String, ToolCallback> callbacks, ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        if (StringUtils.hasText(name)) {
            callbacks.putIfAbsent(name, callback);
        }
    }
}
