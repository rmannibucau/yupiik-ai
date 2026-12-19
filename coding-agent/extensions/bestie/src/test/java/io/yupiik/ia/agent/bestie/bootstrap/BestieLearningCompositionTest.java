/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.cli.CliAwaiter;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeManagementService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.learning.LearningRouteQualification;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.Usage;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BestieLearningCompositionTest {
    @TempDir
    Path directory;

    private ChatClient scripted;

    @Test
    void unconfiguredProductionStatusAndTicksNeverConstructProviders() throws Exception {
        try (final var container = container("learning", "status");
                final var lifecycle = container.lookup(BestieLearningLifecycle.class);
                final var authority = container.lookup(BestieLearningAuthority.class);
                final var journal = container.lookup(BestieJournal.class);
                final var awaiter = container.lookup(CliAwaiter.class)) {
            final var before = journal.instance().snapshot().revision();
            final var status = lifecycle.instance().status();
            assertFalse(status.authorized());
            assertEquals("disabled", status.eligibility());
            assertEquals(BestieLearningLifecycle.Idle.UNKNOWN, status.idle());
            assertNull(authority.instance().get());
            assertEquals(List.of("not-authorized"), lifecycle.instance().tick().reasons());
            assertEquals(
                    0,
                    lifecycle
                            .instance()
                            .idleTick(() -> BestieLearningLifecycle.Idle.IDLE)
                            .calls());
            awaiter.instance().await(); // Real allowlist, command discovery, options and producer dependencies.
            assertEquals(before, journal.instance().snapshot().revision());
        }
        assertFalse(Files.exists(directory.resolve("bestie/state/learner.lock")));
        assertFalse(Files.exists(directory.resolve("bestie/sessions")));
        try (final var container = container("learn");
                final var journal = container.lookup(BestieJournal.class);
                final var awaiter = container.lookup(CliAwaiter.class)) {
            final var before = journal.instance().snapshot().revision();
            final var failure = assertThrows(
                    UncheckedIOException.class, () -> awaiter.instance().await());
            assertTrue(failure.getMessage().contains("an authenticated running controller is required"));
            assertInstanceOf(NoSuchFileException.class, failure.getCause());
            assertEquals(before, journal.instance().snapshot().revision());
        }
        assertFalse(
                Files.exists(directory.resolve("bestie/state/service")),
                "Offline learn must not activate a controller");
        assertFalse(Files.exists(directory.resolve("bestie/state/learner.lock")));
        assertFalse(Files.exists(directory.resolve("bestie/sessions")));
    }

    @Test
    void enabledTypedSettingsCannotManufactureConsentOrAnUnknownPrice() throws Exception {
        Files.writeString(directory.resolve("configuration.json"), """
            {"provider":{"providers":[{"id":"paid","baseUrl":"https://example.invalid/v1/chat/completions",
              "api":"COMPLETIONS","apiKey":"","contextWindow":16000,"outputTokens":1024,"timeoutSeconds":30}]},
              "bestie":{"learning":{"enabled":true,"publication":"review",
              "modelRef":"$paid/model","budgetTimezone":"UTC",
              "limits":{"maxAttempts":1,"maxInputTokens":8192,"maxOutputTokens":1024,
                "maxDailyAttempts":2,"maxDailyInputTokens":16384,"maxDailyOutputTokens":2048}}}}
            """);
        try (final var container = container("learning", "status");
                final var settings = container.lookup(BestieLearningSettings.class);
                final var lifecycle = container.lookup(BestieLearningLifecycle.class);
                final var authority = container.lookup(BestieLearningAuthority.class)) {
            final var review = settings.instance().review();
            assertEquals("$paid/model", review.settings().modelRef());
            assertTrue(review.reason().contains("monetary ceiling"));
            assertNull(review.authorization());
            assertNull(authority.instance().get());
            assertFalse(lifecycle.instance().status().authorized());
            assertEquals(0, lifecycle.instance().tick().calls());
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "\"modelRef\":\"bare-model\"|exact $provider/literal-model",
                "\"modelRef\":\"$p/model\",\"fallbackModelRefs\":[\"$p/other\"]|fallback routes",
                "\"modelRef\":\"$p/model\",\"budgetTimezone\":\"Europe/Paris\"|timezone must be UTC"
            })
    void unsupportedTypedRoutesStayModelFree(final String fields, final String reason) throws Exception {
        Files.writeString(
                directory.resolve("configuration.json"),
                "{\"bestie\":{\"learning\":{\"enabled\":true,\"publication\":\"review\"," + fields + "}}}");
        try (final var container = container("learning", "status");
                final var lifecycle = container.lookup(BestieLearningLifecycle.class)) {
            assertTrue(lifecycle.instance().status().eligibility().contains(reason));
            assertFalse(lifecycle.instance().status().authorized());
            assertEquals(0, lifecycle.instance().tick().calls());
        }
    }

    @Test
    void pricedAndExplicitlyConsentedProductionLearningStillRejectsBeforeClientLookup() throws Exception {
        final var document = """
            {"provider":{"providers":[{"id":"paid","baseUrl":"https://example.invalid/v1/chat/completions",
              "api":"COMPLETIONS","apiKey":"","contextWindow":16000,"outputTokens":1024,"timeoutSeconds":30}]},
              "bestie":{"learning":{"enabled":true,"publication":"review","modelRef":"$paid/model",
              "budgetTimezone":"UTC","limits":{"maxAttempts":1,"maxInputTokens":8192,"maxOutputTokens":1024,
                "maxDailyAttempts":2,"maxDailyInputTokens":16384,"maxDailyOutputTokens":16384,
                "maxDailyMicros":100000%s}}}}
            """;
        final var configuration = directory.resolve("configuration.json");
        Files.writeString(configuration, document.formatted(""));
        try (final var container = container("learning", "status");
                final var settings = container.lookup(BestieLearningSettings.class);
                final var authority = container.lookup(BestieLearningAuthority.class);
                final var lifecycle = container.lookup(BestieLearningLifecycle.class);
                final var sources = container.lookup(LearningSources.class);
                final var records = container.lookup(KnowledgeRecords.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var clock = container.lookup(Clock.class);
                final var owners = container.lookup(BestieActivityOwners.class)) {
            assertTrue(((List<?>) owners.instance().snapshot().get("records")).isEmpty());
            final var fingerprint = settings.instance().review().providerFingerprint();
            assertNotNull(fingerprint);
            final var now = clock.instance().instant();
            Files.writeString(
                    configuration, document.formatted("""
                        ,"priceUpperBound":{"modelRef":"$paid/model","providerFingerprint":"%s","currency":"USD",
                        "maximumMicrosPerToken":2,"validUntil":"%s"}
                        """.formatted(fingerprint, now.plus(Duration.ofDays(1)))));
            final var authorization = settings.instance().authorization();
            assertNotNull(
                    authorization, "Price eligibility remains supported, independently of transport qualification");
            authority
                    .instance()
                    .authorize("consent", records.instance().revision(), "human", authorization, now.plusSeconds(3600));
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(authorization.destination()),
                    true,
                    true,
                    now.plusSeconds(3600).toEpochMilli())));
            final var root =
                    Files.createDirectory(directory.resolve("source-sessions")).toRealPath();
            sources.instance()
                    .registerRealSession(
                            "source",
                            records.instance().revision(),
                            new LearningSources.Setup("root", "a1", policy, true, false),
                            root,
                            "session",
                            "project",
                            LearningSources.Purpose.FOREGROUND,
                            new LearningSources.Exposure(List.of(), List.of(), "session", "turn", false));
            final var source = root.resolve("session.jsonl");
            Files.writeString(
                    source,
                    mapper.instance().toString(SessionEntry.of(0, "user", "Use focused tests.", null, null)) + "\n");
            Files.setLastModifiedTime(source, FileTime.from(now.minus(Duration.ofHours(1))));
            assertTrue(lifecycle.instance().status().authorized());
            final var tick = lifecycle.instance().idleTick(() -> BestieLearningLifecycle.Idle.IDLE);
            assertEquals(0, tick.calls());
            assertTrue(tick.reasons().stream().anyMatch(r -> r.endsWith(":blocked-or-failed")), tick.toString());
            assertTrue(records.instance().entries("learner-attempt").isEmpty());
            assertTrue(records.instance().entries("learner-response").isEmpty());
            final var learners = (List<?>) owners.instance().snapshot().get("records");
            assertEquals(1, learners.size(), "The actual provider passed by the production producer is wrapped");
            final var observation = (Map<?, ?>) learners.getFirst();
            assertEquals("failed-or-uncertain", observation.get("stage"));
            assertEquals(authorization.destination().identity(), observation.get("route"));
            assertEquals(1024, observation.get("outputTokenLimit"));
            assertFalse(observation.toString().contains("Use focused tests."));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "COMPLETIONS,false,false",
        "COMPLETIONS,true,false",
        "CODEX,true,false",
        "RESPONSES,false,false",
        "ANTHROPIC,true,false",
        "CODEX,false,true",
        "RESPONSES,false,true",
        "ANTHROPIC,false,true"
    })
    void productionCountPolicyDispatchesWithoutConstructingAQualifier(
            final ApiFlavor flavor, final boolean paid, final boolean bypass) throws Exception {
        final var calls = new AtomicInteger();
        final var closed = new AtomicInteger();
        final var provider = new AtomicReference<ProviderConfiguration>();
        scripted = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                assertTrue(budget.sharedDialect());
                assertFalse(budget.allowsRetries());
                return new ChatClient() {
                    @Override
                    public ChatResult chat(final ChatCompletionRequest request, final BooleanSupplier cancelled) {
                        assertFalse(cancelled.getAsBoolean());
                        if (flavor != ApiFlavor.COMPLETIONS) {
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> budget.reserveWire(
                                            request, provider.get(), ApiFlavor.COMPLETIONS, new byte[100]));
                        }
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> budget.reserveWire(request, provider.get(), flavor, new byte[32769]));
                        final var operation = budget.reserveWire(request, provider.get(), flavor, new byte[100]);
                        final var usage = new Usage(3L, 2L, 5L);
                        budget.observeUsage(operation, usage);
                        if (flavor == ApiFlavor.COMPLETIONS) {
                            budget.settle(operation, usage);
                        }
                        calls.incrementAndGet();
                        return new ChatResult(Message.user("{\"candidates\":[],\"reason\":\"none\"}"), null);
                    }

                    @Override
                    public void close() {
                        closed.incrementAndGet();
                    }
                };
            }

            @Override
            public void close() {}
        };
        final var price = paid
                ? "\"mode\":\"PAID_REQUEST_BUDGET\",\"billing\":\"OWNER_PRICED\",\"requestReservationMicros\":17,\"maxBatchMicros\":17,\"priceRevision\":\"synthetic-v1\",\"priceAssumptions\":\"Synthetic"
                        + " USD all-charge fixture\",\"priceValidUntil\":\"2099-01-01T00:00:00Z\""
                : "\"mode\":\"FREE_REQUEST_COUNT\",\"billing\":\"FREE\"";
        final var endpoint =
                switch (flavor) {
                    case CODEX -> "/backend-api/codex";
                    case ANTHROPIC -> "/v1/messages";
                    case RESPONSES -> "/v1/responses";
                    case GOOGLE_INTERACTION -> "/v1/interactions";
                    case AUTO, COMPLETIONS, OPENCODE_FREE -> "/v1/chat/completions";
                };
        final var explicitPolicy = """
            ,"requestPolicy":{%s,"providerId":"synthetic","model":"literal",
            "endpoint":"https://example.invalid%s","maxRequestBytes":32768,"maxBatchSeconds":90}
            """.formatted(price, endpoint);
        Files.writeString(directory.resolve("configuration.json"), """
            {"provider":{"providers":[{"id":"synthetic","baseUrl":"https://example.invalid%s",
              "api":"%s","apiKey":"","contextWindow":16000,"outputTokens":1024,
              "maxConcurrent":1,"timeoutSeconds":5,"dynamicHeaders":{"X-Owner":"synthetic"}}]},
              "bestie":{%s"learning":{"enabled":true,"publication":"review","modelRef":"$synthetic/literal",
              "limits":{"maxAttempts":1,"maxInputTokens":9223372036854775807,"maxOutputTokens":1024,
              "maxDailyAttempts":2,"maxDailyInputTokens":9223372036854775807,
              "maxDailyOutputTokens":%d%s}%s}}}
            """.formatted(
                        endpoint,
                        flavor,
                        bypass ? "\"providerOverrides\":{\"synthetic\":{\"enforceCostBudget\":false}}," : "",
                        bypass ? 7024L : Long.MAX_VALUE,
                        bypass ? "" : ",\"maxDailyMicros\":100",
                        bypass ? "" : explicitPolicy));
        try (final var container = container("learning", "status");
                final var settings = container.lookup(BestieLearningSettings.class);
                final var authority = container.lookup(BestieLearningAuthority.class);
                final var lifecycle = container.lookup(BestieLearningLifecycle.class);
                final var sources = container.lookup(LearningSources.class);
                final var records = container.lookup(KnowledgeRecords.class);
                final var runtime = container.lookup(CodingAgentConfiguration.class);
                final var mapper = container.lookup(JsonMapper.class);
                final var clock = container.lookup(Clock.class)) {
            provider.set(runtime.instance().provider().providers().getFirst());
            assertEquals("synthetic", provider.get().dynamicHeaders().get("X-Owner"));
            final var authorization = settings.instance().authorization();
            assertNotNull(authorization, () -> settings.instance().review().reason());
            assertEquals(bypass, authorization.requestPolicy().costBudgetDisabled());
            assertEquals(
                    0,
                    lifecycle
                            .instance()
                            .tick(() -> BestieLearningLifecycle.Idle.IDLE)
                            .calls());
            assertEquals(0, calls.get(), "Configuration must not manufacture consent");
            final var now = clock.instance().instant();
            authority
                    .instance()
                    .authorize("consent", records.instance().revision(), "human", authorization, now.plusSeconds(120));
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(authorization.destination()),
                    true,
                    true,
                    now.plusSeconds(3600).toEpochMilli())));
            final var root =
                    Files.createDirectory(directory.resolve("source-sessions")).toRealPath();
            sources.instance()
                    .registerRealSession(
                            "source",
                            records.instance().revision(),
                            new LearningSources.Setup("root", "a1", policy, true, false),
                            root,
                            "session",
                            "project",
                            LearningSources.Purpose.FOREGROUND,
                            new LearningSources.Exposure(List.of(), List.of(), "session", "turn", false));
            final var source = root.resolve("session.jsonl");
            Files.writeString(
                    source,
                    mapper.instance().toString(SessionEntry.of(0, "user", "Use focused tests.", null, null)) + "\n");
            Files.setLastModifiedTime(source, FileTime.from(now.minus(Duration.ofHours(1))));
            assertEquals(
                    1,
                    lifecycle
                            .instance()
                            .tick(() -> BestieLearningLifecycle.Idle.IDLE)
                            .calls());
            assertEquals(1, calls.get());
            assertEquals(1, closed.get());
            final var status = lifecycle.instance().status();
            assertEquals("UNQUALIFIED", status.tokenQualification());
            assertEquals(1, status.chargedRequests());
            assertEquals(paid ? 17 : 0, status.reservedMicros());
            final var attempt = records.instance()
                    .read(records.instance().entries("learner-attempt").getLast(), BestieLearningService.Attempt.class);
            assertEquals(bypass ? 7024 : 0, attempt.chargedTokens());
            assertEquals(paid ? 17 : 0, attempt.chargedMicros());
            assertEquals(
                    paid ? BestieLearningService.AttemptState.UNCERTAIN : BestieLearningService.AttemptState.KNOWN,
                    attempt.state());
            assertEquals(
                    bypass ? 1 : 0,
                    records.instance().entries("learner-observed-usage").size());
            assertEquals(
                    0,
                    lifecycle
                            .instance()
                            .tick(() -> BestieLearningLifecycle.Idle.IDLE)
                            .calls());
            assertEquals(1, calls.get(), "Unchanged source reuses its durable assessment");
        }
    }

    @Test
    void knowledgeAuthoritiesAreSingleProductionBeansAndShareTheJournal() {
        try (final var container = container("learning", "status");
                final var records = container.lookup(KnowledgeRecords.class);
                final var second = container.lookup(KnowledgeRecords.class);
                final var journal = container.lookup(BestieJournal.class);
                final var knowledge = container.lookups(BestieKnowledgeService.class);
                final var sources = container.lookups(LearningSources.class);
                final var adapters = container.lookups(BestieKnowledgeAdapter.class);
                final var management = container.lookups(BestieKnowledgeManagementService.class)) {
            assertSame(records.instance(), second.instance());
            assertEquals(1, knowledge.instance().size());
            assertEquals(1, sources.instance().size());
            assertEquals(1, adapters.instance().size());
            assertEquals(1, management.instance().size());
            final var revision = records.instance().revision();
            records.instance().commit("shared-learning-record", revision, "learning-composition-test", "shared", "ok");
            assertEquals(revision + 1, journal.instance().snapshot().revision());
            assertEquals(
                    "ok",
                    second.instance()
                            .latest("learning-composition-test", "shared", String.class)
                            .orElseThrow());
        }
    }

    private RuntimeContainer container(final String... command) {
        final var args = new ArrayList<>(List.of("bestie"));
        args.addAll(List.of(command));
        args.addAll(List.of(
                "--storageHome",
                directory.toString(),
                "--bestie-execution-tempRoot",
                directory.resolve("scratch").toString()));
        final var configuring = ConfiguringContainer.of()
                .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                .register(new ProvidedInstanceBean<>(
                        DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                .register(new FusionModule() {
                    @Override
                    public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                        return (container, bean) -> {
                            if (bean.type() == ChatClient.class) {
                                return new ProvidedInstanceBean<>(DefaultScoped.class, ChatClient.class, () -> {
                                    if (scripted != null) {
                                        return scripted;
                                    }
                                    throw new AssertionError("Model-free command constructed ChatClient");
                                });
                            }
                            if (bean.type() == ProviderManager.class) {
                                return new ProvidedInstanceBean<>(DefaultScoped.class, ProviderManager.class, () -> {
                                    throw new AssertionError("Model-free command constructed ProviderManager");
                                });
                            }
                            return bean;
                        };
                    }
                });
        if (scripted != null) {
            configuring.register(
                    new ProvidedInstanceBean<>(DefaultScoped.class, LearningRouteQualification.class, () -> {
                        throw new AssertionError("Count mode must not construct a token qualifier");
                    }));
        }
        return configuring.start();
    }
}
