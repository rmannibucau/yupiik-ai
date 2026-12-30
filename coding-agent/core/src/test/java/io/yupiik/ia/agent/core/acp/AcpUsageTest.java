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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.AgentEvent.UsageUpdated;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.shell.TurnRunner;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@FusionSupport(modules = ConfigurationTestModule.class)
class AcpUsageTest {
    @Test
    void reportsContextAndCumulativeTokensAndRestoresThemWhenReturning(
            @TempDir final Path root, @Fusion final JsonMapper mapper, @Fusion final CodingAgentConfiguration config)
            throws Exception {
        final var events = new ArrayList<UsageUpdated>();
        try (final var peer = new AcpTransportFixture(mapper, root, "normal")) {
            final var store = peer.store();
            final var id = store.create();
            final var runtime = factory(mapper, config, events).create(id, id, root);
            try {
                assertTrue(runtime.selectAcpProvider(
                        "peer", () -> new AcpDelegate(peer.client(), peer.registry, store, runtime), () -> false));
                assertEquals(Usage.EMPTY, events.getLast().usage());
                assertEquals("not reported yet", runtime.acpDelegate().usageSummary());

                assertTrue(runtime.acpDelegate().run(request(id, "usage"), () -> false));
                assertEquals(
                        List.of(Usage.EMPTY, Usage.EMPTY, new Usage(120, 30, 150, 15, 7, 3, 0)),
                        events.stream().map(UsageUpdated::usage).toList());
                assertEquals(250, events.get(1).estimatedContextTokens());
                assertEquals(25.0, events.get(1).contextPercent());
                assertEquals(250, events.getLast().estimatedContextTokens());
                assertEquals(25.0, events.getLast().contextPercent());
                assertEquals(UsageUpdated.Quota.NONE, events.getLast().quota());
                assertEquals(UsageUpdated.Quota.NONE, runtime.quotaSnapshot());
                assertEquals(id, events.getLast().sessionId());
                assertEquals(root, events.getLast().workdir());

                assertTrue(runtime.acpDelegate().run(request(id, "usage-next"), () -> false));
                final var latest = events.getLast();
                assertEquals(5, events.size());
                assertEquals(
                        "in 180, out 40, total 220, context 100/1000",
                        runtime.acpDelegate().usageSummary());
                assertEquals(events.get(2).usage(), events.get(3).usage());
                assertEquals(100, events.get(3).estimatedContextTokens());
                assertEquals(new Usage(180, 40, 220, 15, 7, 3, 0), latest.usage());
                assertEquals(100, latest.estimatedContextTokens());
                assertEquals(10.0, latest.contextPercent());
                assertEquals(0, runtime.usage().promptTokens());
                assertTrue(runtime.acpDelegate().run(request(id, "usage-malformed"), () -> false));
                assertEquals(5, events.size(), "Malformed telemetry must not publish or fail the turn");
                runtime.refreshUsage();
                assertEquals(latest, events.getLast());

                assertTrue(runtime.acpDelegate().run(request(id, "usage-context-only"), () -> false));
                assertEquals(7, events.size());
                final var contextOnly = events.getLast();
                assertEquals(latest.usage(), contextOnly.usage());
                assertEquals(0, contextOnly.estimatedContextTokens());
                assertEquals(0.0, contextOnly.contextPercent());

                assertTrue(runtime.selectNativeProvider(() -> true, () -> false));
                runtime.refreshUsage();
                assertEquals(Usage.EMPTY, events.getLast().usage());
                assertTrue(runtime.selectAcpProvider(
                        "peer",
                        () -> {
                            throw new AssertionError("Expected the parked delegate");
                        },
                        () -> false));
                assertEquals(contextOnly, events.getLast());
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void accumulatesCodexPromptTotalsOnceAndKeepsContextIndependent(
            @TempDir final Path root, @Fusion final JsonMapper mapper, @Fusion final CodingAgentConfiguration config)
            throws Exception {
        final var events = new ArrayList<UsageUpdated>();
        try (final var peer = new AcpTransportFixture(mapper, root, "normal")) {
            final var store = peer.store();
            final var id = store.create();
            final var runtime = factory(mapper, config, events).create(id, id, root);
            try {
                assertTrue(runtime.selectAcpProvider(
                        "peer", () -> new AcpDelegate(peer.client(), peer.registry, store, runtime), () -> false));
                final var delegate = runtime.acpDelegate();
                assertTrue(delegate.run(request(id, "codex-usage"), () -> false));
                assertEquals(
                        new Usage(24, 10, 250, 200, 16, 3, 0, 240),
                        events.getLast().usage());
                assertTrue(delegate.run(request(id, "codex-usage-next"), () -> false));
                final var latest = events.getLast();
                assertEquals(new Usage(29, 19, 350, 280, 22, 6, 0, 331), latest.usage());
                assertEquals(100, latest.estimatedContextTokens());
                assertEquals(10.0, latest.contextPercent());
                assertEquals(UsageUpdated.Quota.NONE, latest.quota());
                assertEquals("in 331, out 19, total 350, context 100/1000", delegate.usageSummary());
                assertTrue(delegate.run(request(id, "usage-context-only"), () -> false));
                assertEquals(latest.usage(), events.getLast().usage());
                assertEquals(0, events.getLast().estimatedContextTokens());
                assertEquals(0, runtime.usage().promptTokens());
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void ignoresMissingAndMalformedUsageWithoutErasingTheLastSnapshot(
            @TempDir final Path root, @Fusion final JsonMapper mapper, @Fusion final CodingAgentConfiguration config) {
        final var events = new ArrayList<UsageUpdated>();
        final var runtime = factory(mapper, config, events).create("local", "local", root);
        try {
            final var usage = new AcpUsage(runtime, () -> true, () -> null);
            usage.result(Map.of("usage", Map.of("inputTokens", 1, "outputTokens", 2, "totalTokens", 3)), false, false);
            usage.update(Map.of("used", 5, "size", 10));
            final var latest = events.getLast();
            usage.update(Map.of("used", 0, "size", 0));
            usage.update(Map.of("used", 0));
            usage.update(Map.of("used", 1.5, "size", 10));
            usage.update(Map.of("used", "2", "size", 10));
            usage.result(Map.of("stopReason", "end_turn"), false, false);
            usage.result(
                    Map.of("_meta", Map.of("quota", Map.of("token_count", Map.of("inputTokens", 900)))), false, false);
            usage.result(Map.of("usage", Map.of("inputTokens", -1, "outputTokens", 2, "totalTokens", 3)), false, false);
            assertEquals(2, events.size());
            usage.refresh();
            assertEquals(latest, events.getLast());
            assertEquals(new Usage(1, 2, 3), latest.usage());
            assertEquals(50.0, latest.contextPercent());
        } finally {
            runtime.close();
        }
    }

    @Test
    void countsEachCallWithoutCountingPromptTotalsAndFallsBackOnTheNextTurn(
            @TempDir final Path root, @Fusion final JsonMapper mapper, @Fusion final CodingAgentConfiguration config)
            throws Exception {
        final var events = new ArrayList<UsageUpdated>();
        try (final var peer = new AcpTransportFixture(mapper, root, "normal")) {
            final var store = peer.store();
            final var id = store.create();
            final var runtime = factory(mapper, config, events).create(id, id, root);
            try {
                assertTrue(runtime.selectAcpProvider(
                        "peer", () -> new AcpDelegate(peer.client(), peer.registry, store, runtime), () -> false));
                final var delegate = runtime.acpDelegate();
                assertTrue(delegate.run(request(id, "per-call"), () -> false));
                final var params = (Map<?, ?>)
                        peer.frames("method", "initialize").getFirst().get("params");
                final var caps = (Map<?, ?>) params.get("clientCapabilities");
                assertEquals(Map.of(), ((Map<?, ?>) caps.get("session")).get("tokenUsage"));
                assertTrue(peer.frames("method", "quota/status").isEmpty());
                assertEquals(
                        List.of(
                                Usage.EMPTY,
                                new Usage(8, 10, 50, 30, 2, 4, 0, 40),
                                new Usage(16, 20, 100, 60, 4, 8, 0, 80)),
                        events.stream().map(UsageUpdated::usage).toList());
                assertTrue(delegate.run(request(id, "legacy-fallback"), () -> false));
                assertTrue(delegate.run(request(id, "per-call-again"), () -> false));
                assertEquals(5, events.size());
                assertEquals(
                        new Usage(32, 40, 200, 120, 8, 16, 0, 160),
                        delegate.usageSnapshot().totals());
                assertEquals(0, delegate.usageSnapshot().contextWindow());
                assertEquals(0, runtime.usage().promptTokens());
            } finally {
                runtime.close();
            }
        }
    }

    @Test
    void usesSetupAndIdleQuotaSnapshotsOnlyForTheSelectedDelegate(
            @TempDir final Path root, @Fusion final JsonMapper mapper, @Fusion final CodingAgentConfiguration config)
            throws Exception {
        final var events = new CopyOnWriteArrayList<UsageUpdated>();
        try (final var peer = new AcpTransportFixture(mapper, root, "quota-live")) {
            final var store = peer.store();
            final var id = store.create();
            final var runtime = factory(mapper, config, events).create(id, id, root);
            try {
                assertTrue(runtime.selectAcpProvider(
                        "peer", () -> new AcpDelegate(peer.client(), peer.registry, store, runtime), () -> false));
                final var delegate = runtime.acpDelegate();
                assertNull(delegate.quota());
                assertTrue(delegate.run(request(id, "hello"), () -> false));
                await(() -> Double.valueOf(42).equals(events.getLast().quota().usedPercent()));
                final var status = peer.frames("method", "quota/status").getFirst();
                assertEquals(Map.of(), status.get("params"));
                assertTrue(peer.frames().indexOf(status)
                        < peer.frames()
                                .indexOf(peer.frames("method", "session/new").getFirst()));
                final var quota = delegate.quota();
                assertEquals(604800, quota.windowSeconds());
                assertEquals(Instant.parse("2026-10-06T18:00:00Z").getEpochSecond(), quota.resetAtEpochSeconds());
                assertEquals("8.5", quota.creditsBalance());
                final var cap =
                        delegate.accountQuota().pools().getLast().meters().getLast();
                assertEquals("P1M", cap.window());
                assertEquals("USD", cap.unit());
                assertEquals(new BigDecimal("1.25"), cap.used());

                try (final var other = peer.registry.acquire("other", "peer", root)) {
                    other.prompt("quota-update", new AcpClient.Listener() {})
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
                    await(() ->
                            Double.valueOf(68).equals(events.getLast().quota().usedPercent()));
                    assertEquals(id, events.getLast().sessionId());
                    assertEquals(root, events.getLast().workdir());
                    assertTrue(runtime.selectNativeProvider(() -> true, () -> false));
                    final var nativeCount = events.size();
                    other.prompt("quota-clear", new AcpClient.Listener() {})
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS);
                    await(() -> delegate.accountQuota().pools().isEmpty());
                    assertEquals(nativeCount, events.size());
                    assertEquals(UsageUpdated.Quota.NONE, delegate.quota());
                    assertTrue(runtime.selectAcpProvider("peer", () -> delegate, () -> false));
                    assertEquals(UsageUpdated.Quota.NONE, events.getLast().quota());
                }
            } finally {
                runtime.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"quota-auth", "quota-read-error"})
    void accountReadErrorsDoNotBreakTheConnectionAndPromptQuotaErrorsCarryOnlyReportedReset(
            final String scenario, @TempDir final Path root, @Fusion final JsonMapper mapper) throws Exception {
        try (final var peer = new AcpTransportFixture(mapper, root, scenario);
                final var binding = peer.registry.acquire("local", "peer", root)) {
            assertNull(binding.accountQuota());
            final var failed = binding.prompt("quota-exceeded", new AcpClient.Listener() {})
                    .toCompletableFuture();
            final var error =
                    (AcpClient.RpcFailure) assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS))
                            .getCause();
            assertEquals(-32003, error.code());
            assertEquals(
                    new AcpQuota.Exceeded("codex", "secondary", Instant.parse("2026-10-06T18:00:00Z")),
                    error.quotaExceeded());
            binding.prompt("hello", new AcpClient.Listener() {})
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertNull(binding.accountQuota());
        }
    }

    private TurnRunner.TurnRequest request(final String id, final String prompt) {
        return new TurnRunner.TurnRequest(null, null, id, null, prompt, null, () -> false);
    }

    private SessionRuntimeFactory factory(
            final JsonMapper mapper, final CodingAgentConfiguration config, final List<UsageUpdated> events) {
        return new SessionRuntimeFactory(
                new SkillLocator(List.of()),
                new SubagentDeliveryBus(),
                new ChatClient() {},
                null,
                new ToolExecutionService(config, null, List.of()),
                config,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                mapper,
                new EventSender(null) {
                    @Override
                    public <T> void emit(final T event) {
                        if (event instanceof UsageUpdated usage) {
                            events.add(usage);
                        }
                    }
                },
                Clock.systemUTC(),
                new PrecisionDurationMarkerProvider(),
                new BackoffSleeper(),
                null,
                null,
                null,
                null,
                null,
                null);
    }
}
