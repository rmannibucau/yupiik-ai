/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import io.yupiik.ia.agent.bestie.worker.WorkerCustomToolProtocol;
import io.yupiik.ia.agent.core.tools.EmbeddedTool;
import io.yupiik.ia.agent.core.tools.SandboxIntegration;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolDiagnosticException;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.ia.agent.core.tools.custom.CustomToolDescriptor;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** Exact allowlisted worker adapter. It contains public metadata and an invocation callback only. */
public final class BestieCustomToolProxy implements EmbeddedTool, SandboxIntegration {
    private static final Set<String> CODES = Set.of(
            "INPUT_LIMIT",
            "OUTPUT_LIMIT",
            "TIMEOUT",
            "CANCELLED",
            "INVALID_OUTPUT",
            "INVOCATION_FAILED",
            "EXIT_NONZERO",
            "SNAP_CONFINEMENT",
            "REVOKED",
            "DUPLICATE",
            "BUDGET_EXHAUSTED");
    private final CustomToolDescriptor descriptor;
    private final Function<WorkerCustomToolProtocol.Invocation, WorkerCustomToolProtocol.Result> invoke;

    public BestieCustomToolProxy(
            final CustomToolDescriptor descriptor,
            final Function<WorkerCustomToolProtocol.Invocation, WorkerCustomToolProtocol.Result> invoke) {
        this.descriptor = Objects.requireNonNull(descriptor);
        this.invoke = Objects.requireNonNull(invoke);
    }

    @Override
    public String sandboxIntegrationId() {
        return "custom:" + name();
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
        if (context.isCancelled() || context.isCallCancelled()) {
            throw diagnostic("CANCELLED", null);
        }
        if (context.allowedTools() != null && !context.allowedTools().contains(name())) {
            throw diagnostic("REVOKED", null);
        }
        final WorkerCustomToolProtocol.Result result;
        final var invocationId = UUID.randomUUID().toString();
        try {
            result = invoke.apply(
                    new WorkerCustomToolProtocol.Invocation(invocationId, name(), descriptor.revision(), args));
        } catch (final RuntimeException unavailable) {
            // Transport ambiguity is an error, never a retry or a successful empty result.
            throw diagnostic("INVOCATION_FAILED", null);
        }
        if (context.isCancelled() || context.isCallCancelled()) {
            throw diagnostic("CANCELLED", null);
        }
        if (result == null || (result.code() == null && result.output() == null)) {
            throw diagnostic("INVOCATION_FAILED", null);
        }
        if (result.code() != null) {
            throw diagnostic(CODES.contains(result.code()) ? result.code() : "INVOCATION_FAILED", result.exitCode());
        }
        if (!invocationId.equals(result.invocationId())) {
            throw diagnostic("INVOCATION_FAILED", null);
        }
        return new ToolResult(
                result.success() ? ToolResult.Status.OK : ToolResult.Status.ERROR,
                result.output(),
                List.of(),
                result.success());
    }

    private static ToolDiagnosticException diagnostic(final String code, final Integer exit) {
        final var reason =
                switch (code) {
                    case "EXIT_NONZERO" ->
                        exit == null ? "process exited unsuccessfully" : "process exited with status " + exit;
                    case "SNAP_CONFINEMENT" ->
                        "process reported a possible Snap launcher confinement failure"
                                + (exit == null ? "" : " (exit status " + exit + ")")
                                + "; check executable compatibility with the controller service sandbox";
                    case "INPUT_LIMIT" -> "JSON input exceeds the invocation byte limit";
                    case "OUTPUT_LIMIT" -> "process output exceeds the invocation byte limit";
                    case "TIMEOUT" -> "process exceeded its execution deadline";
                    case "CANCELLED" -> "execution was cancelled";
                    case "INVALID_OUTPUT" -> "stdout must contain one valid simple-json response object";
                    case "REVOKED" -> "tool authority is unavailable or has changed";
                    case "DUPLICATE" -> "invocation was already consumed and will not be replayed";
                    case "BUDGET_EXHAUSTED" -> "a fresh charged tool-call reservation is required";
                    default -> "could not invoke executable or receive its result";
                };
        final var message = code + ": " + reason;
        return new ToolDiagnosticException(message, message);
    }
}
