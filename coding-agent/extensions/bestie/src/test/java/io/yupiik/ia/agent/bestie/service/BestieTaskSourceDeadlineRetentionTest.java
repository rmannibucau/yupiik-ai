/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.service;

import static io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeTestSupport.testAdapter;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.coordinator.CoordinatorModels.RunSpec;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeAdapter;
import io.yupiik.ia.agent.bestie.knowledge.BestieKnowledgeService;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgePolicy;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.LearningSources;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.runtime.BestieExecutions;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessionTiming;
import io.yupiik.ia.agent.bestie.runtime.BestieTaskSessions;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.storage.RetentionRules;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.security.SecretRedactor;
import io.yupiik.ia.agent.core.security.SecretRegistry;
import io.yupiik.ia.agent.core.security.SecretSessionModes;
import io.yupiik.ia.agent.core.security.SecretVault;
import io.yupiik.ia.agent.core.session.FileSessionStore;
import io.yupiik.ia.agent.core.session.SessionEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTaskSourceDeadlineRetentionTest {
    @TempDir
    Path directory;

    @Test
    void unchangedSourceStillUsesTheDefaultSevenDayBoundary() throws Exception {
        try (final var f = new Fixture(directory, true)) {
            f.at(f.created.plus(Duration.ofDays(7)).minusMillis(1));
            assertEquals(
                    0,
                    f.retention(f.records, f.gate, true)
                            .maintain(RetentionRules.defaults(), 250)
                            .redacted());
            assertFalse(f.sources.expired(f.session.sourceId()));
            f.assertPrivate();
            f.at(f.created.plus(Duration.ofDays(7)));
            assertEquals(
                    1,
                    f.retention(f.records, f.gate, true)
                            .maintain(RetentionRules.defaults(), 250)
                            .redacted());
            assertTrue(f.sources.expired(f.session.sourceId()));
            assertFalse(Files.readString(f.store.path(f.session.id())).contains("private-task-content"));
        }
    }

    @Test
    void sourcePolicyShorteningExpiresAtExactBoundaryWithoutRewritingCreationTiming() throws Exception {
        try (final var f = new Fixture(directory, true)) {
            final var timing = f.records
                    .latest("task-transcript-time", f.session.id(), BestieTaskSessionTiming.class)
                    .orElseThrow();
            f.shorten();
            f.at(f.deadline.minusMillis(1));
            assertEquals(
                    0,
                    f.retention(f.records, f.gate, true)
                            .maintain(RetentionRules.defaults(), 250)
                            .redacted());
            assertFalse(f.sources.expired(f.session.sourceId()));
            f.assertPrivate();
            f.at(f.deadline);
            final var result = f.retention(f.records, f.gate, true).maintain(RetentionRules.defaults(), 250);
            assertEquals(1, result.redacted(), result.toString());
            assertEquals(0, result.held(), result.toString());
            assertTrue(f.sources.expired(f.session.sourceId()));
            assertFalse(Files.readString(f.store.path(f.session.id())).contains("private-task-content"));
            assertEquals(
                    timing,
                    f.records
                            .latest("task-transcript-time", f.session.id(), BestieTaskSessionTiming.class)
                            .orElseThrow());
        }
    }

    @Test
    void interruptedCleanupRemainsExpiredAfterJournalRestartClockRollbackAndCeilingRaise() throws Exception {
        try (final var f = new Fixture(directory, true)) {
            f.shorten();
            final var unknown = f.store.sessionDir(f.session.id()).resolve(f.session.id() + ".unknown");
            Files.writeString(unknown, "unsupported-copy");
            f.at(f.deadline);
            final var first = f.retention(f.records, f.gate, true).maintain(RetentionRules.defaults(), 250);
            assertEquals(1, first.held(), first.toString());
            assertEquals(0, first.redacted());
            assertTrue(f.sources.expired(f.session.sourceId()));
            f.assertPrivate();
            f.support.journal().checkpoint();
            Files.delete(unknown);
            f.at(f.created);
            final var restarted = new BestieJournal(directory.resolve("journal"));
            final var records = new KnowledgeRecords(restarted, f.support.mapper());
            final var gate = new ServiceAdmissionGate(directory, restarted, f.support.mapper());
            assertEquals(
                    1,
                    f.retention(records, gate, true)
                            .maintain(new RetentionRules(Duration.ofDays(30)), 250)
                            .redacted());
            assertFalse(Files.readString(f.store.path(f.session.id())).contains("private-task-content"));
            assertTrue(new LearningSources(records, f.support.mapper()).expired(f.session.sourceId()));
            assertEquals(
                    Map.of("state", "unknown"),
                    records.latest("effect-receipt", "independent", Map.class).orElseThrow());
            assertTrue(records.exclusions().isEmpty(), "Routine expiry must not become a knowledge privacy purge");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invocation-hold", "explicit-hold", "import-alias", "unclosed"})
    void shorterDeadlineNeverGrantsDeletionAuthority(final String hold) throws Exception {
        try (final var f = new Fixture(directory, !hold.equals("unclosed"))) {
            f.shorten();
            switch (hold) {
                case "explicit-hold" ->
                    f.records.commit(
                            KnowledgeRecords.transaction(),
                            f.records.revision(),
                            "session-retention-hold",
                            f.session.id(),
                            Map.of("state", "safety"));
                case "import-alias" ->
                    f.sources.importHistorical(
                            KnowledgeRecords.transaction(),
                            f.records.revision(),
                            new LearningSources.Setup("alias", "1", f.policy(7), true, true),
                            f.store.dir(),
                            f.session.id(),
                            directory.toString());
                default -> {
                    /* Closure and the invocation allow-list below supply the remaining holds. */
                }
            }
            final var retention = f.retention(f.records, f.gate, !hold.equals("invocation-hold"));
            final var plain = f.store.path(f.session.id());
            final var original = Files.readString(plain);
            Files.writeString(plain, original.repeat(20));
            retention.compressRetained(RetentionRules.defaults());
            assertFalse(Files.exists(Path.of(plain + ".gz")));
            assertEquals(original.repeat(20), Files.readString(plain));
            Files.writeString(plain, original);
            f.at(f.created.plus(Duration.ofDays(7)));
            final var result = retention.maintain(RetentionRules.defaults(), 250);
            assertEquals(0, result.redacted(), result.toString());
            assertEquals(1, result.held(), result.toString());
            assertFalse(f.sources.expired(f.session.sourceId()));
            f.assertPrivate();
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ArtifactTestSupport support;
        private final KnowledgeRecords records;
        private final LearningSources sources;
        private final FileSessionStore store;
        private final ServiceAdmissionGate gate;
        private final BestieKnowledgeAdapter adapter;
        private final BestieTaskSessions.Session session;
        private final Instant created;
        private final Instant deadline;
        private final String invocation;

        private Fixture(final Path directory, final boolean closed) throws Exception {
            support = new ArtifactTestSupport(directory);
            created = support.clock().instant();
            deadline = created.plus(Duration.ofDays(2));
            final var mapper = support.mapper();
            final var configuration = mapper.fromString(
                    CodingAgentConfiguration.class,
                    mapper.toString(Map.of("storageHome", directory.toString(), "workingDir", directory.toString())));
            records = new KnowledgeRecords(support.journal(), mapper);
            sources = new LearningSources(records, mapper);
            gate = new ServiceAdmissionGate(directory, support.journal(), mapper);
            store = new FileSessionStore(configuration, mapper, support.clock());
            final var knowledge = new BestieKnowledgeService(records);
            adapter = testAdapter(knowledge, records, support.clock(), () -> BestieKnowledgeService.Mode.OFF);
            final var destination = new KnowledgePolicy.Destination("test", "exact-provider");
            final var pin = knowledge.pin(
                    KnowledgeRecords.transaction(),
                    "task-pin",
                    directory.toString(),
                    "",
                    destination,
                    Set.of(),
                    24000,
                    created);
            final var bound = adapter.bind(pin, directory, "admitted", "invocation", policy(7), null);
            final var task = mapper.fromString(
                    TaskDefinition.class, mapper.toString(Map.of("project", directory.toString(), "modelRef", "$p/m")));
            final var spec = new RunSpec(
                    "task", "1", "1", task, Map.of(), Map.of(), List.of(), created.toString(), null, "agent-task", "");
            invocation = records.specFingerprint(spec);
            final var sessions = new BestieTaskSessions(
                    records,
                    knowledge,
                    sources,
                    store,
                    gate,
                    mapper,
                    support.clock(),
                    (run, route) -> new LearningSources.Setup("tasks", "1", policy(7), true, false),
                    new SecretRedactor(
                            new SecretRegistry(configuration, List.of(), new SecretVault(), List.of()),
                            new SecretSessionModes()),
                    new BestieExecutions());
            session = sessions.open(spec, bound, new ChatSettings("p", "m", null, null), () -> true);
            Files.setPosixFilePermissions(store.dir(), PosixFilePermissions.fromString("rwx------"));
            session.evidenceAppender(session.id())
                    .accept(SessionEntry.of(1, "user", "private-task-content", null, null, null));
            if (closed) {
                session.close();
            }
            records.commit(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    "effect-receipt",
                    "independent",
                    Map.of("state", "unknown"));
        }

        private KnowledgePolicy policy(final int days) {
            return new KnowledgePolicy(List.of(new KnowledgePolicy.Binding(
                    "owner",
                    "1",
                    List.of(new KnowledgePolicy.Destination("test", "exact-provider")),
                    true,
                    true,
                    created.plus(Duration.ofDays(days)).toEpochMilli())));
        }

        private void shorten() {
            sources.eligibility(
                    KnowledgeRecords.transaction(),
                    records.revision(),
                    session.sourceId(),
                    true,
                    "shortened",
                    policy(2));
        }

        private void at(final Instant time) {
            support.clock().set(time.toEpochMilli());
        }

        private void assertPrivate() throws Exception {
            assertTrue(Files.readString(store.path(session.id())).contains("private-task-content"));
        }

        private BestieTaskSessionRetention retention(
                final KnowledgeRecords authority, final ServiceAdmissionGate admission, final boolean allowed) {
            return new BestieTaskSessionRetention(
                    authority,
                    new LearningSources(authority, support.mapper()),
                    store,
                    admission,
                    support.mapper(),
                    support.clock(),
                    () -> new BestieTaskSessionRetention.Holds(
                            authority.revision(), allowed ? Set.of(invocation) : Set.of()));
        }

        @Override
        public void close() {
            session.close();
            adapter.close();
            support.close();
        }
    }
}
