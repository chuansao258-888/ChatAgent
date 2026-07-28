package com.yulong.chatagent.admin.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.agent.application.ToolCapability;
import com.yulong.chatagent.agent.tools.DeadlineMode;
import com.yulong.chatagent.agent.tools.ToolEffectClass;
import com.yulong.chatagent.agent.tools.ToolSource;
import com.yulong.chatagent.support.dto.AgentDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AssistantToolCapabilityFacadeServiceTest {

    @Test
    void shouldProjectOnlyCanonicalOptionalCapabilitiesAndReportSchemaQuality() {
        InternalAssistantService assistantService = mock(InternalAssistantService.class);
        AgentToolCatalogService catalogService = mock(AgentToolCatalogService.class);
        AgentDTO assistant = mock(AgentDTO.class);
        when(assistantService.getRequiredAssistant()).thenReturn(assistant);
        when(catalogService.currentCapabilities(assistant)).thenReturn(List.of(
                capability("fixed", ToolSource.FIXED_SYSTEM, "{}"),
                capability("weather", ToolSource.OPTIONAL_SYSTEM,
                        "{\"type\":\"object\",\"properties\":{}}"),
                capability("inventory", ToolSource.MCP, "not-json")));

        AssistantToolCapabilityFacadeService service = new AssistantToolCapabilityFacadeService(
                assistantService, catalogService, new ObjectMapper());

        assertThat(service.getOptionalCapabilities())
                .extracting(view -> List.of(view.name(), view.source().name(), view.status(),
                        view.effectClass().name(), view.schemaQuality()))
                .containsExactly(
                        List.of("weather", "OPTIONAL_SYSTEM", "AVAILABLE", "READ_ONLY", "VALID"),
                        List.of("inventory", "MCP", "AVAILABLE", "READ_ONLY", "INVALID"));
    }

    private ToolCapability capability(String name, ToolSource source, String schema) {
        return new ToolCapability(name, name + " description", ToolEffectClass.READ_ONLY,
                DeadlineMode.ENFORCED, false, 0, source,
                List.of(new ToolCapability.ToolFunction(name + "_call", "call", schema)));
    }
}
