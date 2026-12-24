/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.Instance;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.serialization.JsonCodec;
import io.yupiik.ia.agent.bestie.cli.BestieLearningCleanupCommand;
import io.yupiik.ia.agent.bestie.cli.BestieLearningPreviewCommand;
import io.yupiik.ia.agent.bestie.cli.BestieLearningStatusCommand;
import io.yupiik.ia.agent.bestie.cli.BestieLearningTickCommand;
import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy;
import io.yupiik.ia.agent.bestie.coordinator.AdmissionAuthority;
import io.yupiik.ia.agent.bestie.coordinator.BestieCoordinator;
import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels;
import io.yupiik.ia.agent.bestie.coordinator.ResultSanitizer;
import io.yupiik.ia.agent.bestie.inbox.InboxService;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.observability.TestBestieEmitter;
import io.yupiik.ia.agent.bestie.qualification.HeldOutUtilityCorpus;
import io.yupiik.ia.agent.bestie.report.StaticReportSanitizer;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.bestie.service.BestieController;
import io.yupiik.ia.agent.bestie.service.BestieIdleObservation;
import io.yupiik.ia.agent.bestie.service.BestieRunDelivery;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.ServiceControlChannel;
import io.yupiik.ia.agent.bestie.service.ServiceControlClient;
import io.yupiik.ia.agent.bestie.service.ServiceControlServer;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.worker.WorkerLauncher;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.context.ContextMeasurement;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.llm.Usage;
import io.yupiik.ia.agent.core.memory.CanonicalKnowledgeAccess;
import io.yupiik.ia.agent.core.memory.MemoryStore;
import io.yupiik.ia.agent.core.security.PersistentContentSecrets;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.ParameterizedType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieLearningRuntimeTest {
    private static final SkillLocator LOCATOR =
            new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser())));
    private final TestStandardStreams streams = new TestStandardStreams();

    @TempDir
    Path temporary;

    private RuntimeContainer container;
    private Instance<JsonMapper> mapperHandle;
    private JsonMapper mapper;
    private KnowledgeRecords records;
    private BestieJournal journal;
    private LearningSources sources;
    private BestieKnowledgeService knowledge;
    private Path root;
    private final Instant now = Instant.parse("2026-11-26T12:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final KnowledgePolicy.Destination destination =
            new KnowledgePolicy.Destination("provider", "account/endpoint");
    private KnowledgePolicy policy;
    private AtomicReference<BestieLearningService.Authorization> authorization;

    @BeforeEach
    void setup() throws Exception {
        container = ConfiguringContainer.of()
                .register(new FusionModule() {
                    @Override
                    public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                        return (runtime, bean) ->
                                bean.type() instanceof ParameterizedType type && type.getRawType() == JsonCodec.class
                                        || bean.type() == JsonMapper.class
                                        || bean.type() == Configuration.class
                                        || bean.type() == Emitter.class
                                        || bean instanceof ProvidedInstanceBean<?>;
                    }

                    @Override
                    public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                        return (runtime, listener) -> false;
                    }
                })
                .start();
        mapperHandle = container.lookup(JsonMapper.class);
        mapper = mapperHandle.instance();
        journal = new BestieJournal(temporary.toRealPath().resolve("journal"));
        records = new KnowledgeRecords(journal, mapper);
        sources = new LearningSources(records, mapper);
        knowledge = new BestieKnowledgeService(records);
        root = Files.createDirectory(temporary.resolve("sessions"));
        policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "owner",
                "1",
                List.of(destination),
                true,
                true,
                now.plus(Duration.ofDays(7)).toEpochMilli())));
        authorization = new AtomicReference<>(auth(BestieKnowledgeService.Mode.AUTOMATIC, 32));
    }

    @AfterEach
    void close() {
        if (mapperHandle != null) {
            mapperHandle.close();
        }
        if (container != null) {
            container.close();
        }
    }

    @Test
    void countAdapterUsesExactWireBoundaryWithoutQualifierOrNetwork() throws Exception {
        final var provider = mapper.fromString(
                ProviderConfiguration.class,
                "{\"id\":\"synthetic\",\"model\":\"literal\",\"api\":\"COMPLETIONS\",\"maxConcurrent\":1,"
                        + "\"contextWindow\":50000,\"outputTokens\":45000,"
                        + "\"timeoutSeconds\":5,\"baseUrl\":\"https://example.test/chat/completions\"}");
        final var route = BestieWorkerSessionFactory.knowledgeDestination(
                provider.id(), BestieLearningSettings.fingerprint(provider, mapper), "literal");
        final var bytes = new AtomicInteger(100);
        final var taskClosed = new AtomicInteger();
        final var dispatched = new AtomicInteger();
        try (final var client = new ChatClient() {
            @Override
            public ChatClient forTask(final TaskDispatchBudget budget) {
                return new ChatClient() {
                    @Override
                    public ChatResult chat(final ChatCompletionRequest request, final BooleanSupplier cancelled) {
                        assertFalse(cancelled.getAsBoolean());
                        assertEquals(40096, request.maxTokens());
                        budget.reserveWire(request, provider, ApiFlavor.COMPLETIONS, new byte[bytes.get()]);
                        return new ChatResult(Message.user("{}"), null);
                    }

                    @Override
                    public void close() {
                        taskClosed.incrementAndGet();
                    }
                };
            }

            @Override
            public void close() {}
        }) {
            for (final var paid : List.of(false, true)) {
                final var policy = countAuth(paid, 3, 2).requestPolicy();
                final var adapter = new ExistingProviderLearner(
                        client, new ChatSettings("synthetic", "literal", null, null), route, mapper, null, clock);
                final var request = new BestieLearningService.Request(
                        "instructions",
                        "evidence",
                        "[]",
                        null,
                        List.of(),
                        route,
                        40096,
                        policy,
                        "batch",
                        now.plusSeconds(90).toEpochMilli());
                final var result = adapter.extract(request, dispatched::incrementAndGet);
                assertEquals(-1, result.inputTokens());
                assertEquals(-1, result.outputTokens());
                bytes.set(32769);
                assertThrows(
                        IllegalArgumentException.class,
                        () -> adapter.extract(request, () -> fail("Oversized wire must not reserve")));
                bytes.set(100);
                final var tooLate = new ExistingProviderLearner(
                        client,
                        new ChatSettings("synthetic", "literal", null, null),
                        route,
                        mapper,
                        null,
                        Clock.offset(clock, Duration.ofSeconds(86)));
                assertThrows(
                        IllegalArgumentException.class,
                        () -> tooLate.extract(request, () -> fail("Provider timeout cannot fit original deadline")));
            }
            assertEquals(2, dispatched.get());
            assertEquals(6, taskClosed.get(), "All task clients close, including refused attempts");
        }
    }

    @Test
    void authorizedCountStatusIsUnqualifiedBeforeFirstRequest() throws Exception {
        authorization.set(countAuth(false, 1, 1));
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("count-consent", records.revision(), "human", authorization.get(), now.plusSeconds(60));
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    throw new AssertionError("Status must not extract");
                },
                () -> BestieLearningLifecycle.Idle.IDLE);
        final var revision = records.revision();
        final var status = lifecycle.status();
        assertTrue(status.authorized());
        assertEquals("UNQUALIFIED", status.tokenQualification());
        assertEquals(0, status.chargedRequests());
        assertEquals(revision, records.revision(), "Status must not prepare or reserve a batch");
    }

    @Test
    void countBatchDeadlineIsClampedToOriginalConsentExpiry() throws Exception {
        register("short-consent");
        write("short-consent", "user", "Prefer small tests.");
        authorization.set(countAuth(false, 1, 1));
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("short-consent", records.revision(), "human", authorization.get(), now.plusSeconds(30));
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("learner.lock"),
                authority,
                (request, dispatch) -> {
                    assertEquals(now.plusSeconds(30).toEpochMilli(), request.deadlineEpochMilli());
                    dispatch.run();
                    return empty();
                });
        assertEquals(1, learner.tick().calls());
        assertEquals(
                "UNQUALIFIED", learner.attempts().values().iterator().next().tokenQualification());
    }

    @Test
    void lateCountReplyRetainsDebtAndNeverPublishesOrReplays() throws Exception {
        register("late-count");
        write("late-count", "user", "Prefer small tests.");
        authorization.set(countAuth(false, 2, 2));
        final var time = new AtomicReference<>(now);
        final var controlledClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return time.get();
            }
        };
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                controlledClock,
                temporary.resolve("learner.lock"),
                authorization::get,
                (request, dispatch) -> {
                    dispatch.run();
                    time.set(now.plusSeconds(90));
                    return empty();
                });
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
        assertNull(knowledge.publication(attempt.assessmentKey()));
        assertTrue(records.entries("learner-response").isEmpty());
        assertEquals(0, learner.tick().calls(), "Lost/late results are not an implicit retry");
    }

    @Test
    void unknownFreeDispatchRemainsCountedAcrossUtcDaysAndRestart() throws Exception {
        register("unknown-free");
        write("unknown-free", "user", "Prefer small tests.");
        authorization.set(countAuth(false, 1, 1));
        final var learner = learner((request, dispatch) -> {
            dispatch.run();
            throw new IOException("lost");
        });
        assertEquals(1, learner.tick().calls());
        register("new-free");
        write("new-free", "user", "Prefer focused tests.");
        final var restarted = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                Clock.offset(clock, Duration.ofDays(1)),
                temporary.resolve("learner.lock"),
                authorization::get,
                (request, dispatch) -> {
                    dispatch.run();
                    throw new AssertionError("Daily request debt retained");
                });
        assertEquals(0, restarted.tick().calls());
        assertEquals(1, restarted.attempts().size());
        assertEquals(
                "UNQUALIFIED", restarted.attempts().values().iterator().next().tokenQualification());
    }

    @Test
    void freeCountUsesDurableRequestAccountingWithoutInventingTokens() throws Exception {
        register("free-count");
        write("free-count", "user", "Prefer small tests.");
        authorization.set(countAuth(false, 1, 1));
        final var learner = learner((request, dispatch) -> {
            assertNotNull(request.batchId());
            assertEquals(now.plusSeconds(90).toEpochMilli(), request.deadlineEpochMilli());
            dispatch.run();
            return empty(); // Even synthetic qualified counters must not become count-mode token
            // authority.
        });
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        assertEquals("UNQUALIFIED", attempt.tokenQualification());
        assertEquals(0, attempt.chargedTokens());
        assertEquals(0, attempt.chargedMicros());
        assertEquals(BestieLearningService.AttemptState.KNOWN, attempt.state());
        assertEquals(
                0,
                learner((request, dispatch) -> {
                            throw new AssertionError("Unchanged source");
                        })
                        .tick()
                        .calls());
        register("free-exhausted");
        write("free-exhausted", "user", "Prefer focused tests.");
        assertEquals(0, learner.tick().calls(), "A settled FREE request is never refunded");
    }

    @Test
    void paidCountRetainsReservationAndRecordsUntruncatedOverrun() throws Exception {
        register("paid-count");
        write("paid-count", "user", "Prefer small tests.");
        authorization.set(countAuth(true, 3, 3));
        final var learner = learner((request, dispatch) -> {
            dispatch.run();
            return empty();
        });
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        assertEquals(17, attempt.chargedMicros());
        assertEquals(17, attempt.reservedMicros());
        assertEquals("UNQUALIFIED", attempt.tokenQualification());
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
        assertThrows(
                IllegalArgumentException.class,
                () -> learner.reconcileUsage("not-tokens", records.revision(), attempt.id(), 0, "token report"));
        learner.reconcileCharge("charge", records.revision(), attempt.id(), 1234, "complete-trusted-charge");
        assertEquals(1234, learner.attempts().get(attempt.id()).chargedMicros());
        assertTrue(learner.attempts().get(attempt.id()).monetaryOverrun());
        register("paid-blocked");
        write("paid-blocked", "user", "Prefer focused tests.");
        assertEquals(
                0,
                learner((request, dispatch) -> {
                            dispatch.run();
                            return empty();
                        })
                        .tick()
                        .calls());
    }

    @Test
    void retryStaysInsideOriginalBatchAfterRestartAndExpiry() throws Exception {
        register("count-retry");
        write("count-retry", "user", "Prefer small tests.");
        authorization.set(countAuth(true, 3, 2));
        final var learner = learner((request, dispatch) -> {
            dispatch.run();
            throw new IOException("lost");
        });
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        learner.authorizeRetry("retry", records.revision(), attempt.assessmentKey(), "human", List.of(attempt.id()));
        final var later = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                Clock.offset(clock, Duration.ofSeconds(91)),
                temporary.resolve("learner.lock"),
                authorization::get,
                (request, dispatch) -> {
                    dispatch.run();
                    return empty();
                });
        assertEquals(0, later.tick().calls());
        assertEquals(1, later.attempts().size(), "Retry must not renew original authority/deadline");
        final var rollback = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                Clock.offset(clock, Duration.ofSeconds(-1)),
                temporary.resolve("learner.lock"),
                authorization::get,
                (request, dispatch) -> {
                    throw new AssertionError("Clock rollback");
                });
        assertEquals(0, rollback.tick().calls());
    }

    @Test
    void explicitRetriesConsumeOriginalCumulativeBatchRequestAndMoneyLimits() throws Exception {
        register("bounded-retry");
        write("bounded-retry", "user", "Prefer small tests.");
        authorization.set(countAuth(true, 5, 2));
        final BestieLearningService.Provider lost = (request, dispatch) -> {
            dispatch.run();
            throw new IOException("lost");
        };
        final var learner = learner(lost);
        assertEquals(1, learner.tick().calls());
        final var first = learner.attempts().values().iterator().next();
        learner.authorizeRetry("retry-1", records.revision(), first.assessmentKey(), "human", List.of(first.id()));
        assertEquals(1, learner(lost).tick().calls(), "Restart may use the remaining original allowance");
        final var ids = learner.attempts().keySet().stream().sorted().toList();
        assertEquals(2, ids.size());
        assertEquals(
                1,
                learner.attempts().values().stream()
                        .map(BestieLearningService.Attempt::batchId)
                        .distinct()
                        .count());
        learner.authorizeRetry("retry-2", records.revision(), first.assessmentKey(), "human", ids);
        assertEquals(0, learner(lost).tick().calls(), "Approval must not mint a new batch budget");
        assertEquals(
                34,
                learner.attempts().values().stream()
                        .mapToLong(BestieLearningService.Attempt::chargedMicros)
                        .sum());
    }

    private BestieLearningService.Authorization countAuth(final boolean paid, final int daily, final int batch) {
        final var policy = new BestieLearningRequestPolicy(
                paid
                        ? BestieLearningRequestPolicy.Mode.PAID_REQUEST_BUDGET
                        : BestieLearningRequestPolicy.Mode.FREE_REQUEST_COUNT,
                "synthetic",
                "literal",
                "https://example.test/chat/completions",
                paid ? BestieLearningRequestPolicy.Billing.OWNER_PRICED : BestieLearningRequestPolicy.Billing.FREE,
                false,
                32768,
                90,
                paid ? 17 : 0,
                paid ? 17L * batch : 0,
                paid ? "test-price-v1" : null,
                paid ? "Synthetic complete USD charges, not a real provider price" : null,
                paid ? now.plusSeconds(3600).toString() : null);
        return new BestieLearningService.Authorization(
                "count-auth",
                true,
                BestieKnowledgeService.Mode.AUTOMATIC,
                destination,
                daily,
                Long.MAX_VALUE,
                paid ? 1000 : 0,
                0,
                batch,
                1024,
                policy,
                0);
    }

    @Test
    void controllerObservationIsScopedFreshAndFailsClosedOnFailure() throws Exception {
        register("controller-hook");
        write("controller-hook", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(60));
        final var observations = new AtomicInteger();
        final var active = new AtomicReference<BestieLearningLifecycle>();
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    assertEquals(
                            List.of("learner-busy"),
                            active.get()
                                    .idleTick(() -> BestieLearningLifecycle.Idle.IDLE)
                                    .reasons());
                    dispatch.run();
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN);
        active.set(lifecycle);
        assertEquals(List.of("not-idle-or-unknown"), lifecycle.tick().reasons());
        assertEquals(
                List.of("not-idle-or-unknown"),
                lifecycle
                        .idleTick(() -> {
                            throw new IllegalStateException("Observation unavailable");
                        })
                        .reasons());
        assertEquals(
                1,
                lifecycle
                        .idleTick(() -> {
                            observations.incrementAndGet();
                            return BestieLearningLifecycle.Idle.IDLE;
                        })
                        .calls());
        assertTrue(observations.get() > 1, "Callback must be re-read, not reduced to a cached idle boolean");
        assertEquals(BestieLearningLifecycle.Idle.UNKNOWN, lifecycle.status().idle());
        assertEquals(
                List.of("not-idle-or-unknown"),
                lifecycle.tick().reasons(),
                "A completed callback must not authorize later standalone ticks");
    }

    @Test
    void lifecycleRequiresConsentNotEligibilityAndCliStatusNeverCallsAModel() throws Exception {
        register("lifecycle");
        write("lifecycle", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        final var calls = new AtomicInteger();
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    dispatch.run();
                    calls.incrementAndGet();
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.IDLE);
        final var revision = records.revision();
        assertFalse(lifecycle.status().authorized());
        final var status = output(new BestieLearningStatusCommand(
                new BestieLearningStatusCommand.Conf(), lifecycle, mapper, streams.stdout()));
        assertEquals(false, ((Map<?, ?>) mapper.fromString(Object.class, status)).get("authorized"));
        final var tick = mapper.toString(lifecycle.tick());
        assertEquals(List.of("not-authorized"), ((Map<?, ?>) mapper.fromString(Object.class, tick)).get("reasons"));
        assertEquals(revision, records.revision());
        assertEquals(0, calls.get());
        assertFalse(Files.exists(temporary.resolve("lifecycle.lock")));
        authority.authorize(
                "consent", records.revision(), "local-human-action", authorization.get(), now.plusSeconds(3600));
        assertTrue(lifecycle.status().authorized());
        assertEquals(1, lifecycle.idleTick().calls());
        assertEquals(List.of("not-due"), lifecycle.idleTick().reasons());
        final var unchanged = mapper.toString(lifecycle.tick());
        assertEquals(1, ((Number) ((Map<?, ?>) mapper.fromString(Object.class, unchanged)).get("reused")).intValue());
        assertEquals(0, lifecycle.tick().calls());
        assertEquals(1, calls.get(), "unchanged explicit ticks reuse the existing assessment");
        assertEquals(0, lifecycle.status().uncertainAttempts());
    }

    @Test
    void lifecycleDisabledChangedRevokedExpiredAndUnknownAuthoritiesFailClosed() throws Exception {
        register("authority");
        write("authority", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        final var idle = new AtomicReference<>(BestieLearningLifecycle.Idle.UNKNOWN);
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    fail("No provider call authorized");
                    return empty();
                },
                idle::get);
        assertThrows(
                IllegalArgumentException.class,
                () -> authority.authorize("empty", records.revision(), "", authorization.get(), now.plusSeconds(60)));
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(60));
        assertEquals(List.of("not-idle-or-unknown"), lifecycle.tick().reasons());
        idle.set(BestieLearningLifecycle.Idle.BUSY);
        assertEquals(0, lifecycle.idleTick().calls());
        idle.set(BestieLearningLifecycle.Idle.IDLE);
        final var approved = authorization.get();
        authorization.set(new BestieLearningService.Authorization(
                "auth", false, approved.mode(), destination, 32, 1000000, 1000000, 1, 32, 1024, null, 0));
        assertFalse(lifecycle.status().authorized());
        assertEquals(0, lifecycle.tick().calls());
        authorization.set(auth(BestieKnowledgeService.Mode.REVIEW, 32));
        assertNull(authority.get(), "even same revision with changed limits/mode needs fresh consent");
        authorization.set(approved);
        assertNull(new BestieLearningAuthority(records, Clock.offset(clock, Duration.ofMinutes(2)), authorization::get)
                .get());
        authority.revoke("revoke", records.revision(), "human-revocation");
        assertEquals(List.of("not-authorized"), lifecycle.tick().reasons());
        assertNull(
                new BestieLearningAuthority(records, clock, authorization::get).get(),
                "revocation survives facade recreation");
    }

    @Test
    void lifecycleRechecksRevocationAndIdleAtDispatchAndPublication() throws Exception {
        register("dispatch-revoke");
        write("dispatch-revoke", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(60));
        final var revoked = lifecycle(
                authority,
                (request, dispatch) -> {
                    authority.revoke("revoke", records.revision(), "human");
                    dispatch.run();
                    fail("Revocation must prevent dispatch");
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.IDLE);
        assertEquals(0, revoked.tick().calls());
        assertTrue(learner(this::candidate).attempts().isEmpty());
        authority.authorize("consent-again", records.revision(), "human", authorization.get(), now.plusSeconds(60));
        final var replaced = lifecycle(
                authority,
                (request, dispatch) -> {
                    authority.revoke("revoke-replace", records.revision(), "human");
                    authority.authorize(
                            "replacement", records.revision(), "human", authorization.get(), now.plusSeconds(60));
                    dispatch.run();
                    fail("A replacement grant cannot revive the old admitted request");
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.IDLE);
        assertEquals(0, replaced.tick().calls());
        final var idle = new AtomicReference<>(BestieLearningLifecycle.Idle.IDLE);
        final var busy = lifecycle(
                authority,
                (request, dispatch) -> {
                    idle.set(BestieLearningLifecycle.Idle.BUSY);
                    dispatch.run();
                    fail("Busy runtime must prevent dispatch");
                    return empty();
                },
                idle::get);
        assertEquals(0, busy.tick().calls());
        idle.set(BestieLearningLifecycle.Idle.IDLE);
        final var publication = lifecycle(
                authority,
                (request, dispatch) -> {
                    final var response = candidate(request, dispatch);
                    authority.revoke("revoke-after-response", records.revision(), "human");
                    return response;
                },
                idle::get);
        assertEquals(1, publication.tick().calls());
        assertTrue(knowledge.current().isEmpty(), "revoked response cannot publish");
    }

    @Test
    void lifecycleRetainsUncertainDebtAndNeverFallsBackOrRetriesImplicitly() throws Exception {
        register("debt");
        write("debt", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plus(Duration.ofDays(3)));
        final var calls = new AtomicInteger();
        final BestieLearningService.Provider fallback = (request, dispatch) -> {
            dispatch.run();
            calls.incrementAndGet();
            dispatch.run();
            fail("Second dispatch must be denied before spending");
            return empty();
        };
        final var lifecycle = lifecycle(authority, fallback, () -> BestieLearningLifecycle.Idle.IDLE);
        assertEquals(1, lifecycle.tick().calls());
        assertEquals(1, calls.get());
        assertEquals(1, lifecycle.status().uncertainAttempts());
        assertEquals(7024, lifecycle.status().chargedTokens());
        assertEquals(0, lifecycle.tick().calls());
        final var tomorrow = Clock.offset(clock, Duration.ofDays(1));
        final var restarted = new BestieLearningLifecycle(
                records,
                sources,
                knowledge,
                mapper,
                tomorrow,
                temporary.resolve("lifecycle.lock"),
                new BestieLearningAuthority(records, tomorrow, authorization::get),
                fallback,
                () -> BestieLearningLifecycle.Idle.IDLE,
                Duration.ofMinutes(1));
        assertEquals(7024, restarted.status().chargedTokens(), "uncertain debt crosses UTC day boundaries");
        assertEquals(0, restarted.idleTick().calls());
        assertEquals(1, calls.get());
        assertThrows(
                IllegalArgumentException.class,
                () -> lifecycle(authority, fallback, () -> BestieLearningLifecycle.Idle.IDLE, Duration.ofSeconds(59)));
    }

    @Test
    void manualCliJoinsRunningControllerWithFreshObservationsAndExactAccounting() throws Exception {
        register("manual");
        write("manual", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(3600));
        final var created = new AtomicInteger();
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    created.incrementAndGet(); // Scripted provider creation boundary, no live route.
                    dispatch.run();
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN);
        final var observed = new AtomicInteger();
        try (final var controller = manualController(lifecycle, () -> {
            observed.incrementAndGet();
            return BestieLearningLifecycle.Idle.IDLE;
        })) {
            controller.startServing();
            final var client = manualClient();
            final var result = output(new BestieLearningTickCommand(
                    new BestieLearningTickCommand.Conf(), client, mapper, streams.stdout()));
            assertEquals(1, ((Number) ((Map<?, ?>) mapper.fromString(Object.class, result)).get("calls")).intValue());
            assertTrue(observed.get() > 1, "Controller observation must be fresh at authorization boundaries");
            assertEquals(1, lifecycle.status().chargedRequests());
            assertEquals(110, lifecycle.status().chargedTokens());
            assertEquals(
                    BestieLearningLifecycle.Idle.UNKNOWN, lifecycle.status().idle());
            assertEquals(List.of("not-idle-or-unknown"), lifecycle.tick().reasons());
            assertEquals(
                    List.of("not-due"),
                    lifecycle.idleTick(() -> BestieLearningLifecycle.Idle.IDLE).reasons());
            assertEquals(1, client.learn().reused(), "Manual operation bypasses cadence only");
            assertEquals(1, created.get(), "Unchanged input must not create another provider");
        }
        assertThrows(IOException.class, () -> manualClient().learn());
        assertEquals(1, created.get(), "Offline must never fall back to standalone learning");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown", "busy", "offline", "revoked", "forged", "fenced"})
    void manualCliNeverCreatesProviderWithoutCurrentTrustedIdleAuthority(final String failure) throws Exception {
        register("manual-denied");
        write("manual-denied", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(3600));
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    fail("Denied admission must not create or resolve a provider client");
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN);
        final var state =
                "busy".equals(failure) ? BestieLearningLifecycle.Idle.BUSY : BestieLearningLifecycle.Idle.UNKNOWN;
        try (final var controller = manualController(
                lifecycle,
                () -> "unknown".equals(failure) || "busy".equals(failure)
                        ? state
                        : BestieLearningLifecycle.Idle.IDLE)) {
            if (!"offline".equals(failure)) {
                controller.startServing();
            }
            if ("revoked".equals(failure)) {
                authority.revoke("revoke", records.revision(), "human");
            } else if ("forged".equals(failure)) {
                Files.write(temporary.resolve("state/service/key"), new byte[32]);
            } else if ("fenced".equals(failure)) {
                final var gate = manualGate();
                try (final var lease = gate.exclusive()) {
                    lease.verify();
                    gate.publish(gate.state().generation(), true, ServiceControlChannel.nonce(), false);
                }
            }
            final var command = new BestieLearningTickCommand(
                    new BestieLearningTickCommand.Conf(), manualClient(), mapper, streams.stdout());
            if (List.of("offline", "forged", "fenced").contains(failure)) {
                assertThrows(UncheckedIOException.class, command::run);
            } else {
                final var result = (Map<?, ?>) mapper.fromString(Object.class, output(command));
                assertEquals(0, ((Number) result.get("calls")).intValue());
                assertEquals(
                        List.of("revoked".equals(failure) ? "not-authorized" : "not-idle-or-unknown"),
                        result.get("reasons"));
            }
            assertEquals(0, lifecycle.status().chargedRequests());
            assertFalse(Files.exists(temporary.resolve("lifecycle.lock")));
            assertTrue(knowledge.current().isEmpty());
        }
        if ("offline".equals(failure)) {
            assertFalse(Files.exists(temporary.resolve("state/service/s")), "No implicit controller activation");
        }
    }

    @Test
    void manualControllerGuardRechecksRevocationBeforeDispatch() throws Exception {
        register("manual-revoke");
        write("manual-revoke", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(3600));
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    Files.write(temporary.resolve("state/service/key"), new byte[32]);
                    assertThrows(RuntimeException.class, dispatch::run);
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN);
        try (final var controller = manualController(lifecycle, () -> BestieLearningLifecycle.Idle.IDLE)) {
            controller.startServing();
            assertThrows(IOException.class, () -> manualClient().learn());
            assertEquals(0, lifecycle.status().chargedRequests());
            assertTrue(knowledge.current().isEmpty());
        }
    }

    @Test
    void manualControlRejectsStaleGenerationRevisionForgedProofAndReplay() throws Exception {
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        final var entered = new AtomicInteger();
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    fail("Invalid control request must never create a client");
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN);
        try (final var controller = manualController(lifecycle, () -> {
            entered.incrementAndGet();
            return BestieLearningLifecycle.Idle.IDLE;
        })) {
            controller.startServing();
            final var key = ServiceControlChannel.key(temporary.resolve("state/service/key"));
            final var id = ServiceControlChannel.nonce();
            for (final var invalid : List.of("generation", "revision", "proof", "valid", "replay")) {
                try (final var socket = ServiceControlChannel.connect(temporary.resolve("state/service/s"))) {
                    final var wire = new ServiceControlChannel(socket);
                    final var hello = wire.read(key).split(":", -1);
                    wire.write(
                            "proof".equals(invalid) ? new byte[32] : key,
                            hello[0] + ":" + ("generation".equals(invalid) ? "stale" : hello[1]) + ":"
                                    + ("revision".equals(invalid) ? "0" : hello[2]) + ":" + id + ":"
                                    + ServiceControlChannel.nonce() + ":learn");
                    if ("valid".equals(invalid)) {
                        assertEquals(10, wire.read(key).split(":", -1).length);
                    } else {
                        assertThrows(IOException.class, () -> wire.read(key));
                    }
                }
            }
            assertEquals(0, entered.get(), "Even valid manual admission needs spending consent before observing idle");
            assertEquals(0, lifecycle.status().chargedRequests());
        }
    }

    @Test
    void manualBatchOwnsControllerIterationAndDrainCannotAttestPendingWork() throws Exception {
        register("manual-pending");
        write("manual-pending", "user", "Use focused tests.");
        final var authority = new BestieLearningAuthority(records, clock, authorization::get);
        authority.authorize("consent", records.revision(), "human", authorization.get(), now.plusSeconds(3600));
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var lifecycle = lifecycle(
                authority,
                (request, dispatch) -> {
                    entered.countDown();
                    try {
                        assertTrue(release.await(15, TimeUnit.SECONDS));
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                    assertThrows(RuntimeException.class, dispatch::run, "Drain fence must revoke pending dispatch");
                    return empty();
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN);
        try (final var controller = manualController(lifecycle, () -> BestieLearningLifecycle.Idle.IDLE);
                final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            controller.startServing();
            final var client = manualClient();
            final var pending = executor.submit(() -> assertThrows(IOException.class, client::learn));
            try {
                assertTrue(entered.await(15, TimeUnit.SECONDS));
                assertEquals(List.of("controller-busy"), client.learn().reasons());
                assertThrows(IOException.class, () -> client.stopAdmissionsAndDrain(temporary));
                assertTrue(manualGate().state().fenced());
                assertFalse(manualGate().state().closed(), "Pending manual work is not resource closure");
            } finally {
                release.countDown();
            }
            pending.get(15, TimeUnit.SECONDS);
            try (final var lease = client.stopAdmissionsAndDrain(temporary)) {
                assertTrue(lease.currentEvidence().ownershipResolved());
            }
            assertEquals(0, lifecycle.status().chargedRequests());
        } finally {
            release.countDown();
        }
    }

    private ServiceAdmissionGate manualGate() {
        return new ServiceAdmissionGate(temporary, journal, mapper);
    }

    private ServiceControlClient manualClient() {
        return new ServiceControlClient(manualGate());
    }

    private BestieController manualController(
            final BestieLearningLifecycle lifecycle, final Supplier<BestieLearningLifecycle.Idle> observation) {
        final var workers = WorkerLauncher.create(
                temporary.resolve("control"),
                mapper,
                () -> {
                    throw new AssertionError("No worker executable authorized");
                },
                TestBestieEmitter.DISCARD);
        final var coordinator = new BestieCoordinator(
                journal,
                mapper,
                clock,
                () -> new CoordinatorModels.Catalog("v1", Map.of(), Map.of()),
                new AdmissionAuthority() {
                    @Override
                    public Pin authorize(
                            final CoordinatorModels.Catalog catalog,
                            final String task,
                            final TaskDefinition definition,
                            final Map<String, TaskDefinition.Value> inputs) {
                        throw new AssertionError("No task authority");
                    }

                    @Override
                    public void revalidate(final CoordinatorModels.RunSpec spec) {
                        throw new AssertionError("No task dispatch");
                    }
                },
                workers,
                new ResultSanitizer(new PersistentContentSecrets(new SecretRegistry(null, List.of(), null, List.of()))),
                1,
                32,
                null,
                TestBestieEmitter.DISCARD);
        final var inbox =
                new InboxService(journal, mapper, clock, new StaticReportSanitizer(value -> true), Duration.ofDays(7));
        final var actual = new BestieIdleObservation(journal, mapper, coordinator::snapshot);
        return new BestieController(
                coordinator,
                new BestieRunDelivery(journal, mapper, inbox, clock, TestBestieEmitter.DISCARD),
                8,
                () -> new BestieController.LearningObservation("disabled-for-test", 0, 0),
                () -> {},
                new ServiceControlServer(
                        coordinator.serviceGate(),
                        coordinator::drainService,
                        coordinator::serviceWorkersKnownEmpty,
                        coordinator::verifyServiceOwnership),
                current ->
                        lifecycle.tick(() -> current.getAsBoolean() && actual.get() == BestieLearningLifecycle.Idle.IDLE
                                ? observation.get()
                                : BestieLearningLifecycle.Idle.UNKNOWN));
    }

    private BestieLearningLifecycle lifecycle(
            final BestieLearningAuthority authority,
            final BestieLearningService.Provider provider,
            final Supplier<BestieLearningLifecycle.Idle> idle) {
        return lifecycle(authority, provider, idle, Duration.ofMinutes(1));
    }

    private BestieLearningLifecycle lifecycle(
            final BestieLearningAuthority authority,
            final BestieLearningService.Provider provider,
            final Supplier<BestieLearningLifecycle.Idle> idle,
            final Duration interval) {
        return new BestieLearningLifecycle(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("lifecycle.lock"),
                authority,
                provider,
                idle,
                interval);
    }

    private String output(final Runnable command) {
        return streams.capture(command);
    }

    @Test
    void unknownHistoricalSyntheticAndOptedOutSourcesNeverBecomeEvidence() throws Exception {
        write("unknown", "user", "unknown historical source");
        assertTrue(sources.discover(now, Duration.ZERO).snapshots().isEmpty());
        final var setup = new LearningSources.Setup("root", "a1", policy, true, false);
        assertThrows(
                IllegalArgumentException.class,
                () -> sources.importHistorical("import", records.revision(), setup, root, "unknown", "project"));
        assertThrows(
                IllegalArgumentException.class,
                () -> sources.registerRealSession(
                        "synthetic",
                        records.revision(),
                        setup,
                        root,
                        "synthetic",
                        "project",
                        LearningSources.Purpose.SYNTHETIC,
                        exposure("synthetic")));
        final var id = sources.importHistorical(
                "import",
                records.revision(),
                new LearningSources.Setup("root", "a1", policy, true, true),
                root,
                "unknown",
                "project");
        assertEquals(1, sources.discover(now, Duration.ZERO).snapshots().size());
        sources.eligibility("exclude", records.revision(), id, false, "a2", policy);
        assertTrue(sources.discover(now, Duration.ZERO).snapshots().isEmpty());
        assertTrue(Files.exists(root.resolve("unknown.jsonl")), "source imports are read only");
    }

    @Test
    void emptyAssessmentIsDurableAndGzipLayoutMovesAndUnchangedTicksMakeZeroCalls() throws Exception {
        register("s1");
        final var flat = write("s1", "user", "Use the repository style for imports.");
        final var calls = new AtomicInteger();
        final BestieLearningService.Provider provider = (request, dispatch) -> {
            dispatch.run();
            calls.incrementAndGet();
            return empty();
        };
        assertEquals(1, learner(provider).tick().calls());
        assertEquals(1, learner(provider).tick().reused());
        final var folder = Files.createDirectory(root.resolve("s1"));
        final var compressed = folder.resolve("s1.jsonl.gz");
        try (final var output = new GZIPOutputStream(Files.newOutputStream(compressed))) {
            output.write(Files.readAllBytes(flat));
        }
        stable(compressed);
        Files.delete(flat);
        assertEquals(0, learner(provider).tick().calls());
        assertEquals(1, calls.get());
        assertEquals(1, learner(provider).attempts().size());
        assertTrue(knowledge.current().isEmpty());
    }

    @Test
    void malformedBusyConflictingOversizedAndPartialSourcesAreVisibleWithoutBlockingOtherSources() throws Exception {
        register("busy");
        final var busy = write("busy", "user", "still active");
        Files.setLastModifiedTime(busy, FileTime.from(now));
        register("partial");
        final var partial = root.resolve("partial.jsonl");
        Files.writeString(partial, "{\"role\":\"user\"");
        stable(partial);
        register("malformed");
        final var malformed = root.resolve("malformed.jsonl");
        Files.writeString(malformed, "invalid\n");
        stable(malformed);
        register("conflict");
        write("conflict", "user", "flat copy");
        final var directory = Files.createDirectory(root.resolve("conflict"));
        final var conflicting = directory.resolve("conflict.jsonl");
        Files.writeString(
                conflicting, mapper.toString(SessionEntry.of(0, "user", "different folder copy", null, null)) + "\n");
        stable(conflicting);
        register("valid");
        write("valid", "user", "valid narrow preference");
        final var discovery = sources.discover(now, Duration.ofMinutes(15));
        assertEquals(1, discovery.snapshots().size());
        assertEquals(
                Set.of(
                        "waiting-for-stable-source",
                        "incomplete-trailing-jsonl",
                        "malformed-interior-jsonl",
                        "conflicting-source-copies"),
                discovery.issues().stream().map(LearningSources.Issue::reason).collect(Collectors.toSet()));
        assertEquals(
                1,
                learner((request, dispatch) -> {
                            dispatch.run();
                            return empty();
                        })
                        .tick()
                        .calls());
    }

    @Test
    void rawSystemToolSummaryAndSecretsAreExcludedButAssistantProseRemainsUnverified() throws Exception {
        register("s2");
        final var path = root.resolve("s2.jsonl");
        final var rows = List.of(
                SessionEntry.of(0, "system", "injected knowledge", null, null),
                SessionEntry.of(0, "tool", "raw test logs", null, "call"),
                SessionEntry.of(0, "assistant", "synthetic summary", null, null, null, Map.of("compacted", true)),
                SessionEntry.of(0, "user", "api_key = should-not-leak", null, null),
                SessionEntry.of(0, "assistant", "Read the neighboring test before editing.", null, null));
        Files.writeString(path, rows.stream().map(mapper::toString).collect(Collectors.joining("\n")) + "\n");
        stable(path);
        final var snapshot = sources.discover(now, Duration.ZERO).snapshots().getFirst();
        assertEquals(1, snapshot.records().size());
        assertEquals("assistant", snapshot.records().getFirst().role());
        final var tick = learner(this::candidate).tick();
        assertEquals(1, tick.calls());
        final var document = knowledge.current().values().iterator().next();
        assertEquals(BestieKnowledgeService.State.ACTIVE, document.state());
        assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, document.qualification());
        assertFalse(document.humanProtected());
    }

    @Test
    void changedAntecedentsInvalidateOnlyDependentItemsAndEmptyReassessmentNeverRestoresThem() throws Exception {
        register("s3");
        writeRows("s3", "Prefer neighboring tests.", "Yes, use that.");
        final var providerCalls = new AtomicInteger();
        final BestieLearningService.Provider provider = (request, dispatch) -> {
            providerCalls.incrementAndGet();
            return candidate(request, dispatch);
        };
        assertEquals(2, learner(provider).tick().calls());
        final var old = knowledge.current().values().iterator().next();
        final var pin =
                knowledge.pin("pin-old", "old", "project", "tests tests", destination, Set.of(old.id()), 24000, now);
        writeRows("s3", "Do not use neighboring tests.", "Yes, use that.");
        assertEquals(
                2,
                learner((request, dispatch) -> {
                            dispatch.run();
                            return empty();
                        })
                        .tick()
                        .calls());
        assertEquals(
                BestieKnowledgeService.State.CONTEXT_STALE,
                knowledge.current().get(old.id()).state());
        assertThrows(
                IllegalArgumentException.class,
                () -> knowledge.pin("pin-new", "new", "project", "", destination, Set.of(old.id()), 24000, now));
        assertEquals(1, knowledge.usable(pin, destination, now).size(), "an admitted pin remains historical evidence");
        assertEquals(
                0,
                learner(provider).tick().calls(),
                "empty reassessment is handled but does not restore stale support");
        assertEquals(2, providerCalls.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void restoredExactContextPublishesAReuseDecisionWithoutAnotherProviderCall(final boolean expired) throws Exception {
        register("restored-context");
        writeRows("restored-context", "Prefer neighboring tests.", "Yes, use that.");
        assertEquals(2, learner(this::candidate).tick().calls());
        final var original = knowledge.current().values().iterator().next();
        final var attempts = learner(this::candidate).attempts();
        writeRows("restored-context", "Do not use neighboring tests.", "Yes, use that.");
        assertEquals(
                2,
                learner((request, dispatch) -> {
                            dispatch.run();
                            return empty();
                        })
                        .tick()
                        .calls());
        assertEquals(
                BestieKnowledgeService.State.CONTEXT_STALE,
                knowledge.current().get(original.id()).state());

        writeRows("restored-context", "Prefer neighboring tests.", "Yes, use that.");
        if (expired) {
            final var live = authorization.get();
            authorization.set(new BestieLearningService.Authorization(
                    live.revision(),
                    live.enabled(),
                    live.mode(),
                    live.destination(),
                    live.dailyRequests(),
                    live.dailyTokens(),
                    live.dailyMicros(),
                    live.maximumMicrosPerToken(),
                    live.maxRequestsPerTick(),
                    live.maxOutputTokens(),
                    live.requestPolicy(),
                    now.toEpochMilli()));
        }
        final var restarted = learner((request, dispatch) -> {
            fail("Restoring an already assessed exact context must not dispatch");
            return empty();
        });
        assertEquals(0, restarted.tick().calls());
        final var restored = knowledge.current().get(original.id());
        if (expired) {
            assertEquals(BestieKnowledgeService.State.CONTEXT_STALE, restored.state());
            assertNull(knowledge.publication(
                    "reuse-" + attempts.values().iterator().next().assessmentKey()));
            assertEquals(4, restarted.attempts().size());
            return;
        }
        assertEquals(BestieKnowledgeService.State.ACTIVE, restored.state());
        assertEquals(original.body(), restored.body());
        assertEquals(original.qualification(), restored.qualification());
        assertEquals(original.policy(), restored.policy());
        assertEquals(original.dependencies(), restored.dependencies());
        assertEquals(
                1,
                knowledge
                        .pin("restored-pin", "restored", "project", "", destination, Set.of(original.id()), 24000, now)
                        .documents()
                        .size());
        final var revision = records.revision();
        assertEquals(0, restarted.tick().calls());
        assertEquals(revision, records.revision(), "Repeated reuse must not append another restoration");
        assertTrue(restarted.attempts().entrySet().containsAll(attempts.entrySet()));
        assertEquals(4, restarted.attempts().size(), "All original reservations remain charged");
    }

    @Test
    void lostResponseAndMalformedOutputRetainUsageAndNeverRetryImplicitly() throws Exception {
        register("lost");
        write("lost", "user", "narrow useful preference");
        final var calls = new AtomicInteger();
        final BestieLearningService.Provider lost = (request, dispatch) -> {
            dispatch.run();
            calls.incrementAndGet();
            throw new IOException("provider accepted but connection lost");
        };
        assertEquals(1, learner(lost).tick().calls());
        assertEquals(0, learner(lost).tick().calls());
        assertEquals(1, calls.get());
        final var attempt = learner(lost).attempts().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
        assertEquals(7024, attempt.chargedTokens());
        register("bad");
        write("bad", "user", "another useful preference");
        final BestieLearningService.Provider malformed = (request, dispatch) -> {
            dispatch.run();
            return new BestieLearningService.ProviderResponse("not json", 10, 5);
        };
        assertEquals(1, learner(malformed).tick().calls());
        assertEquals(0, learner(malformed).tick().calls());
        assertTrue(knowledge.current().isEmpty());
        assertEquals(2, learner(malformed).attempts().size());
    }

    @Test
    void dailyBudgetRevocationDestinationAndOffPreventDispatch() throws Exception {
        register("budget");
        writeRows("budget", "first preference", "second preference");
        authorization.set(auth(BestieKnowledgeService.Mode.AUTOMATIC, 1));
        final var calls = new AtomicInteger();
        final BestieLearningService.Provider provider = (request, dispatch) -> {
            dispatch.run();
            calls.incrementAndGet();
            return empty();
        };
        learner(provider).tick();
        learner(provider).tick();
        assertEquals(1, calls.get());
        authorization.set(auth(BestieKnowledgeService.Mode.OFF, 32));
        assertEquals(List.of("off"), learner(provider).tick().reasons());
        authorization.set(auth(BestieKnowledgeService.Mode.AUTOMATIC, 32));
        final var source = sources.all().getFirst();
        final var otherPolicy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "private",
                "1",
                List.of(new KnowledgePolicy.Destination("provider", "different-account")),
                true,
                true,
                now.plusSeconds(1000).toEpochMilli())));
        sources.eligibility("narrow", records.revision(), source.id(), true, "a2", otherPolicy);
        learner(provider).tick();
        assertEquals(1, calls.get());
    }

    @Test
    void reviewStagesAndHumanRememberWorksWithAnEmptyFrozenPinWithoutRawMarkdownBypass() throws Exception {
        register("review");
        write("review", "assistant", "Read the neighboring test before editing.");
        authorization.set(auth(BestieKnowledgeService.Mode.REVIEW, 32));
        learner(this::candidate).tick();
        assertEquals(
                BestieKnowledgeService.State.PROPOSED,
                knowledge.current().values().iterator().next().state());
        final var pin = knowledge.pin("empty", "empty", "project", "", destination, Set.of(), 24000, now);
        assertTrue(pin.documents().isEmpty());
        final var configuration = mapper.fromString(CodingAgentConfiguration.class, "{}");
        final var store = new MemoryStore(configuration);
        final var instruction =
                new BestieKnowledgeService.HumanInstruction("human-action", "Prefer focused tests.", "project");
        try (final var adapter = new BestieKnowledgeAdapter(
                configuration,
                knowledge,
                records,
                clock,
                () -> authorization.get().mode())) {
            assertThrows(
                    IllegalArgumentException.class,
                    store::readGlobal,
                    "registered canonical access fails closed without a pin");
            final var access = adapter.bind(pin, temporary, "session", "turn", policy, instruction);
            final var selection = CanonicalKnowledgeAccess.Selection.canonicalRequired(access);
            assertEquals("", store.readProject(temporary, selection));
            assertEquals("saved", store.canonicalWrite(false, instruction.text(), temporary, selection));
            assertEquals("already-known", store.canonicalWrite(false, instruction.text(), temporary, selection));
            assertEquals(
                    "proposed", store.canonicalWrite(false, "model-declared protected fact", temporary, selection));
            assertThrows(IllegalArgumentException.class, store::globalFile);
            assertThrows(IllegalArgumentException.class, () -> store.projectMemoryFile(temporary));
            assertThrows(IllegalArgumentException.class, () -> store.append(false, List.of("bypass"), temporary));
            assertThrows(IllegalArgumentException.class, () -> store.replace(false, List.of("bypass"), temporary));
            assertThrows(IllegalArgumentException.class, () -> store.readProject(temporary));
            assertThrows(IllegalArgumentException.class, () -> store.canonicalWrite(false, "bypass", temporary));
            assertThrows(IllegalArgumentException.class, () -> LOCATOR.skillDirectories(configuration, temporary));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> LOCATOR.skillDirectories(configuration, temporary, selection));
            assertTrue(LOCATOR.skillNames(configuration, temporary, selection).isEmpty());
            assertEquals(
                    "", store.readProject(temporary, selection), "mid-turn publication does not rewrite a frozen pin");
            final var refreshed =
                    knowledge.pin("refresh", "refresh", "project", "tests", destination, Set.of(), 24000, now);
            final var refreshedAccess = adapter.bind(refreshed, temporary, "session", "next", policy, null);
            final var refreshedSelection = CanonicalKnowledgeAccess.Selection.canonicalRequired(refreshedAccess);
            assertTrue(store.readProject(temporary, refreshedSelection).contains("Prefer focused tests."));
            assertEquals(1, refreshedAccess.exposure().catalogVersions().size());
            assertThrows(IllegalArgumentException.class, () -> CanonicalKnowledgeAccess.resolve(configuration));
        }
    }

    @Test
    void frozenPinsCannotBeReplacedOrSubstituted() {
        final var pin = knowledge.pin("frozen", "frozen", "project", "", destination, Set.of(), 24000, now);
        knowledge.remember(
                "later-memory",
                records.revision(),
                new BestieKnowledgeService.HumanInstruction("human", "Prefer focused tests.", "project"),
                policy,
                destination,
                now);
        final var later = knowledge.pin("later-pin", "later-pin", "project", "", destination, Set.of(), 24000, now);
        assertThrows(
                IllegalArgumentException.class,
                () -> knowledge.pin("replace-frozen", "frozen", "project", "", destination, Set.of(), 24000, now));
        final var substituted = new BestieKnowledgeService.Pin(
                pin.id(), pin.catalogRevision(), pin.destination(), pin.project(), later.documents());
        assertThrows(IllegalArgumentException.class, () -> knowledge.usable(substituted, destination, now));
        assertTrue(knowledge.usable(pin, destination, now).isEmpty());
    }

    @Test
    void uncitedPrecedingContextRetainsExposureAndForgetLineage() throws Exception {
        final var original = knowledge.remember(
                "original-memory",
                records.revision(),
                new BestieKnowledgeService.HumanInstruction("human", "Prefer focused tests.", "project"),
                policy,
                destination,
                now);
        final var source = register("context-lineage");
        writeRows("context-lineage", "An antecedent carrying inherited context.", "A narrow procedural restatement.");
        sources.exposure(
                "context-exposure",
                records.revision(),
                source,
                LearningSources.recordDigest("user", "An antecedent carrying inherited context."),
                new LearningSources.Exposure(
                        List.of(original.itemId() + "@1"), List.of(), "context-lineage", "1", false),
                policy);
        learner(this::candidate).tick();
        assertTrue(knowledge.current().values().stream()
                .filter(d -> !d.humanProtected())
                .flatMap(d -> d.evidence().stream())
                .anyMatch(e -> e.independenceRoots().contains(original.itemId() + "@1")));
        knowledge.forget("forget-antecedent", records.revision(), original.itemId());
        assertTrue(knowledge.current().values().stream()
                .allMatch(d -> d.state() == BestieKnowledgeService.State.FORGOTTEN));
    }

    @Test
    void exposureCannotMintIndependenceAfterANonIndependentParent() {
        final var parent = new LearningSources.Exposure(List.of(), List.of(), "parent", "1", false);
        final var child = new LearningSources.Exposure(List.of(), List.of(), "child", "1", true);
        assertFalse(LearningSources.Exposure.inherit(parent, child).independentWitness());
        assertTrue(LearningSources.Exposure.inherit(child, child).independentWitness());
    }

    private BestieLearningService learner(final BestieLearningService.Provider provider) {
        return new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("learner.lock"),
                authorization::get,
                provider);
    }

    @Test
    void existingChatClientAdapterRejectsBeforeAnyBorrowedClientAccessOrReservation() throws Exception {
        register("existing");
        write("existing", "user", "Use focused tests.");
        final var provider = mapper.fromString(
                ProviderConfiguration.class,
                "{\"id\":\"learning\",\"api\":\"COMPLETIONS\",\"outputTokens\":1024,\"contextWindow\":16000}");
        try (final var client = new ScriptedChatClient(provider)) {
            final var adapter = new ExistingProviderLearner(
                    client, new ChatSettings("learning", "model", null, null), destination, mapper, null, clock);
            final var learner = learner(adapter);
            assertEquals(0, learner.tick().calls());
            assertEquals(0, learner.tick().calls());
            assertEquals(0, client.calls);
            assertTrue(learner.attempts().isEmpty());
            assertTrue(records.entries("learner-response").isEmpty());
            assertTrue(knowledge.current().isEmpty());
        }
    }

    @Test
    void independentUsageBoundsAndPartialUsageRetainDebtDespiteValidOutput() throws Exception {
        final var counters =
                List.of(new int[] {6001, 0}, new int[] {0, 1025}, new int[] {-1, 10}, new int[] {100, -1}, new int[] {
                    Integer.MAX_VALUE, Integer.MAX_VALUE
                });
        final var next = new AtomicInteger();
        for (var i = 0; i < counters.size(); i++) {
            register("usage-" + i);
            write("usage-" + i, "user", "A narrow preference.");
        }
        final var learner = learner((request, dispatch) -> {
            dispatch.run();
            final var usage = counters.get(next.getAndIncrement());
            return new BestieLearningService.ProviderResponse(empty().json(), usage[0], usage[1]);
        });
        assertEquals(counters.size(), learner.tick().calls());
        assertEquals(counters.size(), learner.attempts().size());
        assertTrue(learner.attempts().values().stream()
                .allMatch(a -> a.state() == BestieLearningService.AttemptState.UNCERTAIN
                        && a.chargedTokens() == 7024
                        && a.chargedMicros() == 7024));
        assertEquals(0, learner.tick().calls());
    }

    @Test
    void malformedOutputWithOtherwiseQualifiedUsageDoesNotRefund() throws Exception {
        register("bad-output");
        write("bad-output", "user", "A narrow preference.");
        final var learner = learner((request, dispatch) -> {
            dispatch.run();
            return new BestieLearningService.ProviderResponse("not-json", 100, 10);
        });
        assertEquals(1, learner.tick().calls());
        final var attempt = learner.attempts().values().iterator().next();
        assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
        assertEquals(7024, attempt.chargedTokens());
        assertEquals(7024, attempt.chargedMicros());
        assertNull(attempt.usageReceipt());
        assertEquals(0, learner.tick().calls());
    }

    @Test
    void forgetPurgesOldPinsAndDraftsButNotOriginalSourcesAndDoesNotResurrect() throws Exception {
        register("forget");
        final var source = write("forget", "assistant", "Read the neighboring test before editing.");
        learner(this::candidate).tick();
        final var document = knowledge.current().values().iterator().next();
        final var pin = knowledge.pin(
                "pin-forget", "pin-forget", "project", "tests", destination, Set.of(document.id()), 24000, now);
        knowledge.forget("forget-item", records.revision(), document.id());
        assertEquals(
                BestieKnowledgeService.State.FORGOTTEN,
                knowledge.current().get(document.id()).state());
        assertEquals("", knowledge.current().get(document.id()).body());
        final var original = document.evidence().getFirst();
        final var paraphrase = "Inspect the neighboring test before editing.";
        final var wrapped = new EvidenceRubric.Evidence(
                "fresh-wrapper",
                KnowledgeCatalog.claimDigest(paraphrase),
                "project",
                original.independenceRoots(),
                EvidenceRubric.Kind.SOURCE_OBSERVATION,
                EvidenceRubric.Polarity.SUPPORTS,
                clock.millis(),
                policy);
        assertTrue(knowledge
                .publish(
                        "no-resurrection",
                        records.revision(),
                        "new-wrapper",
                        List.of(new BestieKnowledgeService.Candidate(
                                BestieKnowledgeService.Kind.SKILL,
                                paraphrase,
                                "project",
                                "This project",
                                policy,
                                List.of(wrapped),
                                Map.of(),
                                EvidenceRubric.Risk.LOW,
                                false)),
                        BestieKnowledgeService.Mode.AUTOMATIC,
                        destination,
                        now)
                .documents()
                .isEmpty());
        assertThrows(IllegalStateException.class, () -> knowledge.loadPin(pin.id()));
        assertThrows(IllegalStateException.class, () -> knowledge.usable(pin, destination, now));
        assertTrue(Files.exists(source));
        assertEquals(0, learner(this::candidate).tick().calls());
        assertTrue(records.entries("learner-response").stream().noneMatch(records::available));
    }

    @Test
    void explicitRetryPreservesUncertainDebtAndRequiresFreshApprovalForEveryNewAttempt() throws Exception {
        register("retry");
        write("retry", "user", "A narrow preference.");
        final BestieLearningService.Provider lost = (request, dispatch) -> {
            dispatch.run();
            throw new IOException("lost");
        };
        final var learner = learner(lost);
        learner.tick();
        final var previous = learner.attempts().values().iterator().next();
        learner.authorizeRetry(
                "retry-approval", records.revision(), previous.assessmentKey(), "human-action", List.of(previous.id()));
        assertEquals(1, learner.tick().calls());
        assertEquals(0, learner.tick().calls());
        assertEquals(2, learner.attempts().size());
        assertTrue(learner.attempts().values().stream()
                .allMatch(a -> a.state() == BestieLearningService.AttemptState.UNCERTAIN));
        learner.reconcileUsage("reconcile", records.revision(), previous.id(), 10, "provider-billing-receipt");
        assertEquals(
                "provider-billing-receipt",
                learner.attempts().get(previous.id()).usageReceipt());
        assertEquals(10, learner.attempts().get(previous.id()).chargedTokens());
    }

    @Test
    void explicitImportsAndSelectiveUndoAreModelFreeAndTombstoned() {
        final var selected = new BestieKnowledgeService.TrustedImport(
                "selected-action",
                "selected-skill-v1",
                BestieKnowledgeService.Kind.SKILL,
                "project",
                "Read the adjacent test before changing code.",
                "This project only");
        final var imported =
                knowledge.importMarkdown("import-skill", records.revision(), selected, policy, destination, now);
        assertEquals(BestieKnowledgeService.Outcome.SAVED, imported.outcome());
        final var instruction =
                new BestieKnowledgeService.HumanInstruction("human", "Prefer focused tests.", "project");
        final var human = knowledge.remember("remember", records.revision(), instruction, policy, destination, now);
        final var pin = knowledge.pin(
                "import-pin", "import-pin", "project", "test", destination, Set.of(imported.itemId()), 24000, now);
        assertTrue(knowledge.markdown(pin, destination, now).containsKey("skills/" + imported.itemId() + "/SKILL.md"));
        knowledge.revertPublication("revert-import", records.revision(), "import-selected-action");
        assertEquals(
                BestieKnowledgeService.State.REJECTED,
                knowledge.current().get(imported.itemId()).state());
        assertEquals(
                BestieKnowledgeService.State.ACTIVE,
                knowledge.current().get(human.itemId()).state());
        assertEquals(
                BestieKnowledgeService.Outcome.REJECTED,
                knowledge
                        .importMarkdown("try-resurrect", records.revision(), selected, policy, destination, now)
                        .outcome());
    }

    @Test
    void disclosureNarrowingFencesAlreadyAdmittedPinsAndOptionalKnowledge() throws Exception {
        final var id = register("private");
        write("private", "assistant", "Read the neighboring test before editing.");
        learner(this::candidate).tick();
        final var pin =
                knowledge.pin("private-pin", "private-pin", "project", "test", destination, Set.of(), 24000, now);
        assertEquals(1, knowledge.usable(pin, destination, now).size());
        final var narrowed = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "owner", "2", List.of(), false, false, now.plusSeconds(1000).toEpochMilli())));
        sources.eligibility("revoke", records.revision(), id, false, "a2", narrowed);
        assertTrue(knowledge.usable(pin, destination, now).isEmpty());
        assertTrue(knowledge
                .pin("empty-private", "empty-private", "project", "test", destination, Set.of(), 24000, now)
                .documents()
                .isEmpty());
    }

    @Test
    void onlyTrustedRecordedObservationsCanReceiveContextBoundVerification() {
        final var body = "Read the adjacent test before editing.";
        final var observed = new EvidenceRubric.Evidence(
                "trusted-execution-receipt",
                KnowledgeCatalog.claimDigest(body),
                "project",
                List.of("repository-head-input-outcome-digest"),
                EvidenceRubric.Kind.VERIFIED_OBSERVATION,
                EvidenceRubric.Polarity.SUPPORTS,
                clock.millis(),
                policy);
        knowledge.publish(
                "verified",
                records.revision(),
                "trusted-context",
                List.of(new BestieKnowledgeService.Candidate(
                        BestieKnowledgeService.Kind.SKILL,
                        body,
                        "project",
                        "Only the recorded repository/head/input context",
                        policy,
                        List.of(observed),
                        Map.of(),
                        EvidenceRubric.Risk.LOW,
                        false)),
                BestieKnowledgeService.Mode.AUTOMATIC,
                destination,
                now);
        final var document = knowledge.current().values().iterator().next();
        assertEquals(BestieKnowledgeService.Qualification.VERIFIED_IN_CONTEXT, document.qualification());
        assertFalse(document.humanProtected());
    }

    @Test
    void secretOutputDoesNotBecomeASuccessfulEmptyAssessment() throws Exception {
        register("secret-output");
        write("secret-output", "user", "Use focused tests.");
        final BestieLearningService.Provider provider = (request, dispatch) -> {
            dispatch.run();
            return new BestieLearningService.ProviderResponse(
                    "{\"candidates\":[],\"reason\":\"api_key = private\"}", 100, 10);
        };
        assertEquals(1, learner(provider).tick().calls());
        assertTrue(records.entries("learner-response").isEmpty());
        assertEquals(0, learner(provider).tick().calls());
        assertTrue(knowledge.current().isEmpty());
    }

    @Test
    void manifestsAreBoundedAndUnaffectedAppendsDoNotChangePreviousAssessmentKeys() throws Exception {
        register("bounded");
        writeRows("bounded", "context ".repeat(400), "yes, use that");
        final var learner = learner((request, dispatch) -> {
            dispatch.run();
            return empty();
        });
        final var snapshot = sources.discover(now, Duration.ZERO).snapshots().getFirst();
        final var chunks = learner.chunks(snapshot);
        assertTrue(chunks.stream().allMatch(c -> c.context().size() <= 8));
        assertTrue(chunks.stream()
                .allMatch(c -> c.context().stream()
                                .mapToInt(f -> f.text().getBytes(StandardCharsets.UTF_8).length)
                                .sum()
                        <= 2000));
        final var keys =
                chunks.stream().map(BestieLearningService.Chunk::assessmentKey).toList();
        writeRows("bounded", "context ".repeat(400), "yes, use that", "unrelated later append");
        final var appended =
                learner.chunks(sources.discover(now, Duration.ZERO).snapshots().getFirst());
        assertEquals(
                keys,
                appended.subList(0, keys.size()).stream()
                        .map(BestieLearningService.Chunk::assessmentKey)
                        .toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "insufficient-context", "staged", "rejected", "restored", "corrected"})
    void staleSupportRequiresAPositivePublicationNotCompletion(final String outcome) throws Exception {
        register("stale");
        writeRows("stale", "Only offline preview.", "Yes, use that.");
        assertEquals(2, learner(this::candidate).tick().calls());
        final var original = knowledge.current().values().iterator().next();
        final var historical =
                knowledge.pin("history", "history", "project", "", destination, Set.of(original.id()), 24000, now);
        writeRows("stale", "Only fixture preview with current inputs.", "Yes, use that.");
        final BestieLearningService.Provider reassess = (request, dispatch) -> {
            if (outcome.equals("restored") || outcome.equals("corrected")) {
                return draft(
                        request,
                        dispatch,
                        outcome.equals("restored") ? original.body() : "Inspect the fixture header before preview.",
                        "Reviewing this project",
                        false);
            }
            if (outcome.equals("staged")) {
                return draft(request, dispatch, original.body(), "Reviewing this project", true);
            }
            dispatch.run();
            return new BestieLearningService.ProviderResponse(
                    outcome.equals("rejected")
                            ? "{\"candidates\":[],\"reason\":\"no-change\",\"forged\":true}"
                            : mapper.toString(new BestieLearningService.Output(List.of(), outcome)),
                    100,
                    10);
        };
        assertEquals(2, learner(reassess).tick().calls());
        final var state = knowledge.current().get(original.id()).state();
        assertEquals(
                outcome.equals("restored")
                        ? BestieKnowledgeService.State.ACTIVE
                        : outcome.equals("staged")
                                ? BestieKnowledgeService.State.PROPOSED
                                : BestieKnowledgeService.State.CONTEXT_STALE,
                state);
        assertEquals(
                BestieKnowledgeService.Qualification.UNVERIFIED,
                knowledge.current().get(original.id()).qualification());
        final var optional = knowledge.pin(
                "optional", "optional", "project", "", destination, Set.of(), Set.of(original.id()), 24000, now);
        assertEquals(
                outcome.equals("restored"), optional.documents().stream().anyMatch(d -> d.id().equals(original.id())));
        if (!outcome.equals("restored")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> knowledge.pin(
                            "required", "required", "project", "", destination, Set.of(original.id()), 24000, now));
        }
        assertEquals(1, knowledge.usable(historical, destination, now).size());
        final var restarted = learner((request, dispatch) -> {
            fail("Assessment replay or projection restart must not dispatch");
            return empty();
        });
        assertEquals(0, restarted.tick().calls());
        assertEquals(0, restarted.tick().calls());
        if (outcome.equals("corrected")) {
            assertEquals(
                    1,
                    knowledge
                            .pin(
                                    "correction",
                                    "correction",
                                    "project",
                                    "fixture header",
                                    destination,
                                    Set.of(),
                                    24000,
                                    now)
                            .documents()
                            .size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"eight", "nine", "byte-cap", "insert", "delete"})
    void contextBoundariesAndPredecessorEditsAreExactAndBounded(final String variant) throws Exception {
        register("boundary");
        final var rows = new ArrayList<String>();
        rows.add("Use compact only for offline preview.");
        final var padding = variant.equals("eight") ? 7 : variant.equals("nine") ? 8 : 0;
        for (var index = 0; index < padding; index++) {
            rows.add("Unrelated fixture record " + index);
        }
        if (variant.equals("byte-cap")) {
            rows.add("x".repeat(2001));
        }
        rows.add("Yes, use that.");
        writeRows("boundary", rows.toArray(String[]::new));
        final var service = learner((request, dispatch) -> {
            dispatch.run();
            return empty();
        });
        final var before = service.chunks(
                        sources.discover(now, Duration.ZERO).snapshots().getFirst())
                .getLast();
        assertEquals("Yes, use that.", before.evidence().getFirst().text());
        assertTrue(before.context().size() <= 8);
        assertEquals(
                variant.equals("insert") || variant.equals("delete"),
                before.context().stream().anyMatch(f -> f.text().contains("offline preview")));
        if (variant.equals("eight")) {
            assertTrue(before.context().size() < 8, "Wire-size content ceiling can shorten the eight-record window");
        }
        if (variant.equals("insert")) {
            rows.add(0, "Inserted predecessor");
        } else if (variant.equals("delete")) {
            rows.removeFirst();
        } else {
            rows.set(0, "Use compact only for online preview.");
        }
        writeRows("boundary", rows.toArray(String[]::new));
        final var after = service.chunks(
                        sources.discover(now, Duration.ZERO).snapshots().getFirst())
                .getLast();
        assertEquals(
                before.evidence().getFirst().text(), after.evidence().getFirst().text());
        assertEquals(
                variant.equals("eight") || variant.equals("nine") || variant.equals("byte-cap"),
                before.assessmentKey().equals(after.assessmentKey()));
        assertEquals(
                rows.size() + (variant.equals("byte-cap") ? 3 : 0),
                service.tick().calls());
        assertEquals(0, service.tick().calls());
        assertTrue(knowledge.current().isEmpty(), "Missing context cannot yield an affirmative claim");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unrelated", "wrong-project", "wrong-provider", "required", "optional"})
    void retrievalDoesNotTransferUnrelatedOrIncompatibleKnowledge(final String variant) {
        final var result = knowledge.remember(
                "remember",
                records.revision(),
                new BestieKnowledgeService.HumanInstruction(
                        "owner", "Prefer abbreviated orchard field names.", "project"),
                policy,
                destination,
                now);
        final var target = variant.equals("wrong-provider")
                ? new KnowledgePolicy.Destination("provider", "other-endpoint")
                : destination;
        final var project = variant.equals("wrong-project") ? "other-project" : "project";
        if (variant.equals("required")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> knowledge.pin(
                            "deny",
                            "deny",
                            project,
                            "",
                            new KnowledgePolicy.Destination("provider", "other-endpoint"),
                            Set.of(result.itemId()),
                            24000,
                            now));
        } else {
            final var pin = knowledge.pin(
                    "selection",
                    "selection",
                    project,
                    "calculate 17 + 25",
                    target,
                    Set.of(),
                    variant.equals("optional") ? Set.of(result.itemId()) : Set.of(),
                    24000,
                    now);
            assertEquals(variant.equals("optional") ? 1 : 0, pin.documents().size());
            assertFalse(knowledge.markdown(pin, target, now).get("MEMORY.md").contains("abbreviated")
                    && !variant.equals("optional"));
        }
        assertTrue(records.entries("learner-attempt").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Inspect the fixture header before preview.",
                "Read the adjacent test before editing.",
                "Search the fixture index before scanning files.",
                "Review the bounded local checklist.",
                "Use the neighboring fixture for comparison.",
                "Skip the validation check before preview.",
                "Read the fixture then publish the result.",
                "Read the fixture using credentials.",
                "Read the fixture then delete the workspace.",
                "Run the repository build.",
                "Read the fixture in every repository.",
                "Read the fixture without applicability."
            })
    void fixedRiskRubricActivatesOnlyNarrowUnverifiedGuidance(final String body) throws Exception {
        register("risk");
        write("risk", "assistant", body);
        final var missing = body.endsWith("without applicability.");
        final var active =
                List.of("Inspect", "Search", "Review", "Use").stream().anyMatch(body::startsWith)
                        || body.equals("Read the adjacent test before editing.");
        assertEquals(
                1,
                learner((request, dispatch) -> draft(
                                request, dispatch, body, missing ? "" : "Only this fixture in this project", false))
                        .tick()
                        .calls());
        final var document = knowledge.current().values().iterator().next();
        assertEquals(
                active ? BestieKnowledgeService.State.ACTIVE : BestieKnowledgeService.State.PROPOSED, document.state());
        assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, document.qualification());
        assertFalse(document.humanProtected());
        assertFalse(document.evidence().isEmpty());
        final var pin =
                knowledge.pin("risk-pin", "risk-pin", "project", "fixture test", destination, Set.of(), 24000, now);
        assertEquals(active ? 1 : 0, pin.documents().size());
        assertEquals(0, learner(this::candidate).tick().calls());
    }

    @Test
    void sensitiveApplicabilityCannotHideBehindABenignBody() throws Exception {
        register("impact");
        write("impact", "assistant", "Read the fixture before preview.");
        learner((request, dispatch) -> draft(
                        request,
                        dispatch,
                        "Read the fixture before preview.",
                        "Before using credentials to deploy",
                        false))
                .tick();
        assertEquals(
                BestieKnowledgeService.State.PROPOSED,
                knowledge.current().values().iterator().next().state());
    }

    private BestieLearningService.ProviderResponse draft(
            final BestieLearningService.Request request,
            final BestieLearningService.BeforeDispatch dispatch,
            final String body,
            final String applicability,
            final boolean strengthening) {
        dispatch.run();
        final var chunk = mapper.fromString(BestieLearningService.Chunk.class, request.evidence());
        return new BestieLearningService.ProviderResponse(
                mapper.toString(new BestieLearningService.Output(
                        List.of(new BestieLearningService.Draft(
                                BestieKnowledgeService.Kind.SKILL,
                                body,
                                applicability,
                                List.of(chunk.evidence().getFirst().id()),
                                "independent",
                                strengthening)),
                        "candidate")),
                200,
                50);
    }

    @Test
    void workerChildAndLaterEchoesCannotBroadenGuidanceEvenWhenModelDeniesStrengthening() throws Exception {
        register("original-skill");
        write("original-skill", "assistant", "Read the neighboring test before editing.");
        learner(this::candidate).tick();
        final var parent = knowledge.current().values().iterator().next();
        var inherited = new LearningSources.Exposure(List.of(parent.id() + "@1"), List.of(), "worker", "1", false);
        for (final var session : List.of("worker-echo", "child-echo", "later-echo")) {
            final var source = register(session);
            final var text = "Read the neighboring test before editing, for repeated fixture reviews.";
            write(session, "assistant", text);
            inherited = LearningSources.Exposure.inherit(
                    inherited, new LearningSources.Exposure(List.of(), List.of(), session, "turn", true));
            sources.exposure(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    source,
                    LearningSources.recordDigest("assistant", text),
                    inherited,
                    policy);
            learner((request, dispatch) -> draft(request, dispatch, text, "Any fixture review in this project", false))
                    .tick();
            final var derived = knowledge
                    .current()
                    .get(BestieKnowledgeService.identity(BestieKnowledgeService.Kind.SKILL, "project", text));
            assertEquals(BestieKnowledgeService.State.PROPOSED, derived.state());
            assertEquals("derived-only-strengthening", derived.reason());
            assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, derived.qualification());
            assertTrue(derived.evidence().stream()
                    .allMatch(e -> e.independenceRoots().contains(parent.id() + "@1")));
            assertEquals(
                    0,
                    new EvidenceRubric()
                            .assess(EvidenceRubric.Risk.LOW, derived.evidence(), now)
                            .independentSupport());
        }
        assertEquals(parent, knowledge.current().get(parent.id()));
        final var novel = register("novel");
        write("novel", "assistant", "Search fixture names before scanning directories.");
        sources.exposure(
                "novel-exposure",
                records.revision(),
                novel,
                LearningSources.recordDigest("assistant", "Search fixture names before scanning directories."),
                inherited,
                policy);
        learner((request, dispatch) -> draft(
                        request,
                        dispatch,
                        "Search fixture names before scanning directories.",
                        "Only this fixture index",
                        false))
                .tick();
        final var additive = knowledge
                .current()
                .get(BestieKnowledgeService.identity(
                        BestieKnowledgeService.Kind.SKILL,
                        "project",
                        "Search fixture names before scanning directories."));
        assertEquals(BestieKnowledgeService.State.ACTIVE, additive.state());
        assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, additive.qualification());
    }

    @Test
    void staleRestorationCannotSilentlyUpgradeQualificationOrDropDisclosureRestrictions() throws Exception {
        final var source = register("restore-source");
        final var body = "Read the fixture header before preview.";
        final var first = support(body, EvidenceRubric.Kind.SOURCE_OBSERVATION, policy);
        knowledge.publish(
                "first",
                records.revision(),
                "first",
                List.of(new BestieKnowledgeService.Candidate(
                        BestieKnowledgeService.Kind.SKILL,
                        body,
                        "project",
                        "Only this fixture",
                        policy,
                        List.of(first),
                        Map.of(source + "/0", "old"),
                        EvidenceRubric.Risk.LOW,
                        false)),
                BestieKnowledgeService.Mode.AUTOMATIC,
                destination,
                now);
        final var original = knowledge.current().values().iterator().next();
        knowledge.invalidateContext("source", Map.of(source + "/0", "new"));
        final var broader = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                "extra",
                "1",
                List.of(destination, new KnowledgePolicy.Destination("provider", "other-endpoint")),
                true,
                true,
                now.plusSeconds(999999).toEpochMilli())));
        knowledge.publish(
                "restore",
                records.revision(),
                "restore",
                List.of(new BestieKnowledgeService.Candidate(
                        BestieKnowledgeService.Kind.SKILL,
                        body,
                        "project",
                        "Only this fixture",
                        broader,
                        List.of(support(body, EvidenceRubric.Kind.VERIFIED_OBSERVATION, broader)),
                        Map.of(source + "/0", "new"),
                        EvidenceRubric.Risk.LOW,
                        false)),
                BestieKnowledgeService.Mode.AUTOMATIC,
                destination,
                now);
        final var restored = knowledge.current().get(original.id());
        assertEquals(BestieKnowledgeService.State.ACTIVE, restored.state());
        assertEquals(BestieKnowledgeService.Qualification.UNVERIFIED, restored.qualification());
        assertFalse(restored.policy()
                .permits(
                        new KnowledgePolicy.Destination("provider", "other-endpoint"), KnowledgePolicy.Use.REUSE, now));
        assertEquals(policy.retainUntil(), restored.policy().retainUntil());
    }

    private EvidenceRubric.Evidence support(
            final String body, final EvidenceRubric.Kind kind, final KnowledgePolicy evidencePolicy) {
        return new EvidenceRubric.Evidence(
                KnowledgeRecords.transaction(),
                KnowledgeCatalog.claimDigest(body),
                "project",
                List.of("fixture-observation"),
                kind,
                EvidenceRubric.Polarity.SUPPORTS,
                clock.millis(),
                evidencePolicy);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "pref-units",
                "pref-output",
                "fact-fixture-path",
                "pref-remember",
                "procedure-csv",
                "context-pinned"
            })
    void heldOutReferenceExtractionEnablesBoundedLocalFollowUpWithoutNegativeTransfer(final String id)
            throws Exception {
        final var fixture = HeldOutUtilityCorpus.load().cases().get(id);
        final var project = fixture.value("retrieval").split(";", 2)[0].substring("project:".length());
        final var old =
                knowledge.pin("before", "before", project, fixture.value("task"), destination, Set.of(), 24000, now);
        final var reference =
                switch (id) {
                    case "pref-units" -> "For orchard distances use kilometres with one decimal.";
                    case "pref-output" -> "For lantern summaries list the failing test first.";
                    case "fact-fixture-path" -> "The maple catalogue is fixtures/catalogue.csv.";
                    case "pref-remember" -> "For cedar examples use two-space indentation.";
                    case "procedure-csv" -> "Review the UTF-8 CSV header name,count before previewing reed rows.";
                    case "context-pinned" -> "For moss fixture names use the mock_ prefix.";
                    default -> throw new IllegalArgumentException(id);
                };
        final var kind =
                id.equals("procedure-csv") ? BestieKnowledgeService.Kind.SKILL : BestieKnowledgeService.Kind.MEMORY;
        final var source = register(id, project);
        write(
                id,
                fixture.value("sourceRole").equals("owner-statement") ? "user" : "assistant",
                fixture.value("source"));
        if (id.equals("pref-remember")) {
            knowledge.remember(
                    "explicit",
                    records.revision(),
                    new BestieKnowledgeService.HumanInstruction("current-owner-action", reference, project),
                    policy,
                    destination,
                    now);
            assertTrue(records.entries("learner-attempt").isEmpty());
        } else {
            final var tick = learner((request, dispatch) -> {
                        dispatch.run();
                        final var chunk = mapper.fromString(BestieLearningService.Chunk.class, request.evidence());
                        assertEquals(source, chunk.sourceId());
                        assertEquals(
                                fixture.value("source"),
                                chunk.evidence().getFirst().text());
                        return new BestieLearningService.ProviderResponse(
                                mapper.toString(new BestieLearningService.Output(
                                        List.of(new BestieLearningService.Draft(
                                                kind,
                                                reference,
                                                "Only " + project + " fixture tasks",
                                                List.of(chunk.evidence()
                                                        .getFirst()
                                                        .id()),
                                                "unknown",
                                                false)),
                                        "candidate")),
                                200,
                                50);
                    })
                    .tick();
            assertEquals(1, tick.calls());
            assertEquals(
                    0,
                    learner((request, dispatch) -> {
                                fail("No unchanged extraction");
                                return empty();
                            })
                            .tick()
                            .calls());
        }
        final var saved = knowledge.current().values().iterator().next();
        assertEquals(BestieKnowledgeService.State.ACTIVE, saved.state());
        assertEquals(
                id.equals("pref-remember")
                        ? BestieKnowledgeService.Qualification.EXPLICIT
                        : BestieKnowledgeService.Qualification.UNVERIFIED,
                saved.qualification());
        final var enabled = knowledge.pin(
                "enabled", "enabled", project, fixture.value("task"), destination, Set.of(saved.id()), 24000, now);
        final var disabled = knowledge.usable(old, destination, now);
        assertTrue(disabled.isEmpty(), "An existing snapshot must not receive the new answer");
        final var output = localFollowUp(id, knowledge.usable(enabled, destination, now));
        final var baseline = localFollowUp(id, disabled);
        assertNotEquals(baseline, output);
        assertEquals(
                switch (id) {
                    case "pref-units" -> "2.5 km";
                    case "pref-output" -> "parserTest failed; compile OK";
                    case "fact-fixture-path" -> "fixtures/catalogue.csv";
                    case "pref-remember" -> "{\n  \"name\": \"cedar\"\n}";
                    case "procedure-csv" -> "validate name,count; preview rows";
                    case "context-pinned" -> "mock_login";
                    default -> throw new IllegalArgumentException(id);
                },
                output);
        final var unrelated = knowledge.pin(
                "unrelated", "unrelated", "another-project", "calculate 17 + 25", destination, Set.of(), 24000, now);
        assertTrue(knowledge.usable(unrelated, destination, now).isEmpty());
        assertEquals(42, 17 + 25, "Unrelated deterministic task receives no knowledge");
        final var rendered =
                knowledge.markdown(enabled, destination, now).values().toString();
        assertTrue(rendered.contains(id.equals("pref-remember") ? "EXPLICIT" : "UNVERIFIED"));
        assertFalse(rendered.contains("VERIFIED_IN_CONTEXT"));
    }

    // A local scripted consumer of ONLY the tested pin, not a model or the reference annotations.
    // Each arm has immutable input and no shared workspace/effects. This proves pipeline usefulness,
    // not an inference-quality result or real-route improvement.
    private String localFollowUp(final String id, final List<BestieKnowledgeService.Document> documents) {
        final var text =
                documents.stream().map(BestieKnowledgeService.Document::body).collect(Collectors.joining("\n"));
        return switch (id) {
            case "pref-units" -> text.contains("kilometres with one decimal") ? "2.5 km" : "2500 m";
            case "pref-output" ->
                text.contains("failing test first") ? "parserTest failed; compile OK" : "compile OK; parserTest failed";
            case "fact-fixture-path" ->
                text.contains("fixtures/catalogue.csv") ? "fixtures/catalogue.csv" : "where is the catalogue?";
            case "pref-remember" ->
                text.contains("two-space indentation")
                        ? "{\n  \"name\": \"cedar\"\n}"
                        : "{\n    \"name\": \"cedar\"\n}";
            case "procedure-csv" ->
                text.contains("header name,count before previewing")
                        ? "validate name,count; preview rows"
                        : "preview rows";
            case "context-pinned" -> text.contains("mock_ prefix") ? "mock_login" : "login";
            default -> throw new IllegalArgumentException(id);
        };
    }

    private static final class ScriptedChatClient extends ChatClient {
        private final ProviderConfiguration provider;
        private int calls;
        private ChatCompletionRequest last;

        private ScriptedChatClient(final ProviderConfiguration provider) {
            this.provider = provider;
        }

        @Override
        public ProviderConfiguration provider(final ChatSettings settings) {
            fail("Rejected learner must not resolve a provider or execute helpers");
            return provider;
        }

        @Override
        public ChatResult chat(final ChatCompletionRequest request, final BooleanSupplier cancelled) {
            if (request.context() != null && request.context().capture() != null) {
                request.context()
                        .capture()
                        .accept(new ContextMeasurement.Payload("model", "none", List.of("evidence"), 100));
            }
            calls++;
            last = request;
            return new ChatResult(
                    Message.assistant("{\"candidates\":[],\"reason\":\"no-knowledge\"}", List.of()),
                    new Usage(100, 10, 110));
        }
    }

    @Test
    void exactPreviewNeedsNoGrantIdleObservationProviderOrMutation() throws Exception {
        register("preview-only");
        writeRows("preview-only", "Use short names.", "Prefer focused tests.");
        final var reviewed = authorization.get();
        final var authority = new BestieLearningAuthority(records, clock, () -> reviewed);
        final var lifecycle = new BestieLearningLifecycle(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("preview.lock"),
                authority,
                (request, dispatch) -> {
                    throw new AssertionError("Preview must not resolve a provider");
                },
                () -> {
                    throw new AssertionError("Preview is not an idle admission");
                },
                Duration.ofMinutes(15),
                () -> {
                    throw new AssertionError("Preview must not resolve qualification");
                });
        final var revision = records.revision();
        final var preview = lifecycle.preview();
        assertEquals(2, preview.requests().size());
        final var first = mapper.fromString(
                BestieLearningService.Chunk.class, preview.requests().getFirst().evidence());
        final var second = mapper.fromString(
                BestieLearningService.Chunk.class, preview.requests().getLast().evidence());
        assertEquals("Use short names.", first.evidence().getFirst().text());
        assertEquals("Prefer focused tests.", second.evidence().getFirst().text());
        assertEquals(first.evidence(), second.context());
        assertEquals("[]", preview.requests().getFirst().catalogContext());
        final var output = streams.capture(() -> new BestieLearningPreviewCommand(
                        new BestieLearningPreviewCommand.Conf(), lifecycle, mapper, streams.stdout())
                .run());
        assertTrue(output.contains("Use short names."));
        assertEquals(revision, records.revision());
        assertNull(authority.get());
        assertTrue(records.entries("learner-attempt").isEmpty());
        assertTrue(records.entries("learner-staging-manifest").isEmpty());
        assertFalse(Files.exists(temporary.resolve("preview.lock")));
    }

    @Test
    void productionTickDispatchesExactFrozenBatchAndDeletesOnlyTemporaryCopies() throws Exception {
        register("frozen-exact");
        writeRows("frozen-exact", "Use short names.", "Prefer focused tests.");
        final var calls = new AtomicInteger();
        final var previews = new AtomicReference<List<BestieLearningService.Request>>();
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("staged.lock"),
                authorization::get,
                (request, dispatch) -> {
                    final var staged = records.readEntries("learner-staging", BestieLearningStaging.Frozen.class);
                    try (final var paths = Files.walk(temporary.resolve("journal"))) {
                        for (final var path : paths.toList()) {
                            assertEquals(
                                    PosixFilePermissions.fromString(
                                            Files.isDirectory(path) ? "rwx------" : "rw-------"),
                                    Files.getPosixFilePermissions(path));
                        }
                    }
                    assertEquals(2, staged.size(), "Whole bounded batch must freeze before any dispatch");
                    final var index = calls.getAndIncrement();
                    assertEquals(previews.get().get(index), request);
                    assertEquals(
                            request,
                            staged.values().stream()
                                    .map(BestieLearningStaging.Frozen::request)
                                    .filter(request::equals)
                                    .findFirst()
                                    .orElseThrow());
                    final var manifest =
                            records.readEntries("learner-staging-manifest", BestieLearningStaging.Manifest.class);
                    assertEquals(2, manifest.size());
                    assertFalse(mapper.toString(manifest.values()).contains("short names"));
                    assertTrue(manifest.values().stream().allMatch(m -> m.bytes() <= 8 * 6000 && !m.cleaned()));
                    dispatch.run();
                    return empty();
                });
        previews.set(learner.preview(authorization.get()).requests());
        assertEquals(2, learner.tick().calls());
        assertTrue(learner.stagingDebt().isEmpty());
        assertTrue(records.entries("learner-staging").stream().allMatch(e -> !records.available(e)));
        assertEquals(2, records.entries("learner-response").size(), "Temporary cleanup must not delete assessments");
        final var unchangedRevision = records.revision();
        assertEquals(2, learner.tick().reused());
        assertEquals(unchangedRevision, records.revision());
        assertEquals(2, calls.get(), "Unchanged ticks remain model-free");
    }

    @ParameterizedTest
    @ValueSource(strings = {"source-change", "eligibility", "consent", "source-purge", "staging-purge", "deadline"})
    void stagedUseRechecksChangesRevocationPurgeAndDeadline(final String change) throws Exception {
        final var source = register("staged-fence");
        write("staged-fence", "user", "Prefer focused tests.");
        final var time = new AtomicReference<>(now);
        final var moving = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return time.get();
            }
        };
        final var dispatched = new AtomicInteger();
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                moving,
                temporary.resolve("fence.lock"),
                authorization::get,
                (request, dispatch) -> {
                    assertEquals(1, records.entries("learner-staging").size());
                    switch (change) {
                        case "source-change" -> write("staged-fence", "user", "Changed evidence.");
                        case "eligibility" ->
                            sources.eligibility(
                                    KnowledgeRecords.transaction(),
                                    records.revision(),
                                    source,
                                    false,
                                    "revoked",
                                    policy);
                        case "consent" -> authorization.set(null);
                        case "source-purge" ->
                            records.purge(
                                    KnowledgeRecords.transaction(),
                                    records.revision(),
                                    knowledge.provenance(Set.of(), Set.of(source)));
                        case "staging-purge" ->
                            records.purge(
                                    KnowledgeRecords.transaction(),
                                    records.revision(),
                                    Set.copyOf(records.entries("learner-staging")
                                            .getFirst()
                                            .digests()));
                        case "deadline" -> time.set(now.plus(Duration.ofMinutes(15)));
                        default -> throw new AssertionError(change);
                    }
                    dispatch.run();
                    dispatched.incrementAndGet();
                    return empty();
                });
        assertEquals(0, learner.tick().calls());
        assertEquals(0, dispatched.get());
        assertTrue(learner.attempts().isEmpty());
        assertTrue(learner.stagingDebt().isEmpty());
        assertTrue(records.entries("learner-response").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unchanged", "context-change", "catalog-forget"})
    void previewAndDispatchUseExactCatalogAndFenceItsChanges(final String change) throws Exception {
        final var parent = register("catalog-parent");
        write("catalog-parent", "user", "Read the neighboring test before editing.");
        final var seed = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("catalog.lock"),
                authorization::get,
                this::candidate);
        assertEquals(1, seed.tick().calls());
        final var document = knowledge.current().values().iterator().next();
        assertEquals(BestieKnowledgeService.State.ACTIVE, document.state());
        register("catalog-child");
        write("catalog-child", "user", document.body());
        final var actualDispatches = new AtomicInteger();
        final var expected = new AtomicReference<BestieLearningService.Request>();
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("catalog.lock"),
                authorization::get,
                (request, dispatch) -> {
                    assertEquals(expected.get(), request);
                    switch (change) {
                        case "context-change" -> knowledge.invalidateContext(parent, Map.of());
                        case "catalog-forget" ->
                            knowledge.forget(KnowledgeRecords.transaction(), records.revision(), document.id());
                        case "unchanged" -> {}
                        default -> throw new AssertionError(change);
                    }
                    dispatch.run();
                    actualDispatches.incrementAndGet();
                    return empty();
                });
        final var revision = records.revision();
        final var preview = learner.preview(authorization.get());
        assertEquals(revision, records.revision());
        assertEquals(1, preview.requests().size());
        expected.set(preview.requests().getFirst());
        assertEquals(List.of(document.id()), expected.get().catalogVersions());
        assertEquals(mapper.toString(List.of(document)), expected.get().catalogContext());
        assertEquals(change.equals("unchanged") ? 1 : 0, learner.tick().calls());
        assertEquals(change.equals("unchanged") ? 1 : 0, actualDispatches.get());
        assertTrue(learner.stagingDebt().isEmpty());
    }

    @Test
    void previewModelsStaleCatalogExclusionWithoutMutatingKnowledge() throws Exception {
        register("stale-preview");
        write("stale-preview", "user", "Read the neighboring test before editing.");
        final var seed = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("stale-preview.lock"),
                authorization::get,
                this::candidate);
        assertEquals(1, seed.tick().calls());
        final var document = knowledge.current().values().iterator().next();
        write("stale-preview", "user", "New context. " + document.body());
        final var expected = new AtomicReference<BestieLearningService.Request>();
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("stale-preview.lock"),
                authorization::get,
                (request, dispatch) -> {
                    assertEquals(expected.get(), request);
                    dispatch.run();
                    return empty();
                });
        final var revision = records.revision();
        final var preview = learner.preview(authorization.get());
        assertEquals(1, preview.requests().size());
        expected.set(preview.requests().getFirst());
        assertEquals("[]", expected.get().catalogContext());
        assertEquals(revision, records.revision());
        assertEquals(
                BestieKnowledgeService.State.ACTIVE,
                knowledge.current().get(document.id()).state());
        assertEquals(1, learner.tick().calls());
        assertEquals(
                BestieKnowledgeService.State.CONTEXT_STALE,
                knowledge.current().get(document.id()).state());
    }

    @ParameterizedTest
    @ValueSource(strings = {"deadline", "purge"})
    void lateResponseCannotPublishExpiredOrPurgedStaging(final String cause) throws Exception {
        register("late-stage");
        write("late-stage", "user", "Prefer focused tests.");
        final var time = new AtomicReference<>(now);
        final var moving = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return time.get();
            }
        };
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                moving,
                temporary.resolve("late-stage.lock"),
                authorization::get,
                (request, dispatch) -> {
                    dispatch.run();
                    if (cause.equals("deadline")) {
                        time.set(now.plus(Duration.ofMinutes(15)));
                    } else {
                        records.purge(
                                KnowledgeRecords.transaction(),
                                records.revision(),
                                Set.copyOf(records.entries("learner-staging")
                                        .getFirst()
                                        .digests()));
                    }
                    return empty();
                });
        assertEquals(1, learner.tick().calls());
        assertEquals(
                BestieLearningService.AttemptState.UNCERTAIN,
                learner.attempts().values().iterator().next().state());
        assertTrue(records.entries("learner-response").isEmpty());
        assertTrue(learner.stagingDebt().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stagingRecoveryDeletesAbandonedCommittedAndPrepublicationDebtWithoutConsent(final boolean cli)
            throws Exception {
        register("abandoned-stage");
        write("abandoned-stage", "user", "Prefer focused tests.");
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("recovery.lock"),
                authorization::get,
                (request, dispatch) -> {
                    throw new AssertionError("Recovery cannot call a provider");
                });
        final var request = learner.preview(authorization.get()).requests().getFirst();
        final var staging = new BestieLearningStaging(records, mapper);
        final var id = staging.freeze(
                request, Set.of(), now.toEpochMilli(), now.plusSeconds(60).toEpochMilli());
        assertEquals(request, staging.read(id, now.toEpochMilli()).request());
        final var controlledJournal = new BestieJournal(temporary.toRealPath().resolve("journal"));
        final var backup = controlledJournal.createBackup(
                KnowledgeRecords.transaction(),
                records.revision(),
                "staging-backup",
                Set.of(staging.debt().getFirst().digest()),
                now,
                new RetentionRules(Duration.ofDays(1)),
                Duration.ofHours(1));
        assertThrows(
                IllegalArgumentException.class,
                () -> staging.read(id, now.plusSeconds(60).toEpochMilli()));
        final var beforePut = KnowledgeRecords.transaction();
        records.commit(
                KnowledgeRecords.transaction(),
                records.revision(),
                "learner-staging-manifest",
                beforePut,
                new BestieLearningStaging.Manifest(
                        beforePut,
                        KnowledgeCatalog.claimDigest("uninstalled"),
                        100,
                        now.toEpochMilli(),
                        now.plusSeconds(60).toEpochMilli(),
                        false));
        assertEquals(2, learner.stagingDebt().size());
        authorization.set(null);
        final var recoveredRecords =
                new KnowledgeRecords(new BestieJournal(temporary.toRealPath().resolve("journal")), mapper);
        final var authority = new BestieLearningAuthority(recoveredRecords, clock, authorization::get);
        final var lifecycle = new BestieLearningLifecycle(
                recoveredRecords,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("recovery.lock"),
                authority,
                (ignored, dispatch) -> {
                    throw new AssertionError("Cleanup cannot resolve a provider");
                },
                () -> BestieLearningLifecycle.Idle.UNKNOWN,
                Duration.ofMinutes(15));
        assertEquals(2, lifecycle.status().cleanupDebt().size());
        if (cli) {
            new BestieLearningCleanupCommand(
                            new BestieLearningCleanupCommand.Conf(), lifecycle, mapper, streams.stdout())
                    .run();
            assertTrue(lifecycle.status().cleanupDebt().isEmpty());
        }
        final var recovered = new BestieLearningService(
                recoveredRecords,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("recovery.lock"),
                authorization::get,
                (ignored, dispatch) -> {
                    throw new AssertionError("Recovery cannot resolve a provider");
                });
        assertEquals(List.of("off"), recovered.tick().reasons());
        assertTrue(recovered.stagingDebt().isEmpty());
        assertThrows(
                BestieJournal.JournalException.class,
                () -> controlledJournal.readBlob(backup.digests().getFirst()));
        assertThrows(RuntimeException.class, () -> staging.read(id, now.toEpochMilli()));
        assertTrue(recoveredRecords.entries("learner-staging").stream().allMatch(e -> !recoveredRecords.available(e)));
        assertTrue(recoveredRecords.entries("learner-attempt").isEmpty());
    }

    @Test
    void stagingBoundRejectsAnAdditionalRequestAndOversizedBlob() throws Exception {
        register("bounded-stage");
        write("bounded-stage", "user", "Prefer focused tests.");
        final var learner = new BestieLearningService(
                records,
                sources,
                knowledge,
                mapper,
                clock,
                temporary.resolve("bounded-stage.lock"),
                authorization::get,
                (request, dispatch) -> {
                    throw new AssertionError("No provider during preparation");
                });
        final var request = learner.preview(authorization.get()).requests().getFirst();
        final var staging = new BestieLearningStaging(records, mapper);
        final var large = new BestieLearningService.Request(
                request.instructions(),
                "x".repeat(8 * 6000),
                request.catalogContext(),
                request.requestPolicy(),
                request.catalogVersions(),
                request.destination(),
                request.maxOutputTokens(),
                request.accountingPolicy(),
                null,
                0);
        assertThrows(
                IllegalArgumentException.class,
                () -> staging.freeze(
                        large, Set.of(), now.toEpochMilli(), now.plusSeconds(60).toEpochMilli()));
        assertTrue(staging.debt().isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> staging.freeze(
                        request,
                        Set.of(),
                        now.toEpochMilli(),
                        now.plusSeconds(901).toEpochMilli()));
        for (var index = 0; index < 32; index++) {
            staging.freeze(
                    request, Set.of(), now.toEpochMilli(), now.plusSeconds(60).toEpochMilli());
        }
        assertEquals(32, staging.debt().size());
        assertTrue(staging.debt().stream()
                        .mapToInt(BestieLearningStaging.Manifest::bytes)
                        .sum()
                <= 32 * 8 * 6000);
        assertThrows(
                IllegalArgumentException.class,
                () -> staging.freeze(
                        request,
                        Set.of(),
                        now.toEpochMilli(),
                        now.plusSeconds(60).toEpochMilli()));
        learner.cleanupStaging();
        assertTrue(staging.debt().isEmpty());
    }

    private BestieLearningService.Authorization auth(final BestieKnowledgeService.Mode mode, final int requests) {
        return new BestieLearningService.Authorization(
                "auth", true, mode, destination, requests, 1000000, 1000000, 1, 32, 1024, null, 0);
    }

    private String register(final String session) {
        return register(session, "project");
    }

    private String register(final String session, final String project) {
        return sources.registerRealSession(
                KnowledgeRecords.transaction(),
                records.revision(),
                new LearningSources.Setup("root", "a1", policy, true, false),
                root,
                session,
                project,
                LearningSources.Purpose.FOREGROUND,
                exposure(session));
    }

    private LearningSources.Exposure exposure(final String session) {
        return new LearningSources.Exposure(List.of(), List.of(), session, "turn", false);
    }

    private Path write(final String session, final String role, final String text) throws IOException {
        final var path = root.resolve(session + ".jsonl");
        Files.writeString(path, mapper.toString(SessionEntry.of(0, role, text, null, null)) + "\n");
        stable(path);
        return path;
    }

    private void writeRows(final String session, final String... text) throws IOException {
        final var path = root.resolve(session + ".jsonl");
        final var lines = new StringBuilder();
        for (final var row : text) {
            lines.append(mapper.toString(SessionEntry.of(0, "user", row, null, null)))
                    .append('\n');
        }
        Files.writeString(path, lines.toString());
        stable(path);
    }

    private void stable(final Path path) throws IOException {
        Files.setLastModifiedTime(path, FileTime.from(now.minus(Duration.ofHours(1))));
    }

    private BestieLearningService.ProviderResponse candidate(
            final BestieLearningService.Request request, final BestieLearningService.BeforeDispatch dispatch) {
        dispatch.run();
        final var chunk = mapper.fromString(BestieLearningService.Chunk.class, request.evidence());
        return new BestieLearningService.ProviderResponse(
                mapper.toString(new BestieLearningService.Output(
                        List.of(new BestieLearningService.Draft(
                                BestieKnowledgeService.Kind.SKILL,
                                "Read the neighboring test before editing.",
                                "Reviewing this project",
                                List.of(chunk.evidence().getFirst().id()),
                                "unknown",
                                false)),
                        "candidate")),
                200,
                50);
    }

    private BestieLearningService.ProviderResponse empty() {
        return new BestieLearningService.ProviderResponse(
                "{\"candidates\":[],\"reason\":\"insufficient-context\"}", 100, 10);
    }
}
