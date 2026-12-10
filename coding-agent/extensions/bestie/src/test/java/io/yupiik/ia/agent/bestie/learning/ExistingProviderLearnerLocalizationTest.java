/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.learning;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieLearningRequestPolicy;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieWorkerSessionFactory;
import io.yupiik.ia.agent.core.configuration.ProviderConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.TaskDispatchBudget;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.llm.client.model.Usage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pure local scripted clients only. No ordinary client construction or transport of any kind. */
class ExistingProviderLearnerLocalizationTest {
    private static final String CANARY = "private-diagnostic-401-unauthorized-timeout";
    private static final String EMPTY = "{\"candidates\":[],\"reason\":\"none\"}";

    @Test
    void fixedStagesReachExistingObservationWithoutRefundOrRetry(@TempDir final Path directory) throws Exception {
        for (final var mode : List.of(
                Mode.CREATE_FAIL,
                Mode.CHAT_FAIL,
                Mode.AFTER_RESERVATION,
                Mode.INVALID_RESPONSE,
                Mode.CLOSE_FAIL,
                Mode.DOUBLE_RESERVE)) {
            try (final var f = new Fixture(privateDirectory(directory), false)) {
                final var script = new Script(f, mode);
                final var learner = f.learner(f.adapter(script));
                final var reserved = mode != Mode.CREATE_FAIL && mode != Mode.CHAT_FAIL;
                final var tick = learner.tick();
                assertEquals(reserved ? 1 : 0, tick.calls());
                assertEquals(List.of(f.sourceId + ":blocked-or-failed"), tick.reasons());
                final var expected =
                        switch (mode) {
                            case CREATE_FAIL -> "BEFORE_TASK_CREATION:UNKNOWN";
                            case CHAT_FAIL -> "CHAT_ENTERED:UNKNOWN";
                            case AFTER_RESERVATION -> "RESERVATION_COMPLETE:TIMEOUT";
                            case INVALID_RESPONSE -> "RESPONSE_VALIDATION:LOCAL_GUARD";
                            case CLOSE_FAIL -> "TASK_CLOSE:UNKNOWN";
                            case DOUBLE_RESERVE -> "RESERVATION_COMPLETE:LOCAL_GUARD";
                            default -> throw new AssertionError("Unexpected mode");
                        };
                assertEquals("unknown", f.item().state());
                assertEquals("extraction-failed:" + expected, f.item().reason());
                assertEquals(reserved ? 1 : 0, script.completedReservations);
                assertEquals(reserved ? 1 : 0, learner.attempts().size());
                if (reserved) {
                    final var attempt = learner.attempts().values().iterator().next();
                    assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
                    assertEquals(6007, attempt.chargedTokens());
                    assertEquals(6007, attempt.chargedMicros());
                    assertNull(attempt.usageReceipt());
                    assertEquals(0, learner.tick().calls(), "A failure never authorizes another attempt");
                    assertEquals(1, script.chatCalls);
                    assertEquals(attempt, learner.attempts().get(attempt.id()), "No refund on later ticks");
                }
                assertTrue(f.records.entries("learner-response").isEmpty());
                assertTrue(f.records.entries("learner-assessed").isEmpty());
                assertTrue(f.knowledge.current().isEmpty());
                assertEquals(mode == Mode.CREATE_FAIL ? 0 : 1, script.taskClosed);
                assertEquals(0, script.borrowedClosed);
                assertFalse(f.support.mapper().toString(f.item()).contains(CANARY));
            }
        }
    }

    @Test
    void responseReturnDeadlineGuardKeepsCountDebt(@TempDir final Path directory) throws Exception {
        try (final var f = new Fixture(directory, true)) {
            final var script = new Script(f, Mode.DEADLINE);
            final var learner = f.learner(f.adapter(script));
            assertEquals(1, learner.tick().calls());
            assertEquals(
                    "extraction-failed:RESPONSE_RETURNED:LOCAL_GUARD", f.item().reason());
            assertEquals(1, script.completedReservations);
            assertEquals(1, learner.attempts().size());
            final var attempt = learner.attempts().values().iterator().next();
            assertEquals(BestieLearningService.AttemptState.UNCERTAIN, attempt.state());
            assertEquals("UNQUALIFIED", attempt.tokenQualification());
            assertEquals(0, attempt.chargedTokens());
            assertNull(attempt.usageReceipt());
            assertEquals(0, learner.tick().calls());
            assertEquals(attempt, learner.attempts().get(attempt.id()));
            assertTrue(f.records.entries("learner-response").isEmpty());
        }
    }

    @Test
    void primaryAndSuppressedCloseRemainOriginalAndInterruptIsRestored(@TempDir final Path directory) throws Exception {
        for (final var mode : List.of(Mode.CHAT_FAIL, Mode.INTERRUPTED)) {
            try (final var f = new Fixture(privateDirectory(directory), false)) {
                final var script = new Script(f, mode);
                script.closeFailure = new IllegalStateException(CANARY);
                assertFalse(Thread.currentThread().isInterrupted());
                try {
                    final var failure = assertThrows(
                            IOException.class,
                            () -> f.adapter(script)
                                    .extract(f.request(), () -> fail("No reservation before scripted failure")));
                    if (mode == Mode.INTERRUPTED) {
                        assertSame(script.primary, failure.getCause());
                        assertArrayEquals(
                                new Throwable[] {script.closeFailure},
                                failure.getCause().getSuppressed());
                        assertEquals("Learning interrupted", failure.getMessage());
                    } else {
                        assertSame(script.primary, failure);
                        assertSame(script.closeFailure, failure.getSuppressed()[0]);
                        assertEquals(CANARY, failure.getMessage());
                    }
                    assertEquals(
                            mode == Mode.INTERRUPTED, Thread.currentThread().isInterrupted());
                    assertEquals(1, script.taskClosed);
                    assertEquals(0, script.borrowedClosed);
                } finally {
                    Thread.interrupted(); // Do not leak this deliberately tested flag into JUnit.
                }
            }
        }
    }

    @Test
    void postCreationSetupFailureAndResponseFailureKeepTheirOwnStage(@TempDir final Path directory) throws Exception {
        try (final var f = new Fixture(directory, false)) {
            final var setup = new Script(f, Mode.SUCCESS);
            final var request = f.request();
            final var missingInstructions = new BestieLearningService.Request(
                    null,
                    request.evidence(),
                    request.catalogContext(),
                    request.requestPolicy(),
                    request.catalogVersions(),
                    request.destination(),
                    request.maxOutputTokens(),
                    request.accountingPolicy(),
                    request.batchId(),
                    request.deadlineEpochMilli());
            final var setupFailure = assertThrows(
                    NullPointerException.class,
                    () -> f.adapter(setup).extract(missingInstructions, () -> fail("No chat entered")));
            assertEquals("extraction-failed:TASK_CREATED:UNKNOWN", ExistingProviderLearner.failureReason(setupFailure));
            assertEquals(0, setup.chatCalls);
            assertEquals(1, setup.taskClosed);

            final var response = new Script(f, Mode.INVALID_RESPONSE);
            response.closeFailure = new IllegalStateException(CANARY);
            final var callbacks = new AtomicInteger();
            final var responseFailure = assertThrows(
                    IllegalArgumentException.class,
                    () -> f.adapter(response).extract(request, callbacks::incrementAndGet));
            assertEquals(
                    "extraction-failed:RESPONSE_VALIDATION:LOCAL_GUARD",
                    ExistingProviderLearner.failureReason(responseFailure));
            assertSame(response.closeFailure, responseFailure.getSuppressed()[0]);
            assertEquals(1, callbacks.get());
            assertEquals(1, response.taskClosed);
        }
    }

    @Test
    void onlyDirectTypedTimeoutOrInterruptClassifiesNotTextOrNestedCause(@TempDir final Path directory)
            throws Exception {
        for (final var primary : List.of(
                new HttpTimeoutException(CANARY),
                new SocketTimeoutException(CANARY),
                new InterruptedIOException(CANARY),
                new IOException(CANARY),
                new IOException(new HttpTimeoutException(CANARY)))) {
            try (final var f = new Fixture(privateDirectory(directory), false)) {
                final var script = new Script(f, Mode.CHAT_FAIL);
                script.primary = primary;
                final var failure = assertThrows(
                        IOException.class, () -> f.adapter(script).extract(f.request(), () -> fail("No reservation")));
                final var kind = primary instanceof HttpTimeoutException || primary instanceof SocketTimeoutException
                        ? "TIMEOUT"
                        : primary instanceof InterruptedIOException ? "INTERRUPTED" : "UNKNOWN";
                assertEquals("extraction-failed:CHAT_ENTERED:" + kind, ExistingProviderLearner.failureReason(failure));
                assertSame(primary, failure);
                assertFalse(Thread.currentThread().isInterrupted(), "Do not invent an interrupt flag from IOException");
            }
        }
    }

    @Test
    void callbackFailureIsNotCallbackCompletion(@TempDir final Path directory) throws Exception {
        try (final var f = new Fixture(directory, false)) {
            final var script = new Script(f, Mode.AFTER_RESERVATION);
            final var callbackFailure = new IllegalStateException(CANARY);
            final var callbacks = new AtomicInteger();
            final var failure = assertThrows(
                    IllegalStateException.class,
                    () -> f.adapter(script).extract(f.request(), () -> {
                        callbacks.incrementAndGet();
                        throw callbackFailure;
                    }));
            assertEquals("extraction-failed:CHAT_ENTERED:UNKNOWN", ExistingProviderLearner.failureReason(failure));
            assertSame(callbackFailure, failure);
            assertEquals(1, callbacks.get());
            assertEquals(0, script.completedReservations);
            assertEquals(1, script.taskClosed);
        }
    }

    @Test
    void explicitPreTaskGuardAndGenericProviderStayBounded(@TempDir final Path directory) throws Exception {
        try (final var f = new Fixture(directory, false)) {
            final var script = new Script(f, Mode.SUCCESS);
            final var adapter = new ExistingProviderLearner(
                    script, f.settings, f.destination, f.support.mapper(), null, f.support.clock());
            final var failure = assertThrows(
                    IllegalStateException.class, () -> adapter.extract(f.request(), () -> fail("Unqualified")));
            assertEquals(
                    "extraction-failed:BEFORE_TASK_CREATION:LOCAL_GUARD",
                    ExistingProviderLearner.failureReason(failure));
            assertEquals(0, script.taskCreations);
            final var generic = f.learner((request, dispatch) -> {
                dispatch.run();
                throw new HttpTimeoutException(CANARY);
            });
            assertEquals(1, generic.tick().calls());
            assertEquals("extraction-failed", f.item().reason(), "Generic Providers gain no inferred metadata");
            assertEquals(
                    BestieLearningService.AttemptState.UNCERTAIN,
                    generic.attempts().values().iterator().next().state());
        }
    }

    @Test
    void suppressionDisabledFailureFallsBackAndExistingInterruptFlagIsNotCleared(@TempDir final Path directory)
            throws Exception {
        try (final var f = new Fixture(directory, false)) {
            final var script = new Script(f, Mode.CHAT_FAIL);
            script.primary = new SuppressionDisabledFailure();
            final var learner = f.learner(f.adapter(script));
            assertEquals(0, learner.tick().calls());
            assertEquals("extraction-failed", f.item().reason());
            assertTrue(learner.attempts().isEmpty());
            assertEquals(0, script.primary.getSuppressed().length);

            script.primary = new IOException(CANARY);
            Thread.currentThread().interrupt();
            try {
                final var failure = assertThrows(
                        IOException.class, () -> f.adapter(script).extract(f.request(), () -> fail("No reservation")));
                assertSame(script.primary, failure);
                assertTrue(Thread.currentThread().isInterrupted());
                assertEquals("extraction-failed:CHAT_ENTERED:UNKNOWN", ExistingProviderLearner.failureReason(failure));
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void closedVocabularyRejectsArbitrarySuffixAndSuccessDoesNotInventUsage(@TempDir final Path directory)
            throws Exception {
        try (final var f = new Fixture(directory, false)) {
            for (final var reason : List.of(
                    "extraction-failed:CHAT_ENTERED:HTTP_AUTH",
                    "extraction-failed:CHAT_ENTERED:" + CANARY,
                    "extraction-failed:EXTRA:UNKNOWN")) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new BestieLearningSourceObservation.Item(
                                f.sourceId, "a".repeat(64), null, "b".repeat(64), "unknown", reason, 1));
            }
            final var script = new Script(f, Mode.SUCCESS);
            final var calls = new AtomicInteger();
            final var result = f.adapter(script).extract(f.request(), calls::incrementAndGet);
            assertEquals(EMPTY, result.json());
            assertEquals(-1, result.inputTokens());
            assertEquals(-1, result.outputTokens());
            assertEquals(1, calls.get());
            assertEquals(1, script.taskClosed);
            assertEquals(0, script.borrowedClosed);
        }
    }

    private enum Mode {
        CREATE_FAIL,
        CHAT_FAIL,
        AFTER_RESERVATION,
        INVALID_RESPONSE,
        CLOSE_FAIL,
        DOUBLE_RESERVE,
        DEADLINE,
        INTERRUPTED,
        SUCCESS
    }

    private static final class SuppressionDisabledFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private SuppressionDisabledFailure() {
            super(CANARY, null, false, false);
        }
    }

    private static Path privateDirectory(final Path parent) throws IOException {
        return Files.createTempDirectory(
                parent, "case-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static final class Script extends ChatClient {
        private final Fixture fixture;
        private final Mode mode;
        private Exception primary;
        private RuntimeException closeFailure;
        private int taskCreations;
        private int chatCalls;
        private int completedReservations;
        private int taskClosed;
        private int borrowedClosed;

        private Script(final Fixture fixture, final Mode mode) {
            this.fixture = fixture;
            this.mode = mode;
            primary = mode == Mode.INTERRUPTED ? new InterruptedException(CANARY) : new IOException(CANARY);
            if (mode == Mode.CLOSE_FAIL) {
                closeFailure = new IllegalStateException(CANARY);
            }
        }

        @Override
        public ChatClient forTask(final TaskDispatchBudget budget) {
            taskCreations++;
            if (mode == Mode.CREATE_FAIL) {
                throw new IllegalStateException(CANARY);
            }
            return new ChatClient() {
                @Override
                public ChatResult chat(final ChatCompletionRequest request) throws IOException, InterruptedException {
                    return chat(request, () -> false);
                }

                @Override
                public ChatResult chat(final ChatCompletionRequest request, final BooleanSupplier cancelled)
                        throws IOException, InterruptedException {
                    chatCalls++;
                    if (mode == Mode.CHAT_FAIL || mode == Mode.INTERRUPTED) {
                        if (primary instanceof InterruptedException interrupted) {
                            throw interrupted;
                        }
                        if (primary instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        throw (IOException) primary;
                    }
                    budget.reserveWire(request, fixture.route, ApiFlavor.COMPLETIONS, new byte[] {1
                    }); // Scripted local callback, never serialization or a wire send.
                    completedReservations++;
                    if (mode == Mode.DOUBLE_RESERVE) {
                        budget.reserveWire(request, fixture.route, ApiFlavor.COMPLETIONS, new byte[] {1});
                    }
                    if (mode == Mode.AFTER_RESERVATION) {
                        throw new HttpTimeoutException(CANARY);
                    }
                    if (mode == Mode.INVALID_RESPONSE || mode == Mode.CLOSE_FAIL) {
                        budget.settle("learning-single-attempt", new Usage(3L, 2L, 5L));
                    }
                    if (mode == Mode.DEADLINE) {
                        fixture.support.clock().set(fixture.support.clock().millis() + 61_000);
                    }
                    return new ChatResult(
                            mode == Mode.INVALID_RESPONSE ? null : Message.assistant(EMPTY, List.of()), null);
                }

                @Override
                public void close() {
                    taskClosed++;
                    if (closeFailure != null) {
                        throw closeFailure;
                    }
                }
            };
        }

        @Override
        public ProviderConfiguration provider(final ChatSettings settings) {
            throw new AssertionError("No provider lookup or helper evaluation");
        }

        @Override
        public void close() {
            borrowedClosed++;
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final BestieKnowledgeService knowledge;
        private final Path lock;
        private final ProviderConfiguration route;
        private final ChatSettings settings = new ChatSettings("scripted", "literal", null, null);
        private final KnowledgePolicy.Destination destination;
        private final BestieLearningService.Authorization authorization;
        private final BestieLearningRequestPolicy accounting;
        private final String sourceId;

        private Fixture(final Path directory, final boolean countAccounting) throws Exception {
            support = new ArtifactTestSupport(directory);
            support.clock().set(Instant.parse("2026-11-26T12:00:00Z").toEpochMilli());
            records = new KnowledgeRecords(support.journal(), support.mapper());
            sources = new LearningSources(records, support.mapper());
            knowledge = new BestieKnowledgeService(records);
            lock = directory.toRealPath().resolve("learner.lock");
            route = support.mapper()
                    .fromString(
                            ProviderConfiguration.class,
                            "{\"id\":\"scripted\",\"model\":\"literal\",\"api\":\"COMPLETIONS\",\"apiKey\":\"\","
                                    + "\"baseUrl\":\"https://scripted.invalid/v1/chat/completions\","
                                    + "\"contextWindow\":16000,\"outputTokens\":1024,"
                                    + "\"maxConcurrent\":1,\"timeoutSeconds\":1}");
            destination = BestieWorkerSessionFactory.knowledgeDestination(
                    "scripted", BestieLearningSettings.fingerprint(route, support.mapper()), "literal");
            accounting = countAccounting
                    ? new BestieLearningRequestPolicy(
                            BestieLearningRequestPolicy.Mode.FREE_REQUEST_COUNT,
                            "scripted",
                            "literal",
                            route.baseUrl(),
                            BestieLearningRequestPolicy.Billing.FREE,
                            false,
                            32768,
                            60,
                            0,
                            0,
                            null,
                            null,
                            null)
                    : null;
            authorization = new BestieLearningService.Authorization(
                    "auth",
                    true,
                    BestieKnowledgeService.Mode.AUTOMATIC,
                    destination,
                    32,
                    countAccounting ? Long.MAX_VALUE : 1000000,
                    1000000,
                    countAccounting ? 0 : 1,
                    1,
                    7,
                    accounting,
                    support.clock().millis() + 86400000);
            final var policy = new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    support.clock().millis() + 86400000)));
            final var root = Files.createDirectory(
                            directory.resolve("sessions"),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                    .toRealPath();
            sources.registerRealSession(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    new LearningSources.Setup("root", "a1", policy, true, false),
                    root,
                    "session",
                    "project",
                    LearningSources.Purpose.FOREGROUND,
                    new LearningSources.Exposure(List.of(), List.of(), "session", "turn", false));
            final var session = Files.createFile(
                    root.resolve("session.jsonl"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(
                    session,
                    support.mapper().toString(SessionEntry.of(0, "user", "synthetic evidence", null, null)) + "\n");
            Files.setLastModifiedTime(
                    session, FileTime.from(support.clock().instant().minus(Duration.ofHours(1))));
            sourceId = sources.all().getFirst().id();
        }

        private ExistingProviderLearner adapter(final Script script) {
            return new ExistingProviderLearner(
                    script,
                    settings,
                    destination,
                    support.mapper(),
                    (provider, model, flavor, body) -> new LearningRouteQualification.Bounds(
                            "script-only", 6000, 7, LearningRouteQualification.Settlement.COMPLETE_PLAIN_TEXT_TOTAL),
                    support.clock());
        }

        private BestieLearningService.Request request() {
            return new BestieLearningService.Request(
                    "instructions",
                    "evidence",
                    "[]",
                    null,
                    List.of(),
                    destination,
                    7,
                    accounting,
                    accounting == null ? null : "batch",
                    support.clock().millis() + 60000);
        }

        private BestieLearningService learner(final BestieLearningService.Provider provider) {
            return new BestieLearningService(
                    records,
                    sources,
                    knowledge,
                    support.mapper(),
                    support.clock(),
                    lock,
                    () -> authorization,
                    provider);
        }

        private BestieLearningSourceObservation.Item item() {
            return records
                    .latest(
                            BestieLearningSourceObservation.KIND,
                            BestieLearningSourceObservation.ENTITY_ID,
                            BestieLearningSourceObservation.class)
                    .orElseThrow()
                    .items()
                    .stream()
                    .filter(i -> i.sourceId().equals(sourceId))
                    .findFirst()
                    .orElseThrow();
        }

        @Override
        public void close() {
            support.close();
        }
    }
}
