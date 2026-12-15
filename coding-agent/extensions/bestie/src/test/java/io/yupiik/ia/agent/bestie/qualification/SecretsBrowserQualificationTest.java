/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.bootstrap.JavaSecretsBrowserJourney;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Journey only: external containment admission and a reviewed fresh PID-namespace observer remain mandatory. */
class SecretsBrowserQualificationTest {
    private static final String PREFIX = "bestie.secrets.browser.";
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
    private static final String PASSED = "{\"schema\":1,\"status\":\"passed\",\"checks\":["
            + String.join(",", CHECKS.stream().map(value -> '"' + value + '"').toList()) + "]}\n";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    @TempDir
    private Path directory;

    @Test
    @EnabledIfSystemProperty(named = "bestie.secrets.browser.serialized", matches = "true")
    @Timeout(175)
    void secrets13BrowserJourney() {
        var passed = false;
        try {
            final var properties = new HashMap<String, String>();
            for (final var name : List.of("uiJar", "uiSha256", "node", "firefox", "metadata", "metadataSha256")) {
                properties.put(PREFIX + name, System.getProperty(PREFIX + name));
            }
            final var inputs = inputs(properties);
            final var parent = privateParent();
            final var command = command(inputs, parent, System.getProperty("java.class.path"));
            passed = runChild(command);
        } catch (final InterruptedException failure) {
            Thread.currentThread().interrupt();
        } catch (final Exception failure) {
            // Deliberately do not attach exceptions: paths and private diagnostics must not reach JUnit reports.
            passed = false;
        }
        assertTrue(passed, "Secrets13 journey not accepted; private inputs, result or owned-child closure failed");
    }

    private static Inputs inputs(final Map<String, String> properties) throws Exception {
        final var digest = properties.get(PREFIX + "uiSha256");
        require(digest != null && SHA256.matcher(digest).matches());
        final var jar = absoluteFile(properties.get(PREFIX + "uiJar"), false);
        final var node = absoluteFile(properties.get(PREFIX + "node"), true);
        final var firefox = absoluteFile(properties.get(PREFIX + "firefox"), true);
        final var adapter = absoluteFile(
                Path.of("src/test/browser/secrets-browser-main.mjs")
                        .toAbsolutePath()
                        .normalize()
                        .toString(),
                false);
        require(digest.equals(sha256(jar)));
        final var metadata = absoluteFile(properties.get(PREFIX + "metadata"), false);
        final var metadataDigest = properties.get(PREFIX + "metadataSha256");
        require(metadataDigest != null && SHA256.matcher(metadataDigest).matches());
        require(metadataDigest.equals(sha256(metadata)));
        return new Inputs(jar, digest, node, adapter, firefox, metadata, metadataDigest);
    }

    private static Path absoluteFile(final String value, final boolean executable) throws IOException {
        require(value != null && !value.isBlank());
        final var path = Path.of(value);
        require(path.isAbsolute() && Files.isRegularFile(path) && Files.isReadable(path));
        require(!executable || Files.isExecutable(path));
        return path.normalize();
    }

    private static String sha256(final Path path) throws Exception {
        final var digest = MessageDigest.getInstance("SHA-256");
        try (final var input = Files.newInputStream(path)) {
            final var buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private Path privateParent() throws IOException {
        return Files.createTempDirectory(
                directory.toAbsolutePath(),
                "journey-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static List<String> command(final Inputs inputs, final Path parent, final String classpath)
            throws IOException {
        require(parent.isAbsolute() && Files.isDirectory(parent));
        require(Files.getPosixFilePermissions(parent).equals(PosixFilePermissions.fromString("rwx------")));
        require(classpath != null && !classpath.isBlank());
        final var entries = new ArrayList<String>();
        for (final var entry : classpath.split(Pattern.quote(File.pathSeparator), -1)) {
            require(!entry.isBlank());
            final var absolute = Path.of(entry).toAbsolutePath().normalize();
            require(Files.exists(absolute));
            entries.add(absolute.toString());
        }
        final var java = absoluteFile(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), true);
        return List.of(
                java.toString(),
                "-cp",
                String.join(File.pathSeparator, entries),
                JavaSecretsBrowserJourney.class.getName(),
                parent.toString(),
                inputs.jar().toString(),
                inputs.node().toString(),
                inputs.adapter().toString(),
                inputs.firefox().toString(),
                inputs.digest(),
                inputs.metadata().toString(),
                inputs.metadataDigest());
    }

    private static boolean accepted(final int exit, final byte[] stdout, final byte[] stderr) {
        return exit == 0
                && stderr.length == 0
                && MessageDigest.isEqual(PASSED.getBytes(StandardCharsets.US_ASCII), stdout);
    }

    private static byte[] readBounded(final InputStream input, final int maximum) throws IOException {
        final var output = new ByteArrayOutputStream();
        final var buffer = new byte[256];
        int count;
        while ((count = input.read(buffer, 0, Math.min(buffer.length, maximum + 1 - output.size()))) != -1) {
            require(output.size() + count <= maximum);
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static <T> T result(final Future<T> future, final long deadline) throws Exception {
        final var remaining = deadline - System.nanoTime();
        require(remaining > 0);
        return future.get(remaining, TimeUnit.NANOSECONDS);
    }

    private static boolean runChild(final List<String> command) throws Exception {
        final var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(135);
        final ExecutorService executor = Executors.newCachedThreadPool(task -> {
            final var thread = new Thread(task, "secrets-qualification-private-pipe");
            thread.setDaemon(true);
            return thread;
        });
        Process child = null;
        var passed = false;
        var closed = false;
        try {
            // Launch on the owning thread: no asynchronous acquisition can race cleanup.
            child = new ProcessBuilder(command).start();
            final var owned = child;
            final var stdout = executor.submit(() -> readBounded(owned.getInputStream(), 2048));
            final var stderr = executor.submit(() -> readBounded(owned.getErrorStream(), 1));
            result(
                    executor.submit(() -> {
                        owned.getOutputStream().close();
                        return true;
                    }),
                    deadline);
            final var out = result(stdout, deadline);
            final var err = result(stderr, deadline);
            require(owned.waitFor(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            require(System.nanoTime() < deadline);
            passed = accepted(owned.exitValue(), out, err);
        } finally {
            // A fresh finite cleanup allowance is inside the 175-second method bound, not an exchange retry.
            final var cleanup = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            // JUnit interruption must not prevent the actual owned-process wait.
            final var interrupted = Thread.interrupted();
            try {
                if (child != null) {
                    if (child.isAlive()) {
                        child.destroy();
                        if (!child.waitFor(3, TimeUnit.SECONDS)) {
                            child.destroyForcibly();
                        }
                    }
                    require(child.waitFor(7, TimeUnit.SECONDS) && !child.isAlive());
                    final var owned = child;
                    result(
                            executor.submit(() -> {
                                for (final var stream : List.of(
                                        owned.getOutputStream(), owned.getInputStream(), owned.getErrorStream())) {
                                    stream.close();
                                }
                                return true;
                            }),
                            cleanup);
                }
                closed = true;
            } finally {
                executor.shutdownNow();
                try {
                    closed &= executor.awaitTermination(Math.max(1, cleanup - System.nanoTime()), TimeUnit.NANOSECONDS);
                } finally {
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        return passed && closed;
    }

    private static void require(final boolean condition) throws IOException {
        if (!condition) {
            throw new IOException("Private qualification invariant");
        }
    }

    private record Inputs(
            Path jar, String digest, Path node, Path adapter, Path firefox, Path metadata, String metadataDigest) {}

    @Test
    void exactOrderedSecrets13VerdictAccepted() {
        final var expected =
                "{\"schema\":1,\"status\":\"passed\",\"checks\":[\"lazy-locked\",\"unlock-empty\",\"dialog-cancel-unchanged\",\"cancel-save-unchanged\",\"save-long-preview\",\"save-short-mask\",\"replace-short-mask\",\"lock-hidden\",\"unlock-persistence\",\"delete-empty\",\"dom-storage-clean\",\"navigation-pending-add-unchanged\",\"task-environment-reference-completion-unchanged\"]}\n";
        assertTrue(accepted(0, bytes(expected), new byte[0]));
    }

    @Test
    void malformedOrIncompleteVerdictsRejected() {
        for (final var value : List.of(
                PASSED.substring(0, PASSED.length() - 2),
                PASSED + "suffix",
                PASSED + PASSED,
                "prefix" + PASSED,
                PASSED + "\n",
                PASSED.replace(",\"unlock-empty\"", ""),
                PASSED.replace("\"unlock-empty\"", "\"lazy-locked\""),
                PASSED.replace("]}", ",\"extra\"]}"),
                PASSED.replace("schema\":1", "schema\":2"),
                PASSED.replace("passed", "failed"),
                PASSED.replace("passed", "HOLD"),
                "{\"schema\":1,\"status\":\"passed\",\"checks\":[]}\n")) {
            assertFalse(accepted(0, bytes(value), new byte[0]));
        }
    }

    @Test
    void nonzeroSignalAndStderrRejected() {
        for (final var exit : List.of(1, 2, 137, 143, -1)) {
            assertFalse(accepted(exit, bytes(PASSED), new byte[0]));
        }
        assertFalse(accepted(0, bytes(PASSED), bytes("x")));
    }

    @Test
    void boundedCaptureRejectsOverflow() throws IOException {
        assertEquals(
                PASSED,
                new String(readBounded(new ByteArrayInputStream(bytes(PASSED)), 2048), StandardCharsets.US_ASCII));
        assertThrows(IOException.class, () -> readBounded(new ByteArrayInputStream(new byte[2049]), 2048));
        assertThrows(IOException.class, () -> readBounded(new ByteArrayInputStream(new byte[2]), 1));
    }

    @Test
    void expiredFutureDeadlineRejected() {
        assertThrows(IOException.class, () -> result(CompletableFuture.completedFuture(true), System.nanoTime() - 1));
    }

    @Test
    void unfinishedCaptureCannotOutliveItsDeadline() {
        final var pending = new CompletableFuture<byte[]>();
        try {
            assertThrows(
                    TimeoutException.class,
                    () -> result(pending, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20)));
        } finally {
            pending.cancel(true);
        }
    }

    @Test
    void explicitInputsAndFixedAdapterAccepted() throws Exception {
        final var properties = validProperties();
        final var value = inputs(properties);
        assertEquals(properties.get(PREFIX + "uiSha256"), value.digest());
        assertEquals(
                Path.of("src/test/browser/secrets-browser-main.mjs")
                        .toAbsolutePath()
                        .normalize(),
                value.adapter());
    }

    @Test
    void missingAndInvalidDigestsRejected() throws Exception {
        final var properties = validProperties();
        properties.remove(PREFIX + "uiSha256");
        assertThrows(IOException.class, () -> inputs(properties));
        for (final var digest : List.of("", "0".repeat(63), "0".repeat(65), "A".repeat(64), "g".repeat(64))) {
            properties.put(PREFIX + "uiSha256", digest);
            assertThrows(IOException.class, () -> inputs(properties));
        }
    }

    @Test
    void mismatchedDigestRejected() throws Exception {
        final var properties = validProperties();
        properties.put(PREFIX + "uiSha256", "0".repeat(64));
        assertThrows(IOException.class, () -> inputs(properties));
    }

    @Test
    void metadataPinIsMandatoryAndNeverAdoptedFromExistingFile() throws Exception {
        final var properties = validProperties();
        properties.remove(PREFIX + "metadataSha256");
        assertThrows(IOException.class, () -> inputs(properties));
        for (final var pin : List.of("", "0".repeat(63), "A".repeat(64), "0".repeat(64))) {
            properties.put(PREFIX + "metadataSha256", pin);
            assertThrows(IOException.class, () -> inputs(properties));
        }
        final var valid = validProperties();
        Files.writeString(Path.of(valid.get(PREFIX + "metadata")), "changed");
        assertThrows(IOException.class, () -> inputs(valid));
    }

    @Test
    void missingRelativeAndNonRegularPathsRejected() throws Exception {
        for (final var name : List.of("uiJar", "node", "firefox", "metadata")) {
            final var properties = validProperties();
            final var saved = properties.remove(PREFIX + name);
            assertThrows(IOException.class, () -> inputs(properties));
            for (final var value :
                    List.of("relative", "", directory.resolve("absent").toString(), directory.toString())) {
                properties.put(PREFIX + name, value);
                assertThrows(IOException.class, () -> inputs(properties));
            }
            properties.put(PREFIX + name, saved);
        }
    }

    @Test
    void nonExecutableBinariesRejected() throws Exception {
        final var file = Files.writeString(directory.resolve("not-executable"), "test-only");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        for (final var name : List.of("node", "firefox")) {
            final var properties = validProperties();
            properties.put(PREFIX + name, file.toString());
            assertThrows(IOException.class, () -> inputs(properties));
        }
    }

    @Test
    void commandIsShellFreeWithAbsoluteClasspathAndEightJourneyArguments() throws Exception {
        final var value = inputs(validProperties());
        final var parent = privateParent();
        final var argv = command(value, parent, "." + File.pathSeparator + directory);
        assertEquals(12, argv.size());
        assertEquals(
                Path.of(System.getProperty("java.home"), "bin", "java")
                        .normalize()
                        .toString(),
                argv.getFirst());
        assertEquals("-cp", argv.get(1));
        for (final var entry : argv.get(2).split(Pattern.quote(File.pathSeparator))) {
            assertTrue(Path.of(entry).isAbsolute());
        }
        assertEquals(
                List.of(
                        JavaSecretsBrowserJourney.class.getName(),
                        parent.toString(),
                        value.jar().toString(),
                        value.node().toString(),
                        value.adapter().toString(),
                        value.firefox().toString(),
                        value.digest(),
                        value.metadata().toString(),
                        value.metadataDigest()),
                argv.subList(3, 12));
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(parent));
        assertThrows(IOException.class, () -> command(value, parent, ""));
        assertThrows(IOException.class, () -> command(value, parent, "." + File.pathSeparator));
        assertThrows(IOException.class, () -> command(value, Path.of("relative"), "."));
    }

    private Map<String, String> validProperties() throws Exception {
        final var jar = Files.writeString(directory.resolve("private artifact ; test.jar"), "not an archive");
        final var binary = Files.writeString(directory.resolve("never executed ; binary"), "test-only");
        Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwx------"));
        final var metadata = Files.writeString(directory.resolve("metadata.json"), "{}");
        return new HashMap<>(Map.of(
                PREFIX + "metadata",
                metadata.toAbsolutePath().toString(),
                PREFIX + "metadataSha256",
                sha256(metadata),
                PREFIX + "uiJar",
                jar.toAbsolutePath().toString(),
                PREFIX + "uiSha256",
                sha256(jar),
                PREFIX + "node",
                binary.toAbsolutePath().toString(),
                PREFIX + "firefox",
                binary.toAbsolutePath().toString()));
    }

    private static byte[] bytes(final String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
