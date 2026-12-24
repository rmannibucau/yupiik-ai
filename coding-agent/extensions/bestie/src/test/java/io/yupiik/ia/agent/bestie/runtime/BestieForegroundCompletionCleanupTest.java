/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.event.Emitter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.core.agent.SubagentDeliveryBus;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.context.BackoffSleeper;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import io.yupiik.ia.agent.core.shell.SessionRuntimeFactory;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import io.yupiik.ia.agent.core.tools.ToolExecutionService;
import io.yupiik.ia.agent.core.tools.ToolRegistry;
import io.yupiik.ia.agent.core.wiring.PrecisionDurationMarkerProvider;
import io.yupiik.ia.agent.core.wiring.ProviderManager;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Model-free completion validation and retry boundaries, using real runtime and home ownership. */
class BestieForegroundCompletionCleanupTest {
    @TempDir
    Path directory;

    @Test
    void nullTurnValidationClosesItsReceiverWithoutNeedingFrontendCleanup() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open();
            assertThrows(IllegalArgumentException.class, () -> session.finishTurn(null));
            assertThrows(IllegalArgumentException.class, session::beginTurn);
            assertTrue(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertNotNull(f.timing(session.id()).closedAt());
            session.close();
        }
    }

    @Test
    void staleTurnValidationFailsClosedButDoesNotCloseTheForeignTurnOwner() {
        try (final var f = new Fixture(directory);
                final var unrelated = f.open()) {
            final var session = f.open();
            final var stale = session.beginTurn();
            session.finishTurn(stale);
            final var foreign = unrelated.beginTurn();
            assertThrows(IllegalArgumentException.class, () -> session.finishTurn(stale));
            assertTrue(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertFalse(f.gate.foregroundGenerationClosed(unrelated.id(), 1));
            unrelated.finishTurn(foreign);
            session.close();
        }
    }

    @Test
    void foreignTurnValidationRetiresOnlyTheReceiver() {
        try (final var f = new Fixture(directory);
                final var unrelated = f.open()) {
            final var session = f.open();
            final var foreign = unrelated.beginTurn();
            assertThrows(IllegalArgumentException.class, () -> session.finishTurnOrClose(foreign));
            assertTrue(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertFalse(f.gate.foregroundGenerationClosed(unrelated.id(), 1));
            unrelated.finishTurn(foreign);
            session.close();
        }
    }

    @Test
    void staleCompletionOnClosedHandleDoesNotRetireResumedGeneration() {
        try (final var f = new Fixture(directory)) {
            final var old = f.open();
            final var stale = old.beginTurn();
            old.finishTurn(stale);
            old.close();
            try (final var resumed = f.sessions.resume(old.id(), f.selection())) {
                final var current = resumed.beginTurn();
                final var retirements = f.retirements.get();
                assertEquals(2, current.generation());
                assertThrows(IllegalArgumentException.class, () -> old.finishTurnOrClose(stale));
                assertEquals(retirements, f.retirements.get());
                assertFalse(f.gate.foregroundGenerationClosed(old.id(), 2));
                assertNull(f.timing(old.id()).closedAt());
                resumed.finishTurn(current);
            }
        }
    }

    @Test
    void sideQuestionValidationClosesTheOwnedAuxiliaryResources() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open();
            final var turn = session.beginTurn();
            final var sideCloses = new AtomicInteger();
            final var side = session.beginSideQuestion(new BestieChildSessions() {
                @Override
                public SubagentSessionHook.History open(
                        final SubagentSessionHook.Origin origin, final ChildState authority) {
                    return new SubagentSessionHook.History() {
                        @Override
                        public void append(final SessionEntry entry) {
                            fail("No child evidence is dispatched by this test");
                        }

                        @Override
                        public void close() {
                            sideCloses.incrementAndGet();
                        }
                    };
                }
            });
            assertThrows(IllegalArgumentException.class, () -> session.finishTurnOrClose(turn));
            assertTrue(side.resources().drained());
            assertEquals(1, sideCloses.get());
            assertTrue(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertThrows(IllegalArgumentException.class, session::beginTurn);
            session.close();
            assertEquals(1, sideCloses.get());
        }
    }

    @Test
    void validationFailurePreservesCleanupFailureAndLaterExplicitCloseCanRetry() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open();
            session.beginTurn();
            f.terminated.set(false);
            final var failure = assertThrows(IllegalArgumentException.class, () -> session.finishTurnOrClose(null));
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(IllegalArgumentException.class, failure.getSuppressed()[0]);
            assertEquals(1, f.retirements.get(), "Validation owns exactly one immediate retirement attempt");
            assertFalse(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertNull(f.timing(session.id()).closedAt());
            assertThrows(IllegalStateException.class, () -> f.sessions.resume(session.id(), f.selection()));
            assertThrows(IllegalArgumentException.class, session::close);
            assertEquals(2, f.retirements.get(), "A later deliberate close still retries retained debt");
            f.terminated.set(true);
            session.close();
            assertTrue(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertNotNull(f.timing(session.id()).closedAt());
            final var retirements = f.retirements.get();
            session.close();
            assertEquals(retirements, f.retirements.get());
        }
    }

    @Test
    void failedClosurePublicationRetriesWithoutRepeatingSuccessfulRuntimeRetirement() {
        try (final var f = new Fixture(directory)) {
            final var session = f.open();
            final var turn = session.beginTurn();
            session.finishTurn(turn);
            f.failPublication.set(true);
            assertThrows(BestieJournal.JournalException.class, session::close);
            assertEquals(2, f.retirements.get(), "Runtime retirement followed by independent owner verification");
            f.failSync.set(false);
            session.close();
            assertEquals(3, f.retirements.get(), "Retry owner publication only, not the drained runtime retirement");
            assertTrue(f.gate.foregroundGenerationClosed(session.id(), 1));
            assertNotNull(f.timing(session.id()).closedAt());
            session.close();
            assertEquals(3, f.retirements.get());
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support;
        private final KnowledgeRecords records;
        private final BestieForegroundSessions sessions;
        private final ServiceAdmissionGate gate;
        private final BestieKnowledgeAdapter adapter;
        private final ChatClient client;
        private final SubagentDeliveryBus bus = new SubagentDeliveryBus();
        private final AtomicBoolean terminated = new AtomicBoolean(true);
        private final AtomicBoolean failSync = new AtomicBoolean();
        private final AtomicBoolean failPublication = new AtomicBoolean();
        private final AtomicInteger retirements = new AtomicInteger();
        private final ChatSettings settings = new ChatSettings("p", "m", null, null);
        private final KnowledgePolicy.Destination destination;
        private final Path directory;

        private Fixture(final Path directory) {
            this.directory = directory;
            support = new ArtifactTestSupport(directory.resolve("mapper"));
            final var mapper = support.mapper();
            final var clock = support.clock();
            final var configuration =
                    mapper.fromString(CodingAgentConfiguration.class, """
                        {"storageHome":"%s","workingDir":"%s","mode":"BUILD",
                         "compaction":{"enabled":false,"mode":"NO_LLM","retriesMaxAttempts":1},"llm":{"maxIterations":4},
                         "pruning":{},"compression":{},"optimize":{},"todos":{},"memory":{"mode":"AUTO"},
                         "skills":{"enabled":false,"exclusiveRoots":true,"roots":[]},"httpClient":{},
                         "tools":{"parallelReadonly":false},
                         "sandbox":{"enabled":false,"helper":{"executable":"never-launch"},"macOs":{"experimental":false},
                           "filesystem":{"allowRead":[],"allowWrite":[],"denyRead":[],"denyWrite":[]},
                           "network":{"allowedDomains":[]},"trustedIntegrations":[],"environment":{"inherit":[],"set":{}},
                           "unix":{"socketBridges":[]}},
                         "provider":{"providers":[{"id":"p","model":"m","api":"COMPLETIONS",
                           "baseUrl":"https://example.invalid/v1/chat/completions","contextWindow":32000,"outputTokens":1024}]}}
                        """.formatted(directory, directory));
            final var journal = new BestieJournal(directory.resolve("journal"), path -> {
                if (failSync.get()) {
                    throw new IOException("Scripted closure publication failure");
                }
                try (final var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                    channel.force(true);
                }
            });
            records = new KnowledgeRecords(journal, mapper);
            final var sources = new LearningSources(records, mapper);
            final var knowledge = new BestieKnowledgeService(records);
            gate = new ServiceAdmissionGate(directory, journal, mapper);
            final var store = new FileSessionStore(configuration, mapper, clock);
            final var providers = new ProviderManager(configuration, mapper);
            final var routes = new BestieForegroundRoutes(providers, mapper);
            destination = routes.destination(settings);
            adapter = testAdapter(knowledge, records, clock, () -> BestieKnowledgeService.Mode.OFF);
            client = new ChatClient(configuration, mapper, providers, clock, null) {
                @Override
                public ChatResult chat(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final BooleanSupplier cancelled) {
                    throw new AssertionError("Completion cleanup must not dispatch a model request");
                }

                @Override
                public Message stream(
                        final ChatCompletionRequest request,
                        final Consumer<PauseEvent> pauses,
                        final Consumer<LlmStreamEvent> deltas,
                        final BooleanSupplier cancelled) {
                    throw new AssertionError("Completion cleanup must not dispatch a model request");
                }
            };
            final var emitter = new EventSender(new Emitter() {
                @Override
                public <T> void emit(final T event) {}
            });
            final var factory = new SessionRuntimeFactory(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    bus,
                    client,
                    ToolRegistry.isolated(List.of()),
                    new ToolExecutionService(configuration, emitter, List.of()),
                    configuration,
                    null,
                    store,
                    null,
                    null,
                    providers,
                    null,
                    null,
                    null,
                    null,
                    mapper,
                    emitter,
                    clock,
                    new PrecisionDurationMarkerProvider(),
                    new BackoffSleeper(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            sessions = new BestieForegroundSessions(
                    records,
                    knowledge,
                    sources,
                    adapter,
                    new BestieForegroundOwnership(directory, journal, mapper),
                    (id, generation, selected, authority) -> factory.create(id, id, selected.workdir(), false),
                    store,
                    new BestieForegroundOwnership.TerminationVerifier() {
                        @Override
                        public boolean allResourcesTerminated(final String id, final long generation) {
                            return terminated.get();
                        }

                        @Override
                        public void retire(final String id, final long generation) {
                            if (retirements.incrementAndGet() == 2 && failPublication.get()) {
                                failSync.set(true); // After physical retirement, just before owner receipt publication.
                            }
                        }
                    },
                    clock,
                    routes,
                    new BestieExecutions());
        }

        private KnowledgePolicy policy() {
            return new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "policy",
                    "1",
                    List.of(destination),
                    true,
                    true,
                    support.clock().instant().plus(Duration.ofDays(30)).toEpochMilli())));
        }

        private BestieForegroundSessions.Selection selection() {
            return new BestieForegroundSessions.Selection(
                    directory, directory.toString(), destination, policy(), "", Set.of(), 24000, false, settings, null);
        }

        private BestieForegroundSessions.Session open() {
            return sessions.openNew(
                    new LearningSources.Setup("foreground", "1", policy(), true, false), selection(), null);
        }

        private BestieForegroundSessionTiming timing(final String id) {
            return records.latest("foreground-transcript-time", id, BestieForegroundSessionTiming.class)
                    .orElseThrow();
        }

        @Override
        public void close() {
            bus.close();
            client.close();
            adapter.close();
            support.close();
        }
    }
}
