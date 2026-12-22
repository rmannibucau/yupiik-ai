/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.tools.custom;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.core.configuration.CustomToolConfiguration;
import io.yupiik.ia.agent.core.sandbox.Sandbox;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.core.tools.ToolDiagnosticException;
import io.yupiik.ia.agent.core.tools.ToolResult;
import io.yupiik.maven.knowledge.process.ProcessService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Executes one trusted executable invocation; neither arguments nor environment values are interpolated. */
@ApplicationScoped
public class CustomToolExecutor {
    private static final String INPUT = "CUSTOM_TOOL_INPUT";
    private static final int STDERR_PREFIX_BYTES = 512;
    private static final long PIPE_GRACE_MILLIS = 200;
    private static final String SNAP_SIGNATURE = "cannot set privileged capabilities: Operation not permitted";
    private final JsonMapper mapper;
    private final ProcessService processes;

    public CustomToolExecutor(final JsonMapper mapper, final ProcessService processes) {
        this.mapper = mapper;
        this.processes = processes;
    }

    protected CustomToolExecutor() {
        this(null, null);
    }

    public ToolResult execute(
            final CustomToolConfiguration config, final Map<String, Object> args, final ToolContext context) {
        return execute(config, args, context, null);
    }

    /** Public so the application-scoped executor proxy dispatches to the injected instance. */
    public ToolResult executeControllerCommand(
            final CustomToolConfiguration config, final ToolContext context, final SessionSandbox sandbox) {
        return execute(config, Map.of(), context, Objects.requireNonNull(sandbox));
    }

    private ToolResult execute(
            final CustomToolConfiguration config,
            final Map<String, Object> args,
            final ToolContext context,
            final SessionSandbox controllerSandbox) {
        try {
            checkCancelled(context);
            if (!config.enabled()
                    || !"simple-json".equals(config.outputProtocol())
                    || config.timeoutSeconds() < 1
                    || config.timeoutSeconds() > 3600
                    || config.maxInputBytes() < 1
                    || config.maxInputBytes() > 16777216
                    || config.maxOutputBytes() < 1
                    || config.maxOutputBytes() > 16777216) {
                throw failure("INVOCATION_FAILED", "invalid executable configuration");
            }
            final var input = controllerSandbox == null ? input(args, config.maxInputBytes()) : null;
            final var binary = trustedPath(config.binary());
            final var directory =
                    config.directory() == null || config.directory().isBlank()
                            ? context.projectDir()
                            : trustedPath(config.directory());
            if (!directory.isAbsolute()) {
                throw failure("INVOCATION_FAILED", "invalid executable configuration");
            }
            final var command = new ArrayList<String>();
            command.add(binary.toString());
            command.addAll(config.args());
            final var builder = new ProcessBuilder(command).directory(directory.toFile());
            final var environment = builder.environment();
            environment.clear();
            if (controllerSandbox != null) {
                if (!config.readonly()
                        || !config.environment().inherit().isEmpty()
                        || !config.environment().set().isEmpty()) {
                    throw failure("INVOCATION_FAILED", "invalid controller command configuration");
                }
            } else if (config.environment() != null) {
                for (final var name : config.environment().inherit()) {
                    if (INPUT.equals(name)) {
                        throw failure("INVOCATION_FAILED", "reserved input environment variable");
                    }
                    final var value = System.getenv(name);
                    if (value != null) {
                        environment.put(name, value);
                    }
                }
                if (config.environment().set().containsKey(INPUT)) {
                    throw failure("INVOCATION_FAILED", "reserved input environment variable");
                }
                environment.putAll(config.environment().set());
            }
            if (controllerSandbox == null) {
                environment.put(INPUT, input);
            }
            checkCancelled(context);
            if (controllerSandbox == null) {
                return invoke(builder, config, context, null);
            }
            try {
                return invoke(builder, config, context, controllerSandbox.launchControllerCommand(builder));
            } catch (final IOException failed) {
                throw failure("INVOCATION_FAILED", "could not launch sandboxed executable");
            }
        } catch (final ToolDiagnosticException failure) {
            throw failure;
        } catch (final RuntimeException | StackOverflowError failure) {
            throw failure("INVOCATION_FAILED", "could not invoke executable");
        }
    }

    /** Monotonic time source, overridable by hosts with a controlled runtime clock. */
    protected long nanoTime() {
        return System.nanoTime();
    }

    private ToolResult invoke(
            final ProcessBuilder builder,
            final CustomToolConfiguration config,
            final ToolContext context,
            final Sandbox.Command sandboxed) {
        Process process = null;
        final var descendants = new HashSet<ProcessHandle>();
        final var readers = Executors.newVirtualThreadPerTaskExecutor();
        final var overflow = new AtomicBoolean();
        final var bytes = new AtomicLong();
        final var stdout = new ByteArrayOutputStream(Math.min(config.maxOutputBytes(), 8192));
        final var stderrPrefix = new ByteArrayOutputStream(Math.min(config.maxOutputBytes(), STDERR_PREFIX_BYTES));
        final var started = nanoTime();
        final var budget = TimeUnit.SECONDS.toNanos(config.timeoutSeconds());
        try (sandboxed) {
            if (sandboxed == null) {
                process = builder.start();
                // Retain ownership even if tracking itself fails.
                processes.track(process);
            } else {
                process = sandboxed.process();
            }
            process.getOutputStream().close(); // input is supplied only through the reserved environment variable
            final var running = process;
            final var out = CompletableFuture.runAsync(
                    () -> drain(
                            running.getInputStream(),
                            stdout,
                            bytes,
                            overflow,
                            config.maxOutputBytes(),
                            config.maxOutputBytes()),
                    readers);
            final var err = CompletableFuture.runAsync(
                    () -> drain(
                            running.getErrorStream(),
                            stderrPrefix,
                            bytes,
                            overflow,
                            config.maxOutputBytes(),
                            STDERR_PREFIX_BYTES),
                    readers);
            final var complete = CompletableFuture.allOf(out, err, process.onExit());
            var stoppedAfterFailure = false;
            while (true) {
                checkCancelled(context);
                if (overflow.get()) {
                    throw failure("OUTPUT_LIMIT", "process output exceeds the configured byte limit");
                }
                if (nanoTime() - started >= budget) {
                    throw failure("TIMEOUT", "process exceeded its execution deadline");
                }
                if (sandboxed == null) {
                    if (process.isAlive()) {
                        sampleDescendants(process.toHandle(), descendants);
                    } else if (!stoppedAfterFailure && process.exitValue() != 0) {
                        // Stop known pipe holders now so a failed tool need not wait for its full
                        // timeout before we can drain and report the real exit status.
                        stopObservedDescendants(process, descendants);
                        stoppedAfterFailure = true;
                    }
                }
                try {
                    complete.get(10, TimeUnit.MILLISECONDS);
                    break;
                } catch (final TimeoutException notFinished) {
                    // Poll cancellation and the deadline even when a descendant holds a pipe open.
                }
            }
            checkCancelled(context);
            if (nanoTime() - started >= budget) {
                throw failure("TIMEOUT", "process exceeded its execution deadline");
            }
            if (overflow.get()) {
                throw failure("OUTPUT_LIMIT", "process output exceeds the configured byte limit");
            }
            final var exit = process.exitValue();
            if (exit != 0) {
                // This is a diagnostic hint, not proof of process identity or absence of side effects.
                // Never include any bytes from the child in the exception.
                final var stderr = stderrPrefix.toString(StandardCharsets.US_ASCII);
                if (stderr.equals(SNAP_SIGNATURE) || stderr.startsWith(SNAP_SIGNATURE + "\n")) {
                    throw failure("SNAP_CONFINEMENT", "process exited with status " + exit);
                }
                throw failure("EXIT_NONZERO", "process exited with status " + exit);
            }
            try {
                final var output = StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(stdout.toByteArray()))
                        .toString();
                checkExecution(context, started, budget);
                StrictJsonDocument.validate(output, () -> checkExecution(context, started, budget));
                checkExecution(context, started, budget);
                // Strict validation has already limited leading whitespace to JSON whitespace.
                if (!output.stripLeading().startsWith("{")) {
                    throw new IllegalArgumentException("Invalid custom tool response");
                }
                final var decoded = mapper.fromString(CustomToolOutput.class, output);
                checkExecution(context, started, budget);
                final var rendered = render(decoded);
                checkExecution(context, started, budget);
                if (rendered.getBytes(StandardCharsets.UTF_8).length > config.maxOutputBytes()) {
                    throw failure("OUTPUT_LIMIT", "rendered response exceeds the configured byte limit");
                }
                checkExecution(context, started, budget);
                final boolean success = decoded.success();
                return new ToolResult(
                        success ? ToolResult.Status.OK : ToolResult.Status.ERROR, rendered, List.of(), success);
            } catch (final ToolDiagnosticException diagnostic) {
                throw diagnostic;
            } catch (final IOException | RuntimeException | StackOverflowError invalid) {
                throw failure("INVALID_OUTPUT", "stdout must contain exactly one valid UTF-8 simple-json object");
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure("CANCELLED", "process execution was cancelled");
        } catch (final IOException | ExecutionException failed) {
            throw failure("INVOCATION_FAILED", "could not invoke executable or read its output");
        } finally {
            // The command handle closes first: it owns namespace and egress teardown, not ProcessService.
            cleanup(process, sandboxed == null, descendants, readers);
        }
    }

    private String render(final CustomToolOutput output) {
        var text = output.result() == null ? "" : output.result();
        if (!output.success() && output.error() != null && !output.error().isEmpty()) {
            text = output.error() + (text.isEmpty() ? "" : "\n" + text);
        }
        final var data = output.data();
        if (data != null) {
            final var json = data instanceof String || data instanceof Number || data instanceof Boolean
                    ? String.valueOf(data)
                    : mapper.toString(data);
            text += (text.isEmpty() ? "" : "\n\n") + "```json\n" + json + "\n```";
        }
        return text;
    }

    private String input(final Map<String, Object> args, final int limit) {
        final var overflow = new AtomicBoolean();
        final var buffer = new ByteArrayOutputStream(Math.min(limit, 8192)) {
            @Override
            public void write(final int value) {
                check(1);
                super.write(value);
            }

            @Override
            public void write(final byte[] value, final int offset, final int length) {
                check(length);
                super.write(value, offset, length);
            }

            private void check(final int length) {
                if (length > limit - count) {
                    overflow.set(true);
                    throw failure("INPUT_LIMIT", "JSON input exceeds the configured byte limit");
                }
            }
        };
        try {
            mapper.write(args, buffer);
        } catch (final RuntimeException failed) {
            if (overflow.get()) {
                throw failure("INPUT_LIMIT", "JSON input exceeds the configured byte limit");
            }
            throw failed;
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private void cleanup(
            final Process process,
            final boolean direct,
            final Set<ProcessHandle> descendants,
            final ExecutorService readers) {
        // Cleanup may reap even when cancellation arrived as an interrupt. Restore the caller's flag afterwards.
        final var interrupted = Thread.interrupted();
        try {
            // Kill before closing pipes: closing a stream while another thread reads it can otherwise block.
            try {
                if (direct && process != null) {
                    try {
                        stopObservedDescendants(process, descendants);
                    } finally {
                        processes.dispose(process);
                    }
                }
            } finally {
                // A reparented, unsampled child can still hold a pipe open after disposal.
                // Never acquire a pipe's read/close lock on the invocation thread.
                if (process != null) {
                    Thread.startVirtualThread(() -> close(process.getInputStream()));
                    Thread.startVirtualThread(() -> close(process.getErrorStream()));
                    Thread.startVirtualThread(() -> close(process.getOutputStream()));
                }
                readers.shutdownNow();
                try {
                    readers.awaitTermination(PIPE_GRACE_MILLIS, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void drain(
            final InputStream stream,
            final ByteArrayOutputStream capture,
            final AtomicLong bytes,
            final AtomicBoolean overflow,
            final int limit,
            final int captureLimit) {
        // The invocation owns these streams. In particular, do not close a pipe on overflow:
        // that could SIGPIPE the leader before ProcessService snapshots and kills its children.
        try {
            final var buffer = new byte[Math.min(8192, limit + 1)];
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (overflow.get()) {
                    continue;
                }
                if (bytes.addAndGet(count) > limit) {
                    overflow.set(true);
                    continue;
                }
                final var remaining = captureLimit - capture.size();
                if (remaining > 0) {
                    capture.write(buffer, 0, Math.min(count, remaining));
                }
            }
        } catch (final IOException failed) {
            throw failure("INVOCATION_FAILED", "could not read process output");
        }
    }

    /** Best effort, not containment or evidence that the whole tree is gone. */
    private void stopObservedDescendants(final Process process, final Set<ProcessHandle> observed) {
        final var toStop = new HashSet<ProcessHandle>();
        if (process.isAlive()) {
            sampleDescendants(process.toHandle(), toStop);
        }
        for (final var child : observed) {
            // A previously observed branch may have reparented and forked since the last poll.
            if (child.isAlive() && toStop.add(child)) {
                sampleDescendants(child, toStop);
            }
        }
        observed.addAll(toStop);
        toStop.forEach(ProcessHandle::destroyForcibly);
    }

    private void sampleDescendants(final ProcessHandle parent, final Set<ProcessHandle> into) {
        if (parent.isAlive()) {
            final var snapshot = parent.descendants().toList();
            // The enumeration can race an exit and PID reuse. Keep only snapshots taken while
            // the original handle was still live, and retain handles rather than looking up PIDs.
            if (parent.isAlive()) {
                into.addAll(snapshot);
            }
        }
    }

    private Path trustedPath(final String value) {
        final var expanded = value.startsWith("~/")
                ? Path.of(System.getProperty("user.home")).resolve(value.substring(2))
                : Path.of(value);
        if (!expanded.isAbsolute()) {
            throw failure("INVOCATION_FAILED", "executable paths must be absolute");
        }
        return expanded;
    }

    private void checkExecution(final ToolContext context, final long started, final long budget) {
        checkCancelled(context);
        if (nanoTime() - started >= budget) {
            throw failure("TIMEOUT", "process exceeded its execution deadline");
        }
    }

    private void checkCancelled(final ToolContext context) {
        if (Thread.currentThread().isInterrupted() || context.isCancelled() || context.isCallCancelled()) {
            throw failure("CANCELLED", "process execution was cancelled");
        }
    }

    private ToolDiagnosticException failure(final String code, final String message) {
        // Metadata only: never attach process exceptions, input, paths, argv, or output.
        final var safe = code + ": " + message;
        return new ToolDiagnosticException(safe, safe);
    }

    private void close(final AutoCloseable resource) {
        try {
            resource.close();
        } catch (final Exception ignored) {
            // Disposal already ran; a pipe close failure must not mask the sanitized execution diagnostic.
        }
    }
}
