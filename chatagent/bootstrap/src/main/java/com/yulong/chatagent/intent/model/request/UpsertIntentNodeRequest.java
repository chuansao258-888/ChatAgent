package com.yulong.chatagent.intent.model.request;

import com.yulong.chatagent.intent.model.IntentKind;
import com.yulong.chatagent.intent.model.IntentNodeLevel;
import com.yulong.chatagent.intent.model.ScopePolicy;
import lombok.Data;

import java.util.List;

/**
 * Unified payload for creating or updating one current intent node.
 */
@Data
public class UpsertIntentNodeRequest {
    private String parentId;
    private IntentNodeLevel nodeLevel;
    private String name;
    private String description;
    private List<String> aliases;
    private List<String> examples;
    private List<String> negativeExamples;
    private IntentKind intentKind;
    private ScopePolicy scopePolicy;
    private List<String> allowedTools;
    private String systemPromptOverride;
    private Boolean enabled;
    private Integer sortOrder;
}
