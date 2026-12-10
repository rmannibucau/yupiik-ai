/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.web;

import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.jsonrpc.impl.JsonRpcMethod;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxConfiguration;
import io.yupiik.ia.agent.core.configuration.SandboxFilesystemConfiguration;
import io.yupiik.ia.agent.core.permissions.PermissionService;
import io.yupiik.ia.agent.core.sandbox.SessionSandbox;
import io.yupiik.ia.agent.core.shell.SessionRuntime;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(TestWebJsonMapper.class)
@FusionSupport(modules = WebConfigurationTestModule.class)
class WebFilePreviewTest {
    @TempDir
    Path root;

    @Test
    void attachedRuntimeNeverCreatesUnknownSessions() {
        try (final var manager = new WebSessionManager(null, null, null, null, null, null, null, null, null, null)) {
            assertThrows(IllegalArgumentException.class, () -> manager.attachedRuntime(null));
            assertThrows(IllegalArgumentException.class, () -> manager.attachedRuntime("unknown"));
            assertFalse(manager.isAttached("unknown"));
        }
    }

    @Test
    void requiresAnAttachedSessionBeforeLookingUpAnyRuntime() {
        final var calls = new AtomicInteger();
        try (final var manager = manager(Map.of(), calls, null)) {
            final var rpc = rpc(manager);
            for (final var id : new String[] {null, "", "unknown"}) {
                assertThrows(IllegalArgumentException.class, () -> rpc.filePreview(id, "text", null));
            }
            assertEquals(0, calls.get(), "runtime() would otherwise attach an arbitrary session");
        }
    }

    @Test
    void mapsCorePagesAndErrorsToWebJsonWithoutBroadcasting(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        final var first = Files.createDirectory(root.resolve("one"));
        final var second = Files.createDirectory(root.resolve("two"));
        Files.writeString(
                first.resolve("text"),
                IntStream.rangeClosed(1, 850).mapToObj(Integer::toString).collect(joining("\n")));
        Files.writeString(second.resolve("text"), "<script>second session</script>");
        Files.writeString(first.resolve("denied"), "private content");
        final var calls = new AtomicInteger();
        final var broker = new SseBroker(mapper);
        try (final var one = sandbox(configuration, first);
                final var two = sandbox(configuration, second);
                final var manager =
                        manager(Map.of("one", runtime(first, one), "two", runtime(second, two)), calls, broker)) {
            final var events = new ArrayList<byte[]>();
            broker.subscribe("one", events::add);
            final var rpc = rpc(manager);
            final var page = rpc.filePreview("one", "text#L401-L403", null);
            assertEquals(first.resolve("text").toString(), page.path());
            assertEquals(400, page.offset());
            assertEquals(400, page.lines().size());
            assertEquals("401", page.lines().getFirst());
            assertEquals(401, page.startLine());
            assertEquals(403, page.endLine());
            assertTrue(page.hasPrevious());
            assertTrue(page.hasNext());
            assertNull(page.error());
            assertEquals(page, mapper.fromString(WebJsonRpc.FilePreview.class, mapper.toString(page)));
            final var last = rpc.filePreview("one", "text#L401-L403", 800);
            assertEquals(800, last.offset());
            assertEquals(50, last.lines().size());
            assertFalse(last.hasNext());
            assertEquals(
                    List.of("<script>second session</script>"),
                    rpc.filePreview("two", "text", null).lines());
            final var denied = rpc.filePreview("one", "denied", 0);
            assertEquals("access_denied", denied.error());
            assertTrue(denied.lines().isEmpty());
            assertFalse(mapper.toString(denied).contains("private content"));
            assertEquals("not_found", rpc.filePreview("one", "missing", null).error());
            assertTrue(events.isEmpty(), "preview content must not enter SSE");
        } finally {
            broker.close();
        }
    }

    @Test
    void generatedRpcBindsIdTargetAndOptionalOffset(
            final JsonMapper mapper, @Fusion final CodingAgentConfiguration configuration) throws Exception {
        Files.writeString(root.resolve("text"), "first\nsecond");
        final var calls = new AtomicInteger();
        try (final var sandbox = sandbox(configuration, root);
                final var manager = manager(Map.of("attached", runtime(root, sandbox)), calls, null)) {
            final var rpc = rpc(manager);
            try (final var bindings = WebBindings.create(rpc, mapper);
                    final var methods = bindings.lookups(JsonRpcMethod.class)) {
                final var method = methods.instance().stream()
                        .filter(candidate -> candidate.name().equals("session.filePreview"))
                        .findFirst()
                        .orElseThrow();
                assertEquals(
                        rpc.filePreview("attached", "text#L2", null),
                        method.invoke(new JsonRpcMethod.Context(null, Map.of("id", "attached", "target", "text#L2")))
                                .toCompletableFuture()
                                .join());
                assertEquals(
                        rpc.filePreview("attached", "text", 1),
                        method.invoke(new JsonRpcMethod.Context(
                                        null, Map.of("id", "attached", "target", "text", "offset", 1)))
                                .toCompletableFuture()
                                .join());
                assertThrows(
                        RuntimeException.class,
                        () -> method.invoke(new JsonRpcMethod.Context(null, Map.of("target", "text")))
                                .toCompletableFuture()
                                .join());
                assertThrows(
                        RuntimeException.class,
                        () -> method.invoke(new JsonRpcMethod.Context(null, Map.of("id", "attached")))
                                .toCompletableFuture()
                                .join());
                assertThrows(
                        IllegalArgumentException.class, () -> rpc.filePreview("attached", "https://example.com", null));
            }
        }
    }

    private SessionSandbox sandbox(final CodingAgentConfiguration configuration, final Path workdir) {
        final var configured = configuration.sandbox();
        return new SessionSandbox(
                new SandboxConfiguration(
                        true,
                        configured.helper(),
                        new SandboxFilesystemConfiguration(
                                List.of(workdir.toString()),
                                List.of(workdir.toString()),
                                List.of(workdir.resolve("denied").toString()),
                                List.of()),
                        configured.network(),
                        configured.trustedIntegrations(),
                        configured.macOs(),
                        configured.environment(),
                        configured.unix()),
                workdir,
                workdir,
                new PermissionService(configuration, workdir),
                workdir.resolve("scratch"));
    }

    private SessionRuntime runtime(final Path workdir, final SessionSandbox sandbox) {
        return new SessionRuntime(
                null, new PermissionService(workdir) {}, null, null, null, null, null, null, workdir, sandbox);
    }

    private WebSessionManager manager(
            final Map<String, SessionRuntime> runtimes, final AtomicInteger calls, final SseBroker broker) {
        return new WebSessionManager(null, null, null, null, null, null, null, broker, null, null) {
            @Override
            public SessionRuntime attachedRuntime(final String id) {
                if (id == null || !runtimes.containsKey(id)) {
                    throw new IllegalArgumentException("Session is not attached");
                }
                calls.incrementAndGet();
                return runtimes.get(id);
            }

            @Override
            public SessionRuntime runtime(final String id) {
                throw new AssertionError("file previews must never auto-attach a session");
            }
        };
    }

    private WebJsonRpc rpc(final WebSessionManager manager) {
        return new WebJsonRpc(
                null, null, manager, null, null, null, null, null, null, null, null, null, new SessionRuntimeFactory() {
                    @Override
                    public Path resolveWorkdir(final Path explicit, final String sessionId) {
                        return root;
                    }
                });
    }
}
