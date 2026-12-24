/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.framework.api.ConfiguringContainer;
import io.yupiik.fusion.framework.api.RuntimeContainer;
import io.yupiik.fusion.framework.api.container.FusionBean;
import io.yupiik.fusion.framework.api.container.FusionListener;
import io.yupiik.fusion.framework.api.container.FusionModule;
import io.yupiik.fusion.framework.api.container.bean.ProvidedInstanceBean;
import io.yupiik.fusion.framework.api.scope.DefaultScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.cli.BestieBackupOperations;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.runtime.BestieChildSessions;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.agent.SubagentSessionHook;
import io.yupiik.ia.agent.core.agent.SubagentSessionOpeningEvent;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.Map;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieOwnedServiceScopingTest {
    @TempDir
    Path directory;

    @Test
    void discoveredServicesUseRealConstructorsAndShareApplicationScopeWithoutOpeningStorage() throws Exception {
        try (final var fixture = new Fixture();
                final var container = fixture.container(fixture.profile);
                final var first = container.lookup(BestieChildSessions.class);
                final var second = container.lookup(BestieChildSessions.class);
                final var backups = container.lookup(BestieBackupOperations.class)) {
            assertSame(first.instance(), second.instance());
            // Calling the lazy proxy must construct the validated service, not use inert proxy fields.
            first.instance()
                    .opening(new SubagentSessionOpeningEvent(
                            fixture.legacyOrigin(),
                            false,
                            ignored -> fail("Unregistered sessions must not attach Bestie history")));
            assertFalse(Files.exists(fixture.store.dir()));
            assertFalse(Files.exists(fixture.profile.home().resolve("state/journal")));
            assertEquals(
                    0L,
                    ((Number) ((Map<?, ?>) fixture.mapper.fromString(
                                            Object.class, backups.instance().list()))
                                    .get("journalRevision"))
                            .longValue());
        }
    }

    @Test
    void scopedChildConstructionCannotBypassPrivateStoreContainment() throws Exception {
        try (final var fixture = new Fixture();
                final var container = fixture.container(new BestieProductProfile(
                        directory.resolve("ordinary"), directory.resolve("ordinary/configuration.json"),
                        directory.resolve("other"), directory.resolve("other/configuration.json")));
                final var children = container.lookup(BestieChildSessions.class)) {
            assertEquals(
                    "Child sessions require private Bestie storage",
                    assertThrows(
                                    IllegalArgumentException.class,
                                    () -> children.instance()
                                            .opening(new SubagentSessionOpeningEvent(
                                                    fixture.legacyOrigin(), false, ignored -> {})))
                            .getMessage());
            assertFalse(Files.exists(fixture.store.dir()));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7, 8})
    void childRealConstructorRequiresEveryDependency(final int missing) throws Exception {
        try (final var fixture = new Fixture()) {
            assertThrows(
                    NullPointerException.class,
                    () -> new BestieChildSessions(
                            missing == 0 ? null : fixture.records,
                            missing == 1 ? null : fixture.knowledge,
                            missing == 2 ? null : fixture.sources,
                            missing == 3 ? null : fixture.store,
                            missing == 4 ? null : fixture.mapper,
                            missing == 5 ? null : fixture.clock,
                            missing == 6 ? null : fixture.configuration,
                            missing == 7 ? null : fixture.profile,
                            missing == 8 ? null : new BestieExecutions()));
            assertFalse(Files.exists(fixture.store.dir()));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void backupRealConstructorRequiresEveryDependencyIncludingBorrowedOwner(final int missing) throws Exception {
        try (final var fixture = new Fixture()) {
            assertThrows(
                    NullPointerException.class,
                    () -> new BestieBackupOperations(
                            missing == 0 ? null : fixture.journal,
                            missing == 1 ? null : fixture.mapper,
                            missing == 2 ? null : fixture.clock,
                            missing == 3 ? null : fixture.configuration,
                            missing == 4 ? null : fixture.owner));
            assertFalse(Files.exists(fixture.profile.home().resolve("state/journal")));
        }
    }

    private final class Fixture implements AutoCloseable {
        private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();
        private final JsonMapper mapper = support.mapper();
        private final Clock clock = Clock.systemUTC();
        private final BestieProductProfile profile = new BestieProductProfile(
                directory.resolve("ordinary"), directory.resolve("ordinary/configuration.json"),
                directory.resolve("bestie"), directory.resolve("bestie/configuration.json"));
        private final BestieConfigurationService configuration = support.service(profile);
        private final BestieJournal journal = new BestieJournal(profile.home().resolve("state/journal"));
        private final KnowledgeRecords records = new KnowledgeRecords(journal, mapper);
        private final BestieKnowledgeService knowledge = new BestieKnowledgeService(records);
        private final LearningSources sources = new LearningSources(records, mapper);
        private final FileSessionStore store = new FileSessionStore(
                mapper.fromString(
                        CodingAgentConfiguration.class,
                        mapper.toString(Map.of("storageHome", profile.home().toString()))),
                mapper,
                clock);
        private final BestieManagement.Owner owner;

        private Fixture() throws Exception {
            Files.createDirectory(
                    profile.home(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            owner = new BestieDomainProducer().managementOwner(profile);
        }

        private SubagentSessionHook.Origin legacyOrigin() {
            return new SubagentSessionHook.Origin(
                    "parent", "child", "turn", directory, new ChatSettings("p", "m", null, null), null);
        }

        private RuntimeContainer container(final BestieProductProfile selectedProfile) {
            return ConfiguringContainer.of()
                    .register(new FusionModule() {
                        @Override
                        public BiPredicate<RuntimeContainer, FusionBean<?>> beanFilter() {
                            return (runtime, bean) -> bean.type() == BestieChildSessions.class
                                    || bean.type() == BestieExecutions.class
                                    || bean.type() == BestieBackupOperations.class
                                    || bean instanceof ProvidedInstanceBean<?>;
                        }

                        @Override
                        public BiPredicate<RuntimeContainer, FusionListener<?>> listenerFilter() {
                            return (runtime, listener) -> false;
                        }
                    })
                    .register(
                            provided(KnowledgeRecords.class, records),
                            provided(BestieKnowledgeService.class, knowledge),
                            provided(LearningSources.class, sources),
                            provided(FileSessionStore.class, store),
                            provided(JsonMapper.class, mapper),
                            provided(Clock.class, clock),
                            provided(BestieConfigurationService.class, configuration),
                            provided(BestieProductProfile.class, selectedProfile),
                            provided(BestieJournal.class, journal),
                            provided(BestieManagement.Owner.class, owner))
                    .start();
        }

        @Override
        public void close() {
            support.close();
        }
    }

    private static <T> ProvidedInstanceBean<T> provided(final Class<T> type, final T value) {
        return new ProvidedInstanceBean<>(DefaultScoped.class, type, () -> value);
    }
}
