/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded local service-manager transport, not a general-purpose command execution API. */
public final class ServiceCommandRunner implements ServiceLifecycle.CommandRunner {
    private static final Set<String> UNIT_OPERATIONS =
            Set.of("is-enabled", "is-active", "enable", "disable", "start", "stop");
    private static final Set<String> ENVIRONMENT =
            Set.of("HOME", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "LANG", "SYSTEMD_PAGER", "SYSTEMD_COLORS");
    private final Path metadata;
    private final Transport transport;
    private final Map<String, String> environment;
    private final Duration timeout;
    private final Duration reapTimeout;
    private final int maxOutputBytes;

    public ServiceCommandRunner(
            final Path unitDirectory,
            final Transport transport,
            final Map<String, String> environment,
            final Duration timeout,
            final Duration reapTimeout,
            final int maxOutputBytes) {
        if (!unitDirectory.isAbsolute() || !unitDirectory.equals(unitDirectory.normalize())) {
            throw new IllegalArgumentException("Absolute normalized unit directory required");
        }
        this.metadata = unitDirectory.resolve(".bestie-service");
        this.transport = Objects.requireNonNull(transport);
        this.environment = Map.copyOf(environment);
        if (!ENVIRONMENT.containsAll(environment.keySet())
                || environment.values().stream()
                        .anyMatch(value -> value.codePoints().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("Unsupported service command environment");
        }
        this.timeout = bounded(timeout, Duration.ofSeconds(60));
        this.reapTimeout = bounded(reapTimeout, Duration.ofSeconds(2));
        if (maxOutputBytes < 1 || maxOutputBytes > 1024 * 1024) {
            throw new IllegalArgumentException("Service command output limit must be 1..1048576 bytes");
        }
        this.maxOutputBytes = maxOutputBytes;
    }

    @Override
    public ServiceLifecycle.CommandResult run(final List<String> argv) throws IOException {
        final var command = trusted(List.copyOf(argv));
        final var process = transport.start(command, environment);
        final var executor = Executors.newVirtualThreadPerTaskExecutor();
        final var result = executor.submit(() -> {
            final var bytes = process.getInputStream().readNBytes(maxOutputBytes + 1);
            if (bytes.length > maxOutputBytes) {
                throw new IOException("Service command output limit exceeded");
            }
            return new ServiceLifecycle.CommandResult(process.waitFor(), new String(bytes, StandardCharsets.UTF_8));
        });
        var interrupted = false;
        try {
            return result.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final TimeoutException failure) {
            throw new IOException("Service command timed out; outcome unknown", failure);
        } catch (final InterruptedException failure) {
            interrupted = true;
            throw new IOException("Service command cancelled; outcome unknown", failure);
        } catch (final ExecutionException failure) {
            // Never include arbitrary command output or transport exception messages in diagnostics.
            if (failure.getCause() instanceof IOException io) {
                throw new IOException("Service command output could not be collected", io);
            }
            throw new IOException("Service command failed; outcome unknown", failure);
        } finally {
            result.cancel(true);
            try {
                reap(process);
            } finally {
                executor.shutdownNow();
                try {
                    if (!executor.awaitTermination(reapTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                        throw new IOException("Service command reader did not terminate; outcome unknown");
                    }
                } catch (final InterruptedException failure) {
                    interrupted = true;
                    throw new IOException("Interrupted while closing service command reader", failure);
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    private void reap(final Process process) throws IOException {
        var interrupted = false;
        try {
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(reapTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                        process.destroyForcibly();
                        if (!process.waitFor(reapTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                            throw new IOException("Service command could not be reaped; outcome unknown");
                        }
                    }
                } catch (final InterruptedException failure) {
                    interrupted = true;
                    process.destroyForcibly();
                    try {
                        if (!process.waitFor(reapTimeout.toNanos(), TimeUnit.NANOSECONDS)) {
                            throw new IOException("Cancelled service command could not be reaped", failure);
                        }
                    } catch (final InterruptedException again) {
                        throw new IOException("Interrupted while reaping service command", again);
                    }
                }
            }
        } finally {
            try (final var output = process.getOutputStream();
                    final var input = process.getInputStream();
                    final var error = process.getErrorStream()) {
                // Close all pipes even on timeout, oversize output, cancellation and wait failures.
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private List<String> trusted(final List<String> argv) throws IOException {
        if (argv.equals(List.of("systemctl", "--user", "daemon-reload"))) {
            return List.of("/usr/bin/systemctl", "--user", "daemon-reload");
        }
        if (argv.size() == 4
                && argv.get(0).equals("systemctl")
                && argv.get(1).equals("--user")
                && UNIT_OPERATIONS.contains(argv.get(2))
                && argv.get(3).equals("bestie.service")) {
            return List.of("/usr/bin/systemctl", "--user", argv.get(2), "bestie.service");
        }
        if (argv.size() == 4 && argv.subList(0, 3).equals(List.of("systemd-analyze", "--user", "verify"))) {
            final var unit = Path.of(argv.get(3));
            if (unit.isAbsolute()
                    && unit.equals(unit.normalize())
                    && unit.getFileName().toString().equals("bestie.service")
                    && unit.getParent() != null
                    && metadata.equals(unit.getParent().getParent())
                    && unit.getParent().getFileName().toString().startsWith("verify-")
                    && !unit.toString().codePoints().anyMatch(Character::isISOControl)) {
                for (var current = unit; current != null; current = current.getParent()) {
                    if (Files.isSymbolicLink(current)) {
                        throw new IOException("Untrusted verification path");
                    }
                }
                if (Files.isRegularFile(unit)) {
                    return List.of("/usr/bin/systemd-analyze", "--user", "verify", unit.toString());
                }
            }
        }
        throw new IOException("Unsupported service command; only fixed Bestie user-manager operations are allowed");
    }

    private static Duration bounded(final Duration value, final Duration maximum) {
        if (value == null || value.isNegative() || value.isZero() || value.compareTo(maximum) > 0) {
            throw new IllegalArgumentException("Invalid service command time limit");
        }
        return value;
    }

    /** Injectable process boundary. Implementations must merge stdout/stderr and never invoke a shell. */
    @FunctionalInterface
    public interface Transport {
        Process start(List<String> argv, Map<String, String> environment) throws IOException;
    }

    /** No process is created until start; PATH and the ambient process environment are never inherited. */
    public static final class LocalTransport implements Transport {
        @Override
        public Process start(final List<String> argv, final Map<String, String> environment) throws IOException {
            final var builder = new ProcessBuilder(argv).redirectErrorStream(true);
            builder.environment().clear();
            builder.environment().putAll(environment);
            return builder.start();
        }
    }
}
