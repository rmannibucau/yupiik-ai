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

import static io.yupiik.ai.acp.protocol.StopReason.cancelled;
import static io.yupiik.ai.acp.protocol.StopReason.end_turn;
import static io.yupiik.ia.agent.core.acp.AcpTransportFixture.await;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.configuration.AcpClientConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.SandboxEnvironmentConfiguration;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@FusionSupport(modules = ConfigurationTestModule.class)
class AcpClientTest {
    @TempDir
    Path root;

    @Test
    void missingExecutableStillFailsBeforeLaunching() {
        final var configuration = new AcpClientConfiguration(
                "peer", List.of(root.resolve("missing").toString()), null);
        assertEquals(
                "ACP executable is unavailable",
                assertThrows(AcpClient.Failure.class, () -> new AcpClient(configuration, root, null, null, null, null))
                        .getMessage());
    }

    @Test
    void setsLiteralEnvironmentAndOverridesInheritedValues(@Fusion final JsonMapper mapper) throws Exception {
        final var codexPath = root.resolve("codex with spaces").toString();
        final var literalHome = "~/${HOME}/$(echo literal)";
        final var environment = new SandboxEnvironmentConfiguration(
                List.of("HOME", "JAVA_HOME"), Map.of("CODEX_PATH", codexPath, "HOME", literalHome));
        try (final var fixture = new AcpTransportFixture(
                mapper, root, "environment", new AcpProcessRegistry.Deadlines(5_000, 500, 60_000), environment)) {
            fixture.registry.acquire("session", "peer", root);
            final var startup = fixture.frames().stream()
                    .filter(frame -> frame.containsKey("started"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(codexPath, startup.get("codexPath"));
            assertEquals(literalHome, startup.get("home"));
            assertEquals(System.getenv("JAVA_HOME") != null, startup.get("javaHomeInherited"));
        }
    }

    @Test
    void interleavesTurnsAndReverseRequestsWithTheSameIdsAsTheirPrompts(@Fusion final JsonMapper mapper)
            throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal")) {
            final var a = fixture.registry.acquire("a", "peer", root);
            final var b = fixture.registry.acquire("b", "peer", root);
            final var left = new Events();
            final var right = new Events();
            final var first = a.prompt("pair", left).toCompletableFuture();
            final var second = b.prompt("pair", right).toCompletableFuture();
            assertEquals(List.of("yes", "no"), left.permission.get(5, SECONDS).optionIds());
            assertEquals(List.of("yes", "no"), right.permission.get(5, SECONDS).optionIds());
            assertThrows(AcpClient.Failure.class, () -> a.prompt("busy", new Events()));
            await(() -> !fixture.frames("id", "unknown").isEmpty());
            final var error =
                    AcpWire.object(fixture.frames("id", "unknown").getFirst().get("error"));
            assertEquals(-32601L, AcpWire.integer(error.get("code")));
            right.decision.complete("no");
            assertEquals(end_turn, second.get(5, SECONDS).stopReason());
            assertFalse(first.isDone());
            left.decision.complete("yes");
            assertEquals(end_turn, first.get(5, SECONDS).stopReason());
            left.assertTurn(a.remoteSessionId(), "yes");
            right.assertTurn(b.remoteSessionId(), "no");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"normal", "quarantine"})
    void stopCancelsPermissionsOnceAndLeavesSiblingActive(final String scenario, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, scenario)) {
            final var a = fixture.registry.acquire("a", "peer", root);
            final var b = fixture.registry.acquire("b", "peer", root);
            final var stopped = new Events();
            final var sibling = new Events();
            final var first = a.prompt("permission", stopped).toCompletableFuture();
            final var second = b.prompt("permission", sibling).toCompletableFuture();
            stopped.permission.get(5, SECONDS);
            sibling.permission.get(5, SECONDS);
            final var status = a.cancel().toCompletableFuture().get(5, SECONDS);
            stopped.decision.complete("yes"); // stale decision cannot grant
            assertFalse(second.isDone());
            if ("quarantine".equals(scenario)) {
                assertEquals(AcpClient.Cancellation.QUARANTINED, status);
                assertInstanceOf(
                        AcpClient.CancellationUnsettled.class,
                        assertThrows(ExecutionException.class, () -> first.get(5, SECONDS))
                                .getCause());
                assertFalse(a.isActive());
            } else {
                assertEquals(AcpClient.Cancellation.SETTLED, status);
                assertEquals(cancelled, first.get(5, SECONDS).stopReason());
                assertTrue(a.isActive());
            }
            fixture.registry.release("a");
            sibling.decision.complete("yes");
            assertEquals(end_turn, second.get(5, SECONDS).stopReason());
            final var cancel = fixture.frames("method", "session/cancel");
            assertEquals(1, cancel.size());
            assertEquals(
                    a.remoteSessionId(),
                    AcpWire.object(cancel.getFirst().get("params")).get("sessionId"));
            final var firstId =
                    fixture.frames("method", "session/prompt").getFirst().get("id");
            final var expected = Map.of("outcome", Map.of("outcome", "cancelled"));
            assertEquals(
                    List.of(expected),
                    fixture.frames("id", firstId).stream()
                            .filter(f -> f.containsKey("result"))
                            .map(f -> f.get("result"))
                            .toList());
            assertEquals(
                    List.of(expected),
                    fixture.frames("id", "late-" + a.remoteSessionId()).stream()
                            .map(f -> f.get("result"))
                            .toList());
            if ("normal".equals(scenario)) {
                assertEquals(1, fixture.frames("method", "session/close").size());
            }
            assertTrue(b.isActive());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"eof", "oversize", "malformed", "invalid-utf8"})
    void brokenStreamInvalidatesAllBindingsWithoutRetry(final String trigger, @Fusion final JsonMapper mapper)
            throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal")) {
            final var a = fixture.registry.acquire("a", "peer", root);
            final var b = fixture.registry.acquire("b", "peer", root);
            final var events = new Events();
            final var outstanding = b.prompt("permission", events).toCompletableFuture();
            events.permission.get(5, SECONDS);
            final var failing = a.prompt(trigger, new Events()).toCompletableFuture();
            assertInstanceOf(
                    AcpClient.Failure.class,
                    assertThrows(ExecutionException.class, () -> failing.get(5, SECONDS))
                            .getCause());
            assertInstanceOf(
                    AcpClient.Failure.class,
                    assertThrows(ExecutionException.class, () -> outstanding.get(5, SECONDS))
                            .getCause());
            assertFalse(a.isActive());
            assertFalse(b.isActive());
            assertEquals(2, fixture.frames("method", "session/prompt").size());
            assertEquals(1, fixture.frames("method", "initialize").size());
        }
    }

    @Test
    void closingBindingSettlesPromptWhileResultListenerIsRunning(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "normal")) {
            final var binding = fixture.registry.acquire("a", "peer", root);
            final var entered = new CompletableFuture<Void>();
            final var resume = new CompletableFuture<Void>();
            final var result = binding.prompt("hello", new AcpClient.Listener() {
                        @Override
                        public void onPromptResult(final Map<String, Object> response) {
                            entered.complete(null);
                            resume.join();
                        }
                    })
                    .toCompletableFuture();
            try {
                entered.get(5, SECONDS);
                binding.close();
                assertInstanceOf(
                        AcpClient.Failure.class,
                        assertThrows(ExecutionException.class, () -> result.get(5, SECONDS))
                                .getCause());
            } finally {
                resume.complete(null);
            }
        }
    }

    @Test
    void drainsStderrBeforeInitializeReply(@Fusion final JsonMapper mapper) throws Exception {
        try (final var fixture = new AcpTransportFixture(mapper, root, "flood")) {
            final var binding = fixture.registry.acquire("a", "peer", root);
            final var events = new Events();
            assertEquals(
                    end_turn,
                    binding.prompt("héllo", events)
                            .toCompletableFuture()
                            .get(5, SECONDS)
                            .stopReason());
            assertEquals(
                    "héllo",
                    AcpWire.object(events.updates.getFirst().get("content")).get("text"));
        }
    }

    private static final class Events implements AcpClient.Listener {
        private final List<Map<String, Object>> updates = new CopyOnWriteArrayList<>();
        private final CompletableFuture<AcpClient.Permission> permission = new CompletableFuture<>();
        private final CompletableFuture<String> decision = new CompletableFuture<>();

        @Override
        public void onUpdate(final AcpClient.Update update) {
            updates.add(update.payload());
        }

        @Override
        public CompletionStage<String> onPermission(final AcpClient.Permission request) {
            permission.complete(request);
            return decision;
        }

        private void assertTurn(final String sessionId, final String choice) {
            assertEquals(3, updates.size());
            assertEquals("same-tool-id", updates.getFirst().get("toolCallId"));
            assertEquals(sessionId, updates.getFirst().get("title"));
            assertEquals(
                    sessionId + ":first",
                    AcpWire.object(updates.get(1).get("content")).get("text"));
            assertEquals(
                    sessionId + ':' + choice,
                    AcpWire.object(updates.getLast().get("content")).get("text"));
        }
    }
}
