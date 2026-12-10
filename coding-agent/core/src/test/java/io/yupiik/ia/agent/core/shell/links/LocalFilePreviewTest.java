/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.shell.links;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxHelperConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxMacOsConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxNetworkConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxUnixConfiguration;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFilePreviewTest {
    @TempDir
    Path root;

    private final LocalFilePreview preview = new LocalFilePreview();

    @Test
    void boundsPagesAndStartsAtTheLinkedLine() throws Exception {
        final var project = Files.createDirectory(root.resolve("project"));
        Files.writeString(
                project.resolve("text"),
                IntStream.rangeClosed(1, 900).mapToObj(Integer::toString).collect(joining("\n")));
        try (final var sandbox = sandbox(project, List.of(), new AtomicInteger())) {
            final var runtime = runtime(project, sandbox);
            final var target = LocalFileLink.parse("text#L401-L403").orElseThrow();
            final var page = preview.read(runtime, target, null);
            assertNull(page.error());
            assertEquals(400, page.offset());
            assertEquals(400, page.lines().size());
            assertEquals("401", page.lines().getFirst());
            assertEquals(401, page.startLine());
            assertEquals(403, page.endLine());
            assertTrue(page.hasPrevious());
            assertTrue(page.hasNext());
            final var previous = preview.read(runtime, target, -400);
            assertEquals(0, previous.offset());
            assertFalse(previous.hasPrevious());
            final var last = preview.read(runtime, target, Integer.MAX_VALUE);
            assertEquals(List.of("900"), last.lines());
            assertFalse(last.hasNext());
        }
    }

    @Test
    void returnsStructuredErrorsForNonTextDirectoriesMissingAndOversizedFiles() throws Exception {
        final var project = Files.createDirectory(root.resolve("project"));
        Files.write(project.resolve("nul"), new byte[] {65, 0, 66});
        Files.write(project.resolve("invalid-utf8"), new byte[] {(byte) 0xff});
        Files.writeString(project.resolve("large"), "x".repeat(1024 * 1024 + 1));
        Files.writeString(project.resolve("empty"), "");
        Files.createDirectory(project.resolve("directory"));
        try (final var sandbox = sandbox(project, List.of(), new AtomicInteger())) {
            final var runtime = runtime(project, sandbox);
            assertEquals("not_text", read(runtime, "nul").error());
            assertEquals("not_text", read(runtime, "invalid-utf8").error());
            assertEquals("too_large", read(runtime, "large").error());
            assertEquals("not_regular_file", read(runtime, "directory").error());
            assertEquals("not_found", read(runtime, "missing").error());
            assertNull(read(runtime, "empty").error());
            assertEquals(List.of(), read(runtime, "empty").lines());
        }
    }

    @Test
    void deniedReadsDoNotDiscloseExistenceOrTextAndSymlinksCannotEscape() throws Exception {
        final var project = Files.createDirectory(root.resolve("project"));
        final var outside = Files.writeString(root.resolve("secret"), "not for the browser");
        Files.writeString(project.resolve("denied"), "not for the browser");
        Files.createSymbolicLink(project.resolve("link"), outside);
        final var approvals = new AtomicInteger();
        try (final var sandbox =
                sandbox(project, List.of(project.resolve("denied").toString()), approvals)) {
            final var runtime = runtime(project, sandbox);
            for (final var target : List.of("denied", "../secret", "../missing", "link")) {
                final var result = read(runtime, target);
                assertEquals("access_denied", result.error(), target);
                assertEquals(List.of(), result.lines());
                assertEquals(target, result.path());
            }
            assertEquals(3, approvals.get(), "Explicit deny must not prompt; outside reads must request permission");
        }
    }

    @Test
    void sessionsResolveTheSameDestinationToTheirOwnWorkdirAndPolicy() throws Exception {
        final var first = Files.createDirectory(root.resolve("first"));
        final var second = Files.createDirectory(root.resolve("second"));
        Files.writeString(first.resolve("text"), "first session");
        Files.writeString(second.resolve("text"), "second session");
        try (final var one = sandbox(first, List.of(), new AtomicInteger());
                final var two = sandbox(second, List.of(), new AtomicInteger())) {
            assertEquals(
                    List.of("first session"), read(runtime(first, one), "text").lines());
            assertEquals(
                    List.of("second session"),
                    read(runtime(second, two), "text").lines());
            assertEquals(
                    "access_denied",
                    read(runtime(first, one), second.resolve("text").toString()).error());
        }
    }

    private LocalFilePreview.Preview read(final SessionRuntime runtime, final String target) {
        return preview.read(runtime, LocalFileLink.parse(target).orElseThrow(), null);
    }

    private SessionRuntime runtime(final Path project, final SessionSandbox sandbox) {
        return new SessionRuntime(
                null, new PermissionService(project) {}, null, null, null, null, null, null, project, sandbox);
    }

    private SessionSandbox sandbox(final Path project, final List<String> denies, final AtomicInteger approvals) {
        final var permissions = new PermissionService(project) {};
        permissions.setGate(request -> {
            approvals.incrementAndGet();
            return ApprovalGate.Result.DENY;
        });
        final var configuration = new SandboxConfiguration(
                true,
                new SandboxHelperConfiguration(""),
                new SandboxFilesystemConfiguration(
                        List.of(project.toString()), List.of(project.toString()), denies, List.of()),
                new SandboxNetworkConfiguration(List.of()),
                List.of(),
                new SandboxMacOsConfiguration(false),
                new SandboxEnvironmentConfiguration(List.of(), Map.of()),
                new SandboxUnixConfiguration(List.of()));
        return new SessionSandbox(configuration, project, project, permissions, project.resolve("scratch"));
    }
}
