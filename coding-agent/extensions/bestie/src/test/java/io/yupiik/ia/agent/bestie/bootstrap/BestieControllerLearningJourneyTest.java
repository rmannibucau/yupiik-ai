/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.BestieLearningService;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.learning.LearningRouteQualification;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieForegroundOwnership;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.service.BestieIdleObservation;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Production discovery and caller-driven controller, not a replacement learner or scheduler.
 * The loopback reference extractor has no model; its qualifier authorizes ONLY this test server.
 * No generic route or utility qualification is implied.
 */
class BestieControllerLearningJourneyTest {
    private static final String BODY = "Read the neighboring test before editing.";
    private static final String ANTECEDENT = "For this project, read the neighboring test before editing.";

    @TempDir
    private Path directory;

    @Test
    void controllerPublishesExactContextAndFreshBoundConsumerWithoutHiddenLearning() throws Exception {
        try (final var fixture = new Journey(true)) {
            String document;
            try (final var runtime = fixture.open()) {
                fixture.approve(runtime, "initial");
                final var before = fixture.bound(runtime, "before");
                assertTrue(before.skills(directory).isEmpty());
                fixture.source(runtime, ANTECEDENT, "Yes, use that.");
                assertEquals(0, fixture.sent.size(), "Discovery, consent and binding never learn implicitly");
                final var controller = fixture.bean(runtime, BestieController.class);
                assertSame(controller, fixture.bean(runtime, BestieController.class));
                assertSame(
                        fixture.bean(runtime, KnowledgeRecords.class), fixture.bean(runtime, KnowledgeRecords.class));
                assertSame(
                        fixture.bean(runtime, BestieLearningLifecycle.class),
                        fixture.bean(runtime, BestieLearningLifecycle.class));
                assertSame(
                        fixture.bean(runtime, BestieCoordinator.class), fixture.bean(runtime, BestieCoordinator.class));
                final var first = controller.tick();
                assertEquals(2, first.learning().calls(), first.toString());
                assertEquals(2, fixture.sent.size());
                fixture.receipts(runtime, 2);
                final var knowledge = fixture.bean(runtime, BestieKnowledgeService.class);
                final var learned = knowledge.current().values().iterator().next();
                document = learned.id();
                assertEquals(BestieKnowledgeService.State.ACTIVE, learned.state());
                assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, learned.qualification());
                assertFalse(learned.humanProtected());
                assertTrue(before.skills(directory).isEmpty(), "An old runtime never silently refreshes its pin");
                final var old = fixture.bound(runtime, "after");
                assertEquals(document, old.skills(directory).getFirst().id());
                assertTrue(old.skill(document, directory).contains(BODY));
                assertEquals(
                        old.pin(),
                        old.child("child", "child-turn", fixture.policy).pin());
                assertEquals(
                        old.exposure().catalogVersions(),
                        old.child("child", "child-turn", fixture.policy)
                                .exposure()
                                .catalogVersions());
                assertFalse(old.child("child", "child-turn", fixture.policy)
                        .exposure()
                        .independentWitness());
                final var notDue = controller.tick();
                assertEquals("not-due", notDue.learning().status());
                assertEquals(0, notDue.learning().calls());
                fixture.clock.advance(Duration.ofHours(1));
                assertEquals(
                        0,
                        controller.tick().learning().calls(),
                        "Unchanged work is suppressed at the next hourly opportunity too");
                assertEquals(2, fixture.sent.size());
                assertEquals(
                        BestieLearningLifecycle.Idle.UNKNOWN,
                        fixture.bean(runtime, BestieLearningLifecycle.class)
                                .status()
                                .idle(),
                        "The trusted callback is not retained as a global idle assertion");
            }
            try (final var runtime = fixture.open()) {
                assertEquals(
                        0,
                        fixture.bean(runtime, BestieController.class)
                                .tick()
                                .learning()
                                .calls());
                assertEquals(
                        2,
                        fixture.sent.size(),
                        "A new real lifecycle must reuse durable publications, not infer again");
                assertTrue(fixture.bound(runtime, "restarted")
                        .skill(document, directory)
                        .contains(BODY));
                fixture.empty.set(true);
                fixture.rewrite(
                        runtime, "For this project, inspect the fixture header before editing.", "Yes, use that.");
                fixture.clock.advance(Duration.ofHours(1));
                assertEquals(
                        2,
                        fixture.bean(runtime, BestieController.class)
                                .tick()
                                .learning()
                                .calls());
                fixture.receipts(runtime, 4);
                assertEquals(
                        BestieKnowledgeService.State.CONTEXT_STALE,
                        fixture.bean(runtime, BestieKnowledgeService.class)
                                .current()
                                .get(document)
                                .state());
                assertTrue(
                        fixture.bound(runtime, "stale").skills(directory).isEmpty(),
                        "An empty assessment is not positive reactivation evidence");
                assertEquals(4, fixture.sent.size());
                fixture.clock.advance(Duration.ofHours(1));
                assertEquals(
                        0,
                        fixture.bean(runtime, BestieController.class)
                                .tick()
                                .learning()
                                .calls());
            }
            try (final var runtime = fixture.open()) {
                assertEquals(
                        0,
                        fixture.bean(runtime, BestieController.class)
                                .tick()
                                .learning()
                                .calls());
                assertTrue(fixture.bound(runtime, "stale-restart")
                        .skills(directory)
                        .isEmpty());
                assertEquals(4, fixture.sent.size());
            }
        }
    }

    @Test
    void inheritedChildExposureDoesNotMintAnIndependentVerifiedWitness() throws Exception {
        try (final var fixture = new Journey(true);
                final var runtime = fixture.open()) {
            fixture.approve(runtime, "initial");
            fixture.source(runtime, ANTECEDENT, "Yes, use that.");
            final var controller = fixture.bean(runtime, BestieController.class);
            assertEquals(2, controller.tick().learning().calls());
            final var parent = fixture.bound(runtime, "parent");
            final var child = parent.child("child", "child-turn", fixture.policy);
            final var learned = parent.skills(directory).getFirst().id();
            fixture.policy = child.producingPolicy();
            fixture.registerSource(
                    runtime, LearningSources.Purpose.SUBAGENT, child.exposure(), ANTECEDENT, "Yes, use that.");
            fixture.clock.advance(Duration.ofHours(1));
            assertEquals(2, controller.tick().learning().calls());
            final var receipts = fixture
                    .bean(runtime, KnowledgeRecords.class)
                    .readEntries("learner-assessed", BestieLearningService.Assessed.class)
                    .values()
                    .stream()
                    .filter(receipt -> receipt.chunk().sourceId().equals(fixture.source))
                    .toList();
            assertEquals(2, receipts.size());
            for (final var receipt : receipts) {
                for (final var fragment : receipt.chunk().evidence()) {
                    assertEquals(
                            parent.exposure().catalogVersions(),
                            fragment.exposure().catalogVersions());
                    assertFalse(fragment.exposure().independentWitness());
                }
            }
            assertEquals(
                    BestieKnowledgeService.Qualification.UNVERIFIED,
                    fixture.bean(runtime, BestieKnowledgeService.class)
                            .current()
                            .get(learned)
                            .qualification(),
                    "Scripted extractor independence annotations and new child IDs are not verification");
            assertEquals(4, fixture.sent.size());
        }
    }

    @Test
    void activeAndUnconfirmedOwnersRefuseUntilPositiveResourceClosure() throws Exception {
        try (final var fixture = new Journey(true);
                final var runtime = fixture.open()) {
            fixture.approve(runtime, "initial");
            fixture.source(runtime, ANTECEDENT, "Yes, use that.");
            final var ownership = fixture.bean(runtime, BestieForegroundOwnership.class);
            final var resourcesClosed = new AtomicBoolean();
            final BestieForegroundOwnership.TerminationVerifier verifier =
                    (session, generation) -> resourcesClosed.get();
            final var controller = fixture.bean(runtime, BestieController.class);
            final long generation;
            final var observation = new BestieIdleObservation(
                    fixture.bean(runtime, BestieJournal.class),
                    fixture.bean(runtime, JsonMapper.class),
                    fixture.bean(runtime, BestieCoordinator.class)::snapshot);
            try (final var owner = ownership.attach(fixture.session)) {
                generation = owner.generation();
                owner.beginTurn();
                assertEquals(BestieLearningLifecycle.Idle.BUSY, observation.get());
                // Full-IDLE admission defers the occurrence before invoking the learner lifecycle.
                final var active = controller.tick().learning();
                assertEquals("not-due", active.status());
                assertEquals(0, active.calls());
                assertThrows(IllegalStateException.class, () -> owner.finishTurn(verifier));
                fixture.clock.advance(Duration.ofHours(1));
                assertEquals(BestieLearningLifecycle.Idle.BUSY, observation.get());
                final var unconfirmed = controller.tick().learning();
                assertEquals("not-due", unconfirmed.status());
                assertEquals(0, unconfirmed.calls());
            }
            fixture.clock.advance(Duration.ofHours(1));
            assertEquals(BestieLearningLifecycle.Idle.UNKNOWN, observation.get());
            final var unlocked = controller.tick().learning();
            assertEquals("not-due", unlocked.status(), "Unlocked ownership with uncertain descendants is not idleness");
            assertEquals(0, unlocked.calls());
            assertThrows(IllegalStateException.class, () -> ownership.reconcile(fixture.session, generation, verifier));
            assertTrue(fixture.sent.isEmpty());
            assertTrue(fixture.bean(runtime, KnowledgeRecords.class)
                    .entries("learner-attempt")
                    .isEmpty());
            resourcesClosed.set(true); // Controllable backend receipt, not age or lock-file inference.
            ownership.reconcile(fixture.session, generation, verifier);
            assertEquals(BestieLearningLifecycle.Idle.IDLE, observation.get());
            // The deferred occurrence is eligible immediately, without waiting for another hour.
            assertEquals(2, controller.tick().learning().calls());
            fixture.receipts(runtime, 2);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "expired", "replaced"})
    void liveGrantChangeAtExactWirePreventsAnySend(final String change) throws Exception {
        try (final var fixture = new Journey(true);
                final var runtime = fixture.open()) {
            fixture.approve(runtime, "initial");
            fixture.source(runtime, ANTECEDENT, "Yes, use that.");
            fixture.beforeReserve.set(() -> fixture.changeGrant(runtime, change));
            assertEquals(
                    0,
                    fixture.bean(runtime, BestieController.class)
                            .tick()
                            .learning()
                            .calls());
            assertEquals(1, fixture.qualified.size());
            assertTrue(fixture.sent.isEmpty());
            assertTrue(fixture.bean(runtime, KnowledgeRecords.class)
                    .entries("learner-attempt")
                    .isEmpty());
            assertTrue(fixture.bean(runtime, BestieKnowledgeService.class)
                    .current()
                    .isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "expired", "replaced"})
    void inFlightGrantChangeFencesPublicationAndKeepsDebt(final String change) throws Exception {
        try (final var fixture = new Journey(true)) {
            try (final var runtime = fixture.open()) {
                fixture.approve(runtime, "initial");
                fixture.source(runtime, ANTECEDENT, "Yes, use that.");
                // Complete the first (empty) assessment, then fence the positive candidate in flight.
                fixture.afterSend.set(() -> fixture.afterSend.set(() -> fixture.changeGrant(runtime, change)));
                final var tick = fixture.bean(runtime, BestieController.class).tick();
                assertEquals(2, tick.learning().calls(), tick.toString());
                assertEquals(2, fixture.sent.size());
                assertEquals(2, fixture.outputs.size());
                assertFalse(
                        fixture.outputs.getLast().candidates().isEmpty(), "The server returned a positive candidate");
                assertTrue(fixture.bean(runtime, BestieKnowledgeService.class)
                        .current()
                        .isEmpty());
                assertEquals(
                        change.equals("expired") ? 1 : 2,
                        fixture.bean(runtime, KnowledgeRecords.class)
                                .entries("learner-response")
                                .size(),
                        "Expired staging rejects the in-flight response before retention; other grant changes fence"
                                + " publication");
                assertEquals(
                        1,
                        fixture.bean(runtime, KnowledgeRecords.class)
                                .entries("learner-assessed")
                                .size());
                assertEquals(
                        !change.equals("expired"),
                        fixture
                                .bean(runtime, KnowledgeRecords.class)
                                .readEntries("learner-response", BestieLearningService.SavedResponse.class)
                                .values()
                                .stream()
                                .anyMatch(response ->
                                        !response.output().candidates().isEmpty()),
                        "Only a response within its original staging lifetime may be retained; retention is not"
                                + " settlement");
                assertEquals(
                        2L,
                        fixture
                                .bean(runtime, KnowledgeRecords.class)
                                .readEntries("learner-attempt", BestieLearningService.Attempt.class)
                                .values()
                                .stream()
                                .map(BestieLearningService.Attempt::id)
                                .distinct()
                                .count());
                assertEquals(
                        1,
                        fixture.bean(runtime, BestieLearningLifecycle.class)
                                .status()
                                .uncertainAttempts());
                if (change.equals("replaced")) {
                    // A later human grant can authorize a new batch. This assertion concerns
                    // fencing the old in-flight batch, not permanently revoking the source.
                    fixture.changeGrant(runtime, "revoked");
                }
            }
            try (final var runtime = fixture.open()) {
                assertEquals(
                        0,
                        fixture.bean(runtime, BestieController.class)
                                .tick()
                                .learning()
                                .calls());
                assertEquals(2, fixture.sent.size());
                assertTrue(fixture.bean(runtime, BestieKnowledgeService.class)
                        .current()
                        .isEmpty());
            }
        }
    }

    @Test
    void disabledScheduleCannotSpendEvenWithConsentPriceAndQualifiedRoute() throws Exception {
        try (final var fixture = new Journey(true);
                final var runtime = fixture.open()) {
            fixture.scheduleEnabled = false;
            fixture.approve(runtime, "initial");
            fixture.source(runtime, ANTECEDENT, "Yes, use that.");
            assertTrue(fixture.bean(runtime, BestieLearningLifecycle.class)
                    .status()
                    .authorized());
            final var controller = fixture.bean(runtime, BestieController.class);
            assertEquals("schedule-disabled", controller.tick().learning().status());
            fixture.clock.advance(Duration.ofHours(1));
            final var disabled = controller.tick();
            assertEquals("schedule-disabled", disabled.learning().status());
            assertEquals(0, disabled.learning().calls());
            assertTrue(fixture.qualified.isEmpty());
            assertTrue(fixture.sent.isEmpty());
            assertTrue(fixture.bean(runtime, KnowledgeRecords.class)
                    .entries("learner-attempt")
                    .isEmpty());
            assertTrue(fixture.bean(runtime, BestieKnowledgeService.class)
                    .current()
                    .isEmpty());
        }
    }

    @Test
    void consentAndPriceWithoutIndependentQualifierRemainDeniedBeforeClientLookup() throws Exception {
        try (final var fixture = new Journey(false);
                final var runtime = fixture.open()) {
            fixture.approve(runtime, "initial");
            fixture.source(runtime, ANTECEDENT, "Yes, use that.");
            assertTrue(fixture.bean(runtime, BestieLearningLifecycle.class)
                    .status()
                    .authorized());
            assertEquals(
                    0,
                    fixture.bean(runtime, BestieController.class)
                            .tick()
                            .learning()
                            .calls());
            assertTrue(fixture.sent.isEmpty());
            assertTrue(fixture.qualified.isEmpty());
            assertTrue(fixture.bean(runtime, KnowledgeRecords.class)
                    .entries("learner-attempt")
                    .isEmpty());
        }
    }

    private final class Journey implements AutoCloseable {
        private final MutableClock clock = new MutableClock();
        private final boolean qualifiedRoute;
        private final HttpServer server;
        private final List<byte[]> qualified = new CopyOnWriteArrayList<>();
        private final List<byte[]> sent = new CopyOnWriteArrayList<>();
        private final List<BestieLearningService.Chunk> supplied = new CopyOnWriteArrayList<>();
        private final List<BestieLearningService.Output> outputs = new CopyOnWriteArrayList<>();
        private final AtomicBoolean empty = new AtomicBoolean();
        private final AtomicReference<Runnable> beforeReserve = new AtomicReference<>();
        private final AtomicReference<Runnable> afterSend = new AtomicReference<>();
        private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        private volatile RuntimeContainer current;
        private KnowledgePolicy policy;
        private String session;
        private String source;
        private String fingerprint;
        private boolean scheduleEnabled = true;

        private Journey(final boolean qualifiedRoute) throws IOException {
            this.qualifiedRoute = qualifiedRoute;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/chat/completions", exchange -> {
                try {
                    final var body = exchange.getRequestBody().readAllBytes();
                    sent.add(body);
                    assertArrayEquals(qualified.get(sent.size() - 1), body);
                    final var mapper = bean(current, JsonMapper.class);
                    final var wire = mapper.fromString(Map.class, new String(body, StandardCharsets.UTF_8));
                    final var messages = (List<?>) wire.get("messages");
                    final var evidence = (String) ((Map<?, ?>) messages.get(1)).get("content");
                    final var chunk = mapper.fromString(
                            BestieLearningService.Chunk.class,
                            evidence.substring("Evidence:\n".length(), evidence.indexOf("\nCatalog context:\n")));
                    supplied.add(chunk);
                    final var drafts = empty.get() || chunk.context().isEmpty()
                            ? List.<BestieLearningService.Draft>of()
                            : List.of(new BestieLearningService.Draft(
                                    BestieKnowledgeService.Kind.SKILL,
                                    BODY,
                                    "Reviewing this project",
                                    List.of(chunk.evidence().getFirst().id()),
                                    "independent",
                                    false));
                    runOnce(afterSend);
                    final var extracted = new BestieLearningService.Output(
                            drafts, drafts.isEmpty() ? "insufficient-context" : "candidate");
                    outputs.add(extracted);
                    final var output = mapper.toString(extracted);
                    final var response = mapper.toString(Map.of(
                                    "id",
                                    "local",
                                    "model",
                                    "literal",
                                    "choices",
                                    List.of(Map.of(
                                            "index",
                                            0,
                                            "message",
                                            Map.of("role", "assistant", "content", output),
                                            "finish_reason",
                                            "stop")),
                                    "usage",
                                    Map.of("prompt_tokens", 3, "completion_tokens", 2, "total_tokens", 5)))
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    try (final var out = exchange.getResponseBody()) {
                        out.write(response);
                    }
                } catch (final Throwable failure) {
                    serverFailure.set(failure);
                    exchange.close();
                }
            });
            server.start();
        }

        private RuntimeContainer open() throws IOException {
            if (!Files.exists(directory.resolve("configuration.json"))) {
                configure(null);
            }
            final var args = List.of(
                    "bestie",
                    "controller",
                    "--storageHome",
                    directory.toString(),
                    "--bestie-execution-tempRoot",
                    directory.resolve("scratch").toString(),
                    "--subagents-maxTurns",
                    "250");
            final var configuring = ConfiguringContainer.of()
                    .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                    .register(new ProvidedInstanceBean<>(
                            DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                    .register(new FusionModule() {
                        @Override
                        public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                            return (runtime, bean) -> {
                                if (bean.type() == Clock.class) {
                                    return new ProvidedInstanceBean<>(DefaultScoped.class, Clock.class, () -> clock);
                                }
                                if (!qualifiedRoute && bean.type() == ChatClient.class) {
                                    return new ProvidedInstanceBean<>(DefaultScoped.class, ChatClient.class, () -> {
                                        throw new AssertionError("Unqualified route looked up a client");
                                    });
                                }
                                return bean;
                            };
                        }
                    });
            if (qualifiedRoute) {
                configuring.register(new ProvidedInstanceBean<>(
                        DefaultScoped.class,
                        LearningRouteQualification.class,
                        () -> (provider, model, flavor, body) -> {
                            assertEquals(endpoint(), provider.baseUrl());
                            assertEquals("local", provider.id());
                            assertEquals("literal", model);
                            assertEquals(ApiFlavor.COMPLETIONS, flavor);
                            assertEquals(
                                    fingerprint,
                                    BestieLearningSettings.fingerprint(provider, bean(current, JsonMapper.class)));
                            final var wire = bean(current, JsonMapper.class)
                                    .fromString(Map.class, new String(body, StandardCharsets.UTF_8));
                            assertEquals("literal", wire.get("model"));
                            assertEquals(1024, ((Number) wire.get("max_tokens")).intValue());
                            assertEquals(false, wire.get("stream"));
                            assertFalse(wire.containsKey("tools"));
                            assertEquals(2, ((List<?>) wire.get("messages")).size());
                            qualified.add(body.clone());
                            runOnce(beforeReserve);
                            return new LearningRouteQualification.Bounds(
                                    "TEST-ONLY-loopback-reference-no-hidden-context",
                                    6000,
                                    1024,
                                    LearningRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL);
                        }));
            }
            current = configuring.start();
            assertEquals(
                    250,
                    bean(current, CodingAgentConfiguration.class).subagents().maxIterations());
            return current;
        }

        private void configure(final String priceFingerprint) throws IOException {
            Files.writeString(
                    directory.resolve("configuration.json"),
                    """
                    {"subagents":{"maxTurns":250,"maxIterations":250},"provider":{"providers":[{"id":"local","baseUrl":"%s","api":"COMPLETIONS",
                      "apiKey":"","contextWindow":16000,"outputTokens":1024,"timeoutSeconds":5}]},
                      "bestie":{"learning":{"enabled":true,"publication":"automatic","modelRef":"$local/literal",
                      "schedule":{"enabled":%s,"trigger":{"type":"interval","anchor":"2026-11-28T00:00:00Z","interval":"PT1H"}},
                      "budgetTimezone":"UTC","limits":{"maxAttempts":4,"maxInputTokens":8192,"maxOutputTokens":1024,
                      "maxDailyAttempts":32,"maxDailyInputTokens":1000000,"maxDailyOutputTokens":1000000,
                      "maxDailyMicros":1000000%s}}}}
                    """.formatted(
                                    endpoint(),
                                    scheduleEnabled,
                                    priceFingerprint == null
                                            ? ""
                                            : ",\"priceUpperBound\":{\"modelRef\":\"$local/literal\",\"providerFingerprint\":\""
                                                    + priceFingerprint
                                                    + "\",\"currency\":\"USD\",\"maximumMicrosPerToken\":1,\"validUntil\":\"2026-12-05T00:00:00Z\"}"));
        }

        private String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions";
        }

        private void approve(final RuntimeContainer runtime, final String id) throws IOException {
            final var settings = bean(runtime, BestieLearningSettings.class);
            fingerprint = settings.review().providerFingerprint();
            configure(fingerprint);
            final var reviewed = settings.authorization();
            assertNotNull(reviewed);
            final var records = bean(runtime, KnowledgeRecords.class);
            bean(runtime, BestieLearningAuthority.class)
                    .authorize(
                            id,
                            records.revision(),
                            "authenticated-local-test-owner",
                            reviewed,
                            clock.instant().plus(Duration.ofHours(12)));
            policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(reviewed.destination()),
                    true,
                    true,
                    clock.instant().plus(Duration.ofDays(2)).toEpochMilli())));
        }

        private void changeGrant(final RuntimeContainer runtime, final String change) {
            final var authority = bean(runtime, BestieLearningAuthority.class);
            final var records = bean(runtime, KnowledgeRecords.class);
            switch (change) {
                case "revoked" -> authority.revoke("revoke", records.revision(), "human-revoke");
                case "expired" -> clock.advance(Duration.ofHours(13));
                case "replaced" ->
                    authority.authorize(
                            "replacement",
                            records.revision(),
                            "human-replacement",
                            bean(runtime, BestieLearningSettings.class).authorization(),
                            clock.instant().plus(Duration.ofHours(12)));
                default -> throw new IllegalArgumentException(change);
            }
        }

        private void source(final RuntimeContainer runtime, final String... rows) throws IOException {
            registerSource(
                    runtime,
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "source", "source-turn", false),
                    rows);
        }

        private void registerSource(
                final RuntimeContainer runtime,
                final LearningSources.Purpose purpose,
                final LearningSources.Exposure exposure,
                final String... rows)
                throws IOException {
            final var store = bean(runtime, FileSessionStore.class);
            session = store.create();
            final var records = bean(runtime, KnowledgeRecords.class);
            source = bean(runtime, LearningSources.class)
                    .registerRealSession(
                            KnowledgeRecords.transaction(),
                            records.revision(),
                            new LearningSources.Setup("journey", "setup", policy, true, false),
                            store.dir().toRealPath(),
                            session,
                            "project",
                            purpose,
                            exposure);
            rewrite(runtime, rows);
        }

        private void rewrite(final RuntimeContainer runtime, final String... rows) throws IOException {
            final var store = bean(runtime, FileSessionStore.class);
            final var mapper = bean(runtime, JsonMapper.class);
            final var text = new StringBuilder();
            final var records = bean(runtime, KnowledgeRecords.class);
            for (final var row : rows) {
                text.append(mapper.toString(SessionEntry.of(clock.millis(), "user", row, null, null)))
                        .append('\n');
                bean(runtime, LearningSources.class)
                        .exposure(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                source,
                                LearningSources.recordDigest("user", row),
                                new LearningSources.Exposure(List.of(), List.of(), session, "source-turn", false),
                                policy);
            }
            Files.writeString(store.path(session), text);
            Files.setLastModifiedTime(
                    store.path(session), FileTime.from(clock.instant().minus(Duration.ofHours(1))));
        }

        private BestieKnowledgeAdapter.BoundAccess bound(final RuntimeContainer runtime, final String id) {
            final var destination =
                    bean(runtime, BestieLearningSettings.class).authorization().destination();
            final var pin = bean(runtime, BestieKnowledgeService.class)
                    .pin(
                            KnowledgeRecords.transaction(),
                            id,
                            "project",
                            "neighboring test",
                            destination,
                            Set.of(),
                            24000,
                            clock.instant());
            return bean(runtime, BestieKnowledgeAdapter.class).bind(pin, directory, "consumer", id, policy, null);
        }

        private void receipts(final RuntimeContainer runtime, final int expected) {
            assertNull(serverFailure.get(), () -> String.valueOf(serverFailure.get()));
            final var records = bean(runtime, KnowledgeRecords.class);
            final var receipts = records.readEntries("learner-assessed", BestieLearningService.Assessed.class);
            assertEquals(expected, receipts.size());
            assertTrue(
                    bean(runtime, BestieJournal.class)
                            .snapshot()
                            .entries()
                            .containsAll(records.entries("learner-assessed")),
                    "Controller, learner and consumer share the production journal, not a private test store");
            for (final var receipt : receipts.values()) {
                assertTrue(
                        supplied.contains(receipt.chunk()),
                        "The receipt must cover the exact context and evidence received at the server");
                assertNotNull(bean(runtime, BestieKnowledgeService.class)
                        .publication(receipt.chunk().assessmentKey()));
                assertEquals(source, receipt.chunk().sourceId());
                assertEquals(64, receipt.chunk().contextDependencyDigest().length());
                assertFalse(receipt.chunk().evidence().isEmpty());
            }
        }

        private <T> T bean(final RuntimeContainer runtime, final Class<T> type) {
            try (final var handle = runtime.lookup(type)) {
                return handle.instance(); // All retained services here are production application-scoped beans.
            }
        }

        private void runOnce(final AtomicReference<Runnable> action) {
            final var callback = action.getAndSet(null);
            if (callback != null) {
                callback.run();
            }
        }

        @Override
        public void close() {
            server.stop(0);
            assertNull(serverFailure.get(), () -> String.valueOf(serverFailure.get()));
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-28T00:00:00Z"));

        private void advance(final Duration duration) {
            now.updateAndGet(value -> value.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            assertEquals(ZoneOffset.UTC, zone);
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
