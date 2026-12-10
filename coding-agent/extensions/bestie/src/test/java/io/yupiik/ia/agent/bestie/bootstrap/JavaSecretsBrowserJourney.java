/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
/* Browser test journey: separate external containment qualification and a reviewed fresh PID-namespace observer are mandatory.
 * No raw exception, child output, protocol data, URL or secret may be printed or persisted.
 * Arguments: private parent, pinned UI jar, absolute Node binary, adapter, absolute Firefox binary, expected UI jar SHA-256,
 * absolute offline metadata file, expected raw metadata SHA-256.
 * The first five arguments must be absolute paths; the digest must be 64 lowercase hexadecimal characters.
 * Configuration and replies exist only in the owned child's stdin pipe.
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

public final class JavaSecretsBrowserJourney {
    private static final List<String> CHECKS = List.of(
            "lazy-locked",
            "unlock-empty",
            "dialog-cancel-unchanged",
            "cancel-save-unchanged",
            "save-long-preview",
            "save-short-mask",
            "replace-short-mask",
            "lock-hidden",
            "unlock-persistence",
            "delete-empty",
            "dom-storage-clean",
            "navigation-pending-add-unchanged",
            "task-environment-reference-completion-unchanged");
    private static final Pattern RESULT =
            Pattern.compile("\\{\"schema\":1,\"status\":\"(passed|failed|HOLD)\",\"checks\":\\[(.*)]}");
    private static final String HOLD = "{\"schema\":1,\"status\":\"HOLD\",\"checks\":[]}";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private JavaSecretsBrowserJourney() {
        // No instances.
    }

    public static void main(final String[] args) {
        final var absolute = System.nanoTime() + TimeUnit.SECONDS.toNanos(125);
        final var output = System.out;
        // Suppress fixture/framework incidental diagnostics too. Only the original stream emits a fixed result.
        System.setOut(new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8));
        final var executor = Executors.newCachedThreadPool(task -> {
            final var thread = new Thread(task, "secrets-private-transport");
            thread.setDaemon(true);
            return thread;
        });
        final var child = new AtomicReference<Process>();
        final var fixture = new AtomicReference<SecretsBrowserFixture>();
        final var cancelled = new AtomicBoolean();
        var answer = HOLD;
        var clean = true;
        try {
            require(args.length == 8);
            for (var i = 0; i < 5; i++) {
                require(Path.of(args[i]).isAbsolute());
            }
            // Both pins are caller authority, not computed defaults. Verify before fixture or child acquisition.
            bounded(
                    executor,
                    () -> {
                        verifyBindingFile(Path.of(args[1]), args[5]);
                        verifyBindingFile(Path.of(args[6]), args[7]);
                        return null;
                    },
                    limit(absolute, 5000));
            // Startup is bounded separately. A late successful acquisition is closed by its acquiring worker.
            final var opened = bounded(
                    executor,
                    () -> {
                        final var value = SecretsBrowserFixture.open(Path.of(args[0]), Path.of(args[1]), args[5]);
                        fixture.set(value);
                        if (cancelled.get()) {
                            value.close();
                            throw new IOException("Cancelled");
                        }
                        return value;
                    },
                    limit(absolute, 15000));
            final var process = bounded(
                    executor,
                    () -> {
                        final var value = new ProcessBuilder(
                                        args[2], args[3], args[0], args[4], args[6], args[7], args[5])
                                .start();
                        child.set(value);
                        if (cancelled.get()) {
                            value.destroyForcibly();
                            throw new IOException("Cancelled");
                        }
                        return value;
                    },
                    limit(absolute, 5000));
            // Entire exchange has one absolute deadline; per-write/control caps do not reset it.
            answer = bounded(
                    executor,
                    () -> exchange(
                            process,
                            opened,
                            executor,
                            Math.min(
                                    absolute - TimeUnit.SECONDS.toNanos(15),
                                    System.nanoTime() + TimeUnit.SECONDS.toNanos(100))),
                    absolute - TimeUnit.SECONDS.toNanos(15));
        } catch (final Exception failure) {
            answer = HOLD;
        } finally {
            cancelled.set(true);
            final var process = child.get();
            if (process != null) {
                try {
                    bounded(
                            executor,
                            () -> {
                                reap(process, Math.min(absolute, System.nanoTime() + TimeUnit.SECONDS.toNanos(8)));
                                return null;
                            },
                            absolute);
                } catch (final Exception failure) {
                    clean = false;
                }
                // Closing a blocked pipe can itself block; never do it on the deadline-owning thread.
                try {
                    bounded(
                            executor,
                            () -> {
                                var complete = true;
                                for (final var stream : List.of(
                                        process.getOutputStream(),
                                        process.getInputStream(),
                                        process.getErrorStream())) {
                                    try {
                                        stream.close();
                                    } catch (final IOException failure) {
                                        complete = false;
                                    }
                                }
                                require(complete);
                                return null;
                            },
                            absolute);
                } catch (final Exception failure) {
                    clean = false;
                }
            }
            final var owned = fixture.get();
            if (owned != null) {
                try {
                    bounded(
                            executor,
                            () -> {
                                owned.close();
                                return null;
                            },
                            absolute);
                } catch (final Exception failure) {
                    clean = false;
                }
            }
            executor.shutdownNow();
            try {
                clean &= executor.awaitTermination(Math.max(1, absolute - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (final InterruptedException failure) {
                Thread.currentThread().interrupt();
                clean = false;
            }
        }
        if (!clean || System.nanoTime() >= absolute) {
            answer = HOLD;
        }
        // The enclosing packet must supply a bounded private result sink (never a public terminal).
        output.println(answer);
        output.flush();
        System.exit(answer.contains("\"passed\"") ? 0 : answer.contains("\"failed\"") ? 1 : 2);
    }

    private static void verifyBindingFile(final Path path, final String expected) throws Exception {
        require(expected != null && SHA256.matcher(expected).matches());
        require(path.isAbsolute() && Files.isRegularFile(path) && Files.isReadable(path));
        final var digest = MessageDigest.getInstance("SHA-256");
        try (final var input = Files.newInputStream(path)) {
            final var buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        require(expected.equals(HexFormat.of().formatHex(digest.digest())));
    }

    private static String exchange(
            final Process child,
            final SecretsBrowserFixture fixture,
            final ExecutorService executor,
            final long deadline)
            throws Exception {
        final var stderr = executor.submit(() -> {
            discard(child.getErrorStream(), 65536);
            return null;
        });
        final Writer pipe = new OutputStreamWriter(child.getOutputStream(), StandardCharsets.US_ASCII);
        bounded(
                executor,
                () -> {
                    fixture.writePrivateConfig(pipe);
                    return null;
                },
                limit(deadline, 5000));
        var controls = 0;
        String result = null;
        for (var lines = 0; lines < 5; lines++) {
            if (stderr.isDone()) {
                stderr.get();
            }
            final var line = bounded(executor, () -> readLine(child.getInputStream(), 2048), deadline);
            if (line == null) {
                break;
            }
            if (line.startsWith("{")) {
                require(result == null && controls == 3);
                result = parseResult(line);
                bounded(
                        executor,
                        () -> {
                            pipe.close();
                            return null;
                        },
                        limit(deadline, 5000));
                // No trailing line, byte or second result is permitted.
                require(bounded(executor, () -> readLine(child.getInputStream(), 2048), deadline) == null);
                break;
            }
            require(result == null && validControl(line, controls));
            controls++;
            final var controlDeadline = limit(deadline, controls == 3 ? 10000 : 5000);
            bounded(
                    executor,
                    () -> {
                        if ("REOPEN_SAME_VAULT".equals(line)) {
                            fixture.reopenSameVault(pipe, controlDeadline);
                        } else {
                            require("OK".equals(fixture.control(line)));
                            pipe.write("OK\n");
                            pipe.flush();
                        }
                        return null;
                    },
                    controlDeadline);
            if (controls == 3) {
                bounded(
                        executor,
                        () -> {
                            pipe.close();
                            return null;
                        },
                        limit(deadline, 5000));
            }
        }
        require(result != null);
        require(child.waitFor(remaining(deadline), TimeUnit.NANOSECONDS));
        stderr.get(remaining(deadline), TimeUnit.NANOSECONDS);
        final var expected = result.contains("\"passed\"") ? 0 : result.contains("\"failed\"") ? 1 : 2;
        require(child.exitValue() == expected);
        require(expected != 0 || controls == 3);
        return result;
    }

    private static boolean validControl(final String line, final int step) {
        return step == 0 && "MARK_CANCEL".equals(line)
                || step == 1 && "CHECK_CANCEL".equals(line)
                || step == 2 && "REOPEN_SAME_VAULT".equals(line);
    }

    private static String parseResult(final String line) throws IOException {
        final var match = RESULT.matcher(line);
        require(match.matches());
        final var values = new ArrayList<String>();
        if (!match.group(2).isEmpty()) {
            final var parts = match.group(2).split(",", -1);
            require(parts.length <= CHECKS.size());
            for (var i = 0; i < parts.length; i++) {
                require(parts[i].equals('"' + CHECKS.get(i) + '"'));
                values.add(CHECKS.get(i));
            }
        }
        require(!"passed".equals(match.group(1)) || values.size() == CHECKS.size());
        // Reconstruct from constants; never echo a child's arbitrary line.
        return "{\"schema\":1,\"status\":\"" + match.group(1) + "\",\"checks\":["
                + String.join(
                        ",", values.stream().map(value -> '"' + value + '"').toList()) + "]}";
    }

    private static String readLine(final InputStream input, final int maximum) throws IOException {
        final var line = new StringBuilder();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') {
                return line.toString();
            }
            require(value >= 32 && value <= 126 && line.length() < maximum);
            line.append((char) value);
        }
        require(line.isEmpty());
        return null;
    }

    private static void discard(final InputStream input, final int maximum) throws IOException {
        final var bytes = new byte[4096];
        var total = 0;
        int count;
        while ((count = input.read(bytes)) != -1) {
            total += count;
            require(total <= maximum);
        }
    }

    private static void reap(final Process child, final long deadline) throws Exception {
        if (child.isAlive()) {
            child.destroy();
            if (!child.waitFor(Math.min(remaining(deadline), TimeUnit.SECONDS.toNanos(3)), TimeUnit.NANOSECONDS)) {
                child.destroyForcibly();
            }
        }
        require(child.waitFor(remaining(deadline), TimeUnit.NANOSECONDS) && !child.isAlive());
    }

    private static <T> T bounded(final ExecutorService executor, final Callable<T> operation, final long deadline)
            throws Exception {
        remaining(deadline);
        final Future<T> work = executor.submit(operation);
        try {
            return work.get(remaining(deadline), TimeUnit.NANOSECONDS);
        } finally {
            if (!work.isDone()) {
                work.cancel(true);
            }
        }
    }

    private static long remaining(final long deadline) throws IOException {
        final var remaining = deadline - System.nanoTime();
        require(remaining > 0);
        return remaining;
    }

    private static long limit(final long deadline, final long milliseconds) {
        return Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds));
    }

    private static void require(final boolean condition) throws IOException {
        if (!condition) {
            throw new IOException("Private transport invariant");
        }
    }
}
