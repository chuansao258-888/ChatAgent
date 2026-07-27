package com.yulong.chatagent.agent.tools;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Objects;

/**
 * Binds execution policy to the exact model-facing callback instance.
 * This avoids a second name registry and keeps ToolDefinition.name(), effect,
 * deadline and returnDirect metadata on one resolution path.
 */
public final class DescribedToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final ToolExecutionDescriptor descriptor;
    private final String ownerToolName;
    private final ToolSource source;

    public DescribedToolCallback(ToolCallback delegate, ToolExecutionDescriptor descriptor) {
        this(delegate, descriptor, descriptor == null ? null : descriptor.callbackName());
    }

    public DescribedToolCallback(ToolCallback delegate,
                                 ToolExecutionDescriptor descriptor,
                                 String ownerToolName) {
        this(delegate, descriptor, ownerToolName, null);
    }

    public DescribedToolCallback(ToolCallback delegate,
                                 ToolExecutionDescriptor descriptor,
                                 String ownerToolName,
                                 ToolSource source) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.ownerToolName = ownerToolName;
        this.source = source;
    }

    public ToolExecutionDescriptor descriptor() {
        return descriptor;
    }

    public String ownerToolName() {
        return ownerToolName;
    }

    /**
     * Where the owning tool came from, as declared by the catalog. {@code null} only for callbacks
     * built outside the current tool catalog, which never carry MCP provenance.
     */
    public ToolSource source() {
        return source;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return delegate.call(toolInput);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return delegate.call(toolInput, toolContext);
    }
}
