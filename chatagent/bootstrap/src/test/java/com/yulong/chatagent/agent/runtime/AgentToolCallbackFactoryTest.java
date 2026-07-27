package com.yulong.chatagent.agent.runtime;

import com.yulong.chatagent.agent.RetrievalToolCallPlanner;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.application.ToolCapability;
import com.yulong.chatagent.agent.application.ToolFacadeService;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequest;
import com.yulong.chatagent.agent.runtime.contract.EvidenceRequestStatus;
import com.yulong.chatagent.agent.runtime.contract.EvidenceSource;
import com.yulong.chatagent.agent.runtime.contract.TaskExecutionKind;
import com.yulong.chatagent.agent.runtime.contract.TurnTask;
import com.yulong.chatagent.agent.tools.DescribedToolCallback;
import com.yulong.chatagent.agent.tools.DirectToolCallbackSource;
import com.yulong.chatagent.agent.tools.Tool;
import com.yulong.chatagent.agent.tools.ToolSource;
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
    void shouldBuildBaseCatalogWithoutReadingAnyTaskOrEvidenceSource() {
        List<Tool> fixed = List.of(dummyTool("SessionFileSearchTool"), dummyTool("OtherFixedTool"));
        ToolFacadeService facadeService = facade(fixed, List.of());

        // The base catalog is permission-only, so both fixed tools appear regardless of the turn.
        List<ToolCallback> callbacks = factory(facadeService, "ALL", List.of()).createCatalog(null);

        assertThat(callbacks).extracting(cb -> cb.getToolDefinition().name())
                .contains("SessionFileSearchTool", "OtherFixedTool");
    }

    @Test
    void shouldKeepFixedToolsExemptFromNonEmptyAgentAllowlist() {
        List<Tool> fixed = List.of(dummyTool("SessionFileSearchTool"), dummyTool("MemoryInspectTool"));
        List<ToolFacadeService.SourcedTool> optional = List.of(
                systemTool("NormalOptionalTool"), systemTool("webSearchTool"));
        ToolFacadeService facadeService = facade(fixed, optional);

        AgentDTO agent = mock(AgentDTO.class);
        when(agent.getId()).thenReturn("agent-1");
        // A real assistant allowlist enumerates only optional tools (see V19).
        when(agent.getAllowedTools()).thenReturn(List.of("webSearchTool"));

        List<ToolCallback> callbacks =
                factory(facadeService, "ALL", List.of()).createCatalog(agent);

        assertThat(callbacks).extracting(cb -> cb.getToolDefinition().name())
                .contains("SessionFileSearchTool", "MemoryInspectTool", "webSearchTool")
                .doesNotContain("NormalOptionalTool");
    }

    @Test
    void shouldEnforceMcpRolloutPolicyByDeclaredSourceNotByNamePrefix() {
        // The System tool is deliberately named like an MCP tool and the MCP tool deliberately is
        // not: only the registry-declared source may drive the rollout gate.
        ToolFacadeService facadeService = facade(List.of(), List.of(
                systemTool("mcp_looks_remote_but_is_local"),
                mcpTool("weather_lookup")));

        AgentToolCallbackFactory factory =
                factory(facadeService, "AGENT_ALLOWLIST", List.of("allowed-agent"));

        AgentDTO deniedAgent = mock(AgentDTO.class);
        when(deniedAgent.getId()).thenReturn("denied-agent");
        AgentDTO allowedAgent = mock(AgentDTO.class);
        when(allowedAgent.getId()).thenReturn("allowed-agent");

        assertThat(factory.createCatalog(deniedAgent))
                .extracting(cb -> cb.getToolDefinition().name())
                .contains("mcp_looks_remote_but_is_local")
                .doesNotContain("weather_lookup");
        assertThat(factory.createCatalog(allowedAgent))
                .extracting(cb -> cb.getToolDefinition().name())
                .contains("mcp_looks_remote_but_is_local", "weather_lookup");
    }

    @Test
    void shouldCarryDeclaredSourceOntoEveryCallback() {
        ToolFacadeService facadeService = facade(
                List.of(dummyTool("SessionFileSearchTool")),
                List.of(systemTool("mcp_looks_remote_but_is_local"), mcpTool("weather_lookup")));

        List<ToolCallback> callbacks = factory(facadeService, "ALL", List.of()).createCatalog(null);

        assertThat(sourceOf(callbacks, "SessionFileSearchTool")).isEqualTo(ToolSource.FIXED_SYSTEM);
        assertThat(sourceOf(callbacks, "mcp_looks_remote_but_is_local"))
                .isEqualTo(ToolSource.OPTIONAL_SYSTEM);
        assertThat(sourceOf(callbacks, "weather_lookup")).isEqualTo(ToolSource.MCP);
    }

    @Test
    void shouldExposeTheSameModelFacingNameToCatalogAndCallbacks() {
        ToolFacadeService facadeService = facade(List.of(), List.of(mcpTool("weather_lookup")));
        AgentToolCatalogService catalog = catalog(facadeService, "ALL", List.of());

        List<ToolCapability> capabilities = catalog.currentCapabilities(null);

        assertThat(capabilities).singleElement().satisfies(capability -> {
            assertThat(capability.backendName()).isEqualTo("weather_lookup");
            assertThat(capability.source()).isEqualTo(ToolSource.MCP);
            assertThat(capability.available()).isTrue();
            assertThat(capability.modelFacingNames()).containsExactly("weather_lookup");
        });
        assertThat(new AgentToolCallbackFactory(catalog).createCatalog(null))
                .extracting(cb -> cb.getToolDefinition().name())
                .containsExactly("weather_lookup");
    }

    @Test
    void shouldTreatAToolWithNoCallableFunctionAsUnavailable() {
        DummyTool empty = mock(DummyTool.class);
        when(empty.getName()).thenReturn("BrokenTool");
        when(empty.getToolCallbacks()).thenReturn(List.of());
        ToolFacadeService facadeService = facade(List.of(empty), List.of());

        assertThat(catalog(facadeService, "ALL", List.of()).currentCapabilities(null)).isEmpty();
        assertThat(factory(facadeService, "ALL", List.of()).createCatalog(null)).isEmpty();
    }

    @Test
    void shouldPropagateOwnedPerRunDispatchCapIntoDescriptor() {
        DummyTool web = dummyTool("webSearch");
        when(web.perRunDispatchCap()).thenReturn(3);
        ToolFacadeService facadeService = facade(List.of(), List.of(
                new ToolFacadeService.SourcedTool(web, ToolSource.OPTIONAL_SYSTEM)));

        ToolCallback callback = factory(facadeService, "ALL", List.of()).createCatalog(null).get(0);

        assertThat(callback).isInstanceOf(DescribedToolCallback.class);
        assertThat(((DescribedToolCallback) callback).descriptor().perRunDispatchCap())
                .isEqualTo(3);
    }

    @Test
    void shouldNarrowAnswerTaskToItsOwnPlannedEvidenceSources() {
        List<ToolCallback> catalog = List.of(
                namedCallback("SessionFileSearchTool"),
                namedCallback(RetrievalToolCallPlanner.WEB_TOOL_NAME));

        TurnTask retrievalOnly = answerTask(EvidenceSource.KNOWLEDGE_BASE);
        assertThat(ReactRuntimeEngine.scopeCallbacks(catalog, retrievalOnly, false))
                .extracting(cb -> cb.getToolDefinition().name())
                .containsExactly("SessionFileSearchTool");

        TurnTask webOnly = answerTask(EvidenceSource.WEB);
        assertThat(ReactRuntimeEngine.scopeCallbacks(catalog, webOnly, false))
                .extracting(cb -> cb.getToolDefinition().name())
                .containsExactly(RetrievalToolCallPlanner.WEB_TOOL_NAME);

        // A task that plans no evidence must not inherit a sibling task's sources.
        TurnTask noEvidence = new TurnTask(
                "T3", "answer", null, TaskExecutionKind.ANSWER, null, List.of(), null, List.of());
        assertThat(ReactRuntimeEngine.scopeCallbacks(catalog, noEvidence, false)).isEmpty();
    }

    private ToolSource sourceOf(List<ToolCallback> callbacks, String modelFacingName) {
        return callbacks.stream()
                .filter(cb -> modelFacingName.equals(cb.getToolDefinition().name()))
                .map(DescribedToolCallback.class::cast)
                .map(DescribedToolCallback::source)
                .findFirst().orElseThrow();
    }

    private TurnTask answerTask(EvidenceSource source) {
        return new TurnTask("T1", "answer", null, TaskExecutionKind.ANSWER, null,
                List.of(new EvidenceRequest("e1", source, "query", null,
                        EvidenceRequestStatus.PENDING, null)),
                null, List.of());
    }

    private ToolFacadeService facade(List<Tool> fixed, List<ToolFacadeService.SourcedTool> optional) {
        ToolFacadeService facadeService = mock(ToolFacadeService.class);
        when(facadeService.getFixedTools()).thenReturn(fixed);
        when(facadeService.getOptionalSourcedTools()).thenReturn(optional);
        return facadeService;
    }

    private ToolFacadeService.SourcedTool systemTool(String name) {
        return new ToolFacadeService.SourcedTool(dummyTool(name), ToolSource.OPTIONAL_SYSTEM);
    }

    private ToolFacadeService.SourcedTool mcpTool(String name) {
        return new ToolFacadeService.SourcedTool(dummyTool(name), ToolSource.MCP);
    }

    private AgentToolCallbackFactory factory(ToolFacadeService facadeService,
                                             String rolloutMode,
                                             List<String> allowedAgentIds) {
        return new AgentToolCallbackFactory(catalog(facadeService, rolloutMode, allowedAgentIds));
    }

    private AgentToolCatalogService catalog(ToolFacadeService facadeService,
                                            String rolloutMode,
                                            List<String> allowedAgentIds) {
        McpRolloutProperties rolloutProps = new McpRolloutProperties();
        rolloutProps.setMode(rolloutMode);
        rolloutProps.setAllowedAgentIds(allowedAgentIds);
        return new AgentToolCatalogService(
                facadeService,
                new McpRolloutPolicy(rolloutProps),
                mock(com.yulong.chatagent.agent.port.AgentRepository.class));
    }

    private ToolCallback namedCallback(String name) {
        ToolCallback callback = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn(name);
        when(callback.getToolDefinition()).thenReturn(definition);
        return callback;
    }

    private DummyTool dummyTool(String name) {
        // Build the callback stub fully before stubbing the tool: nesting one when(...) inside
        // another argument list makes Mockito report UnfinishedStubbing.
        ToolCallback callback = namedCallback(name);
        DummyTool tool = mock(DummyTool.class);
        when(tool.getName()).thenReturn(name);
        when(tool.getToolCallbacks()).thenReturn(List.of(callback));
        return tool;
    }
}
