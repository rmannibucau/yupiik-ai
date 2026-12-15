/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.tools.SandboxIntegration;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** A direct adapter, not an independently discovered EmbeddedTool bean. */
public final class CustomExecutableTool implements SandboxIntegration {
    private final CustomToolConfiguration configuration;
    private final CustomToolDescriptor descriptor;
    private final CustomToolExecutor executor;

    public CustomExecutableTool(
            final CustomToolConfiguration configuration,
            final CustomToolDescriptor descriptor,
            final CustomToolExecutor executor) {
        this.configuration = Objects.requireNonNull(configuration);
        this.descriptor = Objects.requireNonNull(descriptor);
        this.executor = Objects.requireNonNull(executor);
        if (!configuration.name().equals(descriptor.name())
                || !configuration.description().equals(descriptor.description())
                || configuration.readonly() != descriptor.readonly()) {
            throw new IllegalArgumentException("Custom tool descriptor does not match configuration");
        }
    }

    public CustomToolDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public String sandboxIntegrationId() {
        return "custom:" + configuration.name();
    }

    @Override
    public String name() {
        return descriptor.name();
    }

    @Override
    public String description(final Path workdir) {
        return descriptor.description();
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.CUSTOM;
    }

    @Override
    public Map<String, Object> schema() {
        return descriptor.schema();
    }

    @Override
    public boolean readonly() {
        return descriptor.readonly();
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        return executor.execute(configuration, args, context);
    }

    public ToolResult executeControllerCommand(final ToolContext context, final SessionSandbox sandbox) {
        return executor.executeControllerCommand(configuration, context, sandbox);
    }
}
