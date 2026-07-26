package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.application.ToolFacadeService;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolExecutionDescriptor;
import com.yulong.chatagent.mcp.runtime.McpRolloutPolicy;
import com.yulong.chatagent.mcp.runtime.McpToolWrapper;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the Agent-authorized runtime catalog; per-task narrowing happens in ReAct. */
@Component
public class AgentToolCallbackFactory {

    private final ToolFacadeService toolFacadeService;
    private final McpRolloutPolicy rolloutPolicy;

    public AgentToolCallbackFactory(ToolFacadeService toolFacadeService,
                                    McpRolloutPolicy rolloutPolicy) {
        this.toolFacadeService = toolFacadeService;
        this.rolloutPolicy = rolloutPolicy;
    }

    public List<ToolCallback> createCatalog(AgentDTO agentConfig,
                                            TurnExecutionContract contract) {
        List<Tool> tools = new ArrayList<>();
        boolean needsRag = contract.taskPlan().tasks().stream()
                .flatMap(task -> task.evidenceRequests().stream())
                .anyMatch(request -> request.source() != EvidenceSource.WEB);
        for (Tool tool : toolFacadeService.getFixedTools()) {
            if (!"SessionFileSearchTool".equals(tool.getName()) || needsRag) {
                tools.add(tool);
            }
        }
        List<String> agentAllowlist = agentConfig == null || agentConfig.getAllowedTools() == null
                ? List.of() : agentConfig.getAllowedTools();
        for (Tool tool : toolFacadeService.getOptionalTools()) {
            if ((agentAllowlist.isEmpty() || agentAllowlist.contains(tool.getName()))
                    && runtimeAllowed(tool, agentConfig)) {
                tools.add(tool);
            }
        }
        return callbacks(tools);
    }

    private List<ToolCallback> callbacks(List<Tool> tools) {
        Map<String, ToolCallback> callbacks = new LinkedHashMap<>();
        for (Tool tool : tools) {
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

    private boolean runtimeAllowed(Tool tool, AgentDTO agentConfig) {
        if (!(tool instanceof McpToolWrapper)
                && (tool.getName() == null || !tool.getName().startsWith("mcp_"))) {
            return true;
        }
        return rolloutPolicy.isAgentAllowed(agentConfig == null ? null : agentConfig.getId());
    }

    private void register(Map<String, ToolCallback> callbacks, ToolCallback callback) {
        String name = callback.getToolDefinition().name();
        if (StringUtils.hasText(name)) {
            callbacks.putIfAbsent(name, callback);
        }
    }
}
