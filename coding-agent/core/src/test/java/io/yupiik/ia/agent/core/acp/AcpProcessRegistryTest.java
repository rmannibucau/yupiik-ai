/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.acp;

import static io.yupiik.ia.agent.core.acp.AcpTransportFixture.await;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.yupiik.ai.acp.protocol.StopReason;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.core.shell.slash.AcpStatusCommands;
import io.yupiik.ia.agent.core.shell.slash.SlashRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@FusionSupport(modules = ConfigurationTestModule.class)
class AcpProcessRegistryTest {
    @TempDir
    Path root;

    @Test
    void statusCommandDoesNotLaunchAndOnlyDisplaysRedactedArgv(@Fusion final JsonMapper mapper) throws Exception {
        final var hiddenArg = "status-secret-in-command";
        final var hiddenEnv = "status-secret-in-environment";
        try (final var fixture = new AcpTransportFixture(
                mapper,
                Files.createDirectory(root.resolve(hiddenArg)),
                "normal",
                new AcpProcessRegistry.Deadlines(5_000, 500, 60_000),
                new SandboxEnvironmentConfiguration(List.of(), Map.of("SECRET_ENV", hiddenEnv)))) {
            final var clients = new AcpClients(fixture.configuration());
            final var secrets = new PersistentContentSecrets(
                    new SecretRegistry(null, List.of(), null, List.of(() -> List.of(hiddenArg))));
            final var registry = new SlashRegistry(List.of(new AcpStatusCommands(clients, fixture.registry, secrets)));
            assertTrue(acpTranscript(registry, "/acp").contains("`peer`: not started"));
            final var detail = acpTranscript(registry, "/acp peer");
            assertTrue(detail.contains("Status: not started"));
            assertTrue(detail.contains("Command:"));
            assertTrue(detail.contains("[redacted]"));
            assertFalse(detail.contains(hiddenArg));
            assertFalse(detail.contains(hiddenEnv));
            assertFalse(detail.contains("SECRET_ENV"));
            assertInstanceOf(
                    ShellOutcome.Error.class,
                    registry.dispatch("/acp unknown", null)
                            .toCompletableFuture()
                            .join());
            assertTrue(fixture.frames().isEmpty());

            fixture.registry.acquire("a", "peer", root);
            assertTrue(acpTranscript(registry, "/acp").contains("`peer`: started"));
            final var process = ProcessHandle.of(pid(fixture, "started")).orElseThrow();
            assertTrue(process.destroyForcibly());
            process.onExit().get(5, SECONDS);
            assertTrue(acpTranscript(registry, "/acp peer").contains("Status: not started"));
            assertEquals(1, fixture.frames("method", "initialize").size());
        }
    }

    @Test
    void statusReportsInFlightInitializationWithoutWaitingForIt(@Fusion final JsonMapper mapper) throws Exception {
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var fixture = new AcpTransportFixture(
                        mapper, root, "status-starting", new AcpProcessRegistry.Deadlines(30_000, 500, 60_000))) {
            final var starting = executor.submit(() -> fixture.registry.acquire("a", "peer", root));
            await(() -> !fixture.frames("method", "initialize").isEmpty());
            assertEquals(AcpProcessRegistry.Status.STARTING, fixture.registry.status("peer"));
            assertFalse(starting.isDone());
            final var process = ProcessHandle.of(pid(fixture, "started")).orElseThrow();
            assertTrue(process.destroyForcibly());
            process.onExit().get(5, SECONDS);
            assertEquals(AcpProcessRegistry.Status.NOT_STARTED, fixture.registry.status("peer"));
            assertThrows(ExecutionException.class, () -> starting.get(5, SECONDS));
        }
    }

    private static String acpTranscript(final SlashRegistry registry, final String command) {
        return assertInstanceOf(
                        ShellOutcome.Transcript.class,
                        registry.dispatch(command, null).toCompletableFuture().join())
                .markdown();
    }

    @Test
    void recoveryReleasesTheBindingThroughTheApplicationProxy(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal")) {
            final var proxy = new AcpProcessRegistry$FusionSubclass(() -> fixture.registry);
            final var original = proxy.acquire("a", "peer", root);
            proxy.release("a", "peer");
            assertFalse(original.isActive());
            assertTrue(proxy.acquire("a", "peer", root).isActive());
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void peerIsOutsideTheProcessGroupThatReceivesTerminalInterrupts(@Fusion final JsonMapper mapper) throws Exception {
        assumeTrue(
                List.of(Path.of("/usr/bin/setsid"), Path.of("/bin/setsid")).stream()
                        .anyMatch(path -> Files.isRegularFile(path) && Files.isExecutable(path)),
                "requires a system setsid");
        assumeTrue(Files.isReadable(Path.of("/proc/self/stat")), "requires procfs");
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal")) {
            fixture.registry.acquire("a", "peer", root);
            final var peer = pid(fixture, "started");
            final var stat = Files.readString(Path.of("/proc", Long.toString(peer), "stat"));
            // Skip the parenthesized command name, which may contain spaces.
            final var fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            assertEquals(peer, Long.parseLong(fields[2]), "peer process group ID");
            assertEquals(peer, Long.parseLong(fields[3]), "peer session ID");
        }
    }

    @Test
    void concurrentFirstSendsShareStartupButKeepSeparateCanonicalDirectories(@Fusion final JsonMapper mapper)
            throws Exception {
        final var first = Files.createDirectory(root.resolve("one"));
        final var second = Files.createDirectory(root.resolve("two"));
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal");
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            assertTrue(fixture.frames().isEmpty());
            assertThrows(AcpClient.Failure.class, () -> fixture.registry.acquire("x", "missing", root));
            assertThrows(AcpClient.Failure.class, () -> fixture.registry.acquire("x", "peer", root.resolve("missing")));
            assertTrue(fixture.frames().isEmpty());
            final var go = new CompletableFuture<Void>();
            final var left = executor.submit(() -> {
                go.join();
                return fixture.registry.acquire("a", "peer", first.resolve("..").resolve("one"));
            });
            final var right = executor.submit(() -> {
                go.join();
                return fixture.registry.acquire("b", "peer", second);
            });
            go.complete(null);
            final var a = left.get(5, SECONDS);
            final var b = right.get(5, SECONDS);
            assertNotEquals(a.remoteSessionId(), b.remoteSessionId());
            assertSame(a, fixture.registry.acquire("a", "peer", first));
            final var startups = fixture.frames().stream()
                    .filter(f -> f.containsKey("started"))
                    .toList();
            assertEquals(1, startups.size());
            assertEquals(
                    fixture.launch.toRealPath().toString(), startups.getFirst().get("cwd"));
            assertEquals(false, startups.getFirst().get("javaHomeInherited"));
            final var initializations = fixture.frames("method", "initialize");
            assertEquals(1, initializations.size());
            assertEquals(
                    Map.of(
                            "session",
                            Map.of(
                                    "configOptions",
                                    Map.of("boolean", Map.of()),
                                    "notices",
                                    Map.of(),
                                    "tokenUsage",
                                    Map.of(),
                                    "compaction",
                                    Map.of()),
                            "subagents",
                            Map.of()),
                    params(initializations.getFirst()).get("clientCapabilities"));
            final var calls = fixture.frames("method", "session/new");
            assertEquals(2, calls.size());
            assertEquals(
                    Set.of(first.toRealPath().toString(), second.toRealPath().toString()),
                    calls.stream().map(call -> params(call).get("cwd")).collect(Collectors.toSet()));
            assertTrue(calls.stream()
                    .allMatch(call -> List.of().equals(params(call).get("mcpServers"))));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"resume", "load"})
    void restoreUsesExactIdAndSuppressesHistoricalReplay(final String scenario, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, scenario)) {
            assertTrue(fixture.frames().isEmpty());
            final var restored = fixture.registry.restore("a", "peer", root, "saved");
            assertEquals("saved", restored.remoteSessionId());
            assertEquals(1, restored.initialUpdates().size());
            final var control = restored.initialUpdates().getFirst();
            assertTrue(control.historical());
            assertEquals("available_commands_update", control.payload().get("sessionUpdate"));
            assertSame(restored, fixture.registry.restore("a", "peer", root, "saved"));
            assertThrows(AcpClient.Failure.class, () -> fixture.registry.restore("other", "peer", root, "saved"));
            final var calls = fixture.frames("method", "session/" + scenario);
            assertEquals(1, calls.size());
            assertEquals(
                    Map.of("cwd", root.toRealPath().toString(), "mcpServers", List.of(), "sessionId", "saved"),
                    params(calls.getFirst()));
            assertTrue(fixture.frames("method", "session/new").isEmpty());
            assertTrue(fixture.frames("method", "session/prompt").isEmpty());
            final var restoreId = calls.getFirst().get("id");
            await(() -> fixture.frames("id", restoreId).size() == 2);
            assertEquals(
                    Map.of("outcome", Map.of("outcome", "cancelled")),
                    fixture.frames("id", restoreId).getLast().get("result"));
            assertEquals(
                    StopReason.end_turn,
                    restored.prompt("next", new AcpClient.Listener() {})
                            .toCompletableFuture()
                            .get(5, SECONDS)
                            .stopReason());
        }
    }

    @Test
    void missingOrAuthRestoreNeverFallsBackToCreation(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "load")) {
            assertThrows(
                    AcpClient.RemoteSessionMissing.class, () -> fixture.registry.restore("a", "peer", root, "expired"));
            final var auth =
                    assertThrows(AcpClient.RpcFailure.class, () -> fixture.registry.restore("a", "peer", root, "auth"));
            assertEquals(-32000, auth.code());
            assertEquals(2, fixture.frames("method", "session/load").size());
            assertTrue(fixture.frames("method", "session/new").isEmpty());
            assertTrue(fixture.registry.acquire("a", "peer", root).isActive());
        }
    }

    @Test
    void unsupportedRestoreNeverCreatesASession(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal")) {
            assertThrows(
                    AcpClient.RestoreUnsupported.class, () -> fixture.registry.restore("a", "peer", root, "saved"));
            assertTrue(fixture.frames("method", "session/new").isEmpty());
            assertTrue(fixture.frames("method", "session/load").isEmpty());
        }
    }

    @Test
    void rejectsSingleSessionPeerWithoutTakingSiblingDown(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "single")) {
            final var first = fixture.registry.acquire("a", "peer", root);
            assertThrows(AcpClient.RpcFailure.class, () -> fixture.registry.acquire("b", "peer", root));
            assertEquals(
                    StopReason.end_turn,
                    first.prompt("still running", new AcpClient.Listener() {})
                            .toCompletableFuture()
                            .get(5, SECONDS)
                            .stopReason());
            assertEquals(1, fixture.frames("method", "initialize").size());
        }
    }

    @Test
    void rejectsDuplicateRemoteIdAndInvalidatesAmbiguousBinding(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "duplicate")) {
            final var first = fixture.registry.acquire("a", "peer", root);
            assertThrows(AcpClient.Failure.class, () -> fixture.registry.acquire("b", "peer", root));
            assertFalse(first.isActive());
            assertTrue(fixture.frames("method", "session/prompt").isEmpty());
        }
    }

    @Test
    void unsupportedVersionReapsFailedGeneration(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "version")) {
            final var failure =
                    assertThrows(AcpClient.Failure.class, () -> fixture.registry.acquire("a", "peer", root));
            assertTrue(failure.getMessage().contains("version 1"));
            final var pid = pid(fixture, "started");
            await(() -> !alive(pid));
        }
    }

    @Test
    void idleReapingNeverReapsAnAcquiredBinding(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture =
                new AcpTransportFixture(mapper, root, "normal", new AcpProcessRegistry.Deadlines(5_000, 500, 300))) {
            fixture.registry.acquire("a", "peer", root);
            fixture.registry.release("a");
            final var b = fixture.registry.acquire("b", "peer", root);
            final var pid = pid(fixture, "started");
            Thread.sleep(450);
            assertTrue(alive(pid));
            assertTrue(b.isActive());
            assertEquals(1, fixture.frames("method", "initialize").size());
            fixture.registry.release("b");
            await(() -> !alive(pid));
            assertTrue(fixture.registry.acquire("c", "peer", root).isActive());
            assertEquals(2, fixture.frames("method", "initialize").size());
        }
    }

    @Test
    void timedOutStartupReapsStuckPeerAndItsDescendant(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture =
                new AcpTransportFixture(mapper, root, "stuck", new AcpProcessRegistry.Deadlines(1_500, 500, 60_000))) {
            assertThrows(AcpClient.DeadlineExceeded.class, () -> fixture.registry.acquire("a", "peer", root));
            final var pid = pid(fixture, "started");
            final var child = pid(fixture, "descendant");
            fixture.registry.close();
            fixture.registry.close();
            assertFalse(alive(pid));
            assertFalse(alive(child));
        }
    }

    private static long pid(final AcpTransportFixture fixture, final String field) {
        return fixture.frames().stream()
                .filter(frame -> frame.containsKey(field))
                .map(frame -> AcpWire.integer(frame.get(field)))
                .findFirst()
                .orElseThrow();
    }

    private static boolean alive(final long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static Map<String, Object> params(final Map<String, Object> frame) {
        return AcpWire.object(frame.get("params"));
    }
}
