package com.yulong.chatagent.admin.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yulong.chatagent.admin.model.vo.ToolCapabilityVO;
import com.yulong.chatagent.agent.application.AgentToolCatalogService;
import com.yulong.chatagent.agent.application.InternalAssistantService;
import com.yulong.chatagent.agent.application.ToolCapability;
import com.yulong.chatagent.agent.tools.ToolSource;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/** Read model for the intent editor; canonical capability materialization remains elsewhere. */
@Service
@RequiredArgsConstructor
public class AssistantToolCapabilityFacadeService {

    private final InternalAssistantService internalAssistantService;
    private final AgentToolCatalogService toolCatalogService;
    private final ObjectMapper objectMapper;

    public List<ToolCapabilityVO> getOptionalCapabilities() {
        return toolCatalogService.currentCapabilities(internalAssistantService.getRequiredAssistant()).stream()
                .filter(capability -> capability.source() != ToolSource.FIXED_SYSTEM)
                .map(this::toView)
                .toList();
    }

    private ToolCapabilityVO toView(ToolCapability capability) {
        return new ToolCapabilityVO(
                capability.backendName(), capability.description(), capability.source(),
                capability.available() ? "AVAILABLE" : "UNAVAILABLE",
                capability.effectClass(), capability.requiresConfirmation(),
                capability.modelFacingNames(), schemaQuality(capability));
    }

    private String schemaQuality(ToolCapability capability) {
        if (capability.functions().isEmpty()) {
            return "MISSING";
        }
        for (ToolCapability.ToolFunction function : capability.functions()) {
            if (!StringUtils.hasText(function.inputSchema())) {
                return "MISSING";
            }
            try {
                JsonNode schema = objectMapper.readTree(function.inputSchema());
                if (!schema.isObject()) {
                    return "INVALID";
                }
            } catch (Exception invalidJson) {
                return "INVALID";
            }
        }
        return "VALID";
    }
}
