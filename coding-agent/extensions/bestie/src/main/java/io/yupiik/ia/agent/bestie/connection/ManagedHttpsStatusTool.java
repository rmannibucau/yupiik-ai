/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.connection;

import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.SandboxIntegration;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolResult;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Fixed worker proxy: no transport, owner configuration, or target is available here. */
public final class ManagedHttpsStatusTool implements EmbeddedTool, SandboxIntegration {
    private static final Set<String> ARGUMENTS = Set.of("connection", "operation");
    private final BiFunction<String, String, String> invoke;

    public ManagedHttpsStatusTool(final BiFunction<String, String, String> invoke) {
        this.invoke = invoke;
    }

    @Override
    public String name() {
        return ManagedHttpsPolicy.TOOL;
    }

    @Override
    public String sandboxIntegrationId() {
        return ManagedHttpsPolicy.INTEGRATION;
    }

    @Override
    public String description(final Path workdir) {
        return "Check an admitted HTTPS status operation by connection and operation name. Returns a classification only.";
    }

    @Override
    public ToolCategory category() {
        return ToolCategory.CUSTOM;
    }

    @Override
    public boolean readonly() {
        return true;
    }

    @Override
    public Map<String, Object> schema() {
        final var name = Map.of("type", "string", "pattern", "^[a-z][a-z0-9-]{0,63}$");
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of("connection", name, "operation", name),
                "required",
                List.of("connection", "operation"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(final Map<String, Object> args, final ToolContext context) {
        if (cancelled(context)
                || (context.allowedTools() != null && !context.allowedTools().contains(name()))
                || args == null
                || !ARGUMENTS.equals(args.keySet())
                || !(args.get("connection") instanceof String connection)
                || !(args.get("operation") instanceof String operation)) {
            return unavailable();
        }
        try {
            new ManagedHttpsInvocation.Name(connection, operation);
            final var code = invoke.apply(connection, operation);
            if (!cancelled(context)) {
                for (final var outcome : NamedHttpsReads.Outcome.values()) {
                    if (("managed-https-" + outcome.name()).equals(code)) {
                        return new ToolResult(
                                outcome == NamedHttpsReads.Outcome.SUCCEEDED
                                        ? ToolResult.Status.OK
                                        : ToolResult.Status.ERROR,
                                outcome.name());
                    }
                }
            }
        } catch (final RuntimeException unavailable) {
            // Deliberately omit worker, controller and transport diagnostics.
        }
        return unavailable();
    }

    private static boolean cancelled(final ToolContext context) {
        return context.isCancelled()
                || context.isCallCancelled()
                || Thread.currentThread().isInterrupted();
    }

    private static ToolResult unavailable() {
        return new ToolResult(ToolResult.Status.ERROR, "MANAGED_HTTPS_UNAVAILABLE");
    }
}
