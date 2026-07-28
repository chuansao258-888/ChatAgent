package com.yulong.chatagent.admin.model.vo;

import com.yulong.chatagent.agent.tools.ToolEffectClass;
import com.yulong.chatagent.agent.tools.ToolSource;

import java.util.List;

/** Canonical optional-tool facts shown while an administrator edits intent scope. */
public record ToolCapabilityVO(
        String name,
        String description,
        ToolSource source,
        String status,
        ToolEffectClass effectClass,
        boolean requiresConfirmation,
        List<String> modelFacingNames,
        String schemaQuality
) {
}
