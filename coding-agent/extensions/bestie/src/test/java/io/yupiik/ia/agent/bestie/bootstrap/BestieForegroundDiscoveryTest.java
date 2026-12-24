/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.main.Args;
import io.yupiik.fusion.framework.api.main.ArgsConfigSource;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.httpclient.core.ExtendedHttpClient;
import io.yupiik.ia.agent.bestie.cli.BestieForegroundFrontend;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningLifecycle;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieChildSessions;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieActivityOwners;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook.Origin;
import io.yupiik.ia.agent.core.agent.SubagentSessionOpeningEvent;
import io.yupiik.ia.agent.core.event.EventSender;
import io.yupiik.ia.agent.core.llm.ChatClient;
import io.yupiik.ia.agent.core.llm.ChatCompletionRequest;
import io.yupiik.ia.agent.core.llm.ChatResult;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.PauseEvent;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionStore;
import io.yupiik.llm.client.model.LlmStreamEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ordinary generated product discovery, not a manually composed frontend or listener. */
class BestieForegroundDiscoveryTest {
    @TempDir
    private Path directory;

    @Test
    void frontendAndChildOpeningListenerAreDiscoveredWithoutActivation() throws Exception {
        final var requests = new AtomicInteger();
        Files.createDirectory(
                directory.resolve("bestie"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var args = List.of(
                "bestie",
                "learning",
                "status",
                "--storageHome",
                directory.toString(),
                "--bestie-execution-tempRoot",
                directory.resolve("scratch").toString());
        try (final var container = ConfiguringContainer.of()
                        .register(new ProvidedInstanceBean<>(DefaultScoped.class, Args.class, () -> new Args(args)))
                        .register(new ProvidedInstanceBean<>(
                                DefaultScoped.class, ArgsConfigSource.class, () -> new ArgsConfigSource(args)))
                        .register(new FusionModule() {
                            @Override
                            public BiFunction<RuntimeContainer, FusionBean<?>, FusionBean<?>> beanMapper() {
                                return (runtime, bean) -> bean.type() == ChatClient.class
                                        ? new ProvidedInstanceBean<>(
                                                DefaultScoped.class, ChatClient.class, () -> modelFreeClient(requests))
                                        : bean;
                            }
                        })
                        .start();
                final var frontend = container.lookup(BestieForegroundFrontend.class);
                final var frontends = container.lookups(BestieForegroundFrontend.class);
                final var concrete = container.lookup(BestieChildSessions.class);
                final var concretes = container.lookups(BestieChildSessions.class);
                final var events = container.lookup(EventSender.class);
                final var store = container.lookup(FileSessionStore.class);
                final var stores = container.lookups(SessionStore.class);
                final var sources = container.lookup(LearningSources.class);
                final var allSources = container.lookups(LearningSources.class);
                final var records = container.lookup(KnowledgeRecords.class);
                final var allRecords = container.lookups(KnowledgeRecords.class);
                final var journal = container.lookup(BestieJournal.class);
                final var profile = container.lookup(BestieProductProfile.class);
                final var authority = container.lookup(BestieLearningAuthority.class);
                final var learning = container.lookup(BestieLearningLifecycle.class)) {
            assertEquals(List.of(frontend.instance()), frontends.instance());
            assertEquals(List.of(concrete.instance()), concretes.instance());
            assertTrue(events.instance().hasListeners(SubagentSessionOpeningEvent.class));
            events.instance()
                    .emit(new SubagentSessionOpeningEvent(
                            new Origin(
                                    "unowned-parent",
                                    "child",
                                    "turn",
                                    directory,
                                    new ChatSettings("p", "m", null, null),
                                    null),
                            false,
                            ignored -> fail("Discovery must not attach Bestie history to an unowned session")));
            assertEquals(List.of(store.instance()), stores.instance());
            assertEquals(List.of(sources.instance()), allSources.instance());
            assertEquals(List.of(records.instance()), allRecords.instance());
            assertTrue(store.instance()
                    .dir()
                    .toAbsolutePath()
                    .normalize()
                    .startsWith(profile.instance().home()));
            assertEquals(directory.resolve("bestie"), profile.instance().home());
            final var revision = journal.instance().snapshot().revision();
            assertEquals(revision, records.instance().revision());
            assertNull(authority.instance().get());
            assertFalse(learning.instance().status().authorized());
            assertEquals("disabled", learning.instance().status().eligibility());
            assertEquals(List.of("not-authorized"), learning.instance().tick().reasons());
            assertTrue(sources.instance().all().isEmpty());
            assertEquals(revision, journal.instance().snapshot().revision(), "Discovery/tick must not publish");
            assertEquals(0, requests.get());
            try (final var observations = container.lookup(BestieActivityOwners.class)) {
                final var activity = observations.instance().snapshot();
                assertEquals("local-owner-snapshot", activity.get("foregroundStatus"));
                assertTrue(((List<?>) activity.get("foreground")).isEmpty());
                assertTrue(((List<?>) activity.get("children")).isEmpty());
                assertEquals(revision, journal.instance().snapshot().revision());
                assertEquals(0, requests.get());
            }
        }
        assertEquals(0, requests.get(), "Closing the ordinary container must also remain model-free");
        assertFalse(Files.exists(directory.resolve("bestie/state/learner.lock")));
        assertFalse(Files.exists(directory.resolve("bestie/control")));
    }

    private static ChatClient modelFreeClient(final AtomicInteger requests) {
        return new ChatClient() {
            @Override
            public ChatResult chat(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final BooleanSupplier cancelled) {
                requests.incrementAndGet();
                throw new AssertionError("Discovery must not request a model");
            }

            @Override
            public Message stream(
                    final ChatCompletionRequest request,
                    final Consumer<PauseEvent> pauses,
                    final Consumer<LlmStreamEvent> deltas,
                    final BooleanSupplier cancelled) {
                requests.incrementAndGet();
                throw new AssertionError("Discovery must not stream from a model");
            }

            @Override
            public ChatClient forForegroundClient(final ExtendedHttpClient transport) {
                requests.incrementAndGet();
                throw new AssertionError("Discovery must not open a private model client");
            }
        };
    }
}
