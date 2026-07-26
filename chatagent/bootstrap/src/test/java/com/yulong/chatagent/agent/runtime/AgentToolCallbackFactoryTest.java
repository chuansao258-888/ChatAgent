package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.application.ToolFacadeService;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TurnExecutionContract;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.runtime.contract.TurnTaskPlan;
import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.mcp.runtime.McpRolloutPolicy;
import com.yulong.chatagent.mcp.runtime.McpRolloutProperties;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentToolCallbackFactoryTest {

    static abstract class DummyTool implements Tool, DirectToolCallbackSource {}

    @Test
    void shouldFilterOutSessionFileSearchToolWhenNeedsRagIsFalse() {
        Tool sessionSearchTool = dummyTool("SessionFileSearchTool");
        Tool otherTool = dummyTool("OtherFixedTool");

        ToolFacadeService facadeService = mock(ToolFacadeService.class);
        when(facadeService.getFixedTools()).thenReturn(List.of(sessionSearchTool, otherTool));
        when(facadeService.getOptionalTools()).thenReturn(List.of());

        McpRolloutProperties rolloutProps = new McpRolloutProperties();
        rolloutProps.setMode("ALL");
        McpRolloutPolicy rolloutPolicy = new McpRolloutPolicy(rolloutProps);

        AgentToolCallbackFactory factory = new AgentToolCallbackFactory(facadeService, rolloutPolicy);

        TurnTask task = new TurnTask("T1", "act", null, null, null, List.of(
                new EvidenceRequest("e1", EvidenceSource.WEB, "query", null, EvidenceRequestStatus.PENDING, null)
        ), null, List.of());
        TurnExecutionContract contract = new TurnExecutionContract(
                TurnExecutionContract.VERSION, new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)), null, null, null, null, null);

        List<ToolCallback> callbacks = factory.createCatalog(null, contract);

        assertThat(callbacks).extracting(cb -> cb.getToolDefinition().name())
                .contains("OtherFixedTool")
                .doesNotContain("SessionFileSearchTool");
    }

    @Test
    void shouldIncludeSessionFileSearchToolWhenNeedsRagIsTrue() {
        Tool sessionSearchTool = dummyTool("SessionFileSearchTool");
        Tool otherTool = dummyTool("OtherFixedTool");

        ToolFacadeService facadeService = mock(ToolFacadeService.class);
        when(facadeService.getFixedTools()).thenReturn(List.of(sessionSearchTool, otherTool));
        when(facadeService.getOptionalTools()).thenReturn(List.of());

        McpRolloutProperties rolloutProps = new McpRolloutProperties();
        rolloutProps.setMode("ALL");
        McpRolloutPolicy rolloutPolicy = new McpRolloutPolicy(rolloutProps);

        AgentToolCallbackFactory factory = new AgentToolCallbackFactory(facadeService, rolloutPolicy);

        TurnTask task = new TurnTask("T1", "act", null, null, null, List.of(
                new EvidenceRequest("e1", EvidenceSource.KNOWLEDGE_BASE, "query", null, EvidenceRequestStatus.PENDING, null)
        ), null, List.of());
        TurnExecutionContract contract = new TurnExecutionContract(
                TurnExecutionContract.VERSION, new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)), null, null, null, null, null);

        List<ToolCallback> callbacks = factory.createCatalog(null, contract);

        assertThat(callbacks).extracting(cb -> cb.getToolDefinition().name())
                .contains("SessionFileSearchTool", "OtherFixedTool");
    }

    @Test
    void shouldEnforceMcpRolloutPolicyFilterForMcpTools() {
        Tool normalOptionalTool = dummyTool("NormalOptionalTool");
        Tool mcpOptionalTool = dummyTool("mcp_custom_tool");

        ToolFacadeService facadeService = mock(ToolFacadeService.class);
        when(facadeService.getFixedTools()).thenReturn(List.of());
        when(facadeService.getOptionalTools()).thenReturn(List.of(normalOptionalTool, mcpOptionalTool));

        McpRolloutProperties rolloutProps = new McpRolloutProperties();
        rolloutProps.setMode("AGENT_ALLOWLIST");
        rolloutProps.setAllowedAgentIds(List.of("allowed-agent"));
        McpRolloutPolicy rolloutPolicy = new McpRolloutPolicy(rolloutProps);

        AgentToolCallbackFactory factory = new AgentToolCallbackFactory(facadeService, rolloutPolicy);

        TurnTask task = new TurnTask("T1", "act", null, null, null, List.of(), null, List.of());
        TurnExecutionContract contract = new TurnExecutionContract(
                TurnExecutionContract.VERSION, new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(task)), null, null, null, null, null);

        AgentDTO deniedAgent = mock(AgentDTO.class);
        when(deniedAgent.getId()).thenReturn("denied-agent");

        AgentDTO allowedAgent = mock(AgentDTO.class);
        when(allowedAgent.getId()).thenReturn("allowed-agent");

        List<ToolCallback> deniedCallbacks = factory.createCatalog(deniedAgent, contract);
        assertThat(deniedCallbacks).extracting(cb -> cb.getToolDefinition().name())
                .contains("NormalOptionalTool")
                .doesNotContain("mcp_custom_tool");

        List<ToolCallback> allowedCallbacks = factory.createCatalog(allowedAgent, contract);
        assertThat(allowedCallbacks).extracting(cb -> cb.getToolDefinition().name())
                .contains("NormalOptionalTool", "mcp_custom_tool");
    }

    @Test
    void shouldPropagateOwnedPerRunDispatchCapIntoDescriptor() {
        DummyTool web = dummyTool("webSearch");
        when(web.perRunDispatchCap()).thenReturn(3);
        ToolFacadeService facadeService = mock(ToolFacadeService.class);
        when(facadeService.getFixedTools()).thenReturn(List.of());
        when(facadeService.getOptionalTools()).thenReturn(List.of(web));
        McpRolloutProperties rolloutProps = new McpRolloutProperties();
        rolloutProps.setMode("ALL");
        AgentToolCallbackFactory factory = new AgentToolCallbackFactory(
                facadeService, new McpRolloutPolicy(rolloutProps));
        TurnExecutionContract contract = new TurnExecutionContract(
                TurnExecutionContract.VERSION,
                new TurnTaskPlan(TurnTaskPlan.VERSION, List.of(
                        new TurnTask("T1", "web", null, null, null,
                                List.of(new EvidenceRequest(
                                        "e1", EvidenceSource.WEB, "query", null,
                                        EvidenceRequestStatus.PENDING, null)),
                                null, List.of()))),
                null, null, null, null, null);

        ToolCallback callback = factory.createCatalog(null, contract).get(0);

        assertThat(callback).isInstanceOf(DescribedToolCallback.class);
        assertThat(((DescribedToolCallback) callback).descriptor().perRunDispatchCap())
                .isEqualTo(3);
    }

    private DummyTool dummyTool(String name) {
        DummyTool tool = mock(DummyTool.class);
        when(tool.getName()).thenReturn(name);
        ToolCallback callback = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn(name);
        when(callback.getToolDefinition()).thenReturn(definition);
        when(tool.getToolCallbacks()).thenReturn(List.of(callback));
        return tool;
    }
}
